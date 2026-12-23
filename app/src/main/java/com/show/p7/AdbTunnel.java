package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * beta39：本机 ADB shell 透明隧道（用于车机系统按 UID 拦截 App 访问仪表内网时的兼容通道）。
 *
 * <p>原理：复用 P7Show 已有的本机 ADB 授权（{@code adb_key_priv}，与本机 adbd 127.0.0.1:5050 配对），
 * 用 ADB 协议开一个 {@code shell:toybox nc <host> <port> 2>/dev/null} 服务，把 shell 的
 * stdin/stdout 当作 TCP 双向字节流。这样实际发起 TCP 连接的是 shell 身份（UID 2000），
 * 与仪表助手走的是同一类通道；不需要 busybox、FIFO、iptables 或 root。
 *
 * <p>模式（SharedPreferences {@code p7_link_tunnel/mode}）：
 * <ul>
 *   <li>{@code auto}（默认）：直连优先；直连在建连阶段失败（如 ECONNREFUSED）才切 ADB 隧道；</li>
 *   <li>{@code adb}：强制走 ADB 隧道（用于本机强制验证隧道链路）；</li>
 *   <li>{@code direct}：只用直连，不走隧道。</li>
 * </ul>
 * 一次隧道流独占一条到 adbd 的连接与一个 shell 服务，不干扰 AdbClient 的 dumpsys 轮询。
 */
public final class AdbTunnel {

    private static final String TAG = "AdbTunnel";

    private static final String PREFS = "p7_link_tunnel";
    private static final String KEY_MODE = "mode";
    private static final String MODE_AUTO = "auto";
    private static final String MODE_ADB = "adb";
    private static final String MODE_DIRECT = "direct";

    private static final int A_CNXN = 0x4e584e43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_OPEN = 0x4e45504f; // "OPEN"
    private static final int A_OKAY = 0x59414b4f; // "OKAY"
    private static final int A_CLSE = 0x45534c43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_PUBKEY = 3;

    private static final int A_VERSION = 0x01000001;
    private static final int MAX_PAYLOAD = 256 * 1024;
    private static final int WRITE_CHUNK = 32 * 1024;

    /** DigestInfo(SHA1) */
    private static final byte[] DI_SHA1 = new byte[]{
            (byte) 0x30, (byte) 0x21, (byte) 0x30, (byte) 0x09, (byte) 0x06, (byte) 0x05,
            (byte) 0x2B, (byte) 0x0E, (byte) 0x03, (byte) 0x02, (byte) 0x1A, (byte) 0x05,
            (byte) 0x00, (byte) 0x04, (byte) 0x14
    };

    private static final Object KEY_LOCK = new Object();
    private static volatile Context sAppCtx;
    private static volatile String sLastError = "";
    private static volatile String sLastTransport = "direct";
    private static volatile int sPropAdbPort = 0;
    private static volatile long sLastOpenLogAt = 0L;
    private static volatile String sLastOpenLogTarget = "";

    private AdbTunnel() {
    }

    public static void init(Context ctx) {
        if (ctx != null && sAppCtx == null) {
            sAppCtx = ctx.getApplicationContext();
        }
    }

    public static void setAppContext(Context ctx) {
        if (ctx != null) {
            sAppCtx = ctx.getApplicationContext();
        }
    }

