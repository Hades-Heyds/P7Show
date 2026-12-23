package com.xpeng.p7show;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 仪表侧（i.MX6 / 172.20.1.40）匿名 FTP 客户端，主动模式（PORT）。
 *
 * 实测依据（2026-11-21，车机侧 nc 探测）：
 *   USER/PASS            -> 220 / 230
 *   TYPE I               -> 200
 *   MKD  <dir>           -> 257   （可建目录）
 *   SIZE <file>          -> 213 <n>（可查大小）
 *   MDTM <file>          -> 213 <yyyyMMddHHmmss>（可查 mtime）
 *   PORT a,b,c,d,p1,p2   -> 200
 *   STOR <file>          -> 150 ... 226（可覆盖写）
 *   RETR <file>          -> 150 ... 226（可回读，.sh/.txt 均放行）
 *   LIST <dir>           -> 150 ... 226
 *   DELE <file>          -> 550   （不支持删除，覆盖写即可）
 *
 * 设计约束：
 *   1) 服务端只支持主动模式，故由 App 侧开 ServerSocket 并把本地 IP/端口经 PORT 上报，
 *      由仪表反向连入取/送数据。
 *   2) 本地 IP 不允许硬编码 172.20.1.45，必须用已建立控制连接的 socket 的 LocalAddress，
 *      否则换车/换网段后 PORT 会指向错误地址导致数据连接超时。
 *   3) 每次数据操作独立开一个新的 ServerSocket，用完立即关闭，避免端口泄漏。
 */
public class FtpChannel implements Closeable {

    /** beta39：双向传输流（ADB shell 隧道 / 直连 Socket 均可适配）。 */
    public interface Duplex extends Closeable {
        InputStream getInputStream();

        OutputStream getOutputStream();

        void setReadTimeout(int ms) throws IOException;

        void awaitRemoteClose(int timeoutMs) throws IOException;
    }

    /** beta39：FTP 隧道打开器（由 show.p7 层注入，避免本类反向依赖 ADB 实现）。 */
    public interface TunnelOpener {
        boolean enabled();

        boolean prefer();

        Duplex open(String host, int port, int timeoutMs) throws IOException;

        /** 上传专用：提前告知总字节数，shell 侧按精确字节数读完自然退出（避免大文件尾部丢失）。 */
        Duplex openUpload(String host, int port, int timeoutMs, long bytes) throws IOException;
    }

    public static final String DEFAULT_HOST = "172.20.1.40";
    public static final int DEFAULT_PORT = 2221;

    /* 仪表 FTP 为匿名账号，凭据来自 p7assistctl / p7boot.sh 既有部署脚本 */
    public static final String DEFAULT_USER = "p7assist@xpeng";
    public static final String DEFAULT_PASS = "p7@local";
    private static final String USER = DEFAULT_USER;
    private static final String PASS = DEFAULT_PASS;

    private final String host;
    private final int port;
    /** 登录账号：默认取仪表内置账号，可由调用方按前端配置覆盖 */
    private String user = USER;
    private String pass = PASS;

    private Socket ctl;
    private InputStream cin;
    private OutputStream cout;

    private String localIp;
    private int lastCode = -1;
    private String lastResp = "";

    /**
     * 数据连接模式：AUTO = PASV 优先、失败回退 PORT（默认）；
     * PASV = 只走 PASV（失败即抛错，供部署器按 {PASV,PORT} 逐组合重试）；
     * PORT = 只走主动模式。
     */
    public static final int MODE_AUTO = 0;
    public static final int MODE_PASV = 1;
    public static final int MODE_PORT = 2;

    /**
     * v1.10.115（车友方案）：数据连接模式。
     *
     * <p>true = PASV 优先（默认），PASV 被拒（非 227 回包 / 解析失败 / 连不上被动端口）时
     * 自动回退主动模式 PORT；false = 只走主动模式（保持旧行为，供老调用方显式锁定）。
     * 车友实测：部分仪表 FTP 拒绝客户端回连高位端口，只接受 PASV，故此开关是部署成功率的
     * 前置条件。</p>
     */
    private boolean passive = true;
    /** 显式数据模式（与 passive 联动，见 setMode / setPassive） */
    private int dataMode = MODE_AUTO;

    /** PASV 模式下已建立的数据连接（由 prepareData 建立、acceptData 取走） */
    private Socket pasvData;

