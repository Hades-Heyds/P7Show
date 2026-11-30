// srbridge —— 仪表侧常驻推流进程（P2 灰度阶段 B）
//
// 目标：替代 srstream.sh + nc 的「每帧 fork 一次 shell、每次新建 TCP 连接」模型，
// 改为常驻进程 + 常驻采集管道 + 长连接复用，降低单帧开销与连接抖动。
//
// 与车机侧 handler_p2.sh v2 的契约：
//   - 每帧固定 34 行，帧首行以 "T=" 开头（与 srparse.awk 输出一致）
//   - 不发送任何额外分隔符，接收端按 ^T= 判定帧边界
//   - 长连接会让 handler 的「每连接一段 .part」永不收尾，因此本进程必须周期性
//     主动断开重连（-recycle，默认 100 帧），让接收端按段滚动生效
//
// 编译（开发端 Go 1.20.14）：
//   CGO_ENABLED=0 GOOS=linux GOARCH=arm GOARM=7 go build -trimpath \
//     -ldflags "-s -w" -o srbridge srbridge.go
//
// 运行（仪表侧）：
//   ./srbridge -addr 172.20.1.40:7001 -log /data/p7assist/probe/srbridge.log
//   调试：./srbridge -stdout -once -cmd "/data/p7assist/probe/srframe.sh -n 1"
package main

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"os/exec"
	"strings"
	"sync/atomic"
	"time"
)

const (
	frameLinesDefault = 34
	staleFrameDefault = 10 * time.Second
)

type frame struct {
	lines []string
	at    time.Time
}

type stats struct {
	collected  int64 // 采集到的完整帧
	sent       int64 // 成功写出 socket 的帧
	short      int64 // 行数不足被丢弃
	overflow   int64 // 行数超限被丢弃（35 行异常帧）
	dropped    int64 // 队列满被丢弃（背压）
	writeErr   int64 // 写失败
	reconnects int64
	cmdRestart int64
}

func (s *stats) line() string {
	return fmt.Sprintf("frames=%d sent=%d short=%d over=%d drop=%d werr=%d recon=%d crestart=%d",
		atomic.LoadInt64(&s.collected), atomic.LoadInt64(&s.sent),
		atomic.LoadInt64(&s.short), atomic.LoadInt64(&s.overflow),
		atomic.LoadInt64(&s.dropped), atomic.LoadInt64(&s.writeErr),
		atomic.LoadInt64(&s.reconnects), atomic.LoadInt64(&s.cmdRestart))
}

var verbose bool

func vlog(format string, args ...interface{}) {
	if verbose {
		log.Printf(format, args...)
	}
}

