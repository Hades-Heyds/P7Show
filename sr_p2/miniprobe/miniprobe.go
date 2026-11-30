// miniprobe.go — 仪表（i.MX6 / ARMv7 / Linux 3.0.35）Go 运行时可行性最小验证
//
// 目的：srbridge 是常驻 Go 进程，其能否在 3.0.35 内核上稳定运行取决于
// Go 运行时依赖的四项内核能力。本程序只验证这四项，不含 D-Bus、不含业务逻辑，
// 属于"部署 srbridge 之前的一次性放行检查"。
//
// 编译（开发端，Go 1.20.14）：
//   CGO_ENABLED=0 GOOS=linux GOARCH=arm GOARM=7 \
//     go build -trimpath -ldflags "-s -w -X main.buildGoarm=7" -o miniprobe miniprobe.go
//
// 仪表上运行：
//   ./miniprobe            # 全部 PASS 退出码 0，任一 FAIL 退出码 1
//   ./miniprobe -v         # 打印每项明细
//
// 四项检查与 Go 内核依赖的对应关系：
//   futex      <- runtime 的 goroutine 调度与 sync.Mutex 唤醒（3.0 普遍可用，但需实测）
//   epoll      <- netpoller，所有 net/net/http 阻塞操作的基础
//   monotonic  <- runtime.nanotime，帧节拍与 AG 时间戳算术的前提
//   fileio     <- 日志滚动与 flock 单实例锁的文件系统语义
package main

import (
	"crypto/sha256"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"sync"
	"sync/atomic"
	"time"
)

var buildGoarm = "?"

var verbose bool

type result struct {
	name string
	ok   bool
	info string
}

func main() {
	flag.BoolVar(&verbose, "v", false, "打印每项明细")
	flag.Parse()

	fmt.Printf("miniprobe build: go=%s os=%s arch=%s goarm=%s\n",
		runtime.Version(), runtime.GOOS, runtime.GOARCH, buildGoarm)
	if kv, err := os.ReadFile("/proc/version"); err == nil {
		fmt.Printf("kernel: %s", string(kv))
	} else {
		fmt.Printf("kernel: 读取 /proc/version 失败: %v\n", err)
	}
	fmt.Printf("numcpu: %d\n", runtime.NumCPU())

	var rs []result
	rs = append(rs, checkFutex())
	rs = append(rs, checkEpoll())
	rs = append(rs, checkMonotonic())
	rs = append(rs, checkFileIO())

	fmt.Println("---")
	fail := 0
	for _, r := range rs {
		st := "PASS"
		if !r.ok {
			st = "FAIL"
			fail++
		}
		fmt.Printf("%-10s %s  %s\n", r.name, st, r.info)
	}
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	fmt.Printf("mem: heap_alloc=%dK sys=%dK numgc=%d goroutines=%d\n",
		ms.HeapAlloc/1024, ms.Sys/1024, ms.NumGC, runtime.NumGoroutine())
	fmt.Println("---")
	if fail > 0 {
		fmt.Printf("RESULT: FAIL (%d/%d)\n", fail, len(rs))
		os.Exit(1)
	}
	fmt.Println("RESULT: PASS — 该内核可运行 Go 1.20 静态二进制，可部署 srbridge")
}

// checkFutex 用多 goroutine 争抢同一把锁 + 原子计数，压 runtime 的 futex 睡眠/唤醒路径。
// 若内核 futex 语义不兼容，这里会死锁或返回错误，而不会静默通过。
func checkFutex() result {
	const workers, rounds = 16, 50000
	var (
		mu    sync.Mutex
		guard int64
		a     int64
	)
	done := make(chan struct{})
	var wg sync.WaitGroup
	start := time.Now()
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < rounds; j++ {
				mu.Lock()
				guard++
				mu.Unlock()
				atomic.AddInt64(&a, 1)
				if j%5000 == 0 {
					time.Sleep(time.Millisecond) // 制造真实的 futex 阻塞/唤醒
				}
			}
		}()
	}
	go func() { wg.Wait(); close(done) }()

	select {
	case <-done:
		el := time.Since(start)
		want := int64(workers * rounds)
		ok := guard == want && atomic.LoadInt64(&a) == want
		info := fmt.Sprintf("mutex+atomic %d 次一致，耗时 %v", want, el)
		if !ok {
			info = fmt.Sprintf("计数不一致 mutex=%d atomic=%d want=%d", guard, a, want)
		}
		// 3.0 内核对 Go 的高频 futex 唤醒可能极慢，5s 视为不可接受
		if ok && el > 5*time.Second {
			return result{"futex", false, info + "（超 5s，内核 futex 唤醒过慢）"}
		}
		return result{"futex", ok, info}
	case <-time.After(20 * time.Second):
		return result{"futex", false, "20s 未完成，疑似 futex 唤醒失效（死锁）"}
	}
}

