package com.show.p7;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * 仪表命令通道客户端（技术文档 §6）：TCP 172.20.1.40:30510，protobuf 风格二进制帧。
 *
 * 关键时序（§6.3）：发送请求帧后必须保持写通道约 3 秒再读响应，
 * 否则服务端读不全帧，回包长度为 0（表现为 EMPTY(len=0)）。
 */
public class SrRpcClient {

    public static final String DEFAULT_HOST = "172.20.1.40";
    public static final int RPC_PORT = 30510;
    public static final int FTP_PORT = 2221;

    /** 写完请求后保持写通道的时间（文档 §6.3 实测值） */
    public static final int WRITE_HOLD_MS = 3000;
    /** 逐条 RPC 追踪回调（部署日志落盘用） */
    public interface Trace {
        void onRpc(String cmd, RpcResult r);
    }

    private static volatile Trace trace = null;

    public static void setTrace(Trace t) {
        trace = t;
    }

    private static void fireTrace(String cmd, RpcResult r) {
        Trace t = trace;
        if (t == null) return;
        try {
            t.onRpc(cmd, r);
        } catch (Throwable ignore) {
        }
    }

    /** 读响应超时（客户端 20 s 兜底） */
    public static final int READ_TIMEOUT_MS = 20000;
    /** 收到首包后等待后续分片的空闲超时（服务端不主动关连接时避免白等满 readTimeout） */
    public static final int IDLE_TIMEOUT_MS = 800;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    // ===================================================================================
    // 结果
    // ===================================================================================

    public static final class RpcResult {
        public final boolean ok;
        public final String output;
        public final String error;
        public final long elapsedMs;
        /** 原始回包字节数（诊断用：0 表示完全没回包） */
        public final int rawLen;
        /** 原始回包摘要（长度 + 前 48 字节 hex/可见字符），stdout 解析为空时靠它定位 */
        public final String rawHead;

        public RpcResult(boolean ok, String output, String error, long elapsedMs) {
            this(ok, output, error, elapsedMs, 0, "");
        }

        public RpcResult(boolean ok, String output, String error, long elapsedMs,
                         int rawLen, String rawHead) {
            this.ok = ok;
            this.output = output == null ? "" : output;
            this.error = error == null ? "" : error;
            this.elapsedMs = elapsedMs;
            this.rawLen = rawLen;
            this.rawHead = rawHead == null ? "" : rawHead;
        }

        /** 便于日志：命令结果一行化 */
        public String brief() {
            return "ok=" + ok + " raw=" + rawLen + "B out=" + (output.isEmpty() ? "-" : output)
                    + (error.isEmpty() ? "" : " err=" + error);
        }

        public static RpcResult fail(String err) {
            return new RpcResult(false, "", err, 0L);
        }

        @Override
        public String toString() {
            return ok ? ("OK(" + elapsedMs + "ms) " + output) : ("FAIL " + error);
        }
    }

    // ===================================================================================
    // 帧构造（与文档 §6.2 Kotlin 实现等价）
    // ===================================================================================

    public static byte[] varint(long n0) {
        long n = n0;
        List<Byte> out = new ArrayList<Byte>(10);
        while (true) {
            int b = (int) (n & 0x7F);
            n = n >>> 7;
            if (n != 0L) {
                out.add(Byte.valueOf((byte) (b | 0x80)));
            } else {
                out.add(Byte.valueOf((byte) b));
                break;
            }
        }
        byte[] r = new byte[out.size()];
        for (int i = 0; i < r.length; i++) r[i] = out.get(i).byteValue();
        return r;
    }

    public static byte[] field(int tag, byte[] data) {
        byte[] head = concat(varint(((long) tag << 3) | 2L), varint(data.length));
        return concat(head, data);
    }

    /** 构造 30510 请求帧：16 字节头 + payload(inner + "shell" + cmd) */
    public static byte[] buildRpcFrame(String cmd) {
        byte[] inner = concat(new byte[]{0x08}, varint(2121334785L));
        byte[] payload = concat(
                field(1, inner),
                concat(field(2, "shell".getBytes(UTF8)), field(2, cmd.getBytes(UTF8))));
        ByteBuffer header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        header.putShort((short) 257);
        header.putShort((short) 529);
        header.putInt(payload.length + 8);
        header.putShort((short) 32369);
        header.putShort((short) 1);
        header.put(new byte[]{1, 0, 0, 0});
        return concat(header.array(), payload);
    }

    // ===================================================================================
    // 执行
    // ===================================================================================

    public static RpcResult exec(String host, String cmd) {
        return exec(host, cmd, READ_TIMEOUT_MS, WRITE_HOLD_MS);
    }

    /**
     * 执行一条仪表 shell 命令（命令必须压成单行，见文档 §6.4）。
     */
    public static RpcResult exec(String host, String cmd, int readTimeoutMs) {
        return exec(host, cmd, readTimeoutMs, WRITE_HOLD_MS);
    }

    /**
     * 执行一条仪表 shell 命令，写入保持时长可调。
     * 批量投送脚本时命令条数多，逐条 3 s 会让部署总时长不可控，故单独缩短。
     */
    public static RpcResult exec(String host, String cmd, int readTimeoutMs, int writeHoldMs) {
        return exec(host, cmd, readTimeoutMs, writeHoldMs, IDLE_TIMEOUT_MS);
    }