    /** beta39：ADB shell 隧道（控制连接 / 被动数据连接） */
    private TunnelOpener tunnelOpener;
    private Duplex ctlT;
    private Duplex pasvT;

    /**
     * 数据连接超时（ms）：既用于 accept 等待服务端回连，也用于 accept 后数据 socket 的读写。
     *
     * <p>v2.2.6-beta25：由固定 15000ms 改为可配置，默认值保持 15000ms 不变（{@link FtpSrDeployer}
     * 的文本脚本通道行为完全不受影响）；{@code SrBinDeployer} 投送 2MB 二进制时会显式放宽，
     * 避免大文件在慢链路上被 15s 超时截断。</p>
     */
    private int dataTimeoutMs = 15000;

    public FtpChannel() {
        this(DEFAULT_HOST, DEFAULT_PORT);
    }

    public FtpChannel(String host, int port) {
        this.host = host;
        this.port = port;
    }

    /** 覆盖登录账号（null / 空串表示沿用仪表内置账号） */
    public void setAuth(String user, String pass) {
        if (user != null && !user.trim().isEmpty()) {
            this.user = user.trim();
        }
        if (pass != null && !pass.trim().isEmpty()) {
            this.pass = pass.trim();
        }
    }

    /**
     * 精确设置登录账号与密码（空密码按空串发送，不沿用内置默认密码）。
     *
     * <p>v1.10.115 对齐：{@link SrDeployer115} 按 {配置账号, root/""} 组合重试，
     * root 的空密码必须真的发空串，不能落到 {@link #DEFAULT_PASS}。</p>
     */
    public void setCredentials(String user, String pass) {
        this.user = (user == null || user.trim().isEmpty()) ? USER : user.trim();
        this.pass = pass == null ? "" : pass;
    }

    /** beta39：注入 ADB 隧道打开器；直连失败（建连阶段）时自动回退，或按 prefer 强制走隧道。 */
    public void setTunnelOpener(TunnelOpener opener) {
        this.tunnelOpener = opener;
    }

    /* ------------------------------------------------------------------ */
    /* 连接管理                                                            */
    /* ------------------------------------------------------------------ */

    public void open(int timeoutMs) throws IOException {
        Socket s = null;
        Duplex t = null;
        try {
            boolean wantTunnel = tunnelOpener != null && tunnelOpener.enabled() && tunnelOpener.prefer();
            if (wantTunnel) {
                t = tunnelOpener.open(host, port, timeoutMs);
                ctlT = t;
                ctl = null;
                cin = new BufferedInputStream(t.getInputStream(), 8192);
                cout = new BufferedOutputStream(t.getOutputStream(), 8192);
                localIp = host;
                LogTunnel("open prefer tunnel " + host + ":" + port);
            } else {
                s = new Socket();
                boolean directOk = false;
                try {
                    s.connect(new InetSocketAddress(host, port), timeoutMs);
                    directOk = true;
                } catch (IOException ce) {
                    closeQuietly(s);
                    s = null;
                    if (tunnelOpener != null && tunnelOpener.enabled()) {
                        try {
                            t = tunnelOpener.open(host, port, timeoutMs);
                            ctlT = t;
                            ctl = null;
                            cin = new BufferedInputStream(t.getInputStream(), 8192);
                            cout = new BufferedOutputStream(t.getOutputStream(), 8192);
                            localIp = host;
                            LogTunnel("direct connect failed, fallback tunnel " + host + ":" + port);
                            directOk = true;
                        } catch (IOException te) {
                            ce.addSuppressed(te);
                            throw te;
                        }
                    } else {
                        throw ce;
                    }
                }
                if (directOk && s != null) {
                    s.setSoTimeout(timeoutMs);
                    s.setTcpNoDelay(true);
                    ctl = s;
                    cin = new BufferedInputStream(ctl.getInputStream());
                    cout = new BufferedOutputStream(ctl.getOutputStream());
                    localIp = ctl.getLocalAddress().getHostAddress();
                }
            }

            reply();
            if (lastCode != 220) {
                throw new IOException("FTP 欢迎码异常: " + lastResp);
            }

            /* v1.10.115 对齐：USER 接受 230/331，只有服务端回 331 时才需要发 PASS（期望 230）。
             * 实测该仪表多数账号 USER 直接 230，旧实现无条件补发 PASS 属多余交互。 */
            cmd("USER " + user);
            if (lastCode != 230 && lastCode != 331) {
                throw new IOException("FTP 登录失败(USER): " + lastResp);
            }
            if (lastCode == 331) {
                cmd("PASS " + pass);
                if (lastCode != 230) {
                    throw new IOException("FTP 登录失败(PASS): " + lastResp);
                }
            }

            cmd("TYPE I");
            if (lastCode != 200) {
                throw new IOException("FTP 切换二进制模式失败: " + lastResp);
            }
        } catch (IOException e) {
            closeQuietly(s);
            if (t != null) {
                try { t.close(); } catch (Throwable ignore) { }
            }
            ctl = null;
            ctlT = null;
            cin = null;
            cout = null;
            throw e;
        }
    }