func main() {
	var (
		addr     = flag.String("addr", "172.20.1.40:7001", "车机接收端 host:port")
		cmdStr   = flag.String("cmd", "/data/p7assist/probe/srframe.sh -n 1", "采集命令（其 stdout 即 34 行 KEY=VALUE 帧）")
		shell    = flag.String("shell", "sh", "执行采集命令的解释器（车机为 sh，本机自测可改为 powershell.exe）")
		lines    = flag.Int("lines", frameLinesDefault, "每帧行数")
		interval = flag.Duration("interval", 0, "最小帧间隔（0=不限制，上游多快就多快）")
		recycle  = flag.Int("recycle", 100, "每连接推送多少帧后主动断开重连（0=不断开，会让接收端段无限增长）")
		reconGap = flag.Duration("reconnect", 2*time.Second, "重连退避")
		wTimeout = flag.Duration("write-timeout", 3*time.Second, "单帧写超时")
		fTimeout = flag.Duration("frame-timeout", staleFrameDefault, "采集管道多久无帧首行则重启管道")
		queue    = flag.Int("queue", 8, "帧队列深度，满则丢最旧（保实时）")
		logPath  = flag.String("log", "", "日志文件（空=仅 stderr）")
		lockPath = flag.String("lock", "/data/p7assist/probe/.srbridge.lock", "单实例锁文件")
		toStdout = flag.Bool("stdout", false, "不发 socket，帧直接打到 stdout（离线自检）")
		once     = flag.Bool("once", false, "推送一帧后退出（冒烟测试）")
		maxN     = flag.Int("max", 0, "推送 N 帧后退出（0=常驻，自测用）")
		dump     = flag.Bool("v", false, "详细日志")
	)
	flag.Parse()
	verbose = *dump

	if *logPath != "" {
		rotate(*logPath, 512*1024)
		f, err := os.OpenFile(*logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0644)
		if err == nil {
			log.SetOutput(f)
		} else {
			fmt.Fprintf(os.Stderr, "open log fail: %v\n", err)
		}
	}
	log.SetFlags(log.LstdFlags)
	log.Printf("srbridge start addr=%s lines=%d recycle=%d cmd=%q", *addr, *lines, *recycle, *cmdStr)

	if !*toStdout && *lockPath != "" {
		unlock, err := acquireLock(*lockPath)
		if err != nil {
			log.Printf("another instance running (%v), exit", err)
			os.Exit(2)
		}
		defer unlock()
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	st := &stats{}
	frames := make(chan frame, *queue)

	done := make(chan struct{})
	go func() {
		collect(ctx, *shell, *cmdStr, *lines, *interval, *fTimeout, frames, st)
		close(frames)
		close(done)
	}()

	sinkDone := make(chan struct{})
	go func() {
		if *toStdout {
			sinkStdout(ctx, frames, st, *once, *maxN)
		} else {
			sinkNet(ctx, *addr, frames, st, *recycle, *reconGap, *wTimeout, *once, *maxN)
		}
		close(sinkDone)
	}()

	sig := make(chan os.Signal, 2)
	notifySignals(sig)
	for {
		select {
		case s := <-sig:
			if isHangup(s) {
				log.Printf("SIGHUP ignored (log reopen not needed), stats %s", st.line())
				continue
			}
			log.Printf("signal %v, shutting down. stats %s", s, st.line())
			cancel()
			return
		case <-done:
			log.Printf("collector exited. stats %s", st.line())
			cancel()
			return
		case <-sinkDone:
			// 推送侧主动结束（-once / -max / 采集端 EOF）：收尾退出，不留常驻空壳
			log.Printf("sink exited, shutting down. stats %s", st.line())
			cancel()
			time.Sleep(50 * time.Millisecond)
			return
		}
	}
}

// collect 常驻运行采集命令，把它 stdout 的 34 行 KEY=VALUE 拼成帧。
// 命令自行退出或长时间无帧首行时，重启命令（不重建 Go 进程）。
func collect(ctx context.Context, shell, cmdStr string, lines int, interval time.Duration, fTimeout time.Duration, out chan frame, st *stats) {
	backoff := time.Second
	for ctx.Err() == nil {
		start := time.Now()
		cmd := exec.Command(shell, "-c", cmdStr)
		cmd.Stderr = nil
		stdout, err := cmd.StdoutPipe()
		if err != nil {
			log.Printf("pipe fail: %v", err)
			sleep(ctx, backoff)
			continue
		}
		if err := cmd.Start(); err != nil {
			log.Printf("start cmd fail: %v", err)
			sleep(ctx, backoff)
			if backoff < 10*time.Second {
				backoff *= 2
			}
			continue
		}
		backoff = time.Second
		vlog("cmd started pid=%d", cmd.Process.Pid)
		// 进程退出/取消时必须带走采集子进程，否则残留 sh 会一直占着 stdout 管道
		procDone := make(chan struct{})
		go func(pid int) {
			select {
			case <-ctx.Done():
				killPID(pid)
			case <-procDone:
			}
		}(cmd.Process.Pid)

		buf := make([]string, 0, lines)
		sc := bufio.NewScanner(stdout)
		sc.Buffer(make([]byte, 64*1024), 256*1024)
		lastBeat := time.Now()
		staleKill := make(chan struct{})
		go func(pid int) {
			t := time.NewTicker(time.Second)
			defer t.Stop()
			for {
				select {
				case <-staleKill:
					return
				case <-ctx.Done():
					return
				case <-t.C:
					if fTimeout > 0 && time.Since(lastBeat) > fTimeout {
						log.Printf("no frame for %v, kill cmd pid=%d", fTimeout, pid)
						staleKill <- struct{}{}
						killPID(pid)
						return
					}
				}
			}
		}(cmd.Process.Pid)

		for sc.Scan() {
			lastBeat = time.Now()
			line := strings.TrimRight(sc.Text(), "\r")
			if strings.HasPrefix(line, "T=") {
				if len(buf) == lines {
					emit(ctx, out, buf, st)
				} else if len(buf) > 0 {
					atomic.AddInt64(&st.short, 1)
					vlog("drop partial frame lines=%d", len(buf))
				}
				buf = buf[:0]
			} else if len(buf) == 0 {
				// 帧首必须是 T=；能走到这里说明上一帧行数超过 lines，是溢出残留行
				atomic.AddInt64(&st.overflow, 1)
				continue
			}
			buf = append(buf, line)
			if len(buf) == lines {
				emit(ctx, out, buf, st)
				buf = buf[:0]
			} else if len(buf) > lines {
				// 理论上到不了这里（满即发），防御性处理
				atomic.AddInt64(&st.overflow, 1)
				buf = buf[:0]
			}
			if interval > 0 {
				if drift := interval - time.Since(lastBeat); drift > 0 {
					sleep(ctx, drift)
				}
			}
		}
		close(staleKill)
		waitErr := cmd.Wait()
		close(procDone)
		atomic.AddInt64(&st.cmdRestart, 1)
		log.Printf("cmd exit after %v err=%v, restart in %v", time.Since(start).Truncate(time.Millisecond), waitErr, backoff)
		sleep(ctx, backoff)
	}
}

func emit(ctx context.Context, out chan frame, buf []string, st *stats) {
	cp := make([]string, len(buf))
	copy(cp, buf)
	atomic.AddInt64(&st.collected, 1)
	f := frame{lines: cp, at: time.Now()}
	select {
	case out <- f:
	default:
		// 队列满：丢最旧保实时
		select {
		case <-out:
			atomic.AddInt64(&st.dropped, 1)
		default:
		}
		select {
		case out <- f:
		case <-ctx.Done():
		}
	}
}

func sinkStdout(ctx context.Context, frames <-chan frame, st *stats, once bool, maxN int) {
	w := bufio.NewWriter(os.Stdout)
	defer w.Flush()
	for f := range frames {
		for _, l := range f.lines {
			fmt.Fprintln(w, l)
		}
		w.Flush()
		atomic.AddInt64(&st.sent, 1)
		if once || (maxN > 0 && int(atomic.LoadInt64(&st.sent)) >= maxN) {
			log.Printf("[stdout] done, last frame %d lines, stats %s", len(f.lines), st.line())
			return
		}
	}
}

func sinkNet(ctx context.Context, addr string, frames <-chan frame, st *stats, recycle int, reconGap, wTimeout time.Duration, once bool, maxN int) {
	for ctx.Err() == nil {
		conn, err := net.DialTimeout("tcp", addr, 3*time.Second)
		if err != nil {
			atomic.AddInt64(&st.reconnects, 1)
			log.Printf("dial %s fail: %v", addr, err)
			sleep(ctx, reconGap)
			continue
		}
		log.Printf("connected %s -> %s", conn.LocalAddr(), conn.RemoteAddr())
		cnt := 0
		for {
			select {
			case <-ctx.Done():
				conn.Close()
				return
			case f, ok := <-frames:
				if !ok {
					conn.Close()
					return
				}
				if wTimeout > 0 {
					_ = conn.SetWriteDeadline(time.Now().Add(wTimeout))
				}
				var sb strings.Builder
				for _, l := range f.lines {
					sb.WriteString(l)
					sb.WriteByte('\n')
				}
				if _, err := conn.Write([]byte(sb.String())); err != nil {
					atomic.AddInt64(&st.writeErr, 1)
					atomic.AddInt64(&st.reconnects, 1)
					log.Printf("write fail: %v, reconnect", err)
					conn.Close()
					cnt = -1
					break
				}
				atomic.AddInt64(&st.sent, 1)
				cnt++
				vlog("[net] frame #%d lines=%d age=%v", cnt, len(f.lines), time.Since(f.at).Truncate(time.Millisecond))
				if once || (maxN > 0 && int(atomic.LoadInt64(&st.sent)) >= maxN) {
					conn.Close()
					log.Printf("[max] %d frames sent, stats %s", atomic.LoadInt64(&st.sent), st.line())
					return
				}
				if recycle > 0 && cnt >= recycle {
					log.Printf("recycle after %d frames", cnt)
					conn.Close()
					atomic.AddInt64(&st.reconnects, 1)
					cnt = -1
					break
				}
			}
			if cnt < 0 {
				break
			}
		}
		sleep(ctx, reconGap)
	}
}

func sleep(ctx context.Context, d time.Duration) {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}

// acquireLock 用平台文件锁做单实例互斥；文件不存在则创建。
func acquireLock(path string) (func(), error) {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0644)
	if err != nil {
		return nil, err
	}
	if err := lockFile(f); err != nil {
		f.Close()
		return nil, err
	}
	_ = f.Truncate(0)
	fmt.Fprintf(f, "%d\n", os.Getpid())
	return func() {
		unlockFile(f)
		f.Close()
	}, nil
}

// rotate 简易日志滚动：超过上限就把当前日志改名 .1（只保留一代）。
func rotate(path string, limit int64) {
	st, err := os.Stat(path)
	if err != nil || st.Size() < limit {
		return
	}
	_ = os.Rename(path, path+".1")
}
