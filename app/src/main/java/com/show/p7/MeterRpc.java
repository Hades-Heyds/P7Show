package com.show.p7;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 仪表 30510 RPC 客户端（裸 TCP root shell 通道）。
 *
 * <p>契约（技术文档 §4.5）：
 * <pre>
 * 请求帧 = 16 字节头 + Protobuf payload
 *   header : magic(0x0101) version(0x0211) total_len(大端) type(0x7E71) flag(1) tail(01 00 00 00)
 *   payload: field1 = inner( message{ field1 = varint txid } )
 *            field2 = "shell"
 *            field2 = 命令字符串
 * 写完 frame 后<b>禁止关闭写端</b>（不要 shutdownOutput）：仪表 daemon 一旦读到 FIN
 * 就不再回包，读到的 raw 恒为 0 字节。写端必须保持打开，靠响应头 total_len 读满一帧：
 * 读 16 字节头 → body_len = total_len - 8 → readFully 读满 body，不依赖 EOF 判帧。
 * 响应丢弃前 16 字节，剩余按 tag&gt;&gt;3==3 取 stdout、tag&gt;&gt;3==2 递归覆盖；
 * 响应 &lt; 17 字节视为空。
 *
 * 该契约由 2026-11-29 四组对照实验确认（见《P7Show_30510 四组实验核实报告》）：
 * 精确帧 + 立即 EOF（等效 shutdownOutput）raw_len=0；同构帧不 shutdown 读满 raw_len=88
 * 且含 RPC_OK/uid=0(root)。旧契约「发送完必须 shutdownOutput 发 FIN」已被实测证伪。
 * </pre>
 *
 * <p>约束：
 * <ul>
 *   <li>txid 必须全局单调递增且不复用（重复 txid 命中服务端空缓存返回 0 字节，需重启仪表才能解除回放）；</li>
 *   <li>30510 为串行服务，本类所有请求串行化，禁止并发。</li>
 * </ul>
 */
public final class MeterRpc {

    public static final String TAG = "MeterRpc";

    /** 仪表固定地址（与车机同网段，文档 §2.1）。 */
    public static final String DEFAULT_HOST = "172.20.1.40";
    public static final int PORT = 30510;

    public static final int CONNECT_TIMEOUT_MS = 4000;
    /**
     * 单次 read 阻塞超时，默认 30s（测试端 v2 §必改 3 明确建议值）。
     *
     * <p>30510 为单连接串行服务：命令执行 + 16B 帧头回包可能被前一条请求排队拖慢，
     * 旧的 6s 会让慢命令被误判为「回包为空」。短命令如需快速失败由调用方显式传入更小值。
     */
    public static final int READ_TIMEOUT_MS = 30000;

    /**
     * 只读状态类命令的建议读超时（测试端 v2 §必改 3：建议 30s）。
     *
     * <p>⚠ 30510 是单连接串行服务且对 FIN 极敏感：read 超时后必须关闭 Socket 重建，
     * 严禁复用同一连接继续下一次请求（{@link #exec} 每次调用都新建 Socket 并在 finally 关闭）。
     */
    public static final int READ_TIMEOUT_LONG_MS = 30000;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final int HDR_MAGIC = 0x0101;
    private static final int HDR_VERSION = 0x0211;
    private static final int HDR_TYPE = 0x7E71;
    /** 回包头长度（字节）；有效回包至少 {@code HDR_LEN + 1} 字节。 */
    public static final int HDR_LEN = 16;

    /**
     * 全局 txid 计数器。起点带秒级时间偏移，避免 App 重启后回到旧值命中服务端 txid 去重缓存。
     */
    private static final AtomicInteger TXID = new AtomicInteger(
            0x7E710001 + (int) ((System.currentTimeMillis() / 1000L) & 0x3FFFF));

    private static final Object LOCK = new Object();

