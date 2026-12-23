package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;

/**
 * mgrab 取帧链路（v2.2.25-beta58）唯一实现入口。
 *
 * <p>链路分工与现场既有用法完全一致：
 * <ol>
 *   <li><b>部署通道</b>：点「地图部署」→ FTP 2221 上传 APK 内置的 {@code mm/mgrab.sh}
 *       → 仪表 {@code /data/local/tmp/mgrab.sh}。先写 {@code .new} 再做 RNTO 原子改名，
 *       配合远端 SIZE 与 RETR 回读 MD5 双重校验，绝不执行半写文件。</li>
 *   <li><b>控制通道</b>：设置页「仪表地图运行」按钮 → 30510 MeterRpc 下发短命令拉起与停止，
 *       单连接单命令、写完 sleep ≥300ms。拉起后 30510 不回包属预期，不作判据。</li>
 *   <li><b>取帧通道</b>：HTTP {@code GET http://<仪表IP>:18080/frame.jpg}，
 *       判据为 200 + 长度 &gt;MIN_JPEG + 首字节 FFD8。</li>
 * </ol>
 *
 * <p>仪表侧落盘位：脚本 {@code /data/local/tmp/mgrab.sh}，工作目录 / pid / 日志统一在
 * {@code /data/local/tmp/mgrab}（脚本自身 MGRAB_DIR 默认值）。路径刻意选短：
 * 30510 单条命令建议 ≤40 字节，{@code sh /data/local/tmp/mgrab.sh serve &} 正好 40 字节。
 */
public final class Mm7 {

    private static final String TAG = "Mm7";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 仪表 IP（FTP 与控制通道共用）。 */
    public static final String HOST = MeterRpc.DEFAULT_HOST;
    /** FTP 控制端口。 */
    public static final int FTP_PORT = FtpChannel.DEFAULT_PORT;
    /** 取帧 HTTP 端口（mgrab.sh 默认 PORT=18080，App 不下发任何参数）。 */
    public static final int HTTP_PORT = MiniMapRxService.PORT;

    /** APK 内的脚本资产（mgrab.sh v1.1，10857B / LF，首行带 {@code # VER=} 版本标记）。 */
    public static final String ASSET = "mm/mgrab.sh";
    /** 地图链路唯一控制脚本（仪表侧）：承载全部检测/清理/拉起逻辑，30510 只发单字符子命令。 */
    public static final String ASSET_LINK = "mm/mmlink.sh";
    /** FTP 视角的相对路径（相对登录根 /data）。 */
    public static final String FTP_DIR = "local/tmp";
    public static final String FTP_REMOTE = FTP_DIR + "/mgrab.sh";
    public static final String FTP_TMP = FTP_DIR + "/mgrab.new";
    public static final String FTP_LINK = FTP_DIR + "/mmlink.sh";
    public static final String FTP_LINK_TMP = FTP_DIR + "/mmlink.new";
    public static final String FTP_PID = "local/tmp/mgrab/mgrab.pid";
    public static final String FTP_LOG = "local/tmp/mgrab/mgrab.log";
    /**
     * v2.3.0beta41：FTP 拒绝写 /data/local/tmp（车友车 STOR 回 553）时的暂存目录。
     *
     * <p>仪表简化 FTP 服务只放行 /data/sr（SR 部署已证明可写）；地图运行期文件仍落在
     * /data/local/tmp，FTP 先把脚本暂存到 {FTP_STAGE_DIR}/，再由 30510 短命令 mv 搬过去：
     * 搬移成功即离开 sr/，不在 SR 目录长期留地图文件；mv 失败/删除时由 remove 兜底清暂存件。
     */
    public static final String FTP_STAGE_DIR = "sr";
    public static final String FTP_STAGE_LINK = FTP_STAGE_DIR + "/mmlink.sh";
    public static final String FTP_STAGE_GRAB = FTP_STAGE_DIR + "/mgrab.sh";
    /** 30510 短命令：把暂存脚本搬入 /data/local/tmp（38B / 37B，均 ≤40B；mv 同时清掉 sr/ 暂存）。 */
    public static final String CMD_STAGE_MOVE_LINK = "mv /data/sr/mmlink.sh /data/local/tmp/";
    public static final String CMD_STAGE_MOVE_GRAB = "mv /data/sr/mgrab.sh /data/local/tmp/";
    /** 运行期目录 / 暂存目录（30510 视角）。 */
    public static final String DIR_TMP = "/data/local/tmp";
    public static final String DIR_SR = "/data/sr";
    /** beta41 r2：部署前目录探测（ls -d）与缺失补建（mkdir -p）短命令，均 ≤40B、单条不串联。 */
    public static final String CMD_LS_TMP = "ls -d " + DIR_TMP;        // 21B
    public static final String CMD_MKDIR_TMP = "mkdir -p " + DIR_TMP;  // 24B
    public static final String CMD_LS_SR = "ls -d " + DIR_SR;          // 14B
    public static final String CMD_MKDIR_SR = "mkdir -p " + DIR_SR;    // 17B
    /** 30510 视角的绝对路径。 */
    public static final String SH = "/data/local/tmp/mgrab.sh";
    /** 控制脚本在仪表的落点。 */
    public static final String LINK = "/data/local/tmp/mmlink.sh";
    public static final String PID = "/data/local/tmp/mgrab/mgrab.pid";
    public static final String LOG = "/data/local/tmp/mgrab/mgrab.log";
    /** 30510 短命令：FTP 拒绝写 local/tmp 时也能删除脚本本体（27B / 28B）。 */
    public static final String CMD_RM_GRAB = "rm " + SH;
    public static final String CMD_RM_LINK = "rm " + LINK;

    /**
     * 脚本位置参数（mgrab.sh）：<b>必须带子命令 {@code serve}</b>。
     *
     * <p>mgrab.sh 的入口是 {@code case "$1" in serve|lo|once|status|stop)}，不带参数只打印 usage
     * 后退出。拉起用 {@code serve}（采集循环 + HTTP 服务常驻），故此处固定为 " serve"。
     * 30510 只发 40 字节的 {@code sh /data/local/tmp/mgrab.sh serve &}，仍在建议阈值内，
     * 切忌再往命令行追加其它参数。
     */
    public static final String ARGS = " serve";

    /**
     * 控制面命令（beta59 重写）。
     *
     * <p>30510 是单次短命令通道：一条命令一次 RPC，长度上限 40 字节，禁止串联
     * （{@code ; & && || $() for while sleep} 均被 {@link LinkCmd#ensureShort} 拒收）。
     * 历史上把「扫 /proc、逐个 kill、删文件、等端口」拼成一条长命令下发，占满通道，
     * 表现为点「检测/清理进程」后按钮长期卡死、后续动作全部超时。
     *
     * <p>因此全部逻辑下沉到仪表侧 {@code /data/local/tmp/mmlink.sh}，App 只发单字符子命令：
     * <ul>
     *   <li>{@code c} 只读自检：脚本在位/语法/mgrab 进程/18080 监听/历史残留；</li>
     *   <li>{@code k} 只停进程：mgrab + 全部历史 mmhttp 系列；</li>
     *   <li>{@code w} 清场：停旧进程 → 删旧地图文件与日志（部署前置）；</li>
     *   <li>{@code u} 拉起：已在跑则回 {@code state=already}，绝不重复下发；</li>
     *   <li>{@code d} 停止。</li>
     * </ul>
     */
    public static final String CMD_CHK = "sh " + LINK + " c";
    public static final String CMD_KILL = "sh " + LINK + " k";
    public static final String CMD_WIPE = "sh " + LINK + " w";
    public static final String CMD_UP = "sh " + LINK + " u";
    public static final String CMD_DOWN = "sh " + LINK + " d";
    /** 只读取证（t）：cur.jpg 年龄 / state / win.bin / mgrab.log 末行。 */
    public static final String CMD_TAIL = "sh " + LINK + " t";
    /** 部署对账（i）：脚本字节数/md5/缺省参数/是否被环境变量覆盖。 */
    public static final String CMD_INFO = "sh " + LINK + " i";
    /** 兼容旧调用点：语义全部指向 mmlink.sh，不再存在任何长命令。 */
    public static final String CMD_START = CMD_UP;
    public static final String CMD_STOP = CMD_DOWN;
    public static final String CMD_PID = CMD_CHK;
    public static final String CMD_KILL_OLD = CMD_KILL;