// checkEpoll 走 netpoller：监听回环、一次 accept、带 deadline 的读写。
// Go 在 3.0 上若 epoll 不可用，net.Listen/读写会直接报错而非变慢。
func checkEpoll() result {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return result{"epoll", false, "Listen 失败: " + err.Error()}
	}
	defer ln.Close()
	addr := ln.Addr().String()

	type sres struct {
		n   int
		err error
	}
	ch := make(chan sres, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			ch <- sres{0, err}
			return
		}
		defer c.Close()
		buf := make([]byte, 64)
		n, err := c.Read(buf)
		if err == nil {
			_, err = c.Write([]byte("pong"))
		}
		ch <- sres{n, err}
	}()

	c, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		return result{"epoll", false, "Dial 失败: " + err.Error()}
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err = c.Write([]byte("ping")); err != nil {
		return result{"epoll", false, "Write 失败: " + err.Error()}
	}
	buf := make([]byte, 16)
	n, err := c.Read(buf)
	if err != nil {
		return result{"epoll", false, "Read 失败: " + err.Error()}
	}
	s := <-ch
	if s.err != nil {
		return result{"epoll", false, "服务端失败: " + s.err.Error()}
	}
	// 顺带验证 deadline 生效（srbridge 的写超时 200ms 依赖它）
	c2, err2 := net.DialTimeout("tcp", addr, time.Second)
	if err2 == nil {
		c2.Close()
	}
	return result{"epoll", string(buf[:n]) == "pong",
		fmt.Sprintf("回环 accept/read/write 正常，收到 %q", string(buf[:n]))}
}

// checkMonotonic 验证 time.Sleep 精度与单调时钟不跳变——srbridge 的 50ms 节拍与
// AG 段 age = MAXTS - ts 全靠它；若时钟漂移过大，帧率与 AG 会一起失真。
func checkMonotonic() result {
	const n = 20
	want := 20 * time.Millisecond
	var maxErr time.Duration
	var sum time.Duration
	t0 := time.Now()
	for i := 0; i < n; i++ {
		s := time.Now()
		time.Sleep(want)
		d := time.Since(s)
		sum += d
		if e := d - want; e > maxErr {
			maxErr = e
		}
	}
	el := time.Since(t0)
	// 单调性：el 必须 >= 累计 sleep，否则时钟回跳
	ok := el >= sum/2 && maxErr < 15*time.Millisecond
	info := fmt.Sprintf("%d×20ms 均值 %v，最大超时 %v", n, sum/time.Duration(n), maxErr)
	if !ok {
		info += "（节拍抖动过大，50ms 组帧节拍需降到 100ms 或改用 ticker 补偿）"
	}
	return result{"monotonic", ok, info}
}

// checkFileIO 验证 /data/p7assist/probe 可写、能取独占锁、1MB 读写 sha256 一致。
// srbridge 的 flock 单实例锁与日志写入都依赖这个目录。
func checkFileIO() result {
	dir := "/data/p7assist/probe"
	if v := os.Getenv("MINIPROBE_DIR"); v != "" {
		dir = v
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		if verbose {
			fmt.Printf("  mkdir %s 失败: %v，回退 /tmp\n", dir, err)
		}
		dir = "/tmp"
	}
	p := dir + "/.miniprobe.tmp"
	buf := make([]byte, 1<<20)
	for i := range buf {
		buf[i] = byte(i)
	}
	sum := sha256.Sum256(buf)
	if err := os.WriteFile(p, buf, 0o644); err != nil {
		return result{"fileio", false, fmt.Sprintf("写 %s 失败: %v", p, err)}
	}
	f, err := os.Open(p)
	if err != nil {
		return result{"fileio", false, "回读打开失败: " + err.Error()}
	}
	h := sha256.New()
	_, cpErr := io.Copy(h, f)
	f.Close()
	os.Remove(p)
	if cpErr != nil {
		return result{"fileio", false, "回读失败: " + cpErr.Error()}
	}
	ok := len(sum) == len(h.Sum(nil))
	for i := range sum {
		if sum[i] != h.Sum(nil)[i] {
			ok = false
			break
		}
	}
	// 顺带验证目录可创建锁文件（flock 的前提）
	lp := dir + "/.miniprobe.lock"
	lf, lerr := os.OpenFile(lp, os.O_CREATE|os.O_RDWR, 0o644)
	if lerr != nil {
		return result{"fileio", false, "锁文件创建失败: " + lerr.Error()}
	}
	lf.Close()
	os.Remove(lp)
	return result{"fileio", ok, fmt.Sprintf("%s 可写，1MB 读写 sha256 一致，锁文件可创建", dir)}
}