    /**
     * 最近一次 exec 的读取是否因 SocketTimeout 提前中止（输出可能被截断）。
     *
     * <p>超时后 readAll 仍返回已读到的字节，但内容不完整。调用方（如 MmRpcDeployer）
     * 必须先用 {@link #isPartial()} 判否，再决定是否解析结果，避免把半截输出当成功/失败。
     */
    private static volatile boolean sPartial;

    public static boolean isPartial() {
        return sPartial;
    }

    private MeterRpc() {
    }

    /** 最近一次请求的原始响应长度 / txid，便于诊断输出。 */
    /**
     * 连续「空回包 raw=0」次数（测试端 v2 §14）。
     *
     * <p>30510 进入异常回放时会「接受连接但不执行命令、回固定旧响应」，此时回包长度为 0。
     * 连续 3 次即判通道异常，必须停止全部部署与自愈（唯一恢复手段是重启仪表）。
     * 任何一次拿到有效回包都会清零。
     */
    private static volatile int sEmptyStreak = 0;

    /**
     * 连接类失败连续次数（beta31 新增）。
     *
     * <p>只有「连不上/连接被拒/连接超时/socket 被关闭」才计入——这才是通道真的不可用的证据。
     * 读超时与空响应属于单次抖动，**不得**升级为停手依据（测试端 v2 §5.1 的误判根因即此）。
     */
    private static volatile int sConnStreak = 0;

    /**
     * beta38：连续计数的时间窗。跨流程/跨时段的历史失败不再无限累加：
     * 距上次失败超过 {@link #STREAK_WINDOW_MS} 时重新开窗计数，避免后台探测/状态轮询把
     * 很久以前的偶发失败和当前一次抖动拼成「连续 3 次」误熔断。
     */
    private static final long STREAK_WINDOW_MS = 120000L;
    private static volatile long sStreakLastAt = 0L;

    public static int emptyStreak() {
        return sEmptyStreak;
    }

    public static void resetEmptyStreak() {
        sEmptyStreak = 0;
        if (sConnStreak == 0) {
            sStreakLastAt = 0L;
        }
    }

    public static int connStreak() {
        return sConnStreak;
    }

    public static void resetConnStreak() {
        sConnStreak = 0;
        if (sEmptyStreak == 0) {
            sStreakLastAt = 0L;
        }
    }

    private static void clearStreaks() {
        sEmptyStreak = 0;
        sConnStreak = 0;
        sStreakLastAt = 0L;
    }

    private static void openStreakWindow() {
        long now = System.currentTimeMillis();
        if (sStreakLastAt > 0L && now - sStreakLastAt > STREAK_WINDOW_MS) {
            sEmptyStreak = 0;
            sConnStreak = 0;
        }
        sStreakLastAt = now;
    }

    private static void bumpEmpty() {
        openStreakWindow();
        sEmptyStreak++;
    }

    private static void bumpConn() {
        openStreakWindow();
        sConnStreak++;
    }

    /** 熔断阈值：连续 N 次空回包，或连续 N 次连接失败，即判通道异常。 */
    public static final int BREAK_STREAK = 3;

    /**
     * 通道是否已判定异常（beta3 恢复空响应熔断）。
     *
     * <p>空回包（异常回放）与连接失败是同一件事的两个阶段，合并为一条判据：
     * 满足任一条即停手，不再向 30510 下发任何命令。判据只有拿到有效回包才清零，
     * 因此停手后必须由用户显式动作调用 {@link #rearm()} 或重启仪表才能解除。
     */
    public static boolean broken() {
        return sEmptyStreak >= BREAK_STREAK || sConnStreak >= BREAK_STREAK;
    }

    /** 用户显式动作（重新部署 / 一键还原 / 自检等）前的复位：清掉连续计数，允许再打一轮。 */
    public static void rearm() {
        clearStreaks();
    }

    public static volatile int lastRawLen = 0;
    public static volatile int lastTxid = 0;
    public static volatile String lastError = "";