    public static final String ERR_NO_ASSET = "ERR_MM7_ASSET";
    public static final String ERR_FTP = "ERR_MM7_FTP";
    public static final String ERR_SIZE = "ERR_MM7_SIZE";
    public static final String ERR_HTTP = "ERR_MM7_HTTP";

    /** 拉起后允许的首帧等待期，期间取不到帧报 pending 而不是故障。 */
    private static final long WARMUP_MS = 20000L;

    private static final Object SAMPLE = new Object();
    private static int sSampleFrames;
    private static long sSampleAt;

    private static volatile String sHost = HOST;
    private static volatile long sStartedAt;
    // v2.3.0beta36 r18：地图部署 FTP 配置（与 SR 部署共用设置页 host/port/账号/密码/PASV，并支持 root/空密码回退）
    private static volatile int sFtpPort = FTP_PORT;
    private static volatile String sFtpUser = FtpChannel.DEFAULT_USER;
    private static volatile String sFtpPass = FtpChannel.DEFAULT_PASS;
    private static volatile boolean sFtpPasv = true;
    /** beta38：最近一次 FTP 连接失败原因（供部署结果与日志显示实际 host:port / 失败类型，不再只写「FTP 2221 不可用」）。 */
    private static volatile String sLastFtpError = "";
    /** beta41：本 FTP 配置下直写 local/tmp 已被拒（如 553），后续投送直接走 sr/ 暂存 + 30510 mv。 */
    private static volatile boolean sFtpStageSr = false;
    private static volatile String sFtpStageKey = "";
    /** beta41：最近一次 mmlink.sh 投送实际路径：direct（直写 local/tmp）/ stage（sr/ 暂存 + mv）。 */
    private static volatile String sLastPushMode = "";
    /** beta41 r2：最近一次 /data/sr 探测/补建结果（部署日志展示；/data/local/tmp 结果由 ensureTmpDir 直接返回）。 */
    private static volatile String sLastStageDirNote = "";

    private Mm7() {
    }