    public static String mode() {
        try {
            Context c = sAppCtx;
            if (c != null) {
                String m = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_MODE, MODE_AUTO);
                if (MODE_ADB.equals(m) || MODE_DIRECT.equals(m) || MODE_AUTO.equals(m)) {
                    return m;
                }
            }
        } catch (Throwable ignore) {
        }
        return MODE_AUTO;
    }

    public static void setMode(String mode) {
        String m = mode == null ? MODE_AUTO : mode.trim().toLowerCase();
        if (!MODE_ADB.equals(m) && !MODE_DIRECT.equals(m)) {
            m = MODE_AUTO;
        }
        try {
            Context c = sAppCtx;
            if (c != null) {
                c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_MODE, m).apply();
            }
        } catch (Throwable t) {
            Log.w(TAG, "setMode failed: " + t);
        }
        Log.i(TAG, "link tunnel mode=" + m);
    }

    /** 是否允许走 ADB 隧道（auto / adb 模式，且已有 Application Context）。 */
    public static boolean allowed() {
        return sAppCtx != null && !MODE_DIRECT.equals(mode());
    }

    public static boolean allowed(Context ctx) {
        return ctx != null && !MODE_DIRECT.equals(mode());
    }

    /** 是否强制优先走 ADB 隧道（adb 模式）。 */
    public static boolean preferAdb() {
        return sAppCtx != null && MODE_ADB.equals(mode());
    }

    public static String lastError() {
        String e = sLastError;
        return e == null ? "" : e;
    }

    public static String lastTransport() {
        return sLastTransport;
    }

    static void markTransport(String t) {
        if (t != null) {
            sLastTransport = t;
        }
    }

    private static void setLastError(String e) {
        sLastError = e == null ? "" : e;
    }

    private static Context ctxOr(Context ctx) {
        if (ctx != null) {
            return ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        }
        return sAppCtx;
    }

    private static List<Integer> localAdbPorts() {
        List<Integer> ports = new ArrayList<Integer>();
        ports.add(5050);
        int prop = sPropAdbPort;
        if (prop <= 0) {
            try {
                Process pr = Runtime.getRuntime().exec(new String[]{"getprop", "service.adb.tcp.port"});
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                InputStream in = pr.getInputStream();
                byte[] b = new byte[64];
                int n;
                while ((n = in.read(b)) > 0 && bos.size() < 64) {
                    bos.write(b, 0, n);
                }
                in.close();
                String s = new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
                if (s.length() > 0) {
                    prop = Integer.parseInt(s.trim());
                }
            } catch (Throwable ignore) {
                prop = 0;
            }
            sPropAdbPort = prop > 0 ? prop : -1;
        }
        if (prop > 0 && prop < 65536 && !ports.contains(prop)) {
            ports.add(prop);
        }
        return ports;
    }

    /**
     * 打开到 {@code host:port} 的 ADB shell TCP 隧道（toybox nc），返回可直接读写的流。
     * 失败抛出 IOException（原因写入 {@link #lastError()}）。
     */
    public static TunnelStream openTcp(Context ctx, String host, int port, int timeoutMs) throws IOException {
        if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535) {
            setLastError("bad target " + host + ":" + port);
            throw new IOException("ADB 隧道目标非法");
        }
        String h = host.trim();
        String shellCmd = "toybox nc " + h + " " + port + " 2>/dev/null";
        return openWithShell(ctx, h, port, timeoutMs, shellCmd);
    }

    /**
     * beta39：FTP STOR 专用上传隧道。shell 侧用 {@code toybox head -c <bytes> | toybox nc host pasvPort}
     * 精确读取 N 字节后自然关闭 stdin→nc 发 FIN→shell 退出，避免 ADB stream 只能整体关闭（无半关闭）
     * 导致大文件尾部数据丢失。
     */
    public static TunnelStream openTcpUpload(Context ctx, String host, int port, long bytes, int timeoutMs)
            throws IOException {
        if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535 || bytes < 0) {
            setLastError("bad upload target " + host + ":" + port + " bytes=" + bytes);
            throw new IOException("ADB 隧道上传目标非法");
        }
        String h = host.trim();
        String shellCmd = "toybox head -c " + bytes + " 2>/dev/null | toybox nc -q 2 " + h + " " + port
                + " 2>/dev/null";
        return openWithShell(ctx, h, port, timeoutMs, shellCmd);
    }

    /**
     * beta42：打开一条常驻 shell 服务流（不经过 toybox nc 转发；用于 SR 回传的车机侧 shell 监听中继）。
     * 调用方持有返回流即可保持 shell 进程存活；关闭流会向 adbd 发送 CLSE 结束该 shell 会话。
     */
    public static TunnelStream openShellStream(Context ctx, String shellCmd, int timeoutMs)
            throws IOException {
        if (shellCmd == null || shellCmd.trim().isEmpty()) {
            setLastError("empty shell cmd");
            throw new IOException("ADB shell 命令为空");
        }
        Context c = ctxOr(ctx);
        if (c == null) {
            setLastError("no app context");
            throw new IOException("ADB 隧道不可用：无上下文");
        }
        int connectTimeout = Math.max(1200, Math.min(timeoutMs > 0 ? timeoutMs : 6000, 6000));
        IOException last = null;
        for (int adbPort : localAdbPorts()) {
            try {
                TunnelStream ts = connectStream(c, adbPort, "shell", 0, connectTimeout, shellCmd);
                setLastError("");
                Log.i(TAG, "openShellStream ok adbPort=" + adbPort + " cmdLen=" + shellCmd.length());
                return ts;
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "openShellStream fail adbPort=" + adbPort + " err=" + e.getMessage());
            }
        }
        setLastError(last == null ? "adb connect failed" : String.valueOf(last.getMessage()));
        throw last != null ? last : new IOException("ADB shell 打开失败");
    }

    private static TunnelStream openWithShell(Context ctx, String host, int port, int timeoutMs,
                                              String shellCmd) throws IOException {
        Context c = ctxOr(ctx);
        if (c == null) {
            setLastError("no app context");
            throw new IOException("ADB 隧道不可用：无上下文");
        }
        int connectTimeout = Math.max(1200, Math.min(timeoutMs > 0 ? timeoutMs : 6000, 6000));
        IOException last = null;
        for (int adbPort : localAdbPorts()) {
            try {
                TunnelStream ts = connectStream(c, adbPort, host, port, connectTimeout, shellCmd);
                setLastError("");
                long now = System.currentTimeMillis();
                String key = host + ":" + port + (shellCmd.indexOf("head -c") >= 0 ? " (upload)" : "");
                if (!key.equals(sLastOpenLogTarget) || now - sLastOpenLogAt > 15000L) {
                    sLastOpenLogAt = now;
                    sLastOpenLogTarget = key;
                    Log.i(TAG, "openTcp ok adbPort=" + adbPort + " target=" + key);
                }
                return ts;
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "openTcp fail adbPort=" + adbPort + " target=" + host + ":" + port
                        + " err=" + e.getMessage());
            }
        }
        setLastError(last == null ? "adb connect failed" : String.valueOf(last.getMessage()));
        throw last != null ? last : new IOException("ADB 隧道连接失败");
    }

    private static TunnelStream connectStream(Context ctx, int adbPort, String host, int port,
                                              int connectTimeoutMs, String shellCmd) throws IOException {
        Socket sock = new Socket();
        DataInputStream din = null;
        DataOutputStream dout = null;
        try {
            sock.connect(new InetSocketAddress("127.0.0.1", adbPort), connectTimeoutMs);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(Math.max(2000, connectTimeoutMs));
            din = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 16384));
            dout = new DataOutputStream(sock.getOutputStream());
            PrivateKey priv = loadOrCreateKey(ctx);

            sendFrame(dout, A_CNXN, A_VERSION, MAX_PAYLOAD,
                    "host::features=shell_v2,cmd,stat_v2\0".getBytes(StandardCharsets.UTF_8));
            boolean authed = false;
            boolean signed = false;
            long pairDeadline = 0L;
            int serverMaxData = MAX_PAYLOAD;
            for (int i = 0; i < 16 && !authed; i++) {
                Frame f = readFrame(din);
                if (f == null) {
                    break;
                }
                if (f.cmd == A_CNXN) {
                    if (f.arg1 > 0 && f.arg1 < serverMaxData) {
                        serverMaxData = f.arg1;
                    }
                    authed = true;
                } else if (f.cmd == A_AUTH && f.arg0 == AUTH_TOKEN) {
                    if (!signed) {
                        byte[] sig = signToken(priv, f.payload);
                        sendFrame(dout, A_AUTH, AUTH_SIGNATURE, 0, sig);
                        signed = true;
                    } else {
                        sendFrame(dout, A_AUTH, AUTH_PUBKEY, 0, pubkeyPayload(priv));
                        pairDeadline = System.currentTimeMillis() + 2500L;
                        sock.setSoTimeout(600);
                        while (!authed && System.currentTimeMillis() < pairDeadline) {
                            Frame p;
                            try {
                                p = readFrame(din);
                            } catch (SocketTimeoutException ste) {
                                continue;
                            }
                            if (p == null) {
                                break;
                            }
                            if (p.cmd == A_CNXN) {
                                if (p.arg1 > 0 && p.arg1 < serverMaxData) {
                                    serverMaxData = p.arg1;
                                }
                                authed = true;
                            } else if (p.cmd == A_AUTH && p.arg0 == AUTH_TOKEN) {
                                sendFrame(dout, A_AUTH, AUTH_PUBKEY, 0, pubkeyPayload(priv));
                            }
                        }
                        if (!authed) {
                            throw new IOException("ADB 未授权（请在 ADB 配置页允许本机调试授权）");
                        }
                    }
                }
            }
            if (!authed) {
                throw new IOException("ADB 握手失败/未授权");
            }
            sock.setSoTimeout(Math.max(3000, connectTimeoutMs));

            int localId = (int) ((System.nanoTime() & 0x3FFFFFFF) + 1);
            byte[] openPayload = ("shell:" + shellCmd + "\0").getBytes(StandardCharsets.UTF_8);
            sendFrame(dout, A_OPEN, localId, 0, openPayload);
            int remoteId = 0;
            boolean opened = false;
            for (int i = 0; i < 8; i++) {
                Frame f = readFrame(din);
                if (f == null) {
                    break;
                }
                if (f.cmd == A_OKAY && f.arg1 == localId) {
                    remoteId = f.arg0;
                    opened = true;
                    break;
                }
                if (f.cmd == A_CLSE && f.arg1 == localId) {
                    throw new IOException("ADB shell 拒绝打开: " + shellCmd);
                }
            }
            if (!opened) {
                throw new IOException("ADB shell 打开超时: " + shellCmd);
            }
            Log.d(TAG, "stream opened shell=[" + shellCmd + "] lid=" + localId + " rid=" + remoteId
                    + " maxData=" + serverMaxData);
            return new TunnelStream(sock, din, dout, localId, remoteId, serverMaxData);
        } catch (Throwable t) {
            try {
                if (dout != null) {
                    // nothing
                }
            } catch (Throwable ignore) {
            }
            try {
                sock.close();
            } catch (Throwable ignore) {
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException(t.getClass().getSimpleName() + ":" + t.getMessage(), t);
        }
    }

    // ------------------------------------------------------------------ ADB 帧

    private static void sendFrame(DataOutputStream o, int cmd, int arg0, int arg1, byte[] payload)
            throws IOException {
        byte[] p = payload == null ? new byte[0] : payload;
        int crc = 0;
        if (p.length > 0) {
            CRC32 c = new CRC32();
            c.update(p);
            crc = (int) c.getValue();
        }
        synchronized (o) {
            writeIntLE(o, cmd);
            writeIntLE(o, arg0);
            writeIntLE(o, arg1);
            writeIntLE(o, p.length);
            writeIntLE(o, crc);
            writeIntLE(o, ~cmd);
            if (p.length > 0) {
                o.write(p);
            }
            o.flush();
        }
    }

    private static Frame readFrame(DataInputStream i) throws IOException {
        byte[] h = new byte[24];
        int off = 0;
        while (off < 24) {
            int n = i.read(h, off, 24 - off);
            if (n < 0) {
                throw new EOFException("EOF");
            }
            off += n;
        }
        int cmd = readIntLE(h, 0);
        int arg0 = readIntLE(h, 4);
        int arg1 = readIntLE(h, 8);
        int len = readIntLE(h, 12);
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new IOException("bad length " + len);
        }
        byte[] payload = new byte[len];
        off = 0;
        while (off < len) {
            int n = i.read(payload, off, len - off);
            if (n < 0) {
                throw new EOFException("EOF");
            }
            off += n;
        }
        return new Frame(cmd, arg0, arg1, payload);
    }

    private static void writeIntLE(DataOutputStream o, int v) throws IOException {
        o.writeByte(v & 0xff);
        o.writeByte((v >>> 8) & 0xff);
        o.writeByte((v >>> 16) & 0xff);
        o.writeByte((v >>> 24) & 0xff);
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }

    private static final class Frame {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] payload;

        Frame(int cmd, int arg0, int arg1, byte[] payload) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload == null ? new byte[0] : payload;
        }
    }

    // ------------------------------------------------------------------ RSA 密钥/签名

    private static PrivateKey loadOrCreateKey(Context ctx) throws Exception {
        synchronized (KEY_LOCK) {
            File privF = new File(ctx.getFilesDir(), "adb_key_priv");
            if (privF.exists() && privF.length() > 0) {
                byte[] buf = new byte[(int) privF.length()];
                FileInputStream fis = new FileInputStream(privF);
                try {
                    int off = 0;
                    while (off < buf.length) {
                        int n = fis.read(buf, off, buf.length - off);
                        if (n < 0) {
                            break;
                        }
                        off += n;
                    }
                } finally {
                    try { fis.close(); } catch (Throwable ignore) { }
                }
                KeyFactory kf = KeyFactory.getInstance("RSA");
                return kf.generatePrivate(new PKCS8EncodedKeySpec(buf));
            }
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(privF);
                fos.write(kp.getPrivate().getEncoded());
                fos.flush();
            } finally {
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignore) { }
                }
            }
            return kp.getPrivate();
        }
    }

    private static byte[] signToken(PrivateKey priv, byte[] token) throws Exception {
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) priv;
        BigInteger n = rsa.getModulus();
        BigInteger d = rsa.getPrivateExponent();
        int k = (n.bitLength() + 7) / 8;
        byte[] tok = token == null ? new byte[0] : token;
        byte[] body = new byte[DI_SHA1.length + tok.length];
        System.arraycopy(DI_SHA1, 0, body, 0, DI_SHA1.length);
        System.arraycopy(tok, 0, body, DI_SHA1.length, tok.length);
        int padLen = k - 3 - body.length;
        if (padLen < 8) {
            throw new IllegalStateException("RSA key too small");
        }
        byte[] em = new byte[k];
        em[0] = 0x00;
        em[1] = 0x01;
        for (int i = 2; i < 2 + padLen; i++) {
            em[i] = (byte) 0xFF;
        }
        em[2 + padLen] = 0x00;
        System.arraycopy(body, 0, em, 3 + padLen, body.length);
        BigInteger sig = new BigInteger(1, em).modPow(d, n);
        byte[] sb = sig.toByteArray();
        byte[] out = new byte[k];
        if (sb.length > k) {
            System.arraycopy(sb, sb.length - k, out, 0, k);
        } else {
            System.arraycopy(sb, 0, out, k - sb.length, sb.length);
        }
        return out;
    }

    private static byte[] pubkeyPayload(PrivateKey priv) throws Exception {
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) priv;
        BigInteger n = rsa.getModulus();
        BigInteger e = rsa.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;
        byte[] nb = leFixed(n, words * 4);
        BigInteger r = BigInteger.ONE.shiftLeft(words * 32);
        byte[] rrb = leFixed(r.multiply(r).mod(n), words * 4);
        long n0 = 0;
        for (int i = 3; i >= 0; i--) {
            n0 = (n0 << 8) | (nb[i] & 0xffL);
        }
        BigInteger inv = BigInteger.valueOf(n0).modInverse(BigInteger.ONE.shiftLeft(32));
        long n0inv = (-inv.longValue()) & 0xFFFFFFFFL;
        ByteBuffer bb = ByteBuffer.allocate(8 + nb.length + rrb.length + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(words);
        bb.putInt((int) n0inv);
        bb.put(nb);
        bb.put(rrb);
        bb.putInt(e.intValue());
        String b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP);
        return (b64 + " p7show@xpeng\0").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] leFixed(BigInteger v, int bytes) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[bytes];
        for (int i = 0; i < Math.min(be.length, bytes); i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    // ------------------------------------------------------------------ 双向流

    /**
     * ADB shell 服务双向流；继承 FtpChannel.Duplex 以便 FTP 控制/数据连接直接复用。
     * 读/写均按 ADB WRTE/OKAY 流控串行执行。
     */
    public static final class TunnelStream implements Closeable, FtpChannel.Duplex {
        private final Socket sock;
        private final DataInputStream din;
        private final DataOutputStream dout;
        private final int localId;
        private final int remoteId;
        private final int writeChunk;
        private final InputStream input;
        private final OutputStream output;
        private byte[] rx = new byte[128 * 1024];
        private int rxPos = 0;
        private int rxLen = 0;
        private boolean remoteClosed = false;
        private boolean closed = false;

        TunnelStream(Socket sock, DataInputStream din, DataOutputStream dout, int localId, int remoteId,
                     int maxData) {
            this.sock = sock;
            this.din = din;
            this.dout = dout;
            this.localId = localId;
            this.remoteId = remoteId;
            int mc = maxData > 1024 ? maxData - 16 : 1024;
            this.writeChunk = Math.max(1024, Math.min(WRITE_CHUNK, mc));
            this.input = new InputStream() {
                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n <= 0 ? -1 : (one[0] & 0xff);
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return TunnelStream.this.readData(b, off, len);
                }
            };
            this.output = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (len > 0) {
                        writeData(b, off, len);
                    }
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return input;
        }

        @Override
        public OutputStream getOutputStream() {
            return output;
        }

        @Override
        public void setReadTimeout(int ms) throws IOException {
            synchronized (this) {
                try {
                    sock.setSoTimeout(Math.max(1000, ms));
                } catch (Throwable t) {
                    throw new IOException("setReadTimeout failed", t);
                }
            }
        }

        private synchronized int readData(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return 0;
            }
            while (true) {
                if (rxPos < rxLen) {
                    int n = Math.min(len, rxLen - rxPos);
                    System.arraycopy(rx, rxPos, b, off, n);
                    rxPos += n;
                    if (rxPos >= rxLen) {
                        rxPos = 0;
                        rxLen = 0;
                    }
                    return n;
                }
                if (remoteClosed || closed) {
                    return -1;
                }
                Frame f;
                try {
                    f = readFrame(din);
                } catch (EOFException eof) {
                    remoteClosed = true;
                    return -1;
                }
                if (f == null) {
                    remoteClosed = true;
                    return -1;
                }
                if (f.cmd == A_WRTE && f.arg1 == localId) {
                    try {
                        sendFrame(dout, A_OKAY, localId, f.arg0, new byte[0]);
                    } catch (IOException ignore) {
                    }
                    if (f.payload.length > 0) {
                        appendRx(f.payload);
                    }
                } else if (f.cmd == A_CLSE && f.arg1 == localId) {
                    remoteClosed = true;
                    if (rxPos >= rxLen) {
                        return -1;
                    }
                }
            }
        }

        private void appendRx(byte[] data) {
            if (data == null || data.length == 0) {
                return;
            }
            int avail = rxLen - rxPos;
            /* beta39：先压缩到头部；空间仍不足时按需扩容，绝不丢弃收到的字节
             * （adbd 的 WRTE 单帧可达 256KB，旧固定 64KB 缓冲会在 FTP RETR 大文件时截断尾部）。 */
            if (avail + data.length > rx.length) {
                if (avail > 0 && rxPos > 0) {
                    System.arraycopy(rx, rxPos, rx, 0, avail);
                }
                rxPos = 0;
                rxLen = avail;
                int need = rxLen + data.length;
                if (need > rx.length) {
                    int newCap = Math.max(need, rx.length * 2);
                    byte[] nr = new byte[newCap];
                    if (rxLen > 0) {
                        System.arraycopy(rx, 0, nr, 0, rxLen);
                    }
                    rx = nr;
                }
            }
            System.arraycopy(data, 0, rx, rxLen, data.length);
            rxLen += data.length;
        }

        private synchronized void writeData(byte[] b, int off, int len) throws IOException {
            if (closed || remoteClosed) {
                throw new IOException("ADB 隧道已关闭");
            }
            int pos = off;
            int remain = len;
            while (remain > 0) {
                int chunk = Math.min(remain, writeChunk);
                byte[] payload = new byte[chunk];
                System.arraycopy(b, pos, payload, 0, chunk);
                sendFrame(dout, A_WRTE, localId, remoteId, payload);
                waitAck();
                pos += chunk;
                remain -= chunk;
            }
        }

        private void waitAck() throws IOException {
            while (true) {
                if (closed) {
                    throw new IOException("ADB 隧道已关闭");
                }
                if (remoteClosed) {
                    throw new IOException("ADB 隧道远端已关闭");
                }
                Frame f = readFrame(din);
                if (f == null) {
                    remoteClosed = true;
                    throw new IOException("ADB 隧道 EOF");
                }
                if (f.cmd == A_OKAY && f.arg1 == localId) {
                    return;
                } else if (f.cmd == A_WRTE && f.arg1 == localId) {
                    try {
                        sendFrame(dout, A_OKAY, localId, f.arg0, new byte[0]);
                    } catch (IOException ignore) {
                    }
                    if (f.payload.length > 0) {
                        appendRx(f.payload);
                    }
                } else if (f.cmd == A_CLSE && f.arg1 == localId) {
                    remoteClosed = true;
                    throw new IOException("ADB 隧道已被 shell 关闭");
                }
            }
        }

        public boolean isClosed() {
            return closed || remoteClosed;
        }

        /** 等待对端关闭（shell 自然退出）后再关闭，确保 FTP STOR 数据全部交给仪表后再结束。 */
        public synchronized void awaitRemoteClose(int timeoutMs) throws IOException {
            if (remoteClosed || closed) {
                return;
            }
            int oldTimeout = 0;
            try {
                oldTimeout = sock.getSoTimeout();
            } catch (Throwable ignore) {
            }
            try {
                sock.setSoTimeout(300);
            } catch (Throwable ignore) {
            }
            long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
            try {
                while (!remoteClosed && System.currentTimeMillis() < deadline) {
                    Frame f;
                    try {
                        f = readFrame(din);
                    } catch (SocketTimeoutException ste) {
                        continue;
                    }
                    if (f == null) {
                        remoteClosed = true;
                        break;
                    }
                    if (f.cmd == A_CLSE && f.arg1 == localId) {
                        remoteClosed = true;
                        break;
                    }
                    if (f.cmd == A_WRTE && f.arg1 == localId) {
                        try {
                            sendFrame(dout, A_OKAY, localId, f.arg0, new byte[0]);
                        } catch (Throwable ignore) {
                        }
                    }
                }
            } finally {
                try {
                    sock.setSoTimeout(oldTimeout > 0 ? oldTimeout : 15000);
                } catch (Throwable ignore) {
                }
            }
            if (!remoteClosed) {
                throw new IOException("等待 shell 上传结束超时");
            }
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                sendFrame(dout, A_CLSE, localId, remoteId, new byte[0]);
            } catch (Throwable ignore) {
            }
            /* beta39：对端（shell）尚未关闭时短暂等待 CLSE，避免刚发完请求就丢尾帧；
             * 已由 awaitRemoteClose/读到 CLSE 的自然关闭则无需等待。 */
            if (!remoteClosed) {
                try {
                    long deadline = System.currentTimeMillis() + 400L;
                    sock.setSoTimeout(150);
                    while (System.currentTimeMillis() < deadline) {
                        Frame f;
                        try {
                            f = readFrame(din);
                        } catch (SocketTimeoutException ste) {
                            continue;
                        }
                        if (f == null) {
                            break;
                        }
                        if (f.cmd == A_CLSE && f.arg1 == localId) {
                            break;
                        }
                        if (f.cmd == A_WRTE && f.arg1 == localId) {
                            try {
                                sendFrame(dout, A_OKAY, localId, f.arg0, new byte[0]);
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                } catch (Throwable ignore) {
                }
            }
            try {
                sock.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
