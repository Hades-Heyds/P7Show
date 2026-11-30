package com.show.p7;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P7show 仪表小地图读取客户端（30510 RPC 通道）。
 *
 * 来源：测试端交付物 MinimapRpcClient.java（v1.0 / 2026-11-27），
 *       仅改 package 为 com.show.p7，并追加 b64()/md5Of() 两个给桥层用的辅助方法，
 *       通道逻辑（buildFrame / exec / parse / deployScript）保持原样未改。
 *
 * 链路：App -> TCP 172.20.1.40:30510（仪表 root shell）-> /proc/<ECluster>/mem -> base64 回传
 * 脚本：仪表侧执行体 /data/p7assist/probe/p7show_minimap_grab.sh（由 {@link #deployScript} 自举落盘）
 *
 * 实测基线（2026-11-27，ECluster pid=1162，帧 31443B）：
 *   单帧端到端 6.2~6.3s（含 RPC 通道等待），连续多帧 md5 一致（导航未开时帧静止）。
 *
 * 三条硬约束（违反即失败，全部踩过）：
 *   1. 请求帧必须含 field2 的 tag 0x12（漏写则仪表返回 0 字节，历史误判为"端口死"）。
 *   2. 写完整帧后必须 shutdownOutput()，仪表 shell 读到 EOF 才执行。
 *   3. 帧长度随画面变化（实测 12236 / 31443 都出现过），禁止硬编码 JPEG 长度，
 *      必须按 0xFFD8FFE0 ... 0xFFD9 在回传窗口内裁剪。
 */
public class MinimapRpcClient {

    private static final String TAG = "MinimapRpcClient";

    public static final String DEFAULT_HOST = "172.20.1.40";
    public static final int DEFAULT_PORT = 30510;
    public static final String SCRIPT_PATH = "/data/p7assist/probe/p7show_minimap_grab.sh";

    /**
     * ECluster PID 探测（beta10）：与抓帧脚本 pick_pid 同一套三级兜底口径。
     * P0 实测仪表上 pidof 无效、/proc/&lt;pid&gt;/cmdline 为空（ps 显示 [ECluster]），
     * 只能取 /proc/&lt;pid&gt;/stat 的 comm 字段。取不到输出 NONE。
     */
    private static final String PID_PROBE =
            "P=$(pidof ECluster 2>/dev/null); "
            + "[ -z \"$P\" ] && P=$(awk '{n=$0;sub(/^[0-9]+ \\(/,\"\",n);sub(/\\).*/,\"\",n);"
            + "if(n==\"ECluster\"){print $1;exit}}' /proc/[0-9]*/stat 2>/dev/null); "
            + "echo \"${P:-NONE}\"";

    /** 单帧回传窗口（字节）。必须 >= 最大 JPEG 尺寸，实测 31443，留 2 倍余量 */
    private static final int WINDOW = 65536;

    /** 帧长合法区间：5 KB ~ 200 KB（超出即判伪帧/残帧，与仪表侧脚本判据一致） */
    public static final int MIN_JPEG = 5120;
    public static final int MAX_JPEG = 204800;

    /**
     * 严格 JPEG 头：ff d8 ff e0 00 10 4a 46。
     * 只认 SOI 后紧跟合法段标记（APP0 段长 0x0010 + "JF" 标识），
     * 单独 ff d8 ff e0 会在 RGB565 像素数据里误命中（测试端已实证）。
     */
    private static final byte[] SOI = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0x00, 0x10, 0x4A, 0x46};
    private static final byte[] EOI = {(byte) 0xFF, (byte) 0xD9};

    // ===== v1.1：分级超时（文档 §3.4）=====
    /** 建连超时：仪表同网段，4 s 足够 */
    public static final int CONNECT_TIMEOUT_MS = 4000;
    /** 首字节超时：仪表侧脚本要先 dd + hexdump 才吐第一行，8 s 起步 */
    public static final int FIRST_BYTE_TIMEOUT_MS = 8000;
    /** 整帧读取上限：实测 6~8 s，留足余量到 20 s */
    public static final int FRAME_TIMEOUT_MS = 20000;

    // ===== v1.1：响应四类判定（文档 §5）=====
    public static final String R_OK = "OK";
    public static final String R_NOFRAME = "NOFRAME";
    public static final String R_EMPTY = "EMPTY";
    public static final String R_METER_ERR = "METER_ERR";
    public static final String R_PARSE_FAIL = "PARSE_FAIL";
    public static final String R_REPLAY = "REPLAY";

    /** 连续多少次"完全相同的回包"判定为服务端异常回放 */
    public static final int REPLAY_STREAK = 3;

    // ===== v1.1：txid 会话内单调递增（文档 §3.1）=====
    private static final int TX_BASE = 0x7E710000;
    /** 会话标识：进程启动时刻低 16 位，跨进程重启不会从同一 txid 重新计数 */
    private static final int SESSION_ID = (int) (System.currentTimeMillis() & 0xFFFFL);
    private static final AtomicInteger TX_SEQ = new AtomicInteger(TX_BASE | SESSION_ID);

    private static final Pattern META_PATTERN =
            Pattern.compile("META=(\\d+):(\\d+)");

    /** 最近一次 execSmart 的通道诊断（模式/回包长度），供上层日志取证 */
    public volatile String lastDiag = "";

    /** 上一帧命中的 SOI 绝对地址缓存；<=0 表示无缓存，下一帧走全堆扫描重新定位 */
    private volatile long lastSoiAddr = -1L;

    // ===== v1.1：异常回放检测状态（文档 §5）=====
    /** 上一次回包整体 md5（回放时每次字节完全相同，md5 恒定） */
    private volatile String lastRespMd5 = "";
    /** 连续"回包字节完全相同"的次数 */
    private volatile int respSameStreak = 0;
    /** 上次回包里的 META 地址 / 窗口尺寸，用于与画面静止区分 */
    private volatile long lastMetaAddr = -1L;
    private volatile int lastMetaSize = -1;

    /** 最近 10 次结果环形缓冲（自检接口暴露，文档 §8） */
    private final LinkedList<String> recent = new LinkedList<String>();
    /** 同类失败日志限频：result -> 上次完整打印时刻（文档 §8） */
    private final java.util.HashMap<String, Long> lastLogAt =
            new java.util.HashMap<String, Long>();

    private final String host;
    private final int port;

    public MinimapRpcClient() {
        this(DEFAULT_HOST, DEFAULT_PORT);
    }

    public MinimapRpcClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    // ======================= 结果对象 =======================

    public static class Frame {
        public byte[] jpeg;
        public long soiAddr;      // 帧在仪表进程内存中的绝对地址（用于漂移观测）
        public int dumpSize;      // 回传窗口实际字节数
        public long elapsedMs;

        public String md5() {
            return md5Of(jpeg);
        }
    }

    // ======================= 帧构造 =======================

    private static byte[] varint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long v = value;
        while (true) {
            int b = (int) (v & 0x7F);
            v >>>= 7;
            if (v != 0) {
                out.write(b | 0x80);
            } else {
                out.write(b);
                return out.toByteArray();
            }
        }
    }

    /**
     * 取下一个 txid（v1.1 文档 §3.1）。
     *
     * <p>旧实现 txid 固定 0x7E710001，服务端按 txid 去重后会直接回空响应或重复旧帧，
     * 表现为"通道没坏但永远拿不到新帧"。改为会话内单调递增：低 16 位带会话标识，
     * 进程重启也不会从同一值重新计数造成撞车。</p>
     */
    public static int nextTxid() {
        int v = TX_SEQ.incrementAndGet();
        if (v <= 0 || v >= 0x7FFFFFFF) {
            // 回绕：回到会话基址，绝不复用 0
            TX_SEQ.set(TX_BASE | SESSION_ID);
            v = TX_SEQ.incrementAndGet();
        }
        return v;
    }

    /**
     * 构造 30510 请求帧（每次调用自动取新 txid）。
     *
     * 结构（字节级，实测可用）：
     *   01 01 02 11 | (total-8)大端 4B | 7e 71 00 01 | 01 00 00 00
     *   | 0a 06 | 08 <varint TXID> | 12 05 "shell" | 12 <varint len> <cmd>
     *
     * 头 8~11 字节 7e 71 00 01 为固定魔数，按文档 §3.1 保持不动；
     * 仅 body 内 field1 的 txid 逐帧递增，其余字节结构不得改动。
     */
    public static byte[] buildFrame(String cmd) {
        return buildFrame(cmd, nextTxid());
    }

    /** 构造请求帧，可显式指定 txid（部署分片逐条换 txid 用） */
    public static byte[] buildFrame(String cmd, int txidValue) {
        byte[] c = cmd.getBytes(StandardCharsets.UTF_8);
        byte[] txid = varint(txidValue & 0xFFFFFFFFL);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x0A); body.write(0x06);
        body.write(0x08); body.write(txid, 0, txid.length);   // field1: txid
        body.write(0x12); body.write(0x05);                   // field2 tag + len（关键，漏了就 0 字节）
        body.write('s'); body.write('h'); body.write('e'); body.write('l'); body.write('l');
        body.write(0x12);                                     // field3: shell 命令
        byte[] len = varint(c.length);
        body.write(len, 0, len.length);
        body.write(c, 0, c.length);

        byte[] b = body.toByteArray();
        int total = 16 + b.length;
        byte[] frame = new byte[total];
        frame[0] = 0x01; frame[1] = 0x01; frame[2] = 0x02; frame[3] = 0x11;
        // 长度字段 = 总长 - 8，大端
        frame[4] = (byte) ((total - 8) >>> 24);
        frame[5] = (byte) ((total - 8) >>> 16);
        frame[6] = (byte) ((total - 8) >>> 8);
        frame[7] = (byte) (total - 8);
        frame[8] = 0x7E; frame[9] = 0x71; frame[10] = 0x00; frame[11] = 0x01;
        frame[12] = 0x01; frame[13] = 0x00; frame[14] = 0x00; frame[15] = 0x00;
        System.arraycopy(b, 0, frame, 16, b.length);
        return frame;
    }

    // ======================= 通道执行 =======================

    /** 一次通道调用的原始观测数据（判定、结构化日志都以它为准） */
    public static final class Raw {
        public byte[] data = new byte[0];
        public int txid;
        public int cmdLen;
        public long connectMs;
        public long firstByteMs;
        public long totalMs;
        public String err;
    }

    /**
     * 单连接短连接执行核心（v1.1 文档 §3.2 / §3.3 / §3.4）：
     * connect(4 s) → write(frame) → shutdownOutput() → 读到 EOF 或超时 → finally close。
     *
     * <p>分级超时：建连 4 s、首字节 8 s、整帧 20 s。仪表脚本要先 dd + hexdump 才吐第一行，
     * 整帧实测 6~8 s，用 3~5 s 级短超时判死会误伤正常帧。</p>
     */
    private Raw execRaw(String cmd, int firstByteMs, int totalMs) {
        Raw r = new Raw();
        r.cmdLen = cmd.getBytes(StandardCharsets.UTF_8).length;
        r.txid = nextTxid();
        Socket s = new Socket();
        long t0 = System.currentTimeMillis();
        InputStream in = null;
        try {
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            r.connectMs = System.currentTimeMillis() - t0;
            s.setSoTimeout(firstByteMs);
            OutputStream os = s.getOutputStream();
            os.write(buildFrame(cmd, r.txid));
            os.flush();
            // 仪表 shell 必须读到 EOF 才开始执行本次命令
            s.shutdownOutput();
            in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream(8192);
            byte[] tmp = new byte[8192];
            long deadline = System.currentTimeMillis() + totalMs;
            boolean first = true;
            while (true) {
                int n;
                try {
                    n = in.read(tmp);
                } catch (SocketTimeoutException te) {
                    break;
                }
                if (n < 0) break;
                if (first) {
                    first = false;
                    r.firstByteMs = System.currentTimeMillis() - t0;
                    // 收到首字节后切到整帧超时，不能因"已收到 META"提前断开（base64 体还在传）
                    int rest = (int) Math.max(1000L, deadline - System.currentTimeMillis());
                    s.setSoTimeout(rest);
                }
                buf.write(tmp, 0, n);
                if (System.currentTimeMillis() > deadline) break;
            }
            r.data = buf.toByteArray();
        } catch (IOException e) {
            r.err = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
            try { s.close(); } catch (IOException ignored) { }
            r.totalMs = System.currentTimeMillis() - t0;
        }
        return r;
    }

    /** 在仪表上执行一条 shell 命令，返回 stdout 文本（单值超时，兼容既有调用） */
    public String exec(String cmd, int timeoutMs) throws IOException {
        Raw r = execRaw(cmd, timeoutMs, timeoutMs);
        if (r.err != null) {
            throw new IOException(r.err);
        }
        return new String(r.data, StandardCharsets.ISO_8859_1);
    }

    /**
     * 串行短连接执行（v3 唯一通道模式）：
     * connect -> write -> shutdownOutput（仪表 shell 必须读到 EOF 才执行）-> readAll -> close。
     *
     * <p>按测试端要求下线"双模式并发 + keepAlive"：30510 是单例串行 root shell，
     * 保连接对回包没有任何收益，反而把并发连接堆成 TIME_WAIT（实测 26 条）。
     * 本方法一次调用即一次完整连接生命周期，失败只留诊断、不换模式重发。</p>
     */
    public String execShort(String cmd, int timeoutMs) {
        try {
            String r = exec(cmd, timeoutMs);
            int n = r == null ? 0 : r.trim().length();
            lastDiag = "EXEC len=" + n;
            return r == null ? "" : r;
        } catch (IOException e) {
            lastDiag = "EXEC异常:" + e.getMessage();
            Log.w(TAG, "exec failed: " + e.getMessage());
            return "";
        }
    }

    // ======================= 抓帧结果分类（v1.1 文档 §5） =======================

    /** 一次抓帧的结构化结果：判定类型 + 帧 + 全链路观测字段 */
    public static final class FetchResult {
        /** OK / NOFRAME / EMPTY / METER_ERR / PARSE_FAIL / REPLAY */
        public String result = R_EMPTY;
        public Frame frame;
        public int txid;
        public int cmdLen;
        public long connectMs;
        public long firstByteMs;
        public long totalMs;
        public int respBytes;
        public long metaAddr = -1L;
        public int dumpSize = -1;
        public String md5 = "";
        public String detail = "";

        public boolean ok() {
            return R_OK.equals(result);
        }

        /** 通道层面是否算失败：NOFRAME 是"画面没有帧"，不是通道故障 */
        public boolean channelFail() {
            return R_EMPTY.equals(result) || R_METER_ERR.equals(result) || R_PARSE_FAIL.equals(result);
        }

        public String logLine() {
            return String.format(Locale.US,
                    "txid=0x%08X cmdLen=%d connectMs=%d firstByteMs=%d totalMs=%d respBytes=%d "
                            + "metaAddr=%d dumpSize=%d md5=%s result=%s detail=%s",
                    txid, cmdLen, connectMs, firstByteMs, totalMs, respBytes,
                    metaAddr, dumpSize, md5.isEmpty() ? "-" : md5, result, detail);
        }
    }

    /** 成功帧计数，用于"每 10 帧打一次摘要" */
    private volatile int okStreak = 0;

    /**
     * 抓一帧并对响应做四类判定（v1.1 文档 §5）。
     *
     * <ul>
     *   <li>OK：含 META 且解出合法 JPEG → 更新画面、复位失败计数</li>
     *   <li>NOFRAME：仪表回 ERR=NOFRAME → 画面无帧，不算通道故障</li>
     *   <li>EMPTY：回包 &lt; 16 B 或空 → 计通道失败</li>
     *   <li>REPLAY：连续 3 次以上回包字节完全一致、且帧非法 → 服务端异常回放，必须熔断</li>
     *   <li>METER_ERR：ERR=NOPID/NOMAPS/BADHEAP/TOOLS → 仪表侧异常</li>
     *   <li>PARSE_FAIL：有 META 但挑不出合法帧（伪 SOI 等）</li>
     * </ul>
     */
    public FetchResult fetch(String cmd) {
        FetchResult f = new FetchResult();
        Raw r = execRaw(cmd, FIRST_BYTE_TIMEOUT_MS, FRAME_TIMEOUT_MS);
        f.txid = r.txid;
        f.cmdLen = r.cmdLen;
        f.connectMs = r.connectMs;
        f.firstByteMs = r.firstByteMs;
        f.totalMs = r.totalMs;
        f.respBytes = r.data.length;

        String resp = new String(r.data, StandardCharsets.ISO_8859_1);
        if (r.data.length < 16) {
            f.result = R_EMPTY;
            f.detail = "resp=" + r.data.length + "B" + (r.err != null ? " io:" + r.err : "");
            finish(f);
            return f;
        }

        // 回放计数：整包字节完全一致（异常回放每次返回同一份固定内容）
        String respMd5 = md5Of(r.data);
        boolean same = !respMd5.isEmpty() && respMd5.equals(lastRespMd5);
        respSameStreak = same ? respSameStreak + 1 : 1;
        lastRespMd5 = respMd5;

        Matcher m = META_PATTERN.matcher(resp);
        boolean hasMeta = m.find();
        if (hasMeta) {
            try { f.metaAddr = Long.parseLong(m.group(1)); } catch (NumberFormatException ignored) { }
            try { f.dumpSize = Integer.parseInt(m.group(2)); } catch (NumberFormatException ignored) { }
        }

        if (resp.contains("ERR=")) {
            String code = errCode(resp);
            f.result = "NOFRAME".equals(code) ? R_NOFRAME : R_METER_ERR;
            f.detail = snippet(resp);
            finish(f);
            return f;
        }

        Frame fr = hasMeta ? parse(resp) : null;
        if (fr != null) {
            f.frame = fr;
            f.md5 = fr.md5();
            f.result = R_OK;
            // 画面静止时 md5 相同属正常，绝不当回放处理
            respSameStreak = 0;
            lastMetaAddr = f.metaAddr;
            lastMetaSize = f.dumpSize;
            finish(f);
            return f;
        }

        // 帧挑不出来：此时连续一致回包才疑似异常回放（伪 SOI 样本即此类）
        boolean replay = respSameStreak >= REPLAY_STREAK
                && f.metaAddr > 0
                && f.metaAddr == lastMetaAddr
                && f.dumpSize == lastMetaSize;
        if (replay) {
            f.result = R_REPLAY;
            f.detail = "sameResp x" + respSameStreak + " meta=" + f.metaAddr + ":" + f.dumpSize;
        } else {
            f.result = R_PARSE_FAIL;
            f.detail = "meta=" + f.metaAddr + ":" + f.dumpSize + " resp=" + r.data.length + "B";
        }
        finish(f);
        return f;
    }

    /** 从 ERR=<code> 里取错误码 */
    private static String errCode(String resp) {
        int i = resp.indexOf("ERR=");
        if (i < 0) return "";
        int j = i + 4;
        int k = j;
        while (k < resp.length()) {
            char c = resp.charAt(k);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') break;
            k++;
        }
        return resp.substring(j, k);
    }

    /** 结果落账：更新诊断、最近 10 次环形缓冲、限频结构化日志 */
    private void finish(FetchResult f) {
        lastDiag = f.result + (f.detail == null || f.detail.isEmpty() ? "" : " " + f.detail);
        String line = "ts=" + System.currentTimeMillis() + " state=" + stateTag + " " + f.logLine();
        synchronized (recent) {
            recent.addFirst(f.result + " " + f.logLine());
            while (recent.size() > 10) recent.removeLast();
        }
        boolean ok = R_OK.equals(f.result);
        long now = System.currentTimeMillis();
        Long prev = lastLogAt.get(f.result);
        boolean print = ok || prev == null || now - prev > 30000L;
        if (ok) {
            okStreak++;
            if (okStreak % 10 == 0) Log.i(TAG, "MM " + line);
            return;
        }
        if (!print) return;
        lastLogAt.put(f.result, now);
        if (R_NOFRAME.equals(f.result)) {
            Log.i(TAG, "MM " + line);
        } else {
            Log.w(TAG, "MM " + line);
        }
    }

    /** 抓帧线程当前状态（RUNNING / DEGRADED），由桥层写入，仅用于日志标注 */
    public volatile String stateTag = "RUNNING";

    /** 探活：熔断冷却结束后的单次最小命令探测（文档 §4.3） */
    public boolean probeAlive() {
        String r = execShort("echo P7OK", FIRST_BYTE_TIMEOUT_MS);
        boolean alive = r != null && r.contains("P7OK");
        if (!alive) resetReplay();
        return alive;
    }

    /** 复位回放/一致计数（通道恢复或重新启动采集时调用） */
    public void resetReplay() {
        lastRespMd5 = "";
        respSameStreak = 0;
    }

    /** 最近 10 次结果摘要（自检接口用） */
    public String recentStats() {
        synchronized (recent) {
            if (recent.isEmpty()) return "RECENT=none";
            StringBuilder sb = new StringBuilder("RECENT=");
            for (String s : recent) {
                sb.append(s).append(" || ");
            }
            return sb.toString();
        }
    }

    private String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        long deadline = System.currentTimeMillis() + 20000L;
        try {
            while (true) {
                int n = in.read(tmp);
                if (n < 0) break;
                buf.write(tmp, 0, n);
                if (System.currentTimeMillis() > deadline) break;
            }
        } catch (SocketTimeoutException te) {
            // 超时按已有数据返回，交由上层判定
        }
        byte[] d = buf.toByteArray();
        // v3：不再假定正文从第 16 字节开始（日志多次出现前导空白导致 no META 之后为空）。
        // 全量按 ISO-8859-1（字节直射、无损）解码，META= 由 parse 在任意位置定位。
        return new String(d, StandardCharsets.ISO_8859_1);
    }

    // ======================= 抓帧 =======================

    /**
     * 抓一帧（结构化，v1.1）。
     *
     * <p>一次抓帧只开一条连接，内部不再重试：重试与间隔全部交给桥层节拍与退避
     * （文档 §3.2 / §4）。旧实现 grab(1) 会在同一节拍里连开两条连接，正是 TIME_WAIT 堆积的来源。</p>
     *
     * <p>快速路径沿用：把上一帧 SOI 地址交给脚本，命中则跳过整堆扫描；
     * 只有 NOFRAME 以外的失败才作废地址缓存（NOFRAME 时脚本已自证地址无效）。</p>
     */
    public FetchResult grabOnceEx() {
        String cmd = lastSoiAddr > 0
                ? ("ADDR=" + lastSoiAddr + " sh " + SCRIPT_PATH)
                : ("sh " + SCRIPT_PATH);
        FetchResult r = fetch(cmd);
        if (r.ok() && r.frame != null) {
            r.frame.elapsedMs = r.totalMs;
            lastSoiAddr = r.frame.soiAddr;
        } else if (!R_NOFRAME.equals(r.result)) {
            lastSoiAddr = -1L;
        }
        return r;
    }

    /**
     * 兼容旧接口：抓一帧，失败按指数退避重试。
     * 桥层 v1.1 已改为单飞串行，请直接用 {@link #grabOnceEx()}，勿再走这里。
     */
    public Frame grab(int retries) {
        for (int i = 0; i <= retries; i++) {
            FetchResult r = grabOnceEx();
            if (r.ok() && r.frame != null) return r.frame;
            if (i < retries) {
                long backoff = Math.min(8000L, 1000L << Math.min(i, 3));
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return null;
    }

    private Frame grabOnce() {
        return grabOnceEx().frame;
    }

    /** 回包摘要：抓帧失败定位用，避免整帧 base64 进日志 */
    private static String brief(String resp) {
        if (resp == null) {
            return "null";
        }
        String s = resp.replace('\n', '|').trim();
        if (s.isEmpty()) {
            return "0字节";
        }
        // base64 回包很长，只保留头部（META=... / ERR=... 都在最前）
        return s.length() > 96 ? s.substring(0, 96) + "…" : s;
    }

    /**
     * 解析 META=&lt;addr&gt;:&lt;len&gt; + base64 + EOJ，并按三重判据挑帧：
     *
     * <ol>
     *   <li>严格头 ff d8 ff e0 00 10 4a 46（SOI 后必须有合法段标记）</li>
     *   <li>头之后必须扫到 ff d9</li>
     *   <li>帧长必须落在 {@link #MIN_JPEG} ~ {@link #MAX_JPEG}</li>
     * </ol>
     *
     * <p>v3 起仪表脚本已直接裁剪并回传帧本体，故优先认"整块即帧"；
     * 旧格式（回传整个 64 KB 窗口）仍兼容：在 dump 内从后向前枚举严格头候选，
     * 逐个复验，取最近的合法候选 —— 等价于多候选 + 页内偏移回退。</p>
     */
    public static Frame parse(String resp) {
        if (resp == null || resp.isEmpty()) return null;
        if (resp.contains("ERR=")) {
            Log.w(TAG, "meter error: " + snippet(resp));
            return null;
        }

        Matcher m = META_PATTERN.matcher(resp);
        if (!m.find()) {
            Log.w(TAG, "no META in response: " + snippet(resp));
            return null;
        }
        long addr = Long.parseLong(m.group(1));
        int declared = 0;
        try { declared = Integer.parseInt(m.group(2)); } catch (NumberFormatException ignored) { }

        int ei = resp.indexOf("EOJ", m.end());
        String b64 = resp.substring(m.end(), ei > 0 ? ei : resp.length());
        b64 = b64.replaceAll("[^A-Za-z0-9+/=]", "");
        if (b64.isEmpty()) return null;

        byte[] dump = Base64Compat.decode(b64);
        if (dump.length < MIN_JPEG) {
            Log.w(TAG, "dump too short: " + dump.length + " declared=" + declared);
            return null;
        }

        // 候选 1：脚本已裁剪，整块即帧（严格头在 0）
        Frame f = pick(dump, 0, addr);
        if (f != null) return f;

        // 候选 2..n：窗口回包，从后向前枚举严格头（堆尾方向是最近写入的帧）
        int soi = lastIndexOf(dump, SOI, dump.length - SOI.length);
        while (soi > 0) {
            f = pick(dump, soi, addr);
            if (f != null) {
                Log.i(TAG, "frame recovered at window offset " + soi);
                return f;
            }
            soi = lastIndexOf(dump, SOI, soi - 1);
        }

        Log.w(TAG, "no legal jpeg, dump=" + dump.length + " declared=" + declared
                + " headerAt0=" + strictHeaderAt(dump, 0));
        return null;
    }

    /** 从 offset 处按三重判据取帧；不合法返回 null */
    private static Frame pick(byte[] dump, int offset, long addr) {
        if (!strictHeaderAt(dump, offset)) return null;
        int eoi = indexOf(dump, EOI, offset + SOI.length);
        if (eoi <= offset) return null;
        int len = eoi + 2 - offset;
        if (len < MIN_JPEG || len > MAX_JPEG) {
            Log.w(TAG, "candidate rejected len=" + len + " at=" + offset);
            return null;
        }
        Frame f = new Frame();
        f.jpeg = Arrays.copyOfRange(dump, offset, eoi + 2);
        f.soiAddr = addr + offset;
        f.dumpSize = dump.length;
        return f;
    }

    /** 严格头判定：ff d8 ff e0 00 10 4a 46 */
    private static boolean strictHeaderAt(byte[] d, int off) {
        if (off < 0 || off + SOI.length > d.length) return false;
        for (int k = 0; k < SOI.length; k++) {
            if (d[off + k] != SOI[k]) return false;
        }
        return true;
    }

    private static int indexOf(byte[] src, byte[] pat, int from) {
        int start = Math.max(0, from);
        outer:
        for (int i = start; i + pat.length <= src.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (src[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int lastIndexOf(byte[] src, byte[] pat, int from) {
        outer:
        for (int i = Math.min(from, src.length - pat.length); i >= 0; i--) {
            for (int j = 0; j < pat.length; j++) {
                if (src[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static String snippet(String s) {
        String t = s.trim().replace("\n", " ");
        return t.length() > 80 ? t.substring(0, 80) : t;
    }

    // ======================= 部署（自举） =======================

    /**
     * 把脚本内容落盘到仪表。分片 echo '<b64>' > file / >> file，最后 base64 -d 还原并校验 md5。
     * 单条命令长度实测 4000 字符无压力，分片 1500 更稳。
     *
     * @param scriptUtf8 脚本原始字节（App assets 中的 p7show_minimap_grab.sh）
     * @return 落盘后的 md5；失败返回 null
     */
    public static class DeployResult {
        public final boolean ok;
        public final String stage;
        public final String detail;
        public final String md5;
        public final String remoteMd5;

        public DeployResult(boolean ok, String stage, String detail, String md5, String remoteMd5) {
            this.ok = ok;
            this.stage = stage;
            this.detail = detail == null ? "" : detail;
            this.md5 = md5 == null ? "" : md5;
            this.remoteMd5 = remoteMd5 == null ? "" : remoteMd5;
        }

        public String summary() {
            return (ok ? "OK" : "FAIL") + "/" + stage + "/" + detail;
        }
    }

    public String deployScript(byte[] scriptUtf8, int chunk) {
        DeployResult r = deployScriptEx(scriptUtf8, chunk);
        return r.ok ? r.md5 : null;
    }

    /**
     * 分片落盘 + 回读校验，返回带阶段与明细的结果（失败点可直接打到 UI 日志）。
     * 各分片写独立文件（> 覆盖，幂等），最后 cat 合并 decode；
     * 不使用 >> 追加语义，避免重复下发导致内容重复。
     */
    public DeployResult deployScriptEx(byte[] scriptUtf8, int chunk) {
        String localMd5 = md5Of(scriptUtf8);
        // 1. 通道探测：先确认 30510 能拿到回包，避免把"通道不通"误报成"脚本缺失"
        String ping = execShort("echo P7PING", 4000);
        if (ping == null || !ping.contains("P7PING")) {
            return new DeployResult(false, "CHANNEL", "30510 无有效回包（" + lastDiag + "）", localMd5, "");
        }
        // 2. 目录就绪
        String mk = execShort("mkdir -p /data/p7assist/probe; echo MKDIR_DONE", 4000);
        if (mk == null || !mk.contains("MKDIR_DONE")) {
            return new DeployResult(false, "MKDIR", "目录创建无回执（" + lastDiag + "）", localMd5, "");
        }
        // 3. 分片覆盖写
        String b64 = Base64Compat.encode(scriptUtf8);
        int idx = 0;
        for (int off = 0; off < b64.length(); off += chunk, idx++) {
            String seg = b64.substring(off, Math.min(off + chunk, b64.length()));
            String out = execShort("echo '" + seg + "' > /data/p7assist/probe/.mmseg" + idx
                    + "; echo SEG" + idx + "_OK", 6000);
            if (out == null || !out.contains("SEG" + idx + "_OK")) {
                return new DeployResult(false, "PUT" + idx + "/" + idx,
                        "分片写入无回执（" + lastDiag + "）", localMd5, "");
            }
        }
        // 4. 合并 + decode（多方言兜底）+ 回读 size / md5
        String out = execShort(
                "cd /data/p7assist/probe && cat .mmseg* > .mm.b64 && "
                        + "(base64 -d .mm.b64 2>/dev/null || base64 --decode .mm.b64 2>/dev/null "
                        + "|| busybox base64 -d .mm.b64 2>/dev/null) > p7show_minimap_grab.sh; "
                        + "rm -f .mmseg* .mm.b64; wc -c < p7show_minimap_grab.sh; "
                        + "md5sum p7show_minimap_grab.sh | cut -d' ' -f1; echo VERIFY_END",
                20000);
        String text = out == null ? "" : out;
        String remoteMd5 = "";
        Matcher m = Pattern.compile("[0-9a-f]{32}").matcher(text);
        while (m.find()) remoteMd5 = m.group();
        int size = -1;
        Matcher m2 = Pattern.compile("(?m)^[\\s]*([0-9]+)[\\s]*$").matcher(text);
        if (m2.find()) {
            try { size = Integer.parseInt(m2.group(1)); } catch (NumberFormatException ignored) { }
        }
        if (!text.contains("VERIFY_END")) {
            return new DeployResult(false, "DECODE", "decode 校验无回执（" + lastDiag + "）", localMd5, remoteMd5);
        }
        boolean ok = localMd5.equalsIgnoreCase(remoteMd5) && size == scriptUtf8.length;
        // 5. 部署后复探活（文档 §3.2）：写入过程中通道若进入异常回放，
        //    回读到的 md5/size 也可能是旧输出，单凭 md5 一致不足以判定成功
        String ping2 = execShort("echo P7PING", 4000);
        boolean alive2 = ping2 != null && ping2.contains("P7PING");
        String detail = "size=" + size + "/" + scriptUtf8.length
                + " md5=" + (remoteMd5.isEmpty() ? "(空)" : remoteMd5)
                + (ok ? "" : " 本地md5=" + localMd5)
                + (alive2 ? "" : " 部署后探活失败");
        String code = !ok ? "VERIFY" : (alive2 ? "DONE" : "AFTERPING");
        return new DeployResult(ok && alive2, code, detail, localMd5, remoteMd5);
    }

    /** 部署是否已就绪（v3：串行短连接单模式） */
    public boolean isDeployed() {
        String out = execShort("test -s " + SCRIPT_PATH + " && echo READY || echo MISSING", 4000);
        return out != null && out.contains("READY");
    }

    /** 远端脚本 md5（取不到返回空串） */
    public String remoteMd5() {
        String out = execShort("md5sum " + SCRIPT_PATH + " | cut -d' ' -f1", 4000);
        String t = out == null ? "" : out.trim();
        return t.length() >= 32 ? t.substring(0, 32) : t;
    }

    public static String md5Of(byte[] data) {
        if (data == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 供桥层把 JPEG 以 data URL 喂给前端 */
    public static String b64(byte[] data) {
        return data == null ? "" : Base64Compat.encode(data);
    }

    // ======================= base64（避免依赖 API level 26 的 java.util.Base64） =======

    private static class Base64Compat {
        private static final String TBL =
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

        static String encode(byte[] d) {
            StringBuilder sb = new StringBuilder((d.length + 2) / 3 * 4);
            int i = 0;
            while (i + 2 < d.length) {
                int v = ((d[i] & 0xFF) << 16) | ((d[i + 1] & 0xFF) << 8) | (d[i + 2] & 0xFF);
                sb.append(TBL.charAt((v >>> 18) & 0x3F))
                  .append(TBL.charAt((v >>> 12) & 0x3F))
                  .append(TBL.charAt((v >>> 6) & 0x3F))
                  .append(TBL.charAt(v & 0x3F));
                i += 3;
            }
            int rest = d.length - i;
            if (rest == 1) {
                int v = (d[i] & 0xFF) << 16;
                sb.append(TBL.charAt((v >>> 18) & 0x3F)).append(TBL.charAt((v >>> 12) & 0x3F)).append("==");
            } else if (rest == 2) {
                int v = ((d[i] & 0xFF) << 16) | ((d[i + 1] & 0xFF) << 8);
                sb.append(TBL.charAt((v >>> 18) & 0x3F)).append(TBL.charAt((v >>> 12) & 0x3F))
                  .append(TBL.charAt((v >>> 6) & 0x3F)).append('=');
            }
            return sb.toString();
        }

        static byte[] decode(String s) {
            int[] map = new int[128];
            Arrays.fill(map, -1);
            for (int i = 0; i < TBL.length(); i++) map[TBL.charAt(i)] = i;
            int len = s.length();
            ByteArrayOutputStream out = new ByteArrayOutputStream(len * 3 / 4 + 3);
            int buf = 0, bits = 0;
            for (int i = 0; i < len; i++) {
                char ch = s.charAt(i);
                if (ch == '=') break;
                int v = (ch < 128) ? map[ch] : -1;
                if (v < 0) continue;
                buf = (buf << 6) | v;
                bits += 6;
                if (bits >= 8) {
                    bits -= 8;
                    out.write((buf >>> bits) & 0xFF);
                }
            }
            return out.toByteArray();
        }
    }

    // ======================= 便捷入口 =======================

    /** App 内常驻调用：确保脚本就绪后抓一帧 */
    public Frame grabWithBootstrap(byte[] scriptUtf8) {
        if (!isDeployed()) {
            Log.i(TAG, "script missing, deploying...");
            if (deployScript(scriptUtf8, 1500) == null) {
                Log.e(TAG, "deploy failed, abort");
                return null;
            }
        }
        return grab(2);
    }

    /** 自检：返回 [pidof 结果, heap 行, 脚本状态, 工具链, 最近 10 次结果]，用于故障定位 */
    public List<String> selfTest() {
        List<String> r = new ArrayList<String>();
        try {
            // beta10：pidof 在仪表上取不到 ECluster，改用三级兜底探针，HEAP 用探测结果定位
            String pid = exec(PID_PROBE, 4000).trim();
            r.add("PID=" + pid);
            r.add("HEAP=" + exec("grep heap /proc/" + pid + "/maps 2>/dev/null | head -1", 4000).trim());
            r.add("SCRIPT=" + exec("test -s " + SCRIPT_PATH + " && echo READY || echo MISSING", 4000).trim());
            r.add("TOOLS=" + exec("for t in dd hexdump grep cut awk base64 tr pidof; do command -v $t >/dev/null || echo MISSING:$t; done; echo TOOLSOK", 4000).trim());
        } catch (IOException e) {
            r.add("ERR=" + e.getMessage());
        }
        // v1.1：暴露最近 10 次结果与当前状态，便于判断是通道故障还是画面静止
        r.add("SCRIPT_MD5=" + execShort("md5sum " + SCRIPT_PATH + " 2>/dev/null | cut -d' ' -f1", 4000).trim());
        r.add("STATE=" + stateTag + " respStreak=" + respSameStreak
                + " lastMeta=" + lastMetaAddr + ":" + lastMetaSize
                + " lastSoiAddr=" + lastSoiAddr);
        r.add(recentStats());
        return r;
    }
}
