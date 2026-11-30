package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 仪表 srbridge 二进制一键投送器（v2.2.6-beta25，灰度）。
 *
 * <p>与 {@link com.xpeng.p7show.FtpSrDeployer}（文本脚本 FTP 通道）职责独立：本类只做二进制投送，
 * 不遍历 assets/sr_probe，也不对 assets 内容做任何换行符转换（srbridge 是 ELF，FR-1）。FTP 会话
 * 能力复用 {@link FtpChannel}，但目录、文件名与生命周期完全独立，互不干扰。</p>
 *
 * <p>通道（v2.2.6-beta25 起：FTP 主通道 + nc 兜底通道）：
 * <ol>
 *   <li><b>FTP 主通道</b>：仪表 vsftpd 2221（chroot 到 /data）——{@code TYPE I} 二进制模式 +
 *       {@code STOR} 直传 {@code p7assist/probe/srbridge.bin}，随后 {@code SIZE} 与 {@code RETR}
 *       回读，字节数 + 本地 SHA256 双重比对。控制连接由车机发起，数据连接沿用 {@link FtpChannel}
 *       的 PORT 主动模式（仪表回连车机数据端口，与既有一键部署脚本投送同一路径）；</li>
 *   <li><b>nc 兜底通道</b>（FTP 不可用时才走）：App 侧起临时 {@link ServerSocket}（7100 起，
 *       冲突则顺延），{@code nc -w 10 车机IP 端口 > srbridge.bin} 回连拉取 → {@code chmod 755}
 *       → {@code ls -l} 回读，<b>全程不停任何既有进程、不动正式文件</b>；</li>
 *   <li>中转文件落到 {@code /data/p7assist/probe/srbridge.bin} 且字节数校验通过后，RPC#2 才停旧进程
 *       （{@code pkill srbridge} / srwatch.sh / srstream.sh，<b>先停巡检再停推流</b>，避免 30s 巡检
 *       把 srstream 拉回抢占 7000 端口）→ {@code mv -f} 落位 → {@code chmod 755} → {@code ls -l} 回读；</li>
 *   <li>落位校验通过后 RPC#3 拉起进程并回读日志首行自检。</li>
 * </ol>
 *
 * <p>顺序纪律：投送或校验任一步失败都<b>不会</b>提前停旧进程，保证失败后仪表上现有 SR 显示仍然存活。</p>
 *
 * <p>纪律：默认关闭（{@link #gateOn} 为 false 时直接拒绝）；不改动现有 SR 渲染、接收服务与
 * FTP 脚本部署链路；所有下发命令压成单行且长度受 {@link #MAX_CMD_BYTES} 约束。</p>
 */
public final class SrBinDeployer {

    private static final String TAG = "SrBinDeployer";

    // ===================================================================================
    // 内置二进制（构建期原样打包，运行时按字节读取，绝不 toLf）
    // ===================================================================================

    /** assets 内路径 */
    public static final String ASSET_PATH = "sr_bin/srbridge";
    /** 期望字节数（sr_p2/dist/srbridge = 2097152） */
    public static final long EXPECT_SIZE = 2097152L;
    /** 期望 SHA256（sr_p2/dist/SHA256SUMS.txt） */
    public static final String EXPECT_SHA256 =
            "e20e7287f3491096d6bce9ac9073e409f07fbe2d258d3def3f5168c4cef8aa9b";

    // ===================================================================================
    // 仪表侧路径与端口
    // ===================================================================================

    public static final String REMOTE_DIR = "/data/p7assist/probe";
    public static final String REMOTE_BIN = REMOTE_DIR + "/srbridge";
    /** 中转名：严禁使用 *.new（FTP 部署器会把该后缀当临时文件清理） */
    public static final String REMOTE_TMP = REMOTE_DIR + "/srbridge.bin";
    public static final String REMOTE_LOG = REMOTE_DIR + "/srbridge.log";

    /** 临时 TCP 服务起始端口，占用则 +1 顺延 */
    public static final int PUSH_PORT_BASE = 7100;
    public static final int PUSH_PORT_TRIES = 10;
    /**
     * 等仪表 nc 回连的最长时间（v2.2.6-beta25：30000 → 20000ms）。
     *
     * <p>该值同时用于 {@code join(sender)} 等待；2MB 在 100M 网段约 0.2~2s 传完，20000ms 足够覆盖，
     * 又不至于让"nc 根本没连上来"的失败场景白等太久。</p>
     */
    public static final int ACCEPT_TIMEOUT_MS = 20000;
    /** 单条 30510 命令的字节上限（仪表 shell 行长度约束） */
    public static final int MAX_CMD_BYTES = 2400;

    // ---------------- FTP 主通道（v2.2.6-beta25 新增） ----------------

    /**
     * FTP 侧目录（相对路径）：仪表 vsftpd 以 /data 为 chroot 根，故 {@code p7assist/probe}
     * 对应绝对路径 {@link #REMOTE_DIR}。两者必须始终一致。
     */
    public static final String FTP_PROBE_DIR = "p7assist/probe";
    /** FTP 侧中转文件名（相对路径），对应绝对路径 {@link #REMOTE_TMP} */
    public static final String FTP_TMP_REMOTE = FTP_PROBE_DIR + "/srbridge.bin";
    /** FTP 控制连接超时（登录 + TYPE I） */
    public static final int FTP_OPEN_TIMEOUT_MS = 8000;
    /** FTP 数据连接超时（accept 等待 + 2MB 读写） */
    public static final int FTP_DATA_TIMEOUT_MS = 20000;
    /** 通道标识：FTP 主通道 / nc 兜底通道（进 UI 与日志） */
    public static final String CHANNEL_FTP = "FTP";
    public static final String CHANNEL_NC = "nc";
    /** 最近一次实际使用的通道（跨线程读，volatile） */
    private static volatile String lastChannel = "";

    /**
     * nc 兜底通道的连接超时（秒），以 {@code nc -w} 下发（v2.2.6-beta25 修正）。
     *
     * <p>无 {@code -w} 时，仪表 nc 在"车机端口不可达"场景会一直挂在 connect 上，直到 RPC 读超时才
     * 返回，表现为整个投送卡死 60s。</p>
     */
    public static final int NC_CONNECT_TIMEOUT_SEC = 10;
    /** nc 兜底拉取命令的读超时（nc -w 10 自身会快速失败，故 60000 → 30000ms 兜底） */
    public static final int PUSH_READ_TIMEOUT_MS = 30000;
    /** 换名落位命令的读超时（停旧进程 + sleep 1 + mv/chmod/ls，无大流量） */
    public static final int SWAP_READ_TIMEOUT_MS = 25000;
    /** 拉起与首行自检命令的读超时 */
    public static final int RUN_READ_TIMEOUT_MS = 25000;
    /** 写通道保持时长（30510 时序要求，过短回包为空） */
    public static final int WRITE_HOLD_MS = 3000;
    /** srbridge 推流目标端口 = App 内 SrReceiverService 监听端口 */
    public static final int TARGET_PORT = 7000;
    /** 仪表地址（常量，与 SrRpcClient.DEFAULT_HOST 一致） */
    public static final String PEER_HOST = SrRpcClient.DEFAULT_HOST;

    // ===================================================================================
    // 灰度开关
    // ===================================================================================

    private static final String PREF = "srbin_gray";
    private static final String KEY_GATE = "srbin_enable";

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private SrBinDeployer() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 灰度开关：默认 false，未开启时 {@link #deploy} 一律拒绝 */
    public static boolean gateOn(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_GATE, false);
        } catch (Throwable t) {
            Log.w(TAG, "gateOn failed: " + t);
            return false;
        }
    }

    public static void setGate(Context ctx, boolean on) {
        try {
            prefs(ctx).edit().putBoolean(KEY_GATE, on).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setGate failed: " + t);
        }
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    // ===================================================================================
    // 资源读取与校验
    // ===================================================================================

    /** 按原始字节读取 assets/sr_bin/srbridge（不做任何文本处理） */
    public static byte[] assetBytes(Context ctx) throws Exception {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_PATH);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) EXPECT_SIZE);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 包内二进制自检信息（供 status 展示，不触发部署） */
    public static String assetInfoJson(Context ctx) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":");
        try {
            byte[] b = assetBytes(ctx);
            String sha = SrRpcClient.sha256Hex(b);
            boolean sizeOk = b.length == EXPECT_SIZE;
            boolean shaOk = sha.equalsIgnoreCase(EXPECT_SHA256);
            sb.append(sizeOk && shaOk).append(",\"path\":\"").append(jsonEsc(ASSET_PATH)).append('"');
            sb.append(",\"size\":").append(b.length);
            sb.append(",\"expect_size\":").append(EXPECT_SIZE);
            sb.append(",\"sha256\":\"").append(jsonEsc(sha)).append('"');
            sb.append(",\"expect_sha256\":\"").append(jsonEsc(EXPECT_SHA256)).append('"');
            sb.append(",\"size_match\":").append(sizeOk).append(",\"sha256_match\":").append(shaOk);
            sb.append(",\"elf\":").append(isElfArm(b));
        } catch (Throwable t) {
            sb.append("false,\"error\":\"").append(jsonEsc(String.valueOf(t))).append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    /** 粗校验 ELF 头：0x7F 'E' 'L' 'F' + 32 位 + EM_ARM(40) */
    private static boolean isElfArm(byte[] b) {
        if (b == null || b.length < 20) return false;
        return (b[0] & 0xFF) == 0x7F && b[1] == 'E' && b[2] == 'L' && b[3] == 'F'
                && b[4] == 1 && b[18] == 40 && b[19] == 0;
    }

    // ===================================================================================
    // 本机地址 / 命令构造
    // ===================================================================================

    /** 取车机在仪表网段的 IPv4（优先 172.20.1.x），供仪表 nc 回连 */
    public static String localIp() {
        String siteLocal = null;
        String any = null;
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!(a instanceof Inet4Address)) continue;
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.isEmpty()) continue;
                    if (ip.startsWith("172.20.1.")) return ip;
                    if (siteLocal == null && a.isSiteLocalAddress()) siteLocal = ip;
                    if (any == null) any = ip;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "localIp failed: " + t);
        }
        return siteLocal != null ? siteLocal : any;
    }

    /**
     * 最近一次投送实际使用的通道（{@link #CHANNEL_FTP} / {@link #CHANNEL_NC}）。
     * 供 UI 与日志展示；未投送过时返回空串。
     */
    public static String currentChannel() {
        return lastChannel;
    }

    /**
     * 步骤一命令（单行，v2.2.6-beta24）：只回连拉取到中转文件 → chmod 755 → ls -l 回读。
     *
     * <p>纪律：本命令<b>不停止任何既有进程</b>（srbridge / srstream.sh / srwatch.sh 全部保留在跑），
     * 也<b>不触碰</b>正式文件 {@link #REMOTE_BIN}。因此拉取失败或校验失败时，仪表上现有 SR 显示链路
     * 仍完整存活，不会出现"旧进程被杀、新二进制又没到位"的空窗。</p>
     *
     * <p>开头 {@code rm -f} 清掉上次残留的中转文件，避免 nc 未接通时把旧文件的 ls 结果误当成本次成功。</p>
     */
    public static String buildPullCmd(String ip, int port) {
        return "P=" + REMOTE_DIR
                + "; mkdir -p $P"
                + "; rm -f $P/srbridge.bin"
                + "; nc -w " + NC_CONNECT_TIMEOUT_SEC + " " + ip + " " + port + " > $P/srbridge.bin"
                + "; chmod 755 $P/srbridge.bin"
                + "; ls -l $P/srbridge.bin";
    }

    /**
     * 步骤二命令（单行，v2.2.6-beta24）：中转文件校验通过后才停旧进程 → 改名落位 → 回读。
     *
     * <p>pkill 三件事：{@code pkill srbridge} 补上二进制本体（灰度期二次换版时，旧 srbridge 还在跑会让
     * {@code mv -f} 覆盖正在执行的文件，触发 Text file busy）；{@code [s]rwatch.sh / [s]rstream.sh}
     * 用字符类写法，避免 {@code pkill -f} 把承载本命令的 {@code sh -c} 自身匹配掉（其命令行里含同样脚本名）。</p>
     */
    public static String buildSwapCmd() {
        /* v2.2.6-beta25：停旧顺序固定为「先巡检 srwatch → 再推流 srstream → 最后 srbridge 二进制」。
         * srwatch.sh 每 30s 巡检一次，若只停 srstream 而不停 srwatch，巡检会把 srstream 拉回来
         * 抢 7000 端口，导致拉起的新 srbridge 推流被旧链路挤掉。 */
        return "P=" + REMOTE_DIR
                + "; (pkill -f \"[s]rwatch.sh\"; pkill -f \"[s]rstream.sh\"; pkill srbridge) >/dev/null 2>&1"
                + "; sleep 1"
                + "; mv -f $P/srbridge.bin $P/srbridge"
                + "; chmod 755 $P/srbridge"
                + "; ls -l $P/srbridge";
    }

    /**
     * 步骤二命令（单行）：setsid 拉起常驻推流，回读日志首行自检。
     * 推流目标固定为车机 IP + {@link #TARGET_PORT}（App 内接收服务）。
     */
    public static String buildRunCmd(String ip) {
        return "cd " + REMOTE_DIR
                + "; setsid ./srbridge -addr " + ip + ":" + TARGET_PORT
                + " -log " + REMOTE_LOG + " >/dev/null 2>&1 &"
                + " sleep 2"
                + "; head -n 3 " + REMOTE_LOG
                + "; ps | grep srbridge | grep -v grep | wc -l";
    }

    // ===================================================================================
    // 部署主流程
    // ===================================================================================

    /** 进度回调（在部署线程回调，调用方自行切主线程） */
    public interface Callback {
        void onStep(int stepNo, String name, String detail, boolean ok);
    }

    /** 部署结果 */
    public static final class Result {
        public boolean ok;
        public String stage = "";
        public String message = "";
        public long totalMs;
        public long assetSize;
        public String sha256Asset = "";
        public String localIp = "";
        /** 步骤一：回连拉取命令与回包 */
        public String pullCmd = "";
        public String pullOut = "";
        /** 步骤二：停旧进程 + 换名落位命令与回包 */
        public String swapCmd = "";
        public String swapOut = "";
        /** 步骤三：拉起命令 */
        public String runCmd = "";
        public String runOut = "";
        /** 中转文件 srbridge.bin 的 ls -l 行、字节数、可执行位（步骤一校验用） */
        public String binLsLine = "";
        public long binSize = -1L;
        public boolean binExecutable;
        /** 正式文件 srbridge 的 ls -l 行、字节数、可执行位（步骤二校验用） */
        public String lsLine = "";
        public long remoteSize = -1L;
        public boolean remoteExecutable;
        public String firstLogLine = "";
        /** 本次实际使用的投送通道：{@link #CHANNEL_FTP} 或 {@link #CHANNEL_NC} */
        public String channel = "";
        /** FTP 主通道明细（远程相对路径、STOR 回读、SIZE、RETR 回读字节数与 sha256） */
        public String ftpRemote = "";
        public long ftpStorSize = -1L;
        public long ftpSize = -1L;
        public long ftpBackSize = -1L;
        public String ftpBackSha256 = "";
        /** FTP 主通道失败原因（降级 nc 时一并展示） */
        public String ftpError = "";
        /** nc 兜底通道失败原因 */
        public String ncError = "";
        public final List<String> details = new ArrayList<>();

        public String toJson() {
            StringBuilder sb = new StringBuilder(1024);
            sb.append("{\"ok\":").append(ok);
            sb.append(",\"stage\":\"").append(jsonEsc(stage)).append('"');
            sb.append(",\"message\":\"").append(jsonEsc(message)).append('"');
            sb.append(",\"total_ms\":").append(totalMs);
            sb.append(",\"local_ip\":\"").append(jsonEsc(localIp)).append('"');
            sb.append(",\"asset_size\":").append(assetSize);
            sb.append(",\"asset_sha256\":\"").append(jsonEsc(sha256Asset)).append('"');
            sb.append(",\"expect_sha256\":\"").append(jsonEsc(EXPECT_SHA256)).append('"');
            sb.append(",\"remote_path\":\"").append(jsonEsc(REMOTE_BIN)).append('"');
            sb.append(",\"remote_size\":").append(remoteSize);
            sb.append(",\"remote_executable\":").append(remoteExecutable);
            sb.append(",\"bin_ls_line\":\"").append(jsonEsc(binLsLine)).append('"');
            sb.append(",\"bin_size\":").append(binSize);
            sb.append(",\"bin_executable\":").append(binExecutable);
            sb.append(",\"ls_line\":\"").append(jsonEsc(lsLine)).append('"');
            sb.append(",\"first_log_line\":\"").append(jsonEsc(firstLogLine)).append('"');
            sb.append(",\"channel\":\"").append(jsonEsc(channel)).append('"');
            sb.append(",\"ftp_remote\":\"").append(jsonEsc(ftpRemote)).append('"');
            sb.append(",\"ftp_stor_size\":").append(ftpStorSize);
            sb.append(",\"ftp_size\":").append(ftpSize);
            sb.append(",\"ftp_back_size\":").append(ftpBackSize);
            sb.append(",\"ftp_back_sha256\":\"").append(jsonEsc(ftpBackSha256)).append('"');
            sb.append(",\"ftp_error\":\"").append(jsonEsc(ftpError)).append('"');
            sb.append(",\"nc_error\":\"").append(jsonEsc(ncError)).append('"');
            sb.append(",\"pull_cmd\":\"").append(jsonEsc(pullCmd)).append('"');
            sb.append(",\"pull_out\":\"").append(jsonEsc(pullOut)).append('"');
            sb.append(",\"swap_cmd\":\"").append(jsonEsc(swapCmd)).append('"');
            sb.append(",\"swap_out\":\"").append(jsonEsc(swapOut)).append('"');
            sb.append(",\"run_cmd\":\"").append(jsonEsc(runCmd)).append('"');
            sb.append(",\"run_out\":\"").append(jsonEsc(runOut)).append('"');
            sb.append(",\"details\":[");
            for (int i = 0; i < details.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(jsonEsc(details.get(i))).append('"');
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /**
     * 执行一次完整部署（阻塞，需在后台线程调用）。
     *
     * <p>通道顺序（v2.2.6-beta25）：FTP 主通道 → 失败或不可达时降级 nc 兜底通道。
     * 两条通道都只写中转文件 {@link #REMOTE_TMP}，只有中转文件校验通过后才停旧进程落位，
     * 因此任一步失败都不会打断仪表上现有的 SR 显示。</p>
     *
     * @param cb 进度回调，可为 null
     */
    public static Result deploy(Context ctx, Callback cb) {
        final Result r = new Result();
        final long t0 = System.currentTimeMillis();
        if (!gateOn(ctx)) {
            return fail(r, cb, "GATE", "灰度开关未开启（" + PREF + "/" + KEY_GATE
                    + " = false），已拒绝部署；开启后再试");
        }
        if (!RUNNING.compareAndSet(false, true)) {
            return fail(r, cb, "BUSY", "已有一次 srbridge 部署在进行中");
        }

        final int[] seq = new int[]{0};
        try {
            // ---------- 1. 内置二进制 ----------
            byte[] data;
            try {
                data = assetBytes(ctx);
            } catch (Throwable t) {
                return fail(r, cb, "ASSET", "读取 assets/" + ASSET_PATH + " 失败：" + shortMsg(t));
            }
            r.assetSize = data.length;
            r.sha256Asset = SrRpcClient.sha256Hex(data);
            if (data.length != EXPECT_SIZE) {
                return fail(r, cb, "ASSET", "包内二进制大小异常：" + data.length + "B（期望 "
                        + EXPECT_SIZE + "B），疑似打包时被换行转换或截断");
            }
            if (!EXPECT_SHA256.equalsIgnoreCase(r.sha256Asset)) {
                return fail(r, cb, "ASSET", "包内二进制 SHA256 不匹配：" + r.sha256Asset
                        + "（期望 " + EXPECT_SHA256 + "）");
            }
            step(cb, r, ++seq[0], "读取内置二进制", "size=" + data.length + "B sha256="
                    + r.sha256Asset.substring(0, 16) + "… 校验通过", true);

            // ---------- 2. 本机地址与仪表可达性 ----------
            final String ip = localIp();
            r.localIp = ip == null ? "" : ip;
            if (ip == null) {
                return fail(r, cb, "LOCAL_IP", "未取到车机 IPv4 地址（仪表无法回连，推流目标也无法确定），"
                        + "请确认已连车载网络");
            }
            if (!SrRpcClient.probeTcp(PEER_HOST, SrRpcClient.RPC_PORT, 3000)) {
                return fail(r, cb, "PROBE", "仪表 " + PEER_HOST + ":" + SrRpcClient.RPC_PORT
                        + " 不可达（30510 RPC 未通，chmod 与拉起无法执行）");
            }
            step(cb, r, ++seq[0], "探测仪表 30510", "peer=" + PEER_HOST + ":" + SrRpcClient.RPC_PORT
                    + " local=" + ip, true);

            // ---------- 3. 投送：FTP 主通道优先，nc 兜底 ----------
            boolean transferred = false;
            if (SrRpcClient.probeTcp(PEER_HOST, SrRpcClient.FTP_PORT, 3000)) {
                transferred = uploadViaFtp(data, r, cb, seq);
                if (!transferred) {
                    r.details.add("· FTP 主通道未成功，降级 nc 兜底通道：" + r.ftpError);
                }
            } else {
                r.details.add("· FTP " + PEER_HOST + ":" + SrRpcClient.FTP_PORT
                        + " 不可达（FTP 控制连接未通），直接走 nc 兜底通道");
            }
            if (!transferred) {
                Result ncFail = uploadViaNc(data, ip, r, cb, seq);
                if (ncFail != null) {
                    return ncFail;
                }
            }

            // ---------- 4. 停旧进程 + 换名落位（此刻才触碰正式文件） ----------
            r.swapCmd = buildSwapCmd();
            int swapBytes = r.swapCmd.getBytes(StandardCharsets.UTF_8).length;
            if (swapBytes > MAX_CMD_BYTES) {
                return fail(r, cb, "CMD_LEN", "落位命令 " + swapBytes + "B 超过上限 " + MAX_CMD_BYTES + "B");
            }
            r.details.add("· 停旧进程（srwatch/srstream/srbridge）并落位：" + r.swapCmd
                    + "（" + swapBytes + "B）");
            SrRpcClient.RpcResult r2 = SrRpcClient.exec(PEER_HOST, r.swapCmd,
                    SWAP_READ_TIMEOUT_MS, WRITE_HOLD_MS);
            r.swapOut = r2.output;
            r.details.add("· RPC#2 落位 " + r2.brief());

            String ls = pickLsLineFor(r2.output, "srbridge");
            r.lsLine = ls == null ? "" : ls;
            r.remoteSize = parseLsSizeOf(ls);
            r.remoteExecutable = isExecutableOf(ls);
            if (ls == null) {
                r.details.add("✗ 未在回包中找到 " + REMOTE_BIN + " 的 ls -l 行");
                return fail(r, cb, "SWAP", "换名落位未回读到 " + REMOTE_BIN + " 的 ls -l（旧进程已停止，"
                        + "中转文件 " + REMOTE_TMP + " 仍在，可直接重试）：" + brief(r2.output));
            }
            if (r.remoteSize != EXPECT_SIZE) {
                return fail(r, cb, "VERIFY", "落位后字节数异常：" + r.remoteSize + "B（期望 "
                        + EXPECT_SIZE + "B）：" + ls);
            }
            if (!r.remoteExecutable) {
                return fail(r, cb, "VERIFY", "落位后权限位不含执行位（chmod 755 未生效）：" + ls);
            }
            step(cb, r, ++seq[0], "停旧进程并落位", ls, true);

            // ---------- 5. 拉起 + 首行自检 ----------
            r.runCmd = buildRunCmd(ip);
            int runBytes = r.runCmd.getBytes(StandardCharsets.UTF_8).length;
            if (runBytes > MAX_CMD_BYTES) {
                return fail(r, cb, "CMD_LEN", "拉起命令 " + runBytes + "B 超过上限 " + MAX_CMD_BYTES + "B");
            }
            r.details.add("· 拉起并自检：" + r.runCmd + "（" + runBytes + "B）");
            SrRpcClient.RpcResult r3 = SrRpcClient.exec(PEER_HOST, r.runCmd,
                    RUN_READ_TIMEOUT_MS, WRITE_HOLD_MS);
            r.runOut = r3.output;
            r.details.add("· RPC#3 拉起 " + r3.brief());
            r.firstLogLine = firstLine(r3.output);
            if (!selfTestOk(r3.output)) {
                return fail(r, cb, "SELFTEST", "已落位但首行自检未通过（日志首行="
                        + (r.firstLogLine.isEmpty() ? "空" : r.firstLogLine) + "，详见 run_out）");
            }
            step(cb, r, ++seq[0], "拉起与首行自检", r.firstLogLine, true);

            r.ok = true;
            r.stage = "DONE";
            r.message = "srbridge 已落位 " + REMOTE_BIN + "（" + EXPECT_SIZE
                    + "B，755）并拉起，首行自检通过（通道 " + r.channel + "）；停旧动作发生在中转校验通过之后；推流目标 "
                    + ip + ":" + TARGET_PORT;
            r.details.add("✓ " + r.message);
            return r;
        } catch (Throwable t) {
            return fail(r, cb, "EXCEPTION", "部署异常：" + shortMsg(t));
        } finally {
            r.totalMs = System.currentTimeMillis() - t0;
            RUNNING.set(false);
        }
    }

    /* =================================================================================== */
    /* 通道 A：FTP 主通道（TYPE I + STOR，SIZE/RETR 回读校验）                              */
    /* =================================================================================== */

    /**
     * FTP 主通道投送（v2.2.6-beta25 新增）。
     *
     * <p>流程：{@code TYPE I}（{@link FtpChannel#open} 内强制校验 200）→ {@code MKD p7assist/probe}
     * → {@code STOR} → {@code SIZE} 比对字节数 → {@code RETR} 回读比对 SHA256。</p>
     *
     * <p>只要任一步不成立就返回 false（原因写进 {@link Result#ftpError}），由调用方降级 nc 兜底；
     * 异常不外抛，保证降级路径能正常走完。</p>
     */
    private static boolean uploadViaFtp(byte[] data, Result r, Callback cb, int[] seq) {
        r.channel = CHANNEL_FTP;
        lastChannel = CHANNEL_FTP;
        FtpChannel ftp = new FtpChannel(PEER_HOST, SrRpcClient.FTP_PORT);
        try {
            ftp.setDataTimeout(FTP_DATA_TIMEOUT_MS);
            ftp.open(FTP_OPEN_TIMEOUT_MS);
            step(cb, r, ++seq[0], "FTP 主通道连接", PEER_HOST + ":" + SrRpcClient.FTP_PORT
                    + "（TYPE I 二进制模式已确认，数据超时 " + (FTP_DATA_TIMEOUT_MS / 1000) + "s）", true);

            boolean made = ftp.mkd(FTP_PROBE_DIR);
            r.details.add("· FTP 目录 " + FTP_PROBE_DIR + (made ? " 已创建" : " 已存在")
                    + "（绝对路径 " + REMOTE_DIR + "）");

            r.ftpRemote = FTP_TMP_REMOTE;
            long stor = ftp.stor(FTP_TMP_REMOTE, data);
            r.ftpStorSize = stor;
            r.details.add("· FTP STOR(TYPE I) → " + FTP_TMP_REMOTE + "：" + stor + "B"
                    + "（本地 " + data.length + "B）");
            // SIZE 是弱校验：仪表 vsftpd 不支持 SIZE 时返回 -1，此时以 RETR 回读 SHA256 为准
            if (stor >= 0 && stor != data.length) {
                r.ftpError = "STOR 回读 " + stor + "B ≠ 本地 " + data.length + "B";
                r.details.add("✗ " + r.ftpError);
                return false;
            }

            long sz = ftp.size(FTP_TMP_REMOTE);
            r.ftpSize = sz;
            if (sz >= 0 && sz != data.length) {
                r.ftpError = "SIZE 回读 " + sz + "B ≠ 本地 " + data.length + "B";
                r.details.add("✗ " + r.ftpError);
                return false;
            }

            byte[] back = ftp.retr(FTP_TMP_REMOTE);
            r.ftpBackSize = back == null ? -1L : back.length;
            String sha = back == null ? "" : SrRpcClient.sha256Hex(back);
            r.ftpBackSha256 = sha;
            if (back == null || back.length != data.length || !EXPECT_SHA256.equalsIgnoreCase(sha)) {
                r.ftpError = "RETR 回读校验失败：size=" + r.ftpBackSize + "B sha256="
                        + (sha.isEmpty() ? "-" : sha.substring(0, Math.min(16, sha.length())) + "…")
                        + "（期望 " + EXPECT_SHA256.substring(0, 16) + "…）";
                r.details.add("✗ " + r.ftpError);
                return false;
            }
            r.details.add("✓ FTP RETR 回读校验通过：" + back.length + "B sha256="
                    + sha.substring(0, 16) + "… 与包内一致（无需 ASCII 转换）");
            step(cb, r, ++seq[0], "FTP 上传并回读校验", FTP_TMP_REMOTE + "（" + back.length
                    + "B，SIZE + RETR SHA256 与本地一致）", true);
            return true;
        } catch (Throwable t) {
            r.ftpError = shortMsg(t);
            r.details.add("✗ FTP 主通道异常：" + r.ftpError);
            return false;
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /* =================================================================================== */
    /* 通道 B：nc 兜底（App 起临时 TCP 服务，仪表 nc -w 回连拉取）                          */
    /* =================================================================================== */

    /**
     * nc 兜底通道投送（v2.2.6-beta25 起仅在 FTP 不可用时使用）。
     *
     * <p>App 侧起临时 {@link ServerSocket}，下发 {@code nc -w 10 ... > srbridge.bin}；
     * {@code -w} 保证仪表侧连不上车机端口时<b>立即失败</b>而不是挂满整个 RPC 读超时。</p>
     *
     * @return 成功返回 null（中转文件已就位并通过字节数 + 执行位校验）；失败返回已填充的失败结果
     */
    private static Result uploadViaNc(byte[] data, String ip, Result r, Callback cb, int[] seq) {
        r.channel = CHANNEL_NC;
        lastChannel = CHANNEL_NC;
        ServerSocket ss = null;
        Thread sender = null;
        final int[] sent = new int[]{-1};
        final String[] sendErr = new String[]{null};
        try {
            // ---------- 临时 TCP 服务（供仪表 nc 回连） ----------
            int port = -1;
            for (int i = 0; i < PUSH_PORT_TRIES; i++) {
                int p = PUSH_PORT_BASE + i;
                try {
                    ServerSocket cand = new ServerSocket();
                    cand.setReuseAddress(true);
                    cand.bind(new InetSocketAddress(p));
                    cand.setSoTimeout(ACCEPT_TIMEOUT_MS);
                    ss = cand;
                    port = p;
                    break;
                } catch (Throwable te) {
                    Log.w(TAG, "bind " + p + " failed: " + te);
                }
            }
            if (ss == null) {
                return fail(r, cb, "PUSH_LISTEN", "临时端口 " + PUSH_PORT_BASE + "~"
                        + (PUSH_PORT_BASE + PUSH_PORT_TRIES - 1) + " 全部占用" + ftpTail(r));
            }

            final ServerSocket fss = ss;
            final byte[] payload = data;
            sender = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (Socket c = fss.accept()) {
                        c.setTcpNoDelay(true);
                        OutputStream o = c.getOutputStream();
                        o.write(payload);
                        o.flush();
                        // 此处 FIN 是单向推流的结束标记：本端是 ServerSocket，仪表用 nc 回连拉取，
                        // 必须发 EOF 让 nc 退出。它与 30510 RPC 请求-响应通道的契约无关，
                        // 不要参照 MeterRpc 的「禁止 shutdownOutput」一起改掉。
                        try {
                            c.shutdownOutput();
                        } catch (Throwable ignore) {
                        }
                        sent[0] = payload.length;
                    } catch (Throwable t) {
                        sendErr[0] = shortMsg(t);
                    }
                }
            }, "srbin-push");
            sender.setDaemon(true);
            sender.start();
            step(cb, r, ++seq[0], "nc 兜底临时 TCP 服务就绪", "listen 0.0.0.0:" + port
                    + "（等待仪表 nc -w " + NC_CONNECT_TIMEOUT_SEC + " 回连，等回连 "
                    + (ACCEPT_TIMEOUT_MS / 1000) + "s）", true);

            // ---------- 下发拉取命令 ----------
            r.pullCmd = buildPullCmd(ip, port);
            int pullBytes = r.pullCmd.getBytes(StandardCharsets.UTF_8).length;
            if (pullBytes > MAX_CMD_BYTES) {
                return fail(r, cb, "CMD_LEN", "拉取命令 " + pullBytes + "B 超过上限 "
                        + MAX_CMD_BYTES + "B" + ftpTail(r));
            }
            r.details.add("· nc 回连拉取（只写 " + REMOTE_TMP + "，旧进程继续跑）：" + r.pullCmd
                    + "（" + pullBytes + "B）");
            SrRpcClient.RpcResult r1 = SrRpcClient.exec(PEER_HOST, r.pullCmd,
                    PUSH_READ_TIMEOUT_MS, WRITE_HOLD_MS);
            r.pullOut = r1.output;
            r.details.add("· RPC#1 拉取 " + r1.brief());

            // ---------- 传输判定 ----------
            joinQuietly(sender, ACCEPT_TIMEOUT_MS + 8000L);
            if (sent[0] != data.length) {
                String why = sendErr[0] == null
                        ? "仪表未回连或传输中途断开（已发出 " + Math.max(sent[0], 0) + "B / "
                        + data.length + "B）"
                        : "传输失败：" + sendErr[0];
                r.ncError = why;
                r.details.add("✗ " + why);
                r.details.add("· 排查：车机 " + ip + " 与仪表是否同网段、车载网络是否禁止入向连接、"
                        + "仪表 nc 是否支持 -w");
                return fail(r, cb, "PULL", why + "；旧 srstream/srwatch 未被停止，现有 SR 显示不受影响"
                        + ftpTail(r));
            }
            step(cb, r, ++seq[0], "仪表回连并接收", "已投送 " + data.length + "B 至 " + REMOTE_TMP, true);

            // ---------- 中转文件校验（字节数 + 执行位，仍不碰正式文件） ----------
            String binLs = pickLsLineFor(r1.output, "srbridge.bin");
            r.binLsLine = binLs == null ? "" : binLs;
            r.binSize = parseLsSizeOf(binLs);
            r.binExecutable = isExecutableOf(binLs);
            if (binLs == null) {
                r.details.add("✗ 未在回包中找到 " + REMOTE_TMP + " 的 ls -l 行");
                return fail(r, cb, "PULL_VERIFY", "未回读到 " + REMOTE_TMP + " 的 ls -l；旧 srstream/srwatch "
                        + "未被停止，现有 SR 显示不受影响" + ftpTail(r));
            }
            if (r.binSize != EXPECT_SIZE) {
                return fail(r, cb, "PULL_VERIFY", "中转文件字节数异常：" + r.binSize + "B（期望 "
                        + EXPECT_SIZE + "B）；旧 srstream/srwatch 未被停止，现有 SR 显示不受影响"
                        + ftpTail(r));
            }
            if (!r.binExecutable) {
                return fail(r, cb, "PULL_VERIFY", "中转文件权限位不含执行位（chmod 755 未生效）："
                        + binLs + "；旧 srstream/srwatch 未被停止，现有 SR 显示不受影响" + ftpTail(r));
            }
            step(cb, r, ++seq[0], "中转文件校验", binLs, true);
            return null;
        } finally {
            if (ss != null) {
                try {
                    ss.close();
                } catch (Throwable ignore) {
                }
            }
            if (sender != null) {
                joinQuietly(sender, 2000L);
            }
        }
    }

    /** FTP 主通道失败原因尾注（用于 nc 兜底失败时合并展示） */
    private static String ftpTail(Result r) {
        return r.ftpError == null || r.ftpError.isEmpty()
                ? "" : "；FTP 主通道亦失败：" + r.ftpError;
    }

    // ===================================================================================
    // 解析与判定
    // ===================================================================================

    /**
     * 从回包里挑出指定文件名的 ls -l 行（取最后一条）。
     *
     * <p>v2.2.6-beta24：改为按 basename 精确比对，不再用 endsWith/contains 模糊判断——
     * 否则 {@code srbridge} 与 {@code srbridge.bin} 会互相误命中，导致步骤一/步骤二拿错回读行。</p>
     */
    static String pickLsLineFor(String stdout, String name) {
        if (stdout == null || stdout.isEmpty() || name == null || name.isEmpty()) return null;
        String hit = null;
        String[] lines = stdout.split("\n");
        for (String raw : lines) {
            String s = raw.trim();
            if (s.isEmpty() || !s.startsWith("-") || s.length() < 10) continue;
            String[] tok = s.split("\\s+");
            String nm = tok[tok.length - 1];
            int slash = nm.lastIndexOf('/');
            if (slash >= 0) nm = nm.substring(slash + 1);
            if (!nm.equals(name)) continue;
            hit = s;   // 取最后一条匹配
        }
        return hit;
    }

    /** 解析单条 ls -l 行中的字节数；解析不了返回 -1 */
    static long parseLsSizeOf(String lsLine) {
        if (lsLine == null || lsLine.isEmpty()) return -1L;
        String[] tok = lsLine.split("\\s+");
        for (String t : tok) {
            if (t.length() >= 4 && t.matches("\\d+")) {
                try {
                    return Long.parseLong(t);
                } catch (Throwable ignore) {
                    return -1L;
                }
            }
        }
        return -1L;
    }

    /** 单条 ls -l 行的权限位是否含执行位（755 → 3 个 x；兼容组可执行情况） */
    static boolean isExecutableOf(String lsLine) {
        if (lsLine == null || lsLine.length() < 10) return false;
        int x = 0;
        for (int i = 1; i <= 9; i++) {
            if (lsLine.charAt(i) == 'x') x++;
        }
        return x >= 2;
    }

    /** 自检：日志前 3 行中出现 srbridge start addr=（srbridge.go main 的首条日志） */
    static boolean selfTestOk(String runOut) {
        if (runOut == null) return false;
        String[] lines = runOut.split("\n");
        for (String s : lines) {
            if (s.contains("srbridge start addr=")) return true;
        }
        return false;
    }

    static String firstLine(String s) {
        if (s == null) return "";
        String[] lines = s.split("\n");
        for (String ln : lines) {
            String t = ln.trim();
            if (!t.isEmpty()) return t.length() > 200 ? t.substring(0, 200) : t;
        }
        return "";
    }

    private static void joinQuietly(Thread t, long ms) {
        if (t == null) return;
        try {
            t.join(ms);
        } catch (Throwable ignore) {
        }
    }

    private static Result fail(Result r, Callback cb, String stage, String msg) {
        r.ok = false;
        r.stage = stage;
        r.message = msg;
        r.details.add("✗ [" + stage + "] " + msg);
        Log.w(TAG, "[" + stage + "] " + msg);
        if (cb != null) {
            try {
                cb.onStep(0, "失败 · " + stage, msg, false);
            } catch (Throwable ignore) {
            }
        }
        return r;
    }

    private static void step(Callback cb, Result r, int no, String name, String detail, boolean ok) {
        r.details.add("✓ " + no + ". " + name + "：" + detail);
        Log.i(TAG, "step " + no + " " + name + " " + detail);
        if (cb != null) {
            try {
                cb.onStep(no, name, detail, ok);
            } catch (Throwable ignore) {
            }
        }
    }

    private static String brief(String s) {
        if (s == null) return "-";
        String t = s.replace("\r", " ").replace("\n", " | ");
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : (": " + m));
    }

    public static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\u2028':
                    sb.append("\\u2028");
                    break;
                case '\u2029':
                    sb.append("\\u2029");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