    /** 从设置（SrChejiDeployer prefs）刷新地图部署的目标地址与 FTP 连接参数。 */
    public static void configureFtp(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            sHost = SrChejiDeployer.cfgHost(ctx);
            sFtpPort = SrChejiDeployer.cfgFtpPort(ctx);
            sFtpUser = SrChejiDeployer.cfgFtpUser(ctx);
            sFtpPass = SrChejiDeployer.cfgFtpPass(ctx);
            sFtpPasv = SrChejiDeployer.cfgPasv(ctx);
            /* beta41：连接参数变化时重置暂存回退记忆（同一台车一次部署内 pushLink→deploy 共享） */
            String key = sHost + ":" + sFtpPort + ":" + sFtpUser + ":" + sFtpPass + ":" + sFtpPasv;
            if (!key.equals(sFtpStageKey)) {
                sFtpStageKey = key;
                sFtpStageSr = false;
            }
        } catch (Throwable ignore) {
            // 保持默认值
        }
    }

    /** beta41：最近一次 mmlink.sh 投送路径（direct / stage），供部署日志与现场排查。 */
    public static String lastPushMode() {
        String m = sLastPushMode;
        return m == null ? "" : m;
    }

    /** beta41 r2：最近一次 /data/sr 探测/补建结果（仅 stage 路径会写）。 */
    public static String lastStageDirNote() {
        String m = sLastStageDirNote;
        return m == null ? "" : m;
    }

    /** beta41 r2：部署前探测 /data/local/tmp，缺失则由 30510 短命令 mkdir -p 补建（返回部署日志说明）。 */
    public static String ensureTmpDir() {
        return ensureDir(DIR_TMP, CMD_LS_TMP, CMD_MKDIR_TMP);
    }

    // ------------------------------------------------------------------ 基础工具

    /** 帧探测结果。 */
    private static final class Probe {
        boolean ok;
        int len;
        long ms;
        String err = "";
        boolean notFound;
    }

    public static String md5Hex(byte[] data) {
        if (data == null) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString().toUpperCase();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 读取 APK 内的 mgrab.sh（统一 LF，bash 不能吃 CRLF）。 */
    public static byte[] assetBytes(Context ctx) {
        return assetBytes(ctx, ASSET);
    }

    /** 读取 APK 内指定资产（统一 LF）。 */
    public static byte[] assetBytes(Context ctx, String name) {
        if (ctx == null || name == null) {
            return null;
        }
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            byte[] raw = bos.toByteArray();
            String s = new String(raw, UTF8).replace("\r\n", "\n").replace("\r", "\n");
            return s.getBytes(UTF8);
        } catch (Throwable t) {
            Log.w(TAG, "asset read failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Throwable ignore) {
            // ignore
        }
    }

    // ------------------------------------------------------------------ 通道 2：30510

    /** 当前生效的仪表地址（beta37：清理脚本投送需与 mmhttp10 用同一台主机）。 */
    public static String host() {
        return sHost;
    }

    /** beta38：当前生效的 FTP 端口 / 最近一次 FTP 连接错误（诊断与结果文案用）。 */
    public static int ftpPortNow() {
        return sFtpPort;
    }

    public static String lastFtpError() {
        String e = sLastFtpError;
        return e == null ? "" : e;
    }

    /**
     * 拉起取帧进程（beta59）。
     *
     * <p>只发一条 30 字节的 {@code sh /data/local/tmp/mmlink.sh u}：仪表侧脚本先自检 mgrab
     * 是否已在跑，已在跑直接回 {@code state=already} 且<b>不重复拉起</b>；未在跑才清掉占端口的
     * 历史进程再 setsid 拉起，最多等 3 秒。
     */
    /** v2.3.0beta34：记录拉起时刻（供 statusText 计算 WARMUP_MS 窗口；部署/开关直接 exec(CMD_UP) 后补记）。 */
    public static void markStarted() {
        sStartedAt = System.currentTimeMillis();
    }

    /** 是否处于「刚拉起」预热窗口（避免把热路径拿旧状态误判 grab_dead 再行 stop/start）。 */
    public static boolean inWarmup() {
        long t = sStartedAt;
        return t > 0L && System.currentTimeMillis() - t < WARMUP_MS;
    }

    public static boolean start() {
        sStartedAt = System.currentTimeMillis();
        String out = exec(CMD_UP);
        boolean ok = out.contains("ok=1");
        if (!ok) {
            Log.w(TAG, "up failed: " + out);
        } else {
            Log.i(TAG, "up -> " + out);
        }
        return ok;
    }

    /** 停止取帧进程（单条短命令 d）。 */
    public static boolean stop() {
        String out = exec(CMD_DOWN);
        return out.contains("ok=1");
    }

    /** 只读自检（单条短命令 c），返回单行 KV：ok/mg/mgpid/port/sh/syn/old/files/logs/oldlist/filelist。 */
    public static String status() {
        return exec(CMD_CHK);
    }

    /**
     * 仪表侧 mgrab 内部取证（单条短命令 t），返回单行 KV：ok/cur/age/st/win/wb/lg。
     *
     * <p>{@code check} 只能回答「进程在不在、端口听没听」，而这三样都正常、帧却出不来时，
     * 真正的原因只写在 mgrab.log 里，且五种卡点对应五种完全不同的修法：
     * <ul>
     *   <li>{@code pid not found}：PROC 进程名与仪表实际进程不符</li>
     *   <li>{@code locate failed}：堆里扫不到 SOI，JPEG 不在可读匿名段</li>
     *   <li>{@code locate exhausted / budget hit}：v1.1 多段扫描（[heap] → anon/ashmem → 其余 rw）
     *       扫完仍无可用帧头；日志另带 {@code segs=} 扫了几段、{@code scanned=} 扫了多少字节</li>
     *   <li>{@code locate ok addr=}：v1.1 定位成功，下次按该地址直取，不再全堆扫描</li>
     *   <li>{@code eoi not found}：找到了头但窗口内找不到 EOI，窗口偏小</li>
     *   <li>{@code frame too short/long}：帧长校验没过</li>
     * </ul>
     * 此前链路不回传这行，只能靠推断归因，才出现把锅扣给「httpd 没刷新 cur.jpg」的误判。
     */
    public static String tail() {
        return exec(CMD_TAIL);
    }

    /**
     * 部署对账（单条短命令 t 的姊妹命令 i），返回单行 KV：ok/vb/vm/vp/vc/ov/mp/ver/rver。
     *
     * <p>{@code ver} 是磁盘上脚本的版本标记，{@code rver} 是当前运行进程启动时写下的版本；
     * 两者不一致＝脚本已换版、进程还是旧的，需重启进程（{@code mmlink.sh u} 已自动处理）。
     *
     * <p>回答一个不能靠推理消除的问题：「仪表上正在跑的这份 mgrab.sh，是不是测试端跑通的那一份？
     * 参数是不是同一套？」——脚本里 PROC/PORT/INTERVAL 全写成 ${X:-缺省}，实际生效值由启动
     * 那一刻的环境变量决定；测试端 export 过而我没带，跑的就是另一套参数，症状却和「抓不到帧」
     * 完全一样。{@code ov=1} 表示进程环境里有自定义覆盖，参数不是缺省那套。
     */
    public static String info() {
        return exec(CMD_INFO);
    }

    /** 清场：停旧进程 → 删旧地图文件（部署前置，单条短命令 w）。 */
    public static String wipe() {
        return exec(CMD_WIPE);
    }

    /** 只停进程（单条短命令 k），用于「清理进程」。 */
    public static String killAll() {
        return exec(CMD_KILL);
    }

    /** 取仪表侧 mgrab pid（&lt;=0 表示未运行）。 */
    public static int pid() {
        try {
            return Integer.parseInt(kv(status(), "mgpid").trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 是否在跑。 */
    public static boolean running() {
        return pid() > 0;
    }

    /** 从单行 KV 回包里取值，缺失返回空串。 */
    public static String kv(String out, String key) {
        if (out == null || key == null || key.length() == 0) {
            return "";
        }
        String[] parts = out.replace('\n', ' ').replace('\r', ' ').trim().split("\\s+");
        String pre = key + "=";
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].startsWith(pre)) {
                return parts[i].substring(pre.length());
            }
        }
        return "";
    }

    /**
     * 30510 唯一出口：单条短命令、≤40 字节、一次 RPC、不重试。
     *
     * <p>走 {@link LinkCmd#execShort(String)}，由它兜住 40 字节上限、串联语法拒收、
     * 3 秒最小间隔与 8 秒读超时——这是「不再堵死 30510」的硬约束所在。
     */
    public static String exec(String cmd) {
        if (cmd == null || cmd.length() == 0) {
            return "";
        }
        int len = cmd.getBytes(UTF8).length;
        if (len > LinkCmd.MAX_SHORT_BYTES) {
            Log.w(TAG, "reject long cmd(" + len + "B): " + cmd);
            return "";
        }
        LinkCmd.R r = LinkCmd.execShort(cmd);
        if (r == null) {
            return "";
        }
        if (!r.ok) {
            Log.w(TAG, "short fail " + cmd + " => " + r.err);
        }
        return r.out == null ? "" : r.out.trim();
    }

    // ------------------------------------------------------------------ 通道 3：HTTP 取帧

    /**
     * 探测一次 /frame.jpg（mgrab.sh 的取帧接口，GET / 与之等价）。
     *
     * <p>beta24：改为裸 TCP、连上后<b>不发任何字节</b>直接读响应，与
     * {@link MiniMapRxService#pollOnce()} 的实际取帧契约完全一致。
     * 旧实现用 {@link HttpURLConnection} 发标准 GET，请求体会滞留在 nc 服务端的
     * 未读缓冲里——nc 关闭连接时内核回 RST，可能把 JPEG 响应体一起丢掉，
     * 于是「明明能出帧、自检却永远报失败」。这里只做一次探测，读满一帧即断开。
     */
    public static Probe probe(int timeoutMs) {
        Probe p = new Probe();
        java.net.Socket sock = null;
        InputStream in = null;
        long t0 = System.currentTimeMillis();
        try {
            String host = (sHost == null || sHost.length() == 0) ? HOST : sHost;
            sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress(host, HTTP_PORT), Math.min(timeoutMs, 1500));
            sock.setSoTimeout(Math.max(1000, timeoutMs));
            // v2.3.0beta35：仪表供帧为 busybox httpd，需发标准 GET 请求；按 Content-Length 读满。
            java.io.OutputStream out = sock.getOutputStream();
            String req = "GET " + MiniMapRxService.FRAME_PATH + " HTTP/1.0\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes("US-ASCII"));
            out.flush();
            in = new java.io.BufferedInputStream(sock.getInputStream(), 8192);
            String head = readHead(in, 4096);
            if (head == null || head.length() == 0) {
                p.err = "no_head";
                p.ms = System.currentTimeMillis() - t0;
                return p;
            }
            int code = statusOf(head);
            if (code == 404 || code == 503) {
                p.notFound = true;
                p.err = "http " + code;
                p.ms = System.currentTimeMillis() - t0;
                return p;
            }
            if (code != 200) {
                p.err = "http " + code;
                p.ms = System.currentTimeMillis() - t0;
                return p;
            }
            int cl = contentLengthOf(head);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[8192];
            int n;
            int cap = Math.min(MiniMapRxService.MAX_JPEG, 262144);
            while (bos.size() < cap) {
                n = in.read(buf);
                if (n <= 0) {
                    break;
                }
                bos.write(buf, 0, n);
                if (cl > 0 && bos.size() >= cl) {
                    break;
                }
            }
            byte[] body = bos.toByteArray();
            p.len = body.length;
            p.ms = System.currentTimeMillis() - t0;
            p.ok = body.length > MiniMapRxService.MIN_JPEG
                    && body.length >= 2
                    && (body[0] & 0xFF) == 0xFF
                    && (body[1] & 0xFF) == 0xD8;
            if (!p.ok) {
                p.err = "bad jpeg len=" + p.len;
            }
            return p;
        } catch (Throwable t) {
            p.ms = System.currentTimeMillis() - t0;
            p.err = String.valueOf(t);
            return p;
        } finally {
            closeQuietly(in);
            closeQuietly(sock);
        }
    }

    /** 读到 CRLFCRLF / LFLF 为止的响应头，与取帧线程口径一致。 */
    private static String readHead(InputStream in, int max) throws Exception {
        StringBuilder sb = new StringBuilder(256);
        int b;
        while ((b = in.read()) >= 0) {
            sb.append((char) (b & 0xFF));
            int n = sb.length();
            if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n'
                    && sb.charAt(n - 2) == '\r' && sb.charAt(n - 1) == '\n') {
                break;
            }
            if (n >= 2 && sb.charAt(n - 2) == '\n' && sb.charAt(n - 1) == '\n') {
                break;
            }
            if (n > max) {
                return null;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static int statusOf(String head) {
        if (head == null || !head.startsWith("HTTP/")) {
            return -1;
        }
        int sp = head.indexOf(' ');
        if (sp < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(head.substring(sp + 1, Math.min(sp + 4, head.length())).trim());
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private static int contentLengthOf(String head) {
        String v = headerOf(head, "Content-Length");
        if (v == null || v.length() == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private static String headerOf(String head, String name) {
        if (head == null || name == null) {
            return null;
        }
        String lower = head.toLowerCase(java.util.Locale.US);
        String key = name.toLowerCase(java.util.Locale.US) + ":";
        int from = 0;
        while (true) {
            int idx = lower.indexOf(key, from);
            if (idx < 0) {
                return null;
            }
            if (idx == 0 || lower.charAt(idx - 1) == '\n') {
                int eol = lower.indexOf('\n', idx);
                return head.substring(idx + key.length(), eol < 0 ? head.length() : eol).trim();
            }
            from = idx + 1;
        }
    }

    /** 单次可用性判定。 */
    public static boolean alive(int timeoutMs) {
        return probe(timeoutMs).ok;
    }

    /** 轮询等待 HTTP 可出帧。 */
    public static boolean waitReady(int tries, long gapMs) {
        int n = Math.max(1, tries);
        for (int i = 0; i < n; i++) {
            if (alive(1500)) {
                return true;
            }
            sleep(Math.max(100L, gapMs));
        }
        return false;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ 通道 1：FTP 部署

    private static void closeQuietly(FtpChannel f) {
        if (f != null) {
            try {
                f.close();
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    /**
     * beta38：统一经 LinkFtp 回退矩阵（配置账号+配置密码 → 默认账号+p7@local → root/空密码；
     * PASV → PORT），失败信息带实际 host:port 与最后异常，供结果页/日志定位账号/地址/端口问题。
     */
    private static FtpChannel openFtp() throws IOException {
        try {
            FtpChannel f = LinkFtp.openFirst(sHost, sFtpPort, sFtpUser, sFtpPass, sFtpPasv, 15000, 6000);
            sLastFtpError = "";
            return f;
        } catch (IOException e) {
            sLastFtpError = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
            Log.w(TAG, "openFtp fail host=" + sHost + ":" + sFtpPort + " user=" + sFtpUser
                    + " pasv=" + sFtpPasv + " err=" + e);
            throw e;
        } catch (RuntimeException e) {
            sLastFtpError = String.valueOf(e);
            Log.w(TAG, "openFtp runtime host=" + sHost + ":" + sFtpPort + " err=" + e);
            throw new IOException("FTP 运行时异常：" + e);
        }
    }

    /** 远端文件大小，-1 表示不存在或不可读。 */
    public static long remoteSize(String remote) {
        FtpChannel ftp = null;
        try {
            ftp = openFtp();
            return ftp.size(remote);
        } catch (Throwable t) {
            return -1L;
        } finally {
            if (ftp != null) {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    /**
     * 部署 mgrab.sh 到仪表侧（FTP 上传 + 原子改名 + SIZE / RETR 双校验）。
     *
     * <p>语义：只做「放文件」，不含拉起。调用方拿 {@link MmRpcDeployer.Result#ok} 为 true
     * 后再走 {@link #start()}，避免半写文件被执行。
     */
    /**
     * 投送控制脚本 {@code mmlink.sh}（只放文件、不执行）。
     *
     * <p>与 {@link #deploy} 同一套 FTP 2221 契约：写 .new → SIZE → RNTO 原子改名（不支持则直写）
     * → SIZE → RETR 回读 MD5 双校验。仪表侧所有检测/清理/拉起逻辑都在这个脚本里，
     * 因此它必须在任何 30510 命令之前到位。
     *
     * @return true 表示远端文件字节与 MD5 均与本地一致
     */
    public static boolean pushLink(Context ctx) {
        byte[] data = assetBytes(ctx, ASSET_LINK);
        if (data == null || data.length < 512) {
            Log.w(TAG, "asset " + ASSET_LINK + " missing/short");
            sLastFtpError = "内置资产 assets/" + ASSET_LINK + " 缺失或过短";
            sLastPushMode = "";
            return false;
        }
        String want = md5Hex(data);
        String directErr = "";
        if (!sFtpStageSr) {
            PushRes pr = ftpDirect(FTP_LINK_TMP, FTP_LINK, data, want);
            if (pr.ok) {
                sLastPushMode = "direct";
                sLastFtpError = "";
                Log.i(TAG, "pushLink direct " + data.length + "B md5=" + want + " -> true");
                return true;
            }
            directErr = pr.err;
            Log.w(TAG, "pushLink direct fail: " + directErr);
            if (!pr.stageWorthy) {
                /* FTP 连不上或校验不一致：不是 local/tmp 写入被拒，不切暂存（避免无意义重试） */
                sLastPushMode = "direct";
                sLastFtpError = directErr;
                return false;
            }
            /* STOR 阶段异常（如 553）：本配置后续投送直接走 sr/ 暂存 */
            sFtpStageSr = true;
        }
        sLastPushMode = "stage";
        String stageErr = pushLinkViaStage(data, want);
        if (stageErr == null) {
            sLastFtpError = "";
            Log.i(TAG, "pushLink stage " + data.length + "B md5=" + want + " -> true"
                    + (directErr.length() > 0 ? ("（direct: " + directErr + "）") : ""));
            return true;
        }
        sLastFtpError = (directErr.length() > 0 ? ("直写 local/tmp 失败：" + directErr + "；") : "")
                + "sr/ 暂存回退失败：" + stageErr;
        Log.w(TAG, "pushLink stage fail: " + sLastFtpError);
        return false;
    }

    /**
     * beta41：FTP 直写 local/tmp 的统一实现（pushLink 与 deploy 共用原契约）：
     * 写 .new → SIZE → RNTO 原子改名（不支持则直写目标名）→ SIZE → RETR 回读 MD5。
     *
     * <p>stageWorthy 只在「FTP 已连上、写入阶段抛异常」（典型：仪表 FTP 对 local/tmp 回 553）
     * 时为 true，供调用方切 sr/ 暂存回退；连接/登录失败或校验不一致不切，避免无意义重试。
     */
    private static PushRes ftpDirect(String tmpRemote, String finalRemote, byte[] data, String want) {
        PushRes out = new PushRes();
        FtpChannel ftp = null;
        try {
            try {
                ftp = openFtp();
                out.opened = true;
            } catch (Throwable t) {
                out.err = "FTP 连接/传输异常（" + sHost + ":" + sFtpPort + "）：" + errText(t)
                        + (sLastFtpError.length() > 0 && !sLastFtpError.equals(errText(t))
                        ? ("；" + sLastFtpError) : "");
                return out;
            }
            try {
                ftp.mkd(FTP_DIR); // 已存在会返回 5xx，忽略
                ftp.del(tmpRemote);
                long wrote = ftp.stor(tmpRemote, data);
                out.steps.add("stor " + tmpRemote + " -> " + wrote + "B");
                if (wrote != data.length) {
                    out.stage = "stor";
                    out.err = "上传字节数不一致（本地 " + data.length + " / 远端 " + wrote + "）";
                    return out;
                }
                long sz = ftp.size(tmpRemote);
                out.steps.add("size " + tmpRemote + " = " + sz);
                if (sz != data.length) {
                    out.stage = "size";
                    out.reason = ERR_SIZE;
                    out.err = "中间文件 " + tmpRemote + " SIZE 校验失败（" + sz + " != " + data.length + "）";
                    return out;
                }
                boolean renamed;
                try {
                    renamed = ftp.rename(tmpRemote, finalRemote);
                } catch (Throwable t) {
                    renamed = false;
                    out.steps.add("rename failed: " + t);
                }
                out.steps.add("rename -> " + renamed);
                if (!renamed) {
                    // 服务端不支持 RNFR/RNTO 时退化为直写目标名，仍以 SIZE/RETR 校验兜底。
                    ftp.del(finalRemote);
                    long wrote2 = ftp.stor(finalRemote, data);
                    out.steps.add("fallback stor " + finalRemote + " -> " + wrote2 + "B");
                    if (wrote2 != data.length) {
                        out.stage = "stor";
                        out.err = "回退直写失败（" + wrote2 + " != " + data.length + "）";
                        return out;
                    }
                }
                long finalSize = ftp.size(finalRemote);
                out.steps.add("size " + finalRemote + " = " + finalSize);
                if (finalSize != data.length) {
                    out.stage = "size";
                    out.reason = ERR_SIZE;
                    out.err = "目标文件 " + finalRemote + " SIZE 校验失败（" + finalSize + " != " + data.length + "）";
                    return out;
                }
                byte[] back = null;
                try {
                    back = ftp.retr(finalRemote);
                } catch (Throwable t) {
                    out.steps.add("retr failed: " + t);
                }
                if (back != null && back.length > 0) {
                    out.remoteMd5 = md5Hex(back);
                    out.remoteBytes = back.length;
                    out.steps.add("retr " + back.length + "B md5=" + out.remoteMd5);
                }
                if (want.equalsIgnoreCase(out.remoteMd5)) {
                    out.ok = true;
                } else {
                    // 尺寸一致但内容不一致：继续用也不会好，直接判失败，避免现场「部署成功但抓不到帧」。
                    out.stage = "md5";
                    out.reason = ERR_SIZE;
                    out.err = "回读 MD5 不一致（本地 " + want + " / 远端 " + out.remoteMd5 + "）";
                }
                return out;
            } catch (Throwable t) {
                out.opened = true;
                out.stageWorthy = true;
                out.err = errText(t);
                return out;
            }
        } finally {
            closeQuietly(ftp);
        }
    }

    /** beta41：FTP 直写 local/tmp 的结果（direct/stage 两条投送路径与日志共用）。 */
    private static final class PushRes {
        boolean ok;
        /** FTP 是否已连接并登录成功。 */
        boolean opened;
        /** 失败发生在写入阶段（IOException，例如 STOR 被拒 553），可尝试 sr/ 暂存回退。 */
        boolean stageWorthy;
        String err = "";
        /** 失败阶段（供 Result.stage）：ftp / stor / size / md5。 */
        String stage = "ftp";
        /** 失败原因码（供 Result.reason）。 */
        String reason = ERR_FTP;
        String remoteMd5 = "";
        int remoteBytes = -1;
        final java.util.ArrayList<String> steps = new java.util.ArrayList<String>();
    }

    /**
     * beta41：mmlink.sh 暂存回退。FTP 先把文件传到 /data/sr/mmlink.sh（SR 部署已证明该目录可写），
     * SIZE + RETR MD5 校验一致后，用 30510 短命令 {@link #CMD_STAGE_MOVE_LINK}（38B）搬入
     * /data/local/tmp/，再用 {@code sh /data/local/tmp/mmlink.sh c}（30B）确认 sh=1 syn=1。
     */
    private static String pushLinkViaStage(byte[] data, String want) {
        /* beta41 r2：先探 /data/sr，缺失再 mkdir -p 补建并复查（ls -d 14B / mkdir 17B，均单条短命令） */
        sLastStageDirNote = ensureDir(DIR_SR, CMD_LS_SR, CMD_MKDIR_SR);
        String upErr = ftpStageUpload(FTP_STAGE_LINK, data, want);
        if (upErr != null) {
            return upErr;
        }
        LinkCmd.R mv;
        try {
            mv = LinkCmd.execShort(CMD_STAGE_MOVE_LINK);
        } catch (Throwable t) {
            return "30510 搬移命令被拒：" + errText(t);
        }
        /* mv 无 stdout 属正常；用 mmlink c 验证已到位且语法通过（两条 30510 之间由 LinkCmd 闸门强制 ≥3s） */
        String chk = status();
        boolean ok = "1".equals(kv(chk, "sh")) && "1".equals(kv(chk, "syn"));
        Log.i(TAG, "pushLink stage mv [" + CMD_STAGE_MOVE_LINK + "] rpc="
                + (mv == null ? "null" : mv.brief()) + " c=[" + LinkCmd.oneLine(chk) + "] -> " + ok);
        if (!ok) {
            return "已暂存 " + FTP_STAGE_LINK + "，但 30510 搬移/校验失败（mv="
                    + (mv == null ? "null" : (mv.err.length() > 0 ? mv.err : "no-output"))
                    + "，c=" + LinkCmd.oneLine(chk) + "）";
        }
        return null;
    }

    /**
     * beta41：FTP 暂存上传：传 /data/sr/{name}，SIZE + RETR MD5 校验；成功后保留文件交给 30510 mv，
     * 失败时尽力 DELE 清掉暂存件，不在 SR 目录留半截文件。
     */
    private static String ftpStageUpload(String stageRemote, byte[] data, String want) {
        FtpChannel ftp = null;
        boolean keep = false;
        try {
            try {
                ftp = openFtp();
            } catch (Throwable t) {
                return "打开 FTP 失败：" + errText(t);
            }
            try {
                ftp.mkd(FTP_STAGE_DIR);
                ftp.del(stageRemote);
                long wrote = ftp.stor(stageRemote, data);
                if (wrote != data.length) {
                    return "暂存 " + stageRemote + " STOR 长度不符（本地 " + data.length
                            + " / 远端 " + wrote + "）";
                }
                long sz = ftp.size(stageRemote);
                if (sz != data.length) {
                    return "暂存 " + stageRemote + " SIZE 校验失败（" + sz + " != " + data.length + "）";
                }
                byte[] back = ftp.retr(stageRemote);
                if (back == null || !want.equalsIgnoreCase(md5Hex(back))) {
                    return "暂存 " + stageRemote + " 回读 MD5 不一致（本地 " + want + " / 远端 "
                            + (back == null ? "null" : md5Hex(back)) + "）";
                }
                keep = true;
                return null;
            } catch (Throwable t) {
                return "暂存 " + stageRemote + " 失败：" + errText(t);
            } finally {
                if (!keep) {
                    try {
                        ftp.del(stageRemote);
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }
            }
        } finally {
            closeQuietly(ftp);
        }
    }

    private static String errText(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String m = t.getMessage();
        return m == null || m.length() == 0 ? String.valueOf(t) : m;
    }

    /**
     * beta41 r2：部署前目录探测 + 缺失补建。
     *
     * <p>严格红线：探测用 {@code ls -d <dir>}（21B / 14B），补建用 {@code mkdir -p <dir>}（24B / 17B），
     * 均为 30510 单条短命令，走 {@link LinkCmd#execShort} 统一闸门（≤40B、串行 ≥3s、失败不重试）。
     * 只按 RPC 是否拿到完整回包区分「30510 异常（未知，跳过补建）」与「命令已执行但无 stdout（目录缺失）」；
     * 补建后再探测一次确认。本方法只给部署日志/排障用，任何异常都不阻断后续 FTP 尝试。
     *
     * @return 一行说明：exists / missing→mkdir ok / unconfirmed / probe-unknown
     */
    private static String ensureDir(String path, String lsCmd, String mkdirCmd) {
        LinkCmd.R p;
        try {
            p = LinkCmd.execShort(lsCmd);
        } catch (Throwable t) {
            return "探测 " + path + " 被拒：" + errText(t) + "（跳过补建，继续部署）";
        }
        if (p == null || p.err.length() > 0 || p.partial || p.rawLen < MeterRpc.HDR_LEN + 1) {
            String why = p == null ? "null" : (p.err.length() > 0 ? p.err : ("raw=" + p.rawLen));
            return "探测 " + path + " 未知（30510 异常：" + why + "，跳过补建继续部署）";
        }
        String out = p.out == null ? "" : p.out.trim();
        if (dirProbeExists(out, path)) {
            Log.i(TAG, "ensureDir " + path + " exists (ls=[" + LinkCmd.oneLine(out) + "])");
            return path + " 已存在（ls 探测）";
        }
        LinkCmd.R m;
        try {
            m = LinkCmd.execShort(mkdirCmd);
        } catch (Throwable t) {
            return path + " 缺失，补建命令被拒：" + errText(t);
        }
        LinkCmd.R v;
        try {
            v = LinkCmd.execShort(lsCmd);
        } catch (Throwable t) {
            return path + " 缺失，已下发补建 [" + mkdirCmd + "]；复查被拒：" + errText(t);
        }
        String vout = v == null || v.out == null ? "" : v.out.trim();
        boolean vvalid = v != null && v.err.length() == 0 && !v.partial
                && v.rawLen >= MeterRpc.HDR_LEN + 1;
        if (vvalid && dirProbeExists(vout, path)) {
            Log.i(TAG, "ensureDir " + path + " missing -> created ok (mkdir=[" + mkdirCmd + "] ls=["
                    + LinkCmd.oneLine(vout) + "])");
            return path + " 缺失，已补建成功（mkdir [" + mkdirCmd + "]，复查 ls=["
                    + LinkCmd.oneLine(vout) + "]）";
        }
        String merr = m == null ? "null" : (m.err.length() > 0 ? m.err : "no-output");
        String verr = v == null ? "null" : (v.err.length() > 0 ? v.err : ("raw=" + v.rawLen));
        Log.w(TAG, "ensureDir " + path + " missing -> mkdir unconfirmed (mkdir=" + merr
                + " challenge ls=" + verr + " out=[" + LinkCmd.oneLine(vout) + "])");
        return path + " 缺失，补建未确认（mkdir [" + mkdirCmd + "] rpc=" + merr
                + "；复查 ls=[" + LinkCmd.oneLine(vout) + "] rpc=" + verr + "）";
    }

    /** ls -d <path> 回包判定：存在时 stdout 首行为路径本身；错误字样/空输出均判不存在。 */
    private static boolean dirProbeExists(String out, String path) {
        if (out == null) {
            return false;
        }
        String s = out.trim();
        if (s.length() == 0) {
            return false;
        }
        if (s.contains("No such file") || s.contains("not found")
                || s.contains("Permission denied") || s.contains("cannot access")) {
            return false;
        }
        int nl = s.indexOf('\n');
        String first = (nl >= 0 ? s.substring(0, nl) : s).trim();
        return first.equals(path) || first.startsWith(path + " ") || first.contains(path);
    }

    public static MmRpcDeployer.Result deploy(Context ctx, String host) {
        MmRpcDeployer.Result r = new MmRpcDeployer.Result();
        if (host != null && host.length() > 0) {
            sHost = host;
        }
        r.host = sHost;
        r.rxPort = HTTP_PORT;
        r.autoboot = 0;
        r.needsReboot = false;
        r.bootInstalled = false;
        r.bootBlockGone = true;
        r.ecluster = "none";

        byte[] data = assetBytes(ctx);
        if (data == null || data.length < 512) {
            r.ok = false;
            r.stage = "asset";
            r.msg = "内置脚本缺失或过短（assets/" + ASSET + "）";
            r.reason = ERR_NO_ASSET;
            r.mapWhy = "miss_file";
            r.mapWhyText = "App 内未打包 mgrab.sh，无法部署";
            return r;
        }
        r.localBytes = data.length;
        r.localMd5 = md5Hex(data);
        r.pushTotal = 1;
        r.stage = "ftp";
        r.add("asset " + ASSET + " " + data.length + "B md5=" + r.localMd5);
        r.add("ftp target=" + sHost + ":" + sFtpPort + " user=" + sFtpUser + " pasv=" + sFtpPasv);

        boolean staged = sFtpStageSr;
        if (!staged) {
            PushRes pr = ftpDirect(FTP_TMP, FTP_REMOTE, data, r.localMd5);
            for (int i = 0; i < pr.steps.size(); i++) {
                r.add(pr.steps.get(i));
            }
            if (pr.ok) {
                r.remoteBytes = pr.remoteBytes;
                r.remoteMd5 = pr.remoteMd5;
                r.md5Ok = true;
                Log.i(TAG, "deploy mgrab direct " + data.length + "B md5=" + r.localMd5 + " -> true");
            } else if (pr.stageWorthy) {
                /* 与 pushLink 同口径：只有写入阶段异常（如 local/tmp 553）才切 sr/ 暂存 */
                r.add("direct| FAIL " + pr.err + "（改走 sr/ 暂存 + 30510 mv）");
                sFtpStageSr = true;
                staged = true;
            } else {
                r.ok = false;
                r.stage = pr.stage;
                r.reason = pr.reason;
                r.msg = pr.err;
                sLastFtpError = pr.err;
                return r;
            }
        }
        if (staged && !deployGrabViaStage(data, r.localMd5, r)) {
            return r;
        }

        r.pushOk = 1;
        r.filesLeft = 0;
        r.ok = true;
        r.stage = "deployed";
        r.msg = "mgrab.sh 已部署（" + data.length + "B，MD5 一致"
                + (staged ? "；经 /data/sr 暂存 + 30510 mv 搬入 /data/local/tmp" : "") + "）";
        r.boot = "none";
        r.grab = "none";
        r.selfcheck = "deployed";
        r.mapLive = -1;
        r.mapWhy = "pending";
        r.mapWhyText = "已部署，正在拉起取帧进程";
        return r;
    }

    /**
     * beta41：mgrab.sh 暂存回退。FTP 传 /data/sr/mgrab.sh（SIZE + RETR MD5 校验），
     * 用 30510 短命令 {@link #CMD_STAGE_MOVE_GRAB}（37B）搬到 /data/local/tmp/，
     * 再用 {@code sh /data/local/tmp/mmlink.sh i}（30B）核对 vb（字节数）与 vm（MD5 前 8 位）。
     */
    private static boolean deployGrabViaStage(byte[] data, String want, MmRpcDeployer.Result r) {
        r.add("stage| FTP 直写 " + FTP_REMOTE + " 被拒，改暂存 " + FTP_STAGE_GRAB
                + " → 30510 mv 到 /data/local/tmp/");
        String upErr = ftpStageUpload(FTP_STAGE_GRAB, data, want);
        if (upErr != null) {
            r.ok = false;
            r.stage = "ftp";
            r.reason = ERR_FTP;
            r.msg = "mgrab.sh 暂存失败：" + upErr;
            r.add("stage| FAIL " + upErr);
            sLastFtpError = upErr;
            return false;
        }
        r.add("stage| upload " + FTP_STAGE_GRAB + " " + data.length + "B SIZE/RETR MD5 一致");
        LinkCmd.R mv;
        try {
            mv = LinkCmd.execShort(CMD_STAGE_MOVE_GRAB);
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "stage";
            r.reason = ERR_FTP;
            r.msg = "mgrab.sh 搬移命令被拒：" + errText(t);
            r.add("stage| FAIL " + r.msg);
            return false;
        }
        /* mv 无 stdout 属正常；用 mmlink i 核对 /data/local/tmp/mgrab.sh 字节数与 MD5 前 8 位 */
        String info = info();
        String vb = kv(info, "vb");
        String vm = kv(info, "vm");
        String wantShort = want.length() >= 8 ? want.substring(0, 8) : want;
        boolean ok = "1".equals(kv(info, "ok"))
                && String.valueOf(data.length).equals(vb)
                && wantShort.equalsIgnoreCase(vm);
        String mvErr = mv == null ? "null" : (mv.err.length() > 0 ? mv.err : "no-output");
        r.add("stage| mv [" + CMD_STAGE_MOVE_GRAB + "] rpc=" + mvErr
                + " info=[" + LinkCmd.oneLine(info) + "] -> " + ok);
        if (!ok) {
            r.ok = false;
            r.stage = "stage";
            r.reason = ERR_SIZE;
            r.msg = "mgrab.sh 已暂存 " + FTP_STAGE_GRAB
                    + "，但 30510 搬移/对账失败（期望 vb=" + data.length + " vm=" + wantShort
                    + "；实测 " + LinkCmd.oneLine(info) + "）";
            return false;
        }
        r.remoteBytes = data.length;
        r.remoteMd5 = want;
        r.md5Ok = true;
        return true;
    }

    /**
     * 移除链路：停进程 + 删脚本 / pid / 日志。
     *
     * <p>只做物理清除，不判定「本来就没有」为失败：不存在即视为已清理。
     */
    public static MmRpcDeployer.Result remove(Context ctx) {
        MmRpcDeployer.Result r = new MmRpcDeployer.Result();
        r.host = sHost;
        r.rxPort = HTTP_PORT;
        r.autoboot = 0;
        r.needsReboot = false;
        r.bootInstalled = false;
        r.bootBlockGone = true;
        r.ecluster = "none";
        r.stage = "remove";
        try {
            // beta35：先用短命令 w 停进程（含 httpd 进程组）并清掉 /data/local/tmp/mgrab 下
            // www/frame.jpg、state、httpd.log 等运行期文件，再由 FTP 删除脚本本体。
            String w = exec(CMD_WIPE);
            r.add("wipe| " + LinkCmd.oneLine(w));
        } catch (Throwable t) {
            r.add("wipe failed: " + t);
        }
        /* beta41：FTP 拒绝写/删 local/tmp 时靠 30510 短命令 rm 兜底删脚本本体（27B / 28B，无 stdout 属正常） */
        try {
            exec(CMD_RM_GRAB);
            exec(CMD_RM_LINK);
            r.add("rm| 30510 rm 脚本本体已下发（" + CMD_RM_GRAB + "；" + CMD_RM_LINK + "）");
        } catch (Throwable t) {
            r.add("rm| 30510 rm 脚本失败: " + t);
        }
        FtpChannel ftp = null;
        int left = 0;
        try {
            ftp = openFtp();
            boolean a = ftp.del(FTP_REMOTE);
            boolean b = ftp.del(FTP_TMP);
            boolean c = ftp.del(FTP_PID);
            boolean d = ftp.del(FTP_LOG);
            /* beta41：清理异常遗留的 sr/ 暂存件（正常 mv 后已不存在，DELE 回 550 无妨） */
            boolean e = ftp.del(FTP_STAGE_LINK);
            boolean f = ftp.del(FTP_STAGE_GRAB);
            r.add("del sh=" + a + " tmp=" + b + " pid=" + c + " log=" + d
                    + " stageLink=" + e + " stageGrab=" + f);
            if (ftp.size(FTP_REMOTE) > 0) {
                left++;
            }
            if (ftp.size(FTP_PID) > 0) {
                left++;
            }
            if (ftp.size(FTP_LOG) > 0) {
                left++;
            }
            if (ftp.size(FTP_STAGE_LINK) > 0) {
                left++;
            }
            if (ftp.size(FTP_STAGE_GRAB) > 0) {
                left++;
            }
        } catch (Throwable t) {
            r.add("remove ftp exception: " + t);
            r.reason = ERR_FTP;
        } finally {
            if (ftp != null) {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
        r.filesLeft = left;
        r.ok = left == 0;
        r.grab = "none";
        r.boot = "none";
        r.selfcheck = left == 0 ? "clean" : "residual";
        r.mapLive = 0;
        r.mapWhy = "no_file";
        r.mapWhyText = left == 0
                ? "地图链路已移除（脚本 / pid / 日志均已清除）"
                : "地图链路移除后仍残留 " + left + " 个文件";
        r.stage = left == 0 ? "clean" : "residual";
        r.msg = r.mapWhyText;
        return r;
    }

    /**
     * 重启取帧进程：停 → 起 → 等 HTTP 出帧第一帧。
     *
     * <p>返回 KV 文本，字段与 {@link MmRpcDeployer#onceProbe()} 同口径，
     * 供 MinimapBridge 的档 1 / 档 2 修复直接复用。
     */
    public static String restart() {
        stop();
        start();
        boolean ready = waitReady(12, 400); // 约 5 秒，覆盖脚本 PRIME 首帧
        Probe p = probe(1500);
        int pid = pid();
        StringBuilder sb = new StringBuilder(180);
        sb.append("ok=").append(ready || p.ok || pid > 0 ? "1" : "0");
        sb.append(" mm_proc=").append(pid > 0 ? "1" : "0");
        sb.append(" mmpid=").append(pid);
        sb.append(" mm_live=").append(ready || p.ok ? "1" : "0");
        sb.append(" mm_why=").append(ready || p.ok ? "none" : (pid > 0 ? "pending" : "grab_dead"));
        sb.append(" len=").append(p.len);
        sb.append(" mm_push=").append(MiniMapRxService.frames());
        sb.append(" mm_age=").append(ageSec());
        return sb.toString();
    }

    /** 单次运行态探测（供修复流程验证），字段与 statusText 对齐。 */
    public static String onceProbe() {
        int pid = pid();
        Probe p = probe(1500);
        StringBuilder sb = new StringBuilder(160);
        sb.append("ok=").append(p.ok ? "1" : "0");
        sb.append(" mm_proc=").append(pid > 0 ? "1" : "0");
        sb.append(" mmpid=").append(pid);
        sb.append(" mm_live=").append(p.ok ? "1" : "0");
        sb.append(" mm_why=").append(p.ok ? "none" : (pid > 0 ? "pending" : "grab_dead"));
        sb.append(" len=").append(p.len);
        sb.append(" port=").append(HTTP_PORT);
        sb.append(" peer=").append(sHost);
        sb.append(" mm_push=").append(MiniMapRxService.frames());
        sb.append(" mm_age=").append(ageSec());
        if (!p.ok && p.err != null && p.err.length() > 0) {
            sb.append(" err=").append(p.err.replace(' ', '_'));
        }
        return sb.toString();
    }

    private static String ageSec() {
        long last = MiniMapRxService.lastFrameMs();
        if (last <= 0) {
            return "none";
        }
        long age = (System.currentTimeMillis() - last) / 1000L;
        return String.valueOf(Math.max(0L, age));
    }

    private static String safe(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        return t.length() == 0 ? "none" : t;
    }

    /**
     * 仪表 + 车机两侧合并的链路状态 KV（口径与旧 {@code p7setup.sh u} 兼容，
     * 供 {@link MmRpcDeployer#parseStatus(String)} 直接解析）。
     */
    public static String statusText() {
        // beta59：一次只读短命令 c 拿到仪表侧真态（脚本/语法/进程/端口/历史残留），
        // 全程单条 30 字节命令，不再有任何长命令扫描。
        String chk = status();
        String cMg = kv(chk, "mg");
        String cPid = kv(chk, "mgpid");
        String cPort = kv(chk, "port");
        String cSh = kv(chk, "sh");
        String cSyn = kv(chk, "syn");
        String cOld = kv(chk, "old");
        String cFiles = kv(chk, "files");
        String cLogs = kv(chk, "logs");
        String cOldList = kv(chk, "oldlist");
        String cFileList = kv(chk, "filelist");
        /* beta41：c 已回 sh=1 说明 mmlink.sh 在 /data/local/tmp 且看到 mgrab.sh，不再经 FTP SIZE
         * 探测 local/tmp（车友车 FTP 拒绝 local/tmp，既慢又会误报 no_file） */
        long scriptSize = "1".equals(cSh) ? -1L : remoteSize(FTP_REMOTE);
        boolean hasFile = scriptSize > 0 || "1".equals(cSh);
        int pid;
        try {
            pid = Integer.parseInt(cPid.trim());
        } catch (Throwable t) {
            pid = ("1".equals(cMg) && cMg.length() > 0) ? 1 : 0;
        }
        Probe p = probe(1200);
        int frames = MiniMapRxService.frames();
        long lastMs = MiniMapRxService.lastFrameMs();
        long now = System.currentTimeMillis();
        int delta;
        synchronized (SAMPLE) {
            delta = sSampleAt > 0 ? Math.max(0, frames - sSampleFrames) : 0;
            sSampleFrames = frames;
            sSampleAt = now;
        }
        long upMs = sStartedAt > 0 ? now - sStartedAt : Long.MAX_VALUE;
        boolean running = MiniMapRxService.isRunning();

        String why;
        int live;
        if (!hasFile) {
            why = "no_file";
            live = 0;
        } else if (pid <= 0) {
            why = "grab_dead";
            live = 0;
        } else if (!p.ok) {
            // v2.3.0beta34：刚拉起给 pending；超过 WARMUP_MS 仍取不到帧（包括 mgrab 持续回
            // 404/503 no frame 的 p.notFound）就是真正的取帧停滞。旧代码把 p.notFound 也算 pending，
            // 于是 locate 一直失败也永远显示「刚启动」，LinkSelfCheck 也不去抓 tail/info 取证。
            if (upMs < WARMUP_MS) {
                why = "pending";
            } else {
                why = "push_stalled";
            }
            live = 0;
        } else {
            // 拿到 HTTP 200 且是完整帧即算活：mgrab 画面静止时走 SAME hold 不重写 cur.jpg，
            // lastMs（上次成功取帧时间）可能长时间不变，不能据此判 push_stalled。
            why = "none";
            live = 1;
        }

        String hint;
        if ("no_file".equals(why)) {
            hint = "仪表侧没有 mgrab.sh（" + scriptSize + "B），请先点「地图部署」";
        } else if ("grab_dead".equals(why)) {
            hint = "mgrab 采集进程未运行（pid 文件空或进程已退出），点「地图部署」后再点「仪表地图运行」";
        } else if ("pending".equals(why)) {
            hint = "已拉起，等待首帧落盘（约 10 秒，不必重装）";
        } else if ("push_stalled".equals(why)) {
            hint = "取帧停滞（frame.jpg 取不到完整帧：HTTP 失败或解码失败，与画面是否静止无关）";
        } else {
            hint = "取帧正常（" + p.len + "B，" + (lastMs <= 0 ? "刚起流" : "最近一次成功取帧 " + (now - lastMs) / 1000 + " 秒前") + "）";
        }

        StringBuilder sb = new StringBuilder(320);
        sb.append("ok=").append(hasFile && pid > 0 && p.ok ? "1" : "0");
        sb.append(" sr=0");
        sb.append(" mm=").append(hasFile ? "1" : "0");
        sb.append(" grab=").append(p.ok ? "ok" : "none");
        sb.append(" boot=none");
        sb.append(" base=mgrab");
        sb.append(" age=").append(ageSec());
        sb.append(" push=").append(frames);
        sb.append(" len=").append(p.len);
        sb.append(" err=").append(p.ok ? "" : safe(p.err));
        sb.append(" peer=").append(sHost);
        sb.append(" port=").append(HTTP_PORT);
        sb.append(" srpid=0");
        sb.append(" mmpid=").append(pid);
        sb.append(" mm_state=").append(hasFile ? "deployed" : "clean");
        sb.append(" mm_files=").append(hasFile ? "1" : "0");
        // 新链路只有一个脚本，没有 mmconf 配置文件；脚本在位即视为组件齐备，供自检「附加件」行显示
        sb.append(" mmconf=").append(hasFile ? "1" : "0");
        sb.append(" mm_proc=").append(pid > 0 ? "1" : "0");
        sb.append(" mm_residue=").append("0".equals(cOld.length() == 0 ? "0" : cOld) ? "0" : "1");
        sb.append(" mm_old=").append(safe(cOld.length() == 0 ? "0" : cOld));
        sb.append(" mm_oldlist=").append(safe(cOldList));
        sb.append(" mm_legacy_files=").append(safe(cFiles));
        sb.append(" mm_legacy_list=").append(safe(cFileList));
        sb.append(" mm_legacy_logs=").append(safe(cLogs));
        sb.append(" mm_sh=").append(safe(cSh));
        sb.append(" mm_syn=").append(safe(cSyn));
        sb.append(" mm_port=").append(safe(cPort));
        sb.append(" mm_left=").append(hasFile ? "none" : "none");
        sb.append(" mm_leftall=none");
        sb.append(" mm_live=").append(live);
        sb.append(" mm_why=").append(why);
        sb.append(" mm_delta=").append(delta);
        sb.append(" mm_push=").append(frames);
        sb.append(" mm_age=").append(ageSec());
        sb.append(" mm_base=mgrab");
        sb.append(" mm_ver=mgrab");
        sb.append(" mm_boot=none");
        sb.append(" mm_hint=").append(hint.replace(' ', '_'));
        return sb.toString();
    }

    /** 自检：脚本在位 + 进程存活 + HTTP 出帧，三项逐条给结论。 */
    public static MmRpcDeployer.Result selfTest(Context ctx) {
        MmRpcDeployer.Result r = new MmRpcDeployer.Result();
        r.host = sHost;
        r.rxPort = HTTP_PORT;
        r.autoboot = 0;
        r.needsReboot = false;
        r.bootInstalled = false;
        r.bootBlockGone = true;
        r.ecluster = "none";
        r.stage = "selftest";

        /* beta41：脚本在位的权威判据是 mmlink.sh c 的 sh=1（FTP 可能拒绝 SIZE local/tmp）；
         * 同一次 c 回包里解析 mgpid，省掉一次重复的 30510 短命令（3s 间隔）。 */
        String chk = status();
        boolean hasSh = "1".equals(kv(chk, "sh"));
        long scriptSize = remoteSize(FTP_REMOTE);
        boolean hasFile = hasSh || scriptSize > 0;
        int pid;
        try {
            pid = Integer.parseInt(kv(chk, "mgpid").trim());
        } catch (Throwable t) {
            pid = 0;
        }
        Probe p = probe(1500);

        r.localBytes = assetBytes(ctx) == null ? 0 : assetBytes(ctx).length;
        r.remoteBytes = (int) scriptSize;
        r.filesLeft = hasFile ? 0 : 1;
        r.pushTotal = 1;
        r.pushOk = hasFile ? 1 : 0;
        r.grab = pid > 0 ? "ok" : "none";
        r.boot = "none";
        r.md5Ok = hasFile;
        r.selfcheck = hasFile && pid > 0 && p.ok ? "ok" : (hasFile ? "partial" : "clean");
        r.mapLive = p.ok ? 1 : 0;
        if (!hasFile) {
            r.mapWhy = "no_file";
            r.mapWhyText = "仪表侧未安装 mgrab.sh，需要看图时点「地图部署」";
        } else if (pid <= 0) {
            r.mapWhy = "grab_dead";
            r.mapWhyText = "mgrab 采集进程已退出（脚本在位但没供帧进程），点「仪表地图运行」拉起";
        } else if (!p.ok) {
            r.mapWhy = p.notFound ? "pending" : "push_stalled";
            r.mapWhyText = p.notFound
                    ? "采集进程在跑，frame.jpg 还没出第一帧（等 10 秒再刷新）"
                    : "取帧进程在跑但 HTTP 取不到合法帧（" + safe(p.err) + "）";
        } else {
            r.mapWhy = "none";
            r.mapWhyText = "可显示（mgrab.sh 在位、采集进程在跑、" + p.len + "B 合法帧可取）";
        }
        r.ok = hasFile && pid > 0 && p.ok;
        r.stage = r.selfcheck;
        r.msg = r.mapWhyText;
        r.add("selftest script=" + scriptSize + "B pid=" + pid + " http=" + p.ok + " len=" + p.len);
        return r;
    }
}