    /**
     * 执行仪表命令，空闲超时可调。
     * 探针类命令（touch/rm/ls/id）输出短、服务端回包慢，800 ms 空闲超时会在分片之间提前 break，
     * 导致 stdout 丢失并误判为「无回包」，这里允许单独放宽到 3000 ms。
     */
    public static RpcResult exec(String host, String cmd, int readTimeoutMs,
                                 int writeHoldMs, int idleTimeoutMs) {
        if (cmd == null) return RpcResult.fail("cmd is null");
        String oneLine = cmd.replace("\r", " ").replace("\n", " ");
        long t0 = System.currentTimeMillis();
        Socket sock = null;
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, RPC_PORT), 5000);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(readTimeoutMs);
            OutputStream out = sock.getOutputStream();
            out.write(buildRpcFrame(oneLine));
            out.flush();
            // 关键：保持写通道 3 s，服务端要读完整帧后才执行
            try {
                Thread.sleep(writeHoldMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            byte[] raw = readAll(sock, idleTimeoutMs);
            String stdout = parseStdout(raw);
            long cost = System.currentTimeMillis() - t0;
            if (raw.length == 0) {
                RpcResult empty = new RpcResult(false, "", "EMPTY(len=0) — 请求帧后过早关闭写通道",
                        cost, 0, "");
                fireTrace(oneLine, empty);
                return empty;
            }
            RpcResult ok = new RpcResult(true, stdout, "", cost, raw.length, rawDigest(raw));
            fireTrace(oneLine, ok);
            return ok;
        } catch (Exception e) {
            RpcResult failed = new RpcResult(false, "", e.getClass().getSimpleName() + ": " + safeMsg(e),
                    System.currentTimeMillis() - t0);
            fireTrace(oneLine, failed);
            return failed;
        } finally {
            if (sock != null) {
                try {
                    sock.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    private static byte[] readAll(Socket sock, int idleTimeoutMs) throws Exception {
        InputStream in = sock.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        boolean firstPacket = true;
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException te) {
                break;   // 首包前按 readTimeout，收到首包后按 IDLE_TIMEOUT_MS
            }
            if (n <= 0) break;
            if (firstPacket) {
                firstPacket = false;
                try {
                    sock.setSoTimeout(idleTimeoutMs > 0 ? idleTimeoutMs : IDLE_TIMEOUT_MS);
                } catch (Exception ignore) {
                }
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /**
     * 丢弃 16 字节帧头，解析 varint 字段，拼接 tag>>3 == 3 的 chunk 作为 stdout。
     */
    public static String parseStdout(byte[] raw) {
        if (raw == null || raw.length <= 16) return "";
        StringBuilder sb = new StringBuilder();
        int[] pos = new int[]{16};
        int end = raw.length;
        while (pos[0] < end) {
            long tag = readVarint(raw, pos, end);
            if (tag < 0) break;
            int wire = (int) (tag & 0x07);
            int fieldNo = (int) (tag >>> 3);
            if (wire == 0) {
                if (readVarint(raw, pos, end) < 0) break;
            } else if (wire == 1) {
                pos[0] += 8;
            } else if (wire == 2) {
                long len = readVarint(raw, pos, end);
                if (len < 0 || pos[0] + len > end) break;
                if (fieldNo == 3) {
                    sb.append(new String(raw, pos[0], (int) len, UTF8));
                }
                pos[0] += (int) len;
            } else if (wire == 5) {
                pos[0] += 4;
            } else {
                break;
            }
        }
        return sb.toString();
    }

    private static long readVarint(byte[] b, int[] pos, int end) {
        long result = 0L;
        int shift = 0;
        while (pos[0] < end) {
            int x = b[pos[0]++] & 0xFF;
            result |= ((long) (x & 0x7F)) << shift;
            if ((x & 0x80) == 0) return result;
            shift += 7;
            if (shift > 63) return -1L;
        }
        return -1L;
    }

    // ===================================================================================
    // 连通性探测（文档 §7.2 ①）
    // ===================================================================================

    /** ICMP 探测：ping 主机 */
    public static boolean pingHost(String host, int timeoutMs) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isReachable(timeoutMs);
        } catch (Exception e) {
            return false;
        }
    }

    /** TCP 端口探测（替代仪表侧不支持 -z 的 Toybox nc，见文档 §9） */
    public static boolean probeTcp(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
    }

    // ===================================================================================
    // 工具
    // ===================================================================================

    public static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    public static String md5Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < d.length; i++) {
                String h = Integer.toHexString(d[i] & 0xFF);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static String md5Hex(String s) {
        return md5Hex(s.getBytes(UTF8));
    }

    /** 原始回包摘要：总长度 + 前 48 字节 hex 与可见字符，用于判断「有回包但解析不出 stdout」 */
    public static String rawDigest(byte[] raw) {
        if (raw == null || raw.length == 0) return "(0B)";
        int n = Math.min(raw.length, 48);
        StringBuilder hex = new StringBuilder(n * 2);
        StringBuilder asc = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            int v = raw[i] & 0xFF;
            String h = Integer.toHexString(v);
            if (h.length() == 1) hex.append('0');
            hex.append(h);
            asc.append(v >= 32 && v < 127 ? (char) v : '.');
        }
        return raw.length + "B hex=" + hex + " asc=" + asc;
    }

    public static String sha256Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (int i = 0; i < d.length; i++) {
                String h = Integer.toHexString(d[i] & 0xFF);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String safeMsg(Exception e) {
        String m = e.getMessage();
        return m == null ? "" : m.replace('\n', ' ');
    }
}