    /**
     * 执行一条 shell 命令，返回 stdout（失败或无应答返回空串）。
     *
     * @param host  仪表 IP
     * @param cmd   shell 命令（可用 {@code ;} 串联，建议结尾 {@code echo XXX#} 作哨兵）
     */
    public static String exec(String host, String cmd) {
        return exec(host, cmd, READ_TIMEOUT_MS, CONNECT_TIMEOUT_MS);
    }

    /** beta39：30510 传输连接抽象（直连 Socket / 本机 ADB shell 隧道）。 */
    private interface MeterConn {
        InputStream in() throws IOException;

        OutputStream out() throws IOException;

        void setReadTimeout(int ms) throws IOException;

        void close();

        boolean tunnel();
    }

    private static final class SocketConn implements MeterConn {
        private final Socket sock;

        SocketConn(Socket s) {
            this.sock = s;
        }

        @Override
        public InputStream in() throws IOException {
            return sock.getInputStream();
        }

        @Override
        public OutputStream out() throws IOException {
            return sock.getOutputStream();
        }

        @Override
        public void setReadTimeout(int ms) throws IOException {
            sock.setSoTimeout(Math.max(1000, ms));
        }

        @Override
        public void close() {
            closeQuietly(sock);
        }

        @Override
        public boolean tunnel() {
            return false;
        }
    }

    private static final class TunnelConn implements MeterConn {
        private final AdbTunnel.TunnelStream ts;

        TunnelConn(AdbTunnel.TunnelStream ts) {
            this.ts = ts;
        }

        @Override
        public InputStream in() {
            return ts.getInputStream();
        }

        @Override
        public OutputStream out() {
            return ts.getOutputStream();
        }

        @Override
        public void setReadTimeout(int ms) throws IOException {
            ts.setReadTimeout(ms);
        }

        @Override
        public void close() {
            ts.close();
        }

        @Override
        public boolean tunnel() {
            return true;
        }
    }

