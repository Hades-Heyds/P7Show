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

    public static final String DEFAULT_HOST = "172.20.1.40";
    public static final int DEFAULT_PORT = 2221;

    /* 仪表 FTP 为匿名账号，凭据来自 p7assistctl / p7boot.sh 既有部署脚本 */
    private static final String USER = "p7assist@xpeng";
    private static final String PASS = "p7@local";

    private final String host;
    private final int port;

    private Socket ctl;
    private InputStream cin;
    private OutputStream cout;

    private String localIp;
    private int lastCode = -1;
    private String lastResp = "";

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

    /* ------------------------------------------------------------------ */
    /* 连接管理                                                            */
    /* ------------------------------------------------------------------ */

    public void open(int timeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            ctl = s;
            cin = new BufferedInputStream(ctl.getInputStream());
            cout = new BufferedOutputStream(ctl.getOutputStream());
            localIp = ctl.getLocalAddress().getHostAddress();

            reply();
            if (lastCode != 220) {
                throw new IOException("FTP 欢迎码异常: " + lastResp);
            }

            /* 实测该服务端对 USER 直接回 230，但仍按标准补发 PASS（回 230/202，无副作用） */
            cmd("USER " + USER);
            cmd("PASS " + PASS);
            if (lastCode != 230 && lastCode != 202) {
                throw new IOException("FTP 登录失败: " + lastResp);
            }

            cmd("TYPE I");
            if (lastCode != 200) {
                throw new IOException("FTP 切换二进制模式失败: " + lastResp);
            }
        } catch (IOException e) {
            closeQuietly(s);
            ctl = null;
            throw e;
        }
    }

    public boolean isOpen() {
        return ctl != null && ctl.isConnected() && !ctl.isClosed();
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
        cin = null;
        cout = null;
    }

    /* ------------------------------------------------------------------ */
    /* 文件操作                                                            */
    /* ------------------------------------------------------------------ */

    /** 建目录。已存在时返回 false（服务端对已存在目录回非 257 码），不算失败。 */
    public boolean mkd(String remoteDir) throws IOException {
        cmd("MKD " + remoteDir);
        return lastCode == 257;
    }

    /** 删除远端文件。服务端回 250/200 视为成功（文件本不存在时回 550，返回 false）。 */
    public boolean del(String remote) throws IOException {
        cmd("DELE " + remote);
        return lastCode == 250 || lastCode == 200;
    }

    /** 上传（覆盖写）。返回服务端 SIZE 回读的字节数；不支持 SIZE 时返回 -1。 */
    public long stor(String remote, byte[] data) throws IOException {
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

    private ServerSocket prepareData() throws IOException {
        ensureOpen();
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

    private Socket acceptData(ServerSocket ss) throws IOException {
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
        if (ctl == null || ctl.isClosed()) {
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