    public boolean isOpen() {
        return ctlT != null || (ctl != null && ctl.isConnected() && !ctl.isClosed());
    }

    public String localIp() {
        return localIp;
    }

    /** 设置数据连接超时（ms），对 accept 等待与 accept 后的数据读写同时生效 */
    public void setDataTimeout(int ms) {
        this.dataTimeoutMs = ms > 0 ? ms : 15000;
    }

    @Override
    public void close() {
        closeQuietly(ctl);
        ctl = null;
        closeQuietly(pasvData);
        pasvData = null;
        if (ctlT != null) {
            try { ctlT.close(); } catch (Throwable ignore) { }
            ctlT = null;
        }
        if (pasvT != null) {
            try { pasvT.close(); } catch (Throwable ignore) { }
            pasvT = null;
        }
        cin = null;
        cout = null;
    }

    private static void LogTunnel(String msg) {
        try {
            android.util.Log.i("FtpChannel", msg);
        } catch (Throwable ignore) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* 文件操作                                                            */
    /* ------------------------------------------------------------------ */

    /** 建目录。已存在时返回 false（服务端对已存在目录回非 257 码），不算失败。 */
    public boolean mkd(String remoteDir) throws IOException {
        cmd("MKD " + remoteDir);
        return lastCode == 257;
    }

    /**
     * 删除远端文件。服务端回 250/200 视为成功；文件不存在/不可删（550/450）返回 false 不抛异常。
     * （v1.10.115 对齐：SRViewer FtpClient.delete 容忍 250/550/450。）
     */
    public boolean del(String remote) throws IOException {
        cmd("DELE " + remote);
        return lastCode == 250 || lastCode == 200;
    }

    /**
     * 原子改名（RNFR / RNTO）。
     *
     * <p>mmhttp10 部署链路的关键一步：先写 {@code mmhttp10.new}，再改名为 {@code mmhttp12.sh}，
     * 保证仪表侧永远看不到半写文件。服务端不支持 RNFR/RNTO（回 5xx）时返回 false，
     * 由调用方回退为直写目标名。
     */
    public boolean rename(String from, String to) throws IOException {
        cmd("RNFR " + from);
        if (lastCode != 350) {
            return false;
        }
        cmd("RNTO " + to);
        return lastCode == 250 || lastCode == 200;
    }

    /** 上传（覆盖写）。返回服务端 SIZE 回读的字节数；不支持 SIZE 时返回 -1。 */
    public long stor(String remote, byte[] data) throws IOException {
        if (ctlT != null) {
            Duplex d = openTunnelDataForUpload(data == null ? 0 : data.length);
            try {
                cmd("STOR " + remote);
                if (lastCode != 150 && lastCode != 125) {
                    throw new IOException("STOR " + remote + " 被拒: " + lastResp);
                }
                OutputStream o = new BufferedOutputStream(d.getOutputStream(), 16384);
                if (data != null) {
                    o.write(data);
                }
                o.flush();
                /* 等待 shell head|nc 读满 N 字节并自然退出（发 FIN），再进入 226 读取 */
                d.awaitRemoteClose(20000);
            } finally {
                try { d.close(); } catch (Throwable ignore) { }
            }
            reply();
            if (lastCode != 226 && lastCode != 250) {
                throw new IOException("STOR " + remote + " 未完成: " + lastResp);
            }
            return size(remote);
        }
        ServerSocket ss = prepareData();
        try {
            cmd("STOR " + remote);
            if (lastCode != 150 && lastCode != 125) {
                throw new IOException("STOR " + remote + " 被拒: " + lastResp);
            }
            Socket d = acceptData(ss);
            try {
                OutputStream o = new BufferedOutputStream(d.getOutputStream());
                o.write(data);
                o.flush();
            } finally {
                closeQuietly(d);
            }
            reply();
            if (lastCode != 226 && lastCode != 250) {
                throw new IOException("STOR " + remote + " 未完成: " + lastResp);
            }
        } finally {
            closeQuietly(ss);
        }
        return size(remote);
    }

    /** 下载。不支持 RETR 时服务端回 550，此处抛 IOException。 */
    public byte[] retr(String remote) throws IOException {
        if (ctlT != null) {
            Duplex d = openTunnelData();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                cmd("RETR " + remote);
                if (lastCode != 150 && lastCode != 125) {
                    throw new IOException("RETR " + remote + " 被拒: " + lastResp);
                }
                InputStream in = new BufferedInputStream(d.getInputStream(), 8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            } finally {
                try { d.close(); } catch (Throwable ignore) { }
            }
            reply();
            if (lastCode != 226 && lastCode != 250) {
                throw new IOException("RETR " + remote + " 未完成: " + lastResp);
            }
            return bos.toByteArray();
        }
        ServerSocket ss = prepareData();
        try {
            cmd("RETR " + remote);
            if (lastCode != 150 && lastCode != 125) {
                throw new IOException("RETR " + remote + " 被拒: " + lastResp);
            }
            Socket d = acceptData(ss);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                InputStream in = new BufferedInputStream(d.getInputStream());
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            } finally {
                closeQuietly(d);
            }
            reply();
            if (lastCode != 226 && lastCode != 250) {
                throw new IOException("RETR " + remote + " 未完成: " + lastResp);
            }
            return bos.toByteArray();
        } finally {
            closeQuietly(ss);
        }
    }

