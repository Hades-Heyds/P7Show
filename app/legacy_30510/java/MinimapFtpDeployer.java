package com.show.p7;

import com.xpeng.p7show.FtpChannel;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 仪表抓帧脚本的 FTP 投送通道（v2.2.8-beta6 起为部署首选，替代 30510 RPC 落盘）。
 *
 * <p>背景：30510 RPC 通道回包恒空（只连不发 / 精确 RPC 帧 / 纯文本 / HTTP/2 preface 四种输入
 * 均回 0 字节），SrRpcClient 把「回包长度 == 0」判为失败，导致「部署失败」且脚本从未真正落盘。
 * 仪表 vsftpd 2221 可读写（主动模式 PORT），故落盘改走 FTP。</p>
 *
 * <p>要点：</p>
 * <ul>
 *   <li>FTP 根被 chroot 到 {@code /data}，远端路径一律写 {@code p7assist/probe/...}；</li>
 *   <li>抓帧侧命令为 {@code sh /data/p7assist/probe/p7show_minimap_grab.sh}，显式 sh 调用，
 *       FTP 落盘 644 无需执行位；</li>
 *   <li>仪表 DELE 回 550 不可用，全程覆盖写，不做删除；</li>
 *   <li>校验用 SIZE + RETR 回读 + 本地 MD5（仪表无运行时命令通道，不能用远端 md5sum）。</li>
 * </ul>
 */
public final class MinimapFtpDeployer {

    public static final String HOST = "172.20.1.40";
    public static final int PORT = 2221;

    /** FTP 视角（chroot /data）下的目录与文件 */
    public static final String FTP_DIR = "p7assist/probe";
    public static final String FTP_FILE = FTP_DIR + "/p7show_minimap_grab.sh";
    /** 仪表绝对路径（与 MinimapRpcClient.SCRIPT_PATH 一致） */
    public static final String ABS_FILE = "/data/" + FTP_FILE;

    private static final int OPEN_TIMEOUT_MS = 8000;
    private static final int DATA_TIMEOUT_MS = 20000;

    /** 部署结果；stage 为失败阶段，detail 为可读原因，log 为逐条过程明细 */
    public static final class Result {
        public boolean ok;
        public String stage = "INIT";
        public String detail = "";
        public long size = -1;
        public String md5 = "";
        public final List<String> log = new ArrayList<>();

        public String summary() {
            return stage + "：" + detail;
        }
    }

    private MinimapFtpDeployer() {
    }

    /**
     * 经 FTP 把脚本投送到仪表并回读校验。
     *
     * @param script App assets 中的抓帧脚本原始字节
     * @return 结果对象，不抛异常
     */
    public static Result deploy(byte[] script) {
        Result r = new Result();
        if (script == null || script.length == 0) {
            r.stage = "LOCAL";
            r.detail = "脚本内容为空";
            return r;
        }
        final String localMd5 = md5Hex(script);
        FtpChannel ftp = null;
        try {
            r.stage = "CONNECT";
            ftp = new FtpChannel(HOST, PORT);
            ftp.setDataTimeout(DATA_TIMEOUT_MS);
            ftp.open(OPEN_TIMEOUT_MS);
            r.log.add("· FTP 已连接 " + HOST + ":" + PORT + "（" + ftp.lastCode() + "）");

            r.stage = "MKDIR";
            boolean made = ftp.mkd(FTP_DIR);
            r.log.add("· 目录 " + FTP_DIR + (made ? " 已创建" : " 已存在")
                    + "（绝对路径 /data/" + FTP_DIR + "）");

            r.stage = "PUT";
            long stor = ftp.stor(FTP_FILE, script);
            r.log.add("· STOR(TYPE I) " + FTP_FILE + " 回执 " + stor + "B（本地 "
                    + script.length + "B）");
            if (stor >= 0 && stor != script.length) {
                r.detail = "STOR 字节数 " + stor + "B ≠ 本地 " + script.length + "B";
                return r;
            }

            r.stage = "SIZE";
            long sz = ftp.size(FTP_FILE);
            if (sz >= 0 && sz != script.length) {
                r.detail = "SIZE 回读 " + sz + "B ≠ 本地 " + script.length + "B";
                return r;
            }
            r.log.add("· SIZE " + (sz >= 0 ? sz + "B" : "不支持（跳过，以 RETR 为准）"));

            r.stage = "VERIFY";
            byte[] back = ftp.retr(FTP_FILE);
            if (back == null) {
                r.detail = "RETR 回读无数据";
                return r;
            }
            String remoteMd5 = md5Hex(back);
            r.md5 = remoteMd5;
            r.size = back.length;
            if (back.length != script.length || !remoteMd5.equalsIgnoreCase(localMd5)) {
                r.detail = "RETR 回读不一致：size=" + back.length + "B md5=" + shortMd5(remoteMd5)
                        + "（本地 " + script.length + "B md5=" + shortMd5(localMd5) + "）";
                return r;
            }
            r.log.add("· RETR 回读校验通过：" + back.length + "B md5=" + remoteMd5);

            r.stage = "DONE";
            r.ok = true;
            r.detail = ABS_FILE + "（" + back.length + "B，md5 与本地一致；抓帧经 sh 调用，"
                    + "644 权限可直接执行）";
            return r;
        } catch (Throwable t) {
            r.detail = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            return r;
        } finally {
            if (ftp != null) {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                }
            }
            r.log.add("· FTP 连接已关闭");
        }
    }

    /** 字节数组 MD5（大写 32 位十六进制，与 md5sum 输出对齐） */
    public static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String shortMd5(String md5) {
        if (md5 == null || md5.isEmpty()) {
            return "-";
        }
        return md5.length() > 16 ? md5.substring(0, 16) + "…" : md5;
    }
}
