package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.IOException;
import java.util.ArrayList;

/**
 * beta38：仪表 FTP 统一连接参数解析与回退。
 *
 * <p>所有需要 FTP 的链路（SR / 小地图 / 链路脚本 / 救援）都从 {@link SrChejiDeployer}
 * 的连接配置读取 host / port / user / pass / PASV，不再各自硬编码默认地址或默认账号。
 *
 * <p>凭据候选：配置账号+配置密码 → 内置默认账号 p7assist@xpeng + 默认密码 p7@local
 * → root/空密码（去重）；数据模式候选：PASV → PORT（pasv=false 时仅 PORT）。
 */
final class LinkFtp {

    private static final String TAG = "LinkFtp";

    static final int DEFAULT_PORT = 2221;
    static final int DEFAULT_DATA_TIMEOUT_MS = 15000;
    static final int DEFAULT_OPEN_TIMEOUT_MS = 6000;

    private LinkFtp() {
    }

    static String targetHost(Context ctx) {
        if (ctx != null) {
            try {
                return SrChejiDeployer.cfgHost(ctx);
            } catch (Throwable ignore) {
            }
        }
        return LinkCmd.host();
    }

    static int targetPort(Context ctx) {
        if (ctx != null) {
            try {
                return SrChejiDeployer.cfgFtpPort(ctx);
            } catch (Throwable ignore) {
            }
        }
        return DEFAULT_PORT;
    }

    /** 凭据候选矩阵（配置 → 内置默认 → root/空密码），按账号+密码去重。 */
    static String[][] creds(String user, String pass) {
        String u = (user == null || user.trim().isEmpty()) ? FtpChannel.DEFAULT_USER : user.trim();
        String p = pass == null ? "" : pass;
        ArrayList<String[]> out = new ArrayList<String[]>();
        addCred(out, u, p);
        addCred(out, FtpChannel.DEFAULT_USER, FtpChannel.DEFAULT_PASS);
        addCred(out, "root", "");
        return out.toArray(new String[out.size()][]);
    }

    static String[][] creds(Context ctx) {
        if (ctx != null) {
            try {
                return creds(SrChejiDeployer.cfgFtpUser(ctx), SrChejiDeployer.cfgFtpPass(ctx));
            } catch (Throwable ignore) {
            }
        }
        return creds(FtpChannel.DEFAULT_USER, FtpChannel.DEFAULT_PASS);
    }

    private static void addCred(ArrayList<String[]> out, String u, String p) {
        for (int i = 0; i < out.size(); i++) {
            String[] c = out.get(i);
            if (c[0].equals(u) && c[1].equals(p)) {
                return;
            }
        }
        out.add(new String[]{u, p});
    }

    static int[] modes(boolean pasv) {
        return pasv
                ? new int[]{FtpChannel.MODE_PASV, FtpChannel.MODE_PORT}
                : new int[]{FtpChannel.MODE_PORT};
    }

    static String modeName(int mode) {
        return mode == FtpChannel.MODE_PASV ? "PASV" : "PORT";
    }

    /**
     * 通用打开：按 mode×creds 逐个尝试，返回已完成登录与 TYPE I 的连接。
     * 全部失败时抛出最后一次异常（消息含目标 host:port 与失败原因）。
     */
    static FtpChannel openFirst(Context ctx, String host, int port, int dataTimeoutMs, int openTimeoutMs)
            throws IOException {
        String h = (host == null || host.trim().isEmpty()) ? targetHost(ctx) : host.trim();
        int pt = (port > 0 && port < 65536) ? port : targetPort(ctx);
        boolean pasv = true;
        if (ctx != null) {
            try {
                pasv = SrChejiDeployer.cfgPasv(ctx);
            } catch (Throwable ignore) {
            }
        }
        String u = null;
        String p = null;
        if (ctx != null) {
            try {
                u = SrChejiDeployer.cfgFtpUser(ctx);
                p = SrChejiDeployer.cfgFtpPass(ctx);
            } catch (Throwable ignore) {
            }
        }
        return openFirstCtx(ctx, h, pt, u, p, pasv, dataTimeoutMs, openTimeoutMs);
    }

    static FtpChannel openFirst(String host, int port, String user, String pass, boolean pasv,
                                int dataTimeoutMs, int openTimeoutMs) throws IOException {
        return openFirstCtx(null, host, port, user, pass, pasv, dataTimeoutMs, openTimeoutMs);
    }

    /** beta39：给 FTP 连接挂上 ADB shell 隧道回退（auto：直连失败才切；adb：强制走隧道）。 */
    static void attachTunnel(FtpChannel f) {
        attachTunnel(f, null);
    }

    static void attachTunnel(FtpChannel f, final Context ctx) {
        if (f == null) {
            return;
        }
        f.setTunnelOpener(new FtpChannel.TunnelOpener() {
            @Override
            public boolean enabled() {
                return ctx != null ? AdbTunnel.allowed(ctx) : AdbTunnel.allowed();
            }

            @Override
            public boolean prefer() {
                return AdbTunnel.preferAdb();
            }

            @Override
            public FtpChannel.Duplex open(String host, int port, int timeoutMs) throws IOException {
                return AdbTunnel.openTcp(ctx, host, port, timeoutMs);
            }

            @Override
            public FtpChannel.Duplex openUpload(String host, int port, int timeoutMs, long bytes)
                    throws IOException {
                return AdbTunnel.openTcpUpload(ctx, host, port, bytes, timeoutMs);
            }
        });
    }

    private static FtpChannel openFirstCtx(Context ctx, String host, int port, String user, String pass,
                                           boolean pasv, int dataTimeoutMs, int openTimeoutMs) throws IOException {
        String h = (host == null || host.trim().isEmpty()) ? FtpChannel.DEFAULT_HOST : host.trim();
        int pt = (port > 0 && port < 65536) ? port : DEFAULT_PORT;
        int dto = dataTimeoutMs > 0 ? dataTimeoutMs : DEFAULT_DATA_TIMEOUT_MS;
        int oto = openTimeoutMs > 0 ? openTimeoutMs : DEFAULT_OPEN_TIMEOUT_MS;
        IOException last = null;
        int[] modeList = modes(pasv);
        String[][] credList = creds(user, pass);
        for (int mi = 0; mi < modeList.length; mi++) {
            int mode = modeList[mi];
            for (int ci = 0; ci < credList.length; ci++) {
                String[] c = credList[ci];
                FtpChannel f = new FtpChannel(h, pt);
                attachTunnel(f, ctx);
                try {
                    f.setCredentials(c[0], c[1]);
                    f.setMode(mode);
                    f.setDataTimeout(dto);
                    f.open(oto);
                    return f;
                } catch (IOException e) {
                    last = e;
                    Log.w(TAG, "open fail host=" + h + ":" + pt + " mode=" + modeName(mode)
                            + " user=" + c[0] + " err=" + e);
                    closeQuietly(f);
                } catch (RuntimeException e) {
                    last = new IOException("运行时异常：" + e);
                    Log.w(TAG, "open runtime host=" + h + ":" + pt + " mode=" + modeName(mode)
                            + " user=" + c[0] + " err=" + e);
                    closeQuietly(f);
                }
            }
        }
        if (last == null) {
            last = new IOException("FTP 连接失败：无可用凭据模式");
        }
        throw new IOException("FTP " + h + ":" + pt + " 不可用（" + last.getMessage() + "）", last);
    }

    static void closeQuietly(FtpChannel f) {
        if (f == null) {
            return;
        }
        try {
            f.close();
        } catch (Throwable ignore) {
        }
    }
}