    /** 远端文件字节数；服务端不支持或文件不存在时返回 -1。 */
    public long size(String remote) throws IOException {
        cmd("SIZE " + remote);
        if (lastCode != 213) {
            return -1L;
        }
        try {
            return Long.parseLong(firstToken(lastResp));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** 远端文件 mtime（yyyyMMddHHmmss）；不可用返回 null。 */
    public String mdtm(String remote) throws IOException {
        cmd("MDTM " + remote);
        if (lastCode != 213) {
            return null;
        }
        String t = firstToken(lastResp);
        return t.length() == 14 ? t : null;
    }

    /**
     * 远端 chmod（SITE CHMOD &lt;octal&gt; &lt;path&gt;），对齐车友 FtpClient.chmod。
     * 返回 true 表示服务端回 200/250；不支持/失败返回 false（不抛异常）。
     */
    public boolean chmod(int mode, String remote) {
        try {
            cmd("SITE CHMOD " + Integer.toOctalString(mode) + " " + remote);
            return lastCode == 200 || lastCode == 250;
        } catch (IOException e) {
            return false;
        }
    }

    /** 列目录，返回 UNIX ls 风格原始行。 */
    public List<String> list(String remoteDir) throws IOException {
        byte[] raw = retrDir(remoteDir);
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        List<String> out = new ArrayList<>();
        for (String line : text.split("\r?\n")) {
            String t = line.trim();
            if (t.length() > 0) {
                out.add(t);
            }
        }
        return out;
    }

    private byte[] retrDir(String remoteDir) throws IOException {
        if (ctlT != null) {
            Duplex d = openTunnelData();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                cmd("LIST " + remoteDir);
                if (lastCode != 150 && lastCode != 125) {
                    throw new IOException("LIST " + remoteDir + " 被拒: " + lastResp);
                }
                InputStream in = new BufferedInputStream(d.getInputStream(), 8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            } finally {
                try { d.close(); } catch (Throwable ignore) { }
            }
            reply();
            return bos.toByteArray();
        }
        ServerSocket ss = prepareData();
        try {
            cmd("LIST " + remoteDir);
            if (lastCode != 150 && lastCode != 125) {
                throw new IOException("LIST " + remoteDir + " 被拒: " + lastResp);
            }
            Socket d = acceptData(ss);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                InputStream in = new BufferedInputStream(d.getInputStream());
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            } finally {
                closeQuietly(d);
            }
            reply();
            return bos.toByteArray();
        } finally {
            closeQuietly(ss);
        }
    }

    /* ------------------------------------------------------------------ */
    /* 主动模式数据连接                                                     */
    /* ------------------------------------------------------------------ */

    /**
     * 设置数据连接模式：true = PASV 优先并自动回退 PORT（默认），false = 只走 PORT。
     */
    public void setPassive(boolean on) {
        this.passive = on;
        this.dataMode = on ? MODE_AUTO : MODE_PORT;
    }

    /** 显式指定数据连接模式（MODE_AUTO / MODE_PASV / MODE_PORT）。 */
    public void setMode(int mode) {
        if (mode == MODE_PASV) {
            this.dataMode = MODE_PASV;
            this.passive = true;
        } else if (mode == MODE_PORT) {
            this.dataMode = MODE_PORT;
            this.passive = false;
        } else {
            this.dataMode = MODE_AUTO;
            this.passive = true;
        }
    }

    public int mode() {
        return dataMode;
    }

    public String activeModeName() {
        if (dataMode == MODE_PASV) return "PASV 被动";
        if (dataMode == MODE_PORT) return "PORT 主动";
        return "PASV 优先/自动回退";
    }

    /** beta39：隧道模式下的 PASV 数据连接（shell toybox nc → 仪表被动端口）。 */
    private Duplex openTunnelData() throws IOException {
        cmd("PASV");
        if (lastCode != 227) {
            throw new IOException("PASV 数据连接失败: " + lastResp);
        }
        int[] hp = parsePasv(lastResp);
        if (hp == null) {
            throw new IOException("PASV 地址解析失败: " + lastResp);
        }
        if (tunnelOpener == null) {
            throw new IOException("ADB 隧道未配置");
        }
        return tunnelOpener.open(host, hp[1], dataTimeoutMs > 0 ? dataTimeoutMs : 15000);
    }

    private Duplex openTunnelDataForUpload(long bytes) throws IOException {
        cmd("PASV");
        if (lastCode != 227) {
            throw new IOException("PASV 数据连接失败: " + lastResp);
        }
        int[] hp = parsePasv(lastResp);
        if (hp == null) {
            throw new IOException("PASV 地址解析失败: " + lastResp);
        }
        if (tunnelOpener == null) {
            throw new IOException("ADB 隧道未配置");
        }
        return tunnelOpener.openUpload(host, hp[1], dataTimeoutMs > 0 ? dataTimeoutMs : 15000, bytes);
    }

    /**
     * 准备数据连接。
     *
     * <p>v1.10.115：PASV 优先。返回 null 表示已建立被动连接（数据 socket 存在 {@link #pasvData}），
     * 调用方随后执行 STOR/RETR/LIST，再用 {@link #acceptData(ServerSocket)} 取走该 socket；
     * 返回 ServerSocket 表示走主动模式，等待服务端回连。</p>
     */
    private ServerSocket prepareData() throws IOException {
        ensureOpen();
        if (dataMode == MODE_PASV || (dataMode == MODE_AUTO && passive)) {
            if (preparePassive()) {
                return null;
            }
            if (dataMode == MODE_PASV) {
                /* 显式 PASV：失败不静默降级，交给外层把 PASV 组合判失败后改试 PORT */
                throw new IOException("PASV 数据连接失败: " + lastResp);
            }
        }
        ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName(localIp));
        ss.setSoTimeout(dataTimeoutMs > 0 ? dataTimeoutMs : 15000);
        int lp = ss.getLocalPort();
        String[] h = localIp.split("\\.");
        if (h.length != 4) {
            closeQuietly(ss);
            throw new IOException("本地 IP 非法: " + localIp);
        }
        String portArg = h[0] + "," + h[1] + "," + h[2] + "," + h[3]
                + "," + (lp / 256) + "," + (lp % 256);
        try {
            cmd("PORT " + portArg);
            if (lastCode != 200) {
                throw new IOException("PORT " + portArg + " 被拒: " + lastResp);
            }
        } catch (IOException e) {
            closeQuietly(ss);
            throw e;
        }
        return ss;
    }