    /**
     * beta39：打开 30510 连接。auto 模式先直连，建连阶段失败（如车机系统按 UID 返回 ECONNREFUSED）
     * 才改走本机 ADB shell 隧道（shell UID 2000 的 toybox nc）；adb 模式强制走隧道；direct 模式只直连。
     * 隧道发生在“尚未发送任何 30510 帧”之前，不是失败重试。
     */
    private static MeterConn openConn(String host, int connectTimeoutMs) throws IOException {
        int ct = Math.max(1000, connectTimeoutMs);
        if (!AdbTunnel.preferAdb()) {
            Socket s = new Socket();
            try {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(host, PORT), ct);
                AdbTunnel.markTransport("direct");
                return new SocketConn(s);
            } catch (IOException ce) {
                closeQuietly(s);
                if (!AdbTunnel.allowed()) {
                    throw ce;
                }
                try {
                    AdbTunnel.TunnelStream ts = AdbTunnel.openTcp(null, host, PORT, ct);
                    AdbTunnel.markTransport("adb");
                    Log.i(TAG, "transport fallback direct->adb target=" + host + ":" + PORT
                            + " directErr=" + ce);
                    return new TunnelConn(ts);
                } catch (IOException te) {
                    te.addSuppressed(ce);
                    throw te;
                }
            }
        }
        AdbTunnel.TunnelStream ts = AdbTunnel.openTcp(null, host, PORT, ct);
        AdbTunnel.markTransport("adb");
        return new TunnelConn(ts);
    }

    public static String exec(String host, String cmd, int readTimeoutMs, int connectTimeoutMs) {
        if (cmd == null || cmd.length() == 0) {
            return "";
        }
        synchronized (LOCK) {
            MeterConn conn = null;
            sPartial = false;
            /* 本次调用的原始回包长度：连接失败/异常时保持 0，避免调用方把上一次的旧值当成本次已回帧 */
            lastRawLen = 0;
            lastError = "";
            boolean connecting = true;
            try {
                int txid = nextTxid();
                byte[] frame = buildFrame(cmd, txid);
                conn = openConn(host, connectTimeoutMs);
                connecting = false;
                // 单次读超时收敛到 3~8s 区间（默认 READ_TIMEOUT_MS=6000）；长命令由调用方显式放大。
                conn.setReadTimeout(Math.max(1000, readTimeoutMs));
                OutputStream out = conn.out();
                out.write(frame);
                out.flush();
                // 写端保持打开，不发 FIN：仪表 daemon 读到 FIN 即不回包（H1）。
                // 靠响应头的 total_len 读满一帧，不依赖 EOF 判帧。
                InputStream in = conn.in();
                byte[] raw = readFrame(in, conn, readTimeoutMs);
                lastRawLen = raw.length;
                lastTxid = txid;
                if (sPartial) {
                    // beta38：读超时（头部未回或帧体未读满）属于单次抖动，不计入空回包熔断；
                    // 旧实现 raw=0 会被当成「空回包回放」累加 3 次直接锁死通道，误伤慢仪表/忙仪表。
                    lastError = "ReadTimeout";
                    Log.w(TAG, "read timeout txid=0x" + Integer.toHexString(txid) + " raw=" + raw.length
                            + " partial=1（不计入熔断）");
                    return "";
                }
                lastError = "";
                if (raw.length < HDR_LEN + 1) {
                    // beta3：恢复空回包熔断。仪表进入异常回放态时「接受连接但不执行命令、
                    // 回固定旧响应」，raw 长度恒接近 0；此时继续下发只会不断空转。
                    lastError = "EmptyReply(raw=" + raw.length + ")";
                    bumpEmpty();
                    Log.w(TAG, "empty reply txid=0x" + Integer.toHexString(txid) + " raw=" + raw.length
                            + " empty_streak=" + sEmptyStreak + " (>= " + BREAK_STREAK + " 停手)");
                    return "";
                }
                clearStreaks();
                String stdout = decodeStdout(raw, HDR_LEN);
                Log.i(TAG, "exec txid=0x" + Integer.toHexString(txid) + " cmd=" + brief(cmd)
                        + " raw=" + raw.length + " out=" + stdout.length()
                        + " transport=" + (conn.tunnel() ? "adb" : "direct"));
                return stdout == null ? "" : stdout;
            } catch (Throwable t) {
                lastError = t.getClass().getSimpleName() + ":" + t.getMessage();
                /* beta38：建连阶段超时（SocketTimeoutException）也算连接不可用；
                 * 建连完成后的读超时在 readFully 内消化为 sPartial，不走这里。 */
                if ((connecting && t instanceof SocketTimeoutException) || isConnFailure(t)) {
                    bumpConn();
                }
                Log.w(TAG, "exec failed: host=" + host + ":" + PORT + " " + lastError
                        + " conn_streak=" + sConnStreak + " transport=" + AdbTunnel.lastTransport());
                return "";
            } finally {
                if (conn != null) {
                    conn.close();
                }
            }
        }
    }

    /**
     * 是否为「通道不可用」类失败（beta31）。
     *
     * <p>只把连接层面（ConnectException / NoRouteToHost / SocketException 在建连阶段 /
     * connect 超时）算作通道不可用；SocketTimeoutException 在已建连后属于读超时，
     * 归为单次抖动，不计入停手判据。
     */
    private static boolean isConnFailure(Throwable t) {
        if (t == null) {
            return false;
        }
        String n = t.getClass().getSimpleName();
        if ("ConnectException".equals(n) || "NoRouteToHostException".equals(n)
                || "UnknownHostException".equals(n) || "PortUnreachableException".equals(n)) {
            return true;
        }
        if ("SocketException".equals(n)) {
            String m = t.getMessage() == null ? "" : t.getMessage().toLowerCase();
            return m.contains("connect") || m.contains("refused") || m.contains("unreachable")
                    || m.contains("econnreset") || m.contains("reset by peer");
        }
        return false;
    }

    /** 通道探活：能拿到哨兵即视为 30510 可用。 */
    public static boolean probe(String host) {
        String out = exec(host, "echo RPC_OK#");
        return out != null && out.contains("RPC_OK");
    }

    private static String brief(String cmd) {
        String s = cmd.replace('\n', ' ').replace('\r', ' ');
        return s.length() > 60 ? s.substring(0, 60) + ".." : s;
    }

    private static int nextTxid() {
        int v = TXID.incrementAndGet();
        if (v <= 0) {
            // 溢出后重置到合法区间，仍保证不复用旧值语义
            TXID.set(0x7E710001);
            v = TXID.incrementAndGet();
        }
        return v;
    }

    /** 构造 16 字节头 + protobuf payload（字段顺序 inner → "shell" → cmd 不可颠倒）。 */
    public static byte[] buildFrame(String cmd, int txid) {
        ByteArrayOutputStream p = new ByteArrayOutputStream(256);

        // field1: inner message { field1: varint txid }
        ByteArrayOutputStream inner = new ByteArrayOutputStream(16);
        inner.write(0x08);
        writeVarint(inner, txid);
        byte[] innerBytes = inner.toByteArray();
        p.write(0x0A);                 // field1, wire type 2
        writeVarint(p, innerBytes.length);
        p.write(innerBytes, 0, innerBytes.length);

        // field2: "shell"
        byte[] shell = "shell".getBytes(UTF8);
        p.write(0x12);                 // field2, wire type 2
        writeVarint(p, shell.length);
        p.write(shell, 0, shell.length);

        // field2: cmd
        byte[] body = cmd.getBytes(UTF8);
        p.write(0x12);
        writeVarint(p, body.length);
        p.write(body, 0, body.length);

        byte[] payload = p.toByteArray();
        // 文档 §4.5：total_len = len(payload) + 8（不是 16+payload），
        // 实测帧头 01 01 02 11 00 00 00 1C 7E 71 00 01 01 00 00 00 中 0x1C=28=payload(20)+8。
        int total = payload.length + 8;

        // 缓冲长度 = 16 字节头 + payload；total 仅用于头内 total_len 字段（payload+8）
        byte[] frame = new byte[HDR_LEN + payload.length];
        frame[0] = (byte) (HDR_MAGIC >> 8);
        frame[1] = (byte) HDR_MAGIC;
        frame[2] = (byte) (HDR_VERSION >> 8);
        frame[3] = (byte) HDR_VERSION;
        frame[4] = (byte) (total >>> 24);
        frame[5] = (byte) (total >>> 16);
        frame[6] = (byte) (total >>> 8);
        frame[7] = (byte) total;
        frame[8] = (byte) (HDR_TYPE >> 8);
        frame[9] = (byte) HDR_TYPE;
        frame[10] = 0x00;   // flag 高字节
        frame[11] = 0x01;   // flag 低字节（实测 00 01）
        frame[12] = 0x01;
        frame[13] = 0x00;
        frame[14] = 0x00;
        frame[15] = 0x00;
        System.arraycopy(payload, 0, frame, HDR_LEN, payload.length);
        return frame;
    }

    /**
     * 读一帧回包：16 字节头 + body，按头部 total_len 字段读满，不依赖 EOF 判帧。
     *
     * <p>头部魔数/版本不可识别时，退回 {@link #readAll} 的裸流模式（读到 EOF 或超时）。
     * 读不满时置 {@link #isPartial()} 并返回已读数据，调用方须先判 partial 再解析。
     */
    private static byte[] readFrame(InputStream in, MeterConn conn, int readTimeoutMs) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] hdr = new byte[HDR_LEN];
        if (!readFully(in, hdr, 0, HDR_LEN, bos)) {
            return bos.toByteArray();
        }
        int magic = ((hdr[0] & 0xFF) << 8) | (hdr[1] & 0xFF);
        int version = ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        int total = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16)
                | ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
        int bodyLen = total - 8;
        if (magic != HDR_MAGIC || version != HDR_VERSION || bodyLen < 1 || bodyLen > 4 * 1024 * 1024) {
            Log.w(TAG, "unexpected reply header magic=0x" + Integer.toHexString(magic)
                    + " ver=0x" + Integer.toHexString(version) + " total=" + total + "，退回裸流读取");
            byte[] rest = readAll(in);
            bos.write(rest, 0, rest.length);
            return bos.toByteArray();
        }
        // 头已确认到帧边界，body 读超时沿用调用方给定值（长命令需更长等待）。
        conn.setReadTimeout(Math.max(1000, readTimeoutMs));
        byte[] body = new byte[bodyLen];
        readFully(in, body, 0, bodyLen, bos);
        if (!sPartial && in.available() > 0) {
            byte[] rest = readAll(in);
            bos.write(rest, 0, rest.length);
        }
        return bos.toByteArray();
    }

    /**
     * 严格读满 len 字节；中途 EOF 或超时则置 {@link #isPartial()}，把已读部分回填到 echo 并返回 false。
     */
    private static boolean readFully(InputStream in, byte[] dst, int off, int len, ByteArrayOutputStream echo)
            throws IOException {
        int got = 0;
        while (got < len) {
            int n;
            try {
                n = in.read(dst, off + got, len - got);
            } catch (SocketTimeoutException te) {
                sPartial = true;
                if (got > 0) {
                    echo.write(dst, off, got);
                }
                return false;
            }
            if (n <= 0) {
                if (got > 0) {
                    echo.write(dst, off, got);
                }
                return false;
            }
            got += n;
        }
        echo.write(dst, off, len);
        return true;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException te) {
                sPartial = true; // 超时：保留已有数据，但标记输出不完整
                break;
            }
            if (n <= 0) {
                break;
            }
            bos.write(buf, 0, n);
            if (bos.size() > 4 * 1024 * 1024) {
                break; // 防御异常服务端
            }
        }
        return bos.toByteArray();
    }

    /**
     * 跳过 16 字节头，按 protobuf 解析 stdout：tag&gt;&gt;3==3 为 stdout，tag&gt;&gt;3==2 为嵌套 inner 递归查找。
     */
    public static String decodeStdout(byte[] raw, int offset) {
        if (raw == null || raw.length <= offset) {
            return "";
        }
        return parseFields(raw, offset, raw.length, 0);
    }

    private static String parseFields(byte[] b, int off, int end, int depth) {
        if (depth > 4) {
            return "";
        }
        StringBuilder sb = new StringBuilder(256);
        int i = off;
        while (i < end) {
            long tag;
            int[] cursor = new int[]{i};
            tag = readVarint(b, cursor, end);
            if (tag < 0) {
                break;
            }
            i = cursor[0];
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 0x07);
            if (wire == 0) {
                int[] c2 = new int[]{i};
                if (readVarint(b, c2, end) < 0) {
                    break;
                }
                i = c2[0];
                continue;
            }
            if (wire == 1) {
                i += 8;
                continue;
            }
            if (wire == 5) {
                i += 4;
                continue;
            }
            if (wire != 2) {
                break;
            }
            int[] c3 = new int[]{i};
            long lenL = readVarint(b, c3, end);
            if (lenL < 0) {
                break;
            }
            int len = (int) lenL;
            int start = c3[0];
            if (len < 0 || start + len > end) {
                break;
            }
            if (field == 3) {
                sb.append(new String(b, start, len, UTF8));
            } else if (field == 2 && depth < 4) {
                String nested = parseFields(b, start, start + len, depth + 1);
                if (nested != null && nested.length() > 0) {
                    sb.append(nested);
                }
            }
            i = start + len;
        }
        return sb.toString();
    }

    private static long readVarint(byte[] b, int[] cursor, int end) {
        long result = 0;
        int shift = 0;
        int i = cursor[0];
        while (i < end && shift < 64) {
            int v = b[i++] & 0xFF;
            result |= (long) (v & 0x7F) << shift;
            if ((v & 0x80) == 0) {
                cursor[0] = i;
                return result;
            }
            shift += 7;
        }
        return -1;
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while (true) {
            if ((v & ~0x7FL) == 0) {
                out.write((int) v);
                return;
            }
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Throwable ignore) {
        }
    }
}