    /**
     * 尝试建立 PASV 数据连接。成功返回 true 并把 socket 放进 {@link #pasvData}；
     * 任何失败（非 227 / 解析不出来 / 被动端口连不上）都返回 false，由调用方回退主动模式。
     */
    private boolean preparePassive() {
        try {
            /* 上一次数据操作中途失败可能遗留已连上的 pasvData，先释放避免 socket 泄漏 */
            closeQuietly(pasvData);
            pasvData = null;
            cmd("PASV");
            if (lastCode != 227) {
                return false;
            }
            int[] hp = parsePasv(lastResp);
            if (hp == null) {
                return false;
            }
            /*
             * 实测：仪表回包的 PASV 地址不一定是客户端可达地址（内部网卡 / 0.0.0.0），
             * 因此固定用控制连接的目的 host，只取回包里的端口号。
             */
            Socket d = new Socket();
            d.connect(new InetSocketAddress(host, hp[1]), dataTimeoutMs > 0 ? dataTimeoutMs : 15000);
            d.setSoTimeout(dataTimeoutMs > 0 ? dataTimeoutMs : 15000);
            d.setTcpNoDelay(true);
            pasvData = d;
            return true;
        } catch (Exception e) {
            closeQuietly(pasvData);
            pasvData = null;
            return false;
        }
    }

    /** 解析 227 回包 "(h1,h2,h3,h4,p1,p2)"，返回 {ip, port}；解析失败返回 null。 */
    private static int[] parsePasv(String resp) {
        if (resp == null) {
            return null;
        }
        int l = resp.indexOf('(');
        int r = resp.indexOf(')', l + 1);
        if (l < 0 || r < 0 || r <= l) {
            return null;
        }
        String[] p = resp.substring(l + 1, r).split(",");
        if (p.length < 6) {
            return null;
        }
        try {
            int port = Integer.parseInt(p[4].trim()) * 256 + Integer.parseInt(p[5].trim());
            if (port <= 0 || port > 65535) {
                return null;
            }
            return new int[]{0, port};
        } catch (NumberFormatException e) {
            return null;
        }
    }


    private Socket acceptData(ServerSocket ss) throws IOException {
        /* v1.10.115：PASV 模式下 prepareData 已连好被动端口，直接取走 */
        if (ss == null) {
            Socket d = pasvData;
            pasvData = null;
            if (d == null) {
                throw new IOException("PASV 数据连接未建立");
            }
            return d;
        }
        try {
            Socket d = ss.accept();
            /* v2.2.6-beta25：accept 后同样套用数据超时，避免 2MB 二进制在慢链路上读到一半被判超时 */
            d.setSoTimeout(dataTimeoutMs > 0 ? dataTimeoutMs : 15000);
            d.setTcpNoDelay(true);
            return d;
        } catch (IOException e) {
            throw new IOException("数据连接未被回连（PORT 地址不可达？）: " + e.getMessage(), e);
        }
    }

    /* ------------------------------------------------------------------ */
    /* 协议底层                                                            */
    /* ------------------------------------------------------------------ */

    private String cmd(String line) throws IOException {
        ensureOpen();
        byte[] b = (line + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
        cout.write(b);
        cout.flush();
        return reply();
    }

    private String reply() throws IOException {
        ensureOpen();
        StringBuilder sb = new StringBuilder();
        lastCode = -1;
        for (int guard = 0; guard < 64; guard++) {
            String line = readLine();
            if (line == null) {
                break;
            }
            sb.append(line).append('\n');
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                lastCode = parseIntSafe(line.substring(0, 3));
                break;
            }
            if (line.length() == 3) {
                lastCode = parseIntSafe(line);
                break;
            }
        }
        lastResp = sb.toString().trim();
        return lastResp;
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = cin.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                bos.write(c);
            }
            if (bos.size() > 4096) {
                break;
            }
        }
        if (c == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private void ensureOpen() throws IOException {
        if (ctlT == null && (ctl == null || ctl.isClosed())) {
            throw new IOException("FTP 控制连接未建立");
        }
    }

    /* ------------------------------------------------------------------ */
    /* 工具                                                                */
    /* ------------------------------------------------------------------ */

    public String lastResponse() {
        return lastResp;
    }

    public int lastCode() {
        return lastCode;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String firstToken(String resp) {
        String[] parts = resp.trim().split("\\s+");
        return parts.length > 1 ? parts[1] : "";
    }

    public static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) {
                sb.append(String.format(Locale.US, "%02x", x & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                /* 主动关闭链路上的异常无处理价值 */
            }
        }
    }
}
