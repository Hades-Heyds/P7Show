package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 仪表小地图取帧链路的部署器（30510 RPC 唯一通道）。
 *
 * <p>链路（技术文档 §4 / §7）：
 * <pre>
 * 车机 App --30510 RPC--> 仪表 root shell
 *   1) 分片 base64 上传 assets/mm/mminstall.sh（自解压：mmgrab.sh + mmboot.sh）
 *   2) 执行 mminstall.sh --host &lt;车机IP&gt; --port 9999 --check
 *      → 落盘 /data/p7assist/probe/{mmgrab.sh,mmboot.sh,mmconf} → setsid 拉起 mmboot.sh
 *   3) 挂开机自启（/data/p7assist/p7boot.sh，其次 /etc/rc.d/rc.local）
 * 仪表 mmgrab.sh --nc--> 车机 9999 被动收帧（App 侧 MiniMapRxService）
 * </pre>
 *
 * <p>仪表不支持 adbd / SITE EXEC / DELE，一切文件操作走 30510。
 */
public final class MmRpcDeployer {

    public static final String TAG = "MmRpcDeployer";

    /** 仪表地址（与 MeterRpc 一致）。 */
    public static final String HOST = MeterRpc.DEFAULT_HOST;

    /** 仪表侧安装目录。 */
    public static final String DIR = "/data/p7assist";
    public static final String PROBE_DIR = DIR + "/probe";
    public static final String LOG_DIR = DIR + "/log";
    public static final String CONF = PROBE_DIR + "/mmconf";
    public static final String BOOT_SH = DIR + "/p7boot.sh";

    /** 开机自启入口 rc.local（mm* 自启行与 SR 自启行常混居于此）。 */
    private static final String RC_LOCAL = "/etc/rc.d/rc.local";

    /**
     * SR 外置开机片段的三个候选路径（p7boot.sh 剥离后 mmboot 调用实际常驻于其中一处）。
     * 清理与回读必须使用同一份清单，否则会出现「剥离 A 处、校验 B 处」的永久残留。
     */
    private static final String BOOT_EXTRA_FILES =
            DIR + "/boot_extra.sh /data/sr/boot_extra.sh " + PROBE_DIR + "/boot_extra.sh";

    /**
     * SR 侧行特征（ERE）。判定「mm 与 SR 混写同一行」的依据：
     * 同一行既含 {@code mmboot/mmgrab} 又含其中任一关键词，即视为混写 —— 该行宁可保留，
     * 也绝不允许为了清零 mm 计数而误删 SR 自启/取数逻辑。
     */
    private static final String SR_ERE = "srstream|srboot|srfwd|sribin|srparse|sr_frame";

    /** 临时分片文件与最终安装包路径。 */
    private static final String TMP_B64 = "/tmp/u.b64";

    /**
     * 安装脚本的<b>正式路径</b>：{@code /data/p7assist/mminstall.sh}。
     *
     * <p>历史实现错误地指向 {@code /data/p7assist/probe/mminstall.sh}，该路径在仪表上并不存在
     * （实测 FTP SIZE = 0），导致每次部署都先报「脚本缺失」再走 base64 重投兜底。
     * 仪表侧真实脚本固定落在 {@link #DIR} 下，此处必须与之对齐。
     */
    private static final String REMOTE_INSTALL = DIR + "/mminstall.sh";

    /** 历史错误路径：仅用于清理遗留副本与兼容探测，禁止作为部署/执行入口。 */
    private static final String LEGACY_INSTALL = PROBE_DIR + "/mminstall.sh";

    /** 通道探活哨兵命令；成功要求回包含 {@link #RPC_OK}。 */
    private static final String RPC_PROBE_CMD = "echo RPC_OK#";
    private static final String RPC_OK = "RPC_OK";

    /** 错误分档：仪表侧缺少安装脚本（可经 FTP 补投）。 */
    public static final String ERR_SCRIPT_MISSING = "ERR_SCRIPT_MISSING";
    /** 错误分档：30510 命令通道无应答（脚本是否存在无从判断，禁止盲目重投）。 */
    public static final String ERR_RPC_NO_REPLY = "ERR_RPC_NO_REPLY";

    /** 自解压包在 assets 中的路径。 */
    private static final String ASSET = "mm/mminstall.sh";

    /**
     * 采集周期（秒，允许小数）。0.2 = 5fps。由上层通过 {@link #setInterval(double)} 调整，
     * 不再在安装命令里写死 --interval 1。
     */
    private static volatile double INTERVAL_SEC = 0.2;

    /** 设置采集周期（秒），钳位 [0.1, 10]。 */
    public static void setInterval(double sec) {
        double v = sec;
        if (v < 0.1) {
            v = 0.1;
        }
        if (v > 10.0) {
            v = 10.0;
        }
        INTERVAL_SEC = v;
    }

    /** 当前采集周期（秒）。 */
    public static double interval() {
        return INTERVAL_SEC;
    }

    private static String intervalArg() {
        double v = INTERVAL_SEC;
        if (Math.abs(v - Math.rint(v)) < 0.0001) {
            return String.valueOf((long) Math.rint(v));
        }
        return String.valueOf(v);
    }

    /** 分片大小（文档 §4.2：单片 1200~1500 字符，片间 sleep 0.3s）。 */
    private static final int CHUNK = 1200;

    /** 车机侧小地图接收端口（文档 §7.1）。 */
    public static final int RX_PORT = MiniMapRxService.PORT;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 最近一次部署结果，供 status() 直接展示。 */
    public static volatile Result lastDeploy;
    public static volatile Result lastRestore;
    public static volatile long lastDeployAt;

    private MmRpcDeployer() {
    }

    /** 部署/还原结果。ok 仅在"上传校验 + 安装判据 + 自启"全部达标时为 true。 */
    public static final class Result {
        public boolean ok;
        public boolean accepted = true;
        public boolean needsReboot = false;
        public boolean bootInstalled;
        public boolean bootBlockGone;
        public boolean md5Ok;
        public String stage = "";
        public String msg = "";
        public String reason = "";
        public String localMd5 = "";
        public String remoteMd5 = "";
        public int localBytes;
        public int remoteBytes;
        public String grab = "none";
        public String boot = "none";
        public String selfcheck = "none";

    /** 回验时 live.jpg 距今秒数（none=未知/无文件）。 */
    public String frameAge = "none";
        public String ecluster = "none";
        public String host = "";
        public int rxPort = RX_PORT;

        /** 清除结果：仪表侧残留的 probe 脚本+log 现场文件数（-1=未回读到）。 */
        public int filesLeft = -1;
        /** 清除结果：p7boot.sh / boot_extra.sh / rc.local 中残留的自启行数（-1=未回读到）。 */
        public int autoboot = -1;
        /**
         * 清除结果：「mm 与 SR 混写同一行」的残留行数。
         *
         * <p>此类行无法在不误删 SR 逻辑的前提下剥离，故对所在文件整文件跳过剥离，
         * 仅作<b>提示字段</b>回显，<b>不参与 ok 判定</b>（否则会永久自锁在 residual）。
         */
        public int mixedLeft = 0;
        /** 清除结果：mminstall.sh --clean 逐项明细（proc、file、log、state_dir、legacy 各类）。 */
        public final List<String> items = new ArrayList<String>();
        public final List<String> log = new ArrayList<String>();

        public void add(String line) {
            if (line == null || line.length() == 0) {
                return;
            }
            log.add(line);
            Log.i(TAG, line);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(768);
            sb.append('{')
              .append("\"ok\":").append(ok).append(',')
              .append("\"accepted\":").append(accepted).append(',')
              .append("\"needs_reboot\":").append(needsReboot).append(',')
              .append("\"need_reboot\":").append(needsReboot).append(',')
              .append("\"boot_installed\":").append(bootInstalled).append(',')
              .append("\"boot_block_gone\":").append(bootBlockGone).append(',')
              .append("\"md5_ok\":").append(md5Ok).append(',')
              .append("\"stage\":\"").append(esc(stage)).append("\",")
              .append("\"msg\":\"").append(esc(msg)).append("\",")
              .append("\"reason\":\"").append(esc(reason)).append("\",")
              .append("\"local_md5\":\"").append(esc(localMd5)).append("\",")
              .append("\"remote_md5\":\"").append(esc(remoteMd5)).append("\",")
              .append("\"local_bytes\":").append(localBytes).append(',')
              .append("\"remote_bytes\":").append(remoteBytes).append(',')
              .append("\"grab\":\"").append(esc(grab)).append("\",")
              .append("\"boot\":\"").append(esc(boot)).append("\",")
              .append("\"selfcheck\":\"").append(esc(selfcheck)).append("\",")
              .append("\"ecluster\":\"").append(esc(ecluster)).append("\",")
              .append("\"host\":\"").append(esc(host)).append("\",")
              .append("\"rx_port\":").append(rxPort).append(',')
              .append("\"files_left\":").append(filesLeft).append(',')
              .append("\"autoboot\":").append(autoboot).append(',')
              .append("\"mixed_left\":").append(mixedLeft).append(',')
              .append("\"items\":").append(itemsJson()).append(',')
              .append("\"files_ok\":").append(ok ? 3 : 0).append(',')
              .append("\"files_total\":3,")
              // 前端 onDeploy 兼容字段：新链路以 p7boot.sh / rc.local 自启，不依赖 /data/sr/srboot.sh，
              // 故 srboot_present 恒为 true，避免前端误报「请先部署 SR」。
              .append("\"srboot_present\":true,")
              .append("\"missing\":").append(missingJson()).append(',')
              .append("\"log\":").append(logJson());
            sb.append('}');
            return sb.toString();
        }

        private String missingJson() {
            StringBuilder sb = new StringBuilder(64);
            sb.append('[');
            boolean first = true;
            if ("none".equals(grab)) {
                sb.append("\"grab\"");
                first = false;
            }
            if (!"ok".equals(selfcheck)) {
                if (!first) {
                    sb.append(',');
                }
                sb.append("\"selfcheck\"");
                first = false;
            }
            if (!bootInstalled) {
                if (!first) {
                    sb.append(',');
                }
                sb.append("\"boot\"");
            }
            sb.append(']');
            return sb.toString();
        }

        private String itemsJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append('[');
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('"').append(esc(items.get(i))).append('"');
            }
            sb.append(']');
            return sb.toString();
        }

        private String logJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append('[');
            int n = Math.min(log.size(), 40);
            int start = log.size() - n;
            for (int i = start; i < log.size(); i++) {
                if (i > start) {
                    sb.append(',');
                }
                sb.append('"').append(esc(log.get(i))).append('"');
            }
            sb.append(']');
            return sb.toString();
        }
    }

    /** 读取 assets 中的自解压安装包。 */
    public static byte[] readInstallAsset(Context ctx) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "readInstallAsset failed: " + t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * 完整部署：上传 → 安装 → 自启。
     *
     * @param ctx    Context
     * @param carIp  车机侧回连 IP（写入 mmconf 的 HOST），为空则自动探测
     * @param rxPort 车机侧接收端口
     */
    public static Result deploy(Context ctx, String carIp, int rxPort) {
        Result r = new Result();
        String ip = (carIp == null || carIp.length() == 0) ? localIp() : carIp;
        r.host = ip;
        r.rxPort = rxPort > 0 ? rxPort : RX_PORT;

        byte[] local = readInstallAsset(ctx);
        if (local == null || local.length == 0) {
            return fail(r, "asset", "asset_missing", "assets/" + ASSET + " 未打包进 APK");
        }
        r.localBytes = local.length;
        r.localMd5 = md5Hex(local);
        r.add("asset bytes=" + local.length + " md5=" + r.localMd5);

        // ---- 1) 通道探活 ----
        // MeterRpc 已改为「不 shutdownOutput + 按帧长读满」，能拿到哨兵即通道可用。
        r.stage = "rpc";
        String probe = MeterRpc.exec(HOST, RPC_PROBE_CMD);
        if (!probe.contains(RPC_OK)) {
            // 通道不通：脚本是否存在无从判断，禁止在此之后做任何 base64 重投。
            return fail(r, "rpc", ERR_RPC_NO_REPLY,
                    "仪表命令通道无响应（30510，raw=" + MeterRpc.lastRawLen + "）"
                            + (MeterRpc.lastError.length() > 0 ? "：" + MeterRpc.lastError : "")
                            + "；请检查车机与仪表 30510 连通性，或断电重启仪表解除 txid 去重");
        }
        r.add("rpc ok");

        // ---- 2) 环境预检 ----
        r.stage = "precheck";
        String pre = MeterRpc.exec(HOST,
                "pidof ECluster; mkdir -p " + PROBE_DIR + " " + LOG_DIR
                        + "; [ -w " + PROBE_DIR + " ] && echo P7OK#");
        r.ecluster = firstField(pre, "ECLUSTER");
        String ecl = MeterRpc.exec(HOST, "E=$(pidof ECluster); [ -z \"$E\" ] && E=none; echo ECLUSTER=$E#");
        r.ecluster = firstField(ecl, "ECLUSTER");
        if (!pre.contains("P7OK")) {
            return fail(r, "precheck", "probe_dir_not_writable",
                    PROBE_DIR + " 不可写（仪表可能未完成开机或 /data 只读）");
        }
        r.add("precheck ok ecluster=" + r.ecluster);

        // ---- 3) 脚本存在性判定（FTP SIZE）+ 按需投送 ----
        // 分档原则：脚本缺失 → ERR_SCRIPT_MISSING（可补投）；通道无应答 → ERR_RPC_NO_REPLY（禁止重投）。
        // 重投只允许发生在「通道已探活通过」之后，即此处之后。
        r.stage = "preflight";
        long remoteSz = remoteScriptSize();
        boolean scriptExists = remoteSz > 0;
        r.add("preflight " + REMOTE_INSTALL + " size=" + remoteSz + (scriptExists ? "（已存在，跳过投送）" : "（缺失）"));
        if (!scriptExists) {
            r.stage = "upload";
            if (!upload(r, local)) {
                // 投送失败：脚本依旧缺失，整体归入 ERR_SCRIPT_MISSING 分档，前端提示走 FTP 补投。
                String detail = r.msg == null ? "" : r.msg;
                r.ok = false;
                r.reason = ERR_SCRIPT_MISSING;
                r.msg = "仪表侧缺少安装脚本 " + REMOTE_INSTALL + "，自动投送失败："
                        + (detail.length() > 0 ? detail : "upload_failed")
                        + "；请先经 FTP 2221 投送该脚本后重试";
                return r;
            }
        }

        // ---- 3b) 安装前状态闸门 ----
        // --status 只读、可重试；--host/--port 会重写 mmconf 并重启 mmgrab，属带副作用命令，
        // 必须先经 --status 判定当前状态与本次目标是否一致，禁止盲目重复下发。
        r.stage = "status_gate";
        String preSt = execStatus(r, 2);
        boolean preOk = preSt.contains("ok=1");
        String preGrab = sfield(preSt, "grab");
        String preHost = sfield(preSt, "host");
        boolean hostMatch = preHost.length() == 0 || preHost.equals(ip);
        boolean already = preOk && preGrab.length() > 0 && !"none".equals(preGrab) && hostMatch;
        r.add("status_gate ok=" + preOk + " grab=" + (preGrab.length() == 0 ? "none" : preGrab)
                + " host=" + (preHost.length() == 0 ? "-" : preHost) + " target=" + ip
                + " → " + (already ? "已在跑且目标一致，跳过安装" : "需安装"));

        // ---- 4) 安装并拉起（本步带副作用：重写 mmconf、重启 mmgrab）----
        r.stage = "install";
        String grab;
        String boot;
        String selfcheck;
        if (already) {
            grab = preGrab;
            boot = sfield(pre, "boot");
            selfcheck = "ok";
            r.add("install| 跳过（--status 已确认在跑且 host 一致），不重复下发带副作用的 --host/--port");
            r.grab = grab;
            r.boot = boot.length() == 0 ? "none" : boot;
            r.selfcheck = selfcheck;
            String preEcl = sfield(pre, "ecluster");
            if (preEcl.length() > 0) {
                r.ecluster = preEcl;
            }
        } else {
            // --check（抓一帧自检）已从安装命令里摘掉：安装只做落盘 + 拉起，
            // 自检改由下面的独立 --status 回验承担，避免 relocate 抖动把 60s 超时打穿。
            String installCmd = "sh " + REMOTE_INSTALL + " --host " + ip + " --port " + r.rxPort
                    + " --interval " + intervalArg() + " --hb 5 2>&1; echo MM_INSTALL_END#";
            String out = MeterRpc.exec(HOST, installCmd, 90000, MeterRpc.CONNECT_TIMEOUT_MS);
            for (String line : splitLines(out)) {
                r.add("install| " + line);
            }
            if (MeterRpc.isPartial() && !out.contains("INSTALL done")) {
                // 不自动重试：半截回显说明通道或仪表侧繁忙，盲重试等于重复执行 --host/--port。
                return fail(r, "install", "timeout_partial",
                        "安装回显不完整（30510 读超时，已丢弃半截输出不做解析）；仪表可能已部分落盘，"
                                + "请勿直接重试安装，先查 --status 或先清除链路再判定");
            }
            if (out.contains("ok=0")) {
                String reason = sfield(out, "reason");
                return fail(r, "install", reason.length() == 0 ? "install_failed" : reason,
                        "安装脚本返回失败：" + (reason.length() == 0 ? lineOf(out) : reason));
            }
            grab = sfield(out, "grab");
            boot = sfield(out, "boot");
            selfcheck = sfield(out, "selfcheck");
            String ecluster = sfield(out, "ecluster");
            r.grab = grab.length() == 0 ? "none" : grab;
            r.boot = boot.length() == 0 ? "none" : boot;
            r.selfcheck = selfcheck.length() == 0 ? "none" : selfcheck;
            if (ecluster.length() > 0) {
                r.ecluster = ecluster;
            }
            if (!out.contains("ok=1")) {
                return fail(r, "install", "install_no_ok",
                        "安装脚本无 ok=1 输出（可能超时或被中断）；请先查 --status 再决定是否重试");
            }
            if ("none".equals(r.grab)) {
                return fail(r, "install", "grab_not_running",
                        "mmgrab.sh 未拉起（pid=none），检查 /data/p7assist/log/mmboot.log");
            }
            r.add("install ok grab=" + r.grab + " boot=" + r.boot + " selfcheck=" + r.selfcheck);
        }


        // ---- 4b) 独立回验：安装完成后单独一次 exec 拉 --status（异步补验，不占安装超时） ----
        r.stage = "verify";
        String st = MeterRpc.exec(HOST,
                "if [ -f " + REMOTE_INSTALL + " ]; then sh " + REMOTE_INSTALL + " --status 2>&1; "
                        + "else echo STATUS_MISSING#; fi", 20000, MeterRpc.CONNECT_TIMEOUT_MS);
        boolean verifyPartial = MeterRpc.isPartial();
        if (verifyPartial && !st.contains("STATUS ok=1")) {
            // 超时半截输出不可信：不解析、不据此判 ok，交由终态给出 timeout_partial
            r.add("verify| 输出不完整（30510 读超时），已丢弃半截回显不做解析");
        } else {
            for (String line : splitLines(st)) {
                r.add("verify| " + line);
            }
        }
        if (st.contains("STATUS ok=1")) {
            String vGrab = sfield(st, "grab");
            String vBoot = sfield(st, "boot");
            String vAge = sfield(st, "age");
            String vBase = sfield(st, "base");
            r.frameAge = vAge.length() == 0 ? "none" : vAge;
            if (vGrab.length() > 0) {
                r.grab = vGrab;
            }
            if (vBoot.length() > 0) {
                r.boot = vBoot;
            }
            // 回验判据：mmgrab 在跑即认为自检通过；帧龄（live.jpg 距今秒数）只做提示，
            // 因为静默画面在 HB 心跳下本来就可能十几秒不出新帧。
            r.selfcheck = "none".equals(r.grab) ? "none" : "ok";
            r.add("verify ok grab=" + r.grab + " boot=" + r.boot + " age=" + r.frameAge
                    + " base=" + vBase);
        } else {
            r.selfcheck = "none";
            r.add("verify status_missing（--status 无回显，仅以安装回显为准）");
        }

        // ---- 5) 开机自启 ----
        r.stage = "boot";
        boolean bootOk = installBoot(r);
        r.bootInstalled = bootOk;
        if (!bootOk) {
            r.add("boot| 自启未写入（p7boot.sh 与 rc.local 均不可写），本次已拉起，重启后需重新部署");
        }

        // 部署判据（文档第 10 章）：ok=1 + grab 非 none + selfcheck=ok
        r.stage = "done";
        r.needsReboot = !bootOk;
        boolean grabOk = !"none".equals(r.grab);
        boolean selfOk = "ok".equals(r.selfcheck);
        r.ok = grabOk && selfOk;
        if (!selfOk) {
            if (verifyPartial && "none".equals(r.selfcheck)) {
                r.reason = "timeout_partial";
                r.msg = "脚本已安装、进程状态 grab=" + r.grab + "，但回验 --status 读超时（20s），半截输出不做解析；"
                        + "请稍后重试部署或点「清除」后重装";
            } else {
                r.reason = "selfcheck_failed";
                r.msg = "脚本已安装、进程状态 grab=" + r.grab + "，但仪表侧自检未通过（selfcheck="
                        + r.selfcheck + "），取帧未验证；检查仪表 /data/p7assist/log/mmgrab.out.log";
            }
        } else {
            if (!bootOk) {
                r.msg = "小地图链路已就绪（grab=" + r.grab + "，自检 " + r.selfcheck + "），回连 "
                        + ip + ":" + r.rxPort + "；但开机自启未写入，仪表重启后需重新部署";
            } else {
                r.msg = "小地图链路已就绪：脚本 " + PROBE_DIR + "，回连 " + ip + ":" + r.rxPort
                        + "，自检 " + r.selfcheck + "，开机自启已挂";
            }
        }
        lastDeploy = r;
        lastDeployAt = System.currentTimeMillis();
        return r;
    }

    /**
     * 用 FTP SIZE 探测仪表侧安装脚本是否存在（独立于 30510 通道，FTP 只读不写）。
     *
     * <p>目的：把「脚本缺失」与「通道无应答」两类故障分开——前者可经 FTP 补投，
     * 后者禁止任何盲目重投。
     *
     * @return 远程字节数；不存在（FTP 回 550）或探测失败返回 -1
     */
    /**
     * 执行 {@code mminstall.sh --status}（只读，可重试）。
     *
     * <p>与 {@code --host/--port} 不同，--status 不改变仪表任何状态，因此允许在无有效回显时重试；
     * 命中 {@code ok=} 即返回，避免无意义的重复下发。
     */
    private static String execStatus(Result r, int maxTry) {
        String last = "";
        for (int n = 1; n <= Math.max(1, maxTry); n++) {
            last = MeterRpc.exec(HOST,
                    "if [ -f " + REMOTE_INSTALL + " ]; then sh " + REMOTE_INSTALL + " --status 2>&1; "
                            + "elif [ -f " + LEGACY_INSTALL + " ]; then sh " + LEGACY_INSTALL + " --status 2>&1; "
                            + "else echo STATUS_SCRIPT_MISSING#; fi", 20000, MeterRpc.CONNECT_TIMEOUT_MS);
            for (String line : splitLines(last)) {
                r.add("status" + n + "| " + line);
            }
            if (last.contains("ok=")) {
                return last;
            }
            if (last.contains("STATUS_SCRIPT_MISSING")) {
                r.add("status" + n + " 脚本缺失：" + REMOTE_INSTALL + " 与 " + LEGACY_INSTALL + " 均不存在");
                break;
            }
            r.add("status" + n + " 重试：无有效回显（"
                    + (MeterRpc.isPartial() ? "读超时半截，已丢弃" : "空回包") + "）");
        }
        return last;
    }

    private static long remoteScriptSize() {
        FtpChannel ftp = new FtpChannel();
        try {
            ftp.open(6000);
            long n = ftp.size(REMOTE_INSTALL);
            Log.i(TAG, "ftp size " + REMOTE_INSTALL + " = " + n);
            return n;
        } catch (Throwable t) {
            Log.w(TAG, "ftp size probe failed: " + t);
            return -1L;
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
                // 忽略关闭异常
            }
        }
    }

    private static boolean upload(Result r, byte[] local) {
        String b64 = base64(local);
        int total = b64.length();
        int chunks = (total + CHUNK - 1) / CHUNK;
        r.add("upload chunk=" + CHUNK + " total=" + total + " chunks=" + chunks);

        if (!MeterRpc.exec(HOST, "rm -f " + TMP_B64 + " && echo CLEAN#").contains("CLEAN")) {
            fail(r, "upload", "clean_failed", "无法清理临时分片 " + TMP_B64);
            return false;
        }
        for (int i = 0; i < chunks; i++) {
            int from = i * CHUNK;
            int to = Math.min(total, from + CHUNK);
            String part = b64.substring(from, to);
            String cmd = "printf '%s' '" + part + "' >> " + TMP_B64 + "; echo C" + i + "#";
            String res = MeterRpc.exec(HOST, cmd);
            if (!res.contains("C" + i)) {
                fail(r, "upload", "chunk_failed", "第 " + (i + 1) + "/" + chunks + " 片上传失败");
                return false;
            }
            if (i % 4 == 3) {
                sleep(300L); // 片间节流，避免仪表 shell 丢字节
            }
        }

        String dec = MeterRpc.exec(HOST,
                "base64 -d " + TMP_B64 + " > " + REMOTE_INSTALL
                        + " 2>/dev/null && chmod 755 " + REMOTE_INSTALL + " && echo DECODED#");
        if (!dec.contains("DECODED")) {
            fail(r, "upload", "decode_failed", "仪表 base64 解码失败（可能分片截断）");
            return false;
        }

        String szRaw = MeterRpc.exec(HOST, "wc -c < " + REMOTE_INSTALL + "; echo SZ#");
        int remoteSize = parseInt(firstInt(szRaw));
        r.remoteBytes = remoteSize;
        if (remoteSize != local.length) {
            fail(r, "upload", "size_mismatch",
                    "落盘大小不一致 本地 " + local.length + "B / 仪表 " + remoteSize + "B");
            return false;
        }

        String mdRaw = MeterRpc.exec(HOST, "md5sum " + REMOTE_INSTALL + "; echo MD5END#");
        String remoteMd5 = firstToken(mdRaw);
        r.remoteMd5 = remoteMd5;
        r.md5Ok = remoteMd5.length() > 0 && remoteMd5.equalsIgnoreCase(r.localMd5);
        if (!r.md5Ok) {
            fail(r, "upload", "md5_mismatch",
                    "MD5 不一致 本地 " + r.localMd5 + " / 仪表 " + remoteMd5);
            return false;
        }

        String syn = MeterRpc.exec(HOST, "sh -n " + REMOTE_INSTALL + " && echo SYNTAX_OK#");
        if (!syn.contains("SYNTAX_OK")) {
            fail(r, "upload", "syntax_error", "安装包语法校验未通过");
            return false;
        }
        r.add("upload ok bytes=" + remoteSize + " md5=" + remoteMd5);
        return true;
    }

    /** 把拉起命令追加到 p7boot.sh（首选）与 rc.local（兜底），并回读校验。 */
    private static boolean installBoot(Result r) {
        String mark = "# >>> mmboot >>>";
        String line = "mkdir -p " + LOG_DIR + "; [ -f " + PROBE_DIR
                + "/mmboot.sh ] && sh " + PROBE_DIR + "/mmboot.sh >>" + LOG_DIR + "/mmboot.boot.log 2>&1 &";

        String cmd = "B=" + BOOT_SH
                + "; if [ -f \"$B\" ]; then "
                + "  if grep -q 'probe/mmboot.sh' \"$B\" 2>/dev/null; then echo BOOT_ALREADY#; "
                + "  else cp \"$B\" \"$B.bak_mm\" 2>/dev/null; "
                + "       printf '\\n" + mark + "\\n" + line + "\\n' >> \"$B\"; echo BOOT_WROTE#; fi; "
                + "else echo BOOT_MISSING#; fi";
        String out = MeterRpc.exec(HOST, cmd);
        r.add("boot| p7boot: " + lineOf(out));

        boolean p7 = out.contains("BOOT_WROTE") || out.contains("BOOT_ALREADY");
        if (p7) {
            String verify = MeterRpc.exec(HOST,
                    "grep -c 'probe/mmboot.sh' " + BOOT_SH + "; echo GVER#");
            int cnt = parseInt(firstInt(verify));
            r.add("boot| p7boot verify count=" + cnt);
            p7 = cnt > 0;
        }

        boolean rc = false;
        String rcCmd = "mount -o remount,rw / 2>/dev/null; F=/etc/rc.d/rc.local; "
                + "if [ -f \"$F\" ]; then "
                + "  if grep -q 'probe/mmboot.sh' \"$F\" 2>/dev/null; then echo RC_ALREADY#; "
                + "  else printf '\\n[ -f " + PROBE_DIR + "/mmboot.sh ] && sh " + PROBE_DIR
                + "/mmboot.sh >>" + LOG_DIR + "/mmboot.boot.log 2>&1 &\\n' >> \"$F\" && echo RC_WROTE#; fi; "
                + "fi";
        String rcOut = MeterRpc.exec(HOST, rcCmd);
        rc = rcOut.contains("RC_WROTE") || rcOut.contains("RC_ALREADY");
        r.add("boot| rc.local: " + lineOf(rcOut));

        return p7 || rc;
    }

    /**
     * 清除链路：走 {@code mminstall.sh --clean}，逐项回显并回读确认。
     *
     * <p>与 {@link #uninstall(Context)} 的区别：clear 优先用安装包自带的 --clean 分支
     * （它会逐项 echo CLEAN ...），脚本缺失时退化为内联等价清理；两者都做残留回读。
     */
    public static Result clear(Context ctx) {
        Result r = new Result();
        r.stage = "clear";
        String ip = localIp();

        String probe = MeterRpc.exec(HOST, RPC_PROBE_CMD);
        if (!probe.contains(RPC_OK)) {
            return fail(r, "rpc", ERR_RPC_NO_REPLY,
                    "仪表命令通道无响应（30510，raw=" + MeterRpc.lastRawLen + "），无法清除，需仪表在线");
        }

        // --clean 与部署使用同一正式路径，避免再次出现「路径写错 → 永远走兜底」的隐性故障。
        String out = MeterRpc.exec(HOST,
                "if [ -f " + REMOTE_INSTALL + " ]; then sh " + REMOTE_INSTALL + " --clean 2>&1; "
                        + "elif [ -f " + LEGACY_INSTALL + " ]; then sh " + LEGACY_INSTALL + " --clean 2>&1; "
                        + "else echo CLEAN_SCRIPT_MISSING#; fi", 45000, MeterRpc.CONNECT_TIMEOUT_MS);
        for (String line : splitLines(out)) {
            r.add("clean| " + line);
        }
        parseCleanItems(r, out);
        boolean scriptMissing = out.contains("CLEAN_SCRIPT_MISSING");

        if (scriptMissing || !out.contains("ok=1 action=clean")) {
            // 兜底：脚本缺失/半途中断时仍能收敛，只做「停进程 + 删文件」。
            // 自启行剥离一律交给 stripBootMm()，避免两套剥离口径互相打脸。
            String clean = MeterRpc.exec(HOST,
                    "for p in $(ps 2>/dev/null | grep -F " + PROBE_DIR + "/mm | grep -v grep | awk '{print $1}'); "
                            + "do kill -9 $p 2>/dev/null; done; sleep 1; "
                            + "rm -f " + PROBE_DIR + "/mmgrab.sh " + PROBE_DIR + "/mmboot.sh "
                            + PROBE_DIR + "/mmconf " + PROBE_DIR + "/mminstall.sh; "
                            + "rm -f " + LOG_DIR + "/base.txt " + LOG_DIR + "/live.jpg " + LOG_DIR + "/push.log; "
                            + "rm -rf /tmp/mm_state; "
                            + "echo CLEAN_FALLBACK_DONE#", 45000, MeterRpc.CONNECT_TIMEOUT_MS);
            r.add("fallback| " + lineOf(clean));
        }

        // 自启行剥离（核心修复）：回读统计一直包含 boot_extra.sh(extraLines) 与 rc.local(rcLines)，
        // 但清理动作此前从未真正剥离这两处，只要 boot_extra.sh 存在 mm* 调用就会永久
        // ok=false reason=residual（一键还原必失败的自锁）。此处逐文件安全剥离。
        stripBootMm(r);

        // 回读确认：六项一致校验（procs / p7boot.sh / boot_extra.sh / rc.local / probe 文件 / log 文件）。
        // boot_extra.sh 与 rc.local 中的「mm 与 SR 混写行」不计入 ok，仅作提示字段。
        String state = MeterRpc.exec(HOST, verifyStateCmd(), 30000, MeterRpc.CONNECT_TIMEOUT_MS);
        int[] v = parseCleanVerify(state);
        int procs = v[0];
        int bootLines = v[1];
        int extraLines = v[2];
        int rcLines = v[3];
        int files = v[6];
        int logs = v[7];
        r.mixedLeft = v[4] + v[5];
        r.bootBlockGone = bootLines == 0 && extraLines == 0 && rcLines == 0;
        r.add("verify procs=" + procs + " boot_lines=" + bootLines + " boot_extra_lines=" + extraLines
                + " rc_local_lines=" + rcLines + " mixed_skip=" + r.mixedLeft
                + " probe_files=" + files + " log_files=" + logs);
        boolean full = v[8] >= 8;
        r.ok = full && procs == 0 && bootLines == 0 && extraLines == 0 && rcLines == 0 && files == 0 && logs == 0;
        r.reason = r.ok ? "" : (full ? "residual" : "verify_incomplete");
        r.filesLeft = files;
        r.autoboot = bootLines + extraLines + rcLines;
        r.add("CLEAN_SUMMARY ok=" + r.ok + " verify_lines=" + v[8] + " files_left=" + r.filesLeft + " autoboot=" + r.autoboot
                + " mixed_left=" + r.mixedLeft + " grab=" + r.grab + " boot=" + r.boot + " log_files=" + logs);
        String mixedNote = r.mixedLeft > 0
                ? "；另有 " + r.mixedLeft + " 行 mm* 与 SR 混写、无法安全剥离，已保留（不影响链路清理）"
                : "";
        r.msg = r.ok
                ? "链路已清除：mmgrab/mmboot 进程已停，probe 脚本与 log 现场（base.txt/live.jpg/push.log）已删，"
                        + "开机自启三处（p7boot.sh / boot_extra.sh / rc.local）均无残留" + mixedNote
                : "清除不完整（procs=" + procs + " probe_files=" + files + " log_files=" + logs
                        + " boot_lines=" + bootLines + " boot_extra=" + extraLines + " rc_local=" + rcLines
                        + "），请重试或检查仪表权限" + mixedNote;
        r.host = ip;
        lastRestore = r;
        return r;
    }

    /**
     * 安全剥离三处开机自启文件中的 mm* 行（{@link #clear(Context)} 与 {@link #uninstall(Context)} 共用）。
     *
     * <p>修复的缺陷：回读统计一直包含 boot_extra.sh(extraLines) 与 rc.local(rcLines)，
     * 但清理动作从未真正剥离这两处，只要 boot_extra.sh 存在 mmboot/mmgrab 调用，
     * 一键还原就会永久停在 {@code ok=false reason=residual}。
     *
     * <p>每个文件独立执行，安全边界：
     * <ul>
     *   <li>剥离前先读原文，统计 SR 行数 s0、mm 行数 m0、混写行数 mixed；</li>
     *   <li>存在「mm* 与 SR 关键词同行」的混写行 → 整文件跳过剥离（skip_mixed），绝不误删 srstream 等 SR 行；</li>
     *   <li>只删除同时满足「含 mmboot/mmgrab」且「不含任何 SR 关键词」的行；</li>
     *   <li>剥离后回读核对 s1 == s0 且 m1 == 0，任一不符立即从备份回滚原文件（rollback）。</li>
     * </ul>
     */
    private static void stripBootMm(Result r) {
        String[] targets = new String[]{
                BOOT_SH, DIR + "/boot_extra.sh", "/data/sr/boot_extra.sh", PROBE_DIR + "/boot_extra.sh", RC_LOCAL
        };
        for (String path : targets) {
            String out = MeterRpc.exec(HOST, stripMmCmd(path), 30000, MeterRpc.CONNECT_TIMEOUT_MS);
            String line = "";
            for (String s : splitLines(out)) {
                if (s.indexOf("MMSTRIP file=") >= 0) {
                    line = s;
                    break;
                }
            }
            if (line.length() == 0) {
                r.add("strip| " + path + " 无回显（raw=" + MeterRpc.lastRawLen + "）");
                continue;
            }
            r.add("strip| " + line);
            if (line.indexOf("act=skip_mixed") >= 0) {
                r.add("strip| " + path + " 存在 mm* 与 SR 混写行，已跳过剥离（仅提示，不计入 ok）");
            } else if (line.indexOf("act=rollback") >= 0 || line.indexOf("act=write_fail") >= 0
                    || line.indexOf("act=backup_fail") >= 0) {
                r.add("strip| " + path + " 剥离未生效，已回滚原文件（残留将由回读判据体现）");
            }
        }
    }

    /**
     * 单个文件的安全剥离命令（一文件一条 RPC，避免命令过长被仪表端截断）。
     *
     * <p>输出一行 {@code MMSTRIP file=.. s0=.. m0=.. mixed=.. act=..}：{@code none} 无 mm 行、
     * {@code absent} 文件不存在、{@code skip_mixed} 混写跳过、{@code strip} 剥离成功、
     * {@code rollback} 回读核对不符已回滚、{@code write_fail/backup_fail} 异常。
     */
    private static String stripMmCmd(String path) {
        StringBuilder c = new StringBuilder(1024);
        c.append("SRE='").append(SR_ERE).append("'; F=").append(path).append("; ");
        c.append("if [ ! -f \"$F\" ]; then echo \"MMSTRIP file=$F act=absent#\"; exit 0; fi; ");
        c.append("S0=$(grep -c -E \"$SRE\" \"$F\" 2>/dev/null); ");
        c.append("M0=$(grep -c -e mmboot -e mmgrab \"$F\" 2>/dev/null); ");
        c.append("X0=$(grep -e mmboot -e mmgrab \"$F\" 2>/dev/null | grep -c -E \"$SRE\"); ");
        c.append("[ -z \"$S0\" ] && S0=0; [ -z \"$M0\" ] && M0=0; [ -z \"$X0\" ] && X0=0; ");
        c.append("if [ \"$M0\" = \"0\" ]; then echo \"MMSTRIP file=$F s0=$S0 m0=0 mixed=0 act=none#\"; exit 0; fi; ");
        c.append("if [ \"$X0\" != \"0\" ]; then echo \"MMSTRIP file=$F s0=$S0 m0=$M0 mixed=$X0 act=skip_mixed#\"; exit 0; fi; ");
        c.append("BK=/tmp/mms_$$.bak; NW=/tmp/mms_$$.new; ");
        c.append("cp -f \"$F\" \"$BK\" 2>/dev/null || { echo \"MMSTRIP file=$F act=backup_fail#\"; exit 0; }; ");
        c.append("awk -v re=\"$SRE\" '{ if ((index($0,\"mmboot\")>0 || index($0,\"mmgrab\")>0) && $0 !~ re) next; print }' ");
        c.append("\"$F\" > \"$NW\" 2>/dev/null; ");
        c.append("S1=$(grep -c -E \"$SRE\" \"$NW\" 2>/dev/null); ");
        c.append("M1=$(grep -c -e mmboot -e mmgrab \"$NW\" 2>/dev/null); ");
        c.append("[ -z \"$S1\" ] && S1=0; [ -z \"$M1\" ] && M1=0; ");
        c.append("if [ \"$S1\" = \"$S0\" ] && [ \"$M1\" = \"0\" ]; then ");
        c.append("if cat \"$NW\" > \"$F\" 2>/dev/null; then ");
        c.append("echo \"MMSTRIP file=$F s0=$S0 s1=$S1 m0=$M0 m1=0 act=strip#\"; ");
        c.append("else cat \"$BK\" > \"$F\" 2>/dev/null; ");
        c.append("echo \"MMSTRIP file=$F s0=$S0 s1=$S1 m0=$M0 m1=$M1 act=write_fail#\"; fi; ");
        c.append("else echo \"MMSTRIP file=$F s0=$S0 s1=$S1 m0=$M0 m1=$M1 act=rollback#\"; fi; ");
        c.append("rm -f \"$BK\" \"$NW\"; echo MMSTRIP_END#");
        return c.toString();
    }

    /**
     * 六项回读 + 混写提示的统计命令，行序与 {@link #parseCleanVerify(String)} 严格对应。
     *
     * <p>参与 ok 判定的 mm 行一律排除「与 SR 混写」的行（{@code grep -v -E SR_ERE}）；
     * 混写行单独统计为提示字段，避免可有可无的残留把清理结果永久压成 residual。
     */
    private static String verifyStateCmd() {
        StringBuilder c = new StringBuilder(896);
        c.append("ps 2>/dev/null | grep -F " + PROBE_DIR + "/mm | grep -v grep | wc -l; ");
        c.append("cat " + BOOT_SH + " 2>/dev/null | grep -e mmboot -e mmgrab | grep -v -E '" + SR_ERE + "' | wc -l; ");
        c.append("cat " + BOOT_EXTRA_FILES + " 2>/dev/null | grep -e mmboot -e mmgrab | grep -v -E '" + SR_ERE + "' | wc -l; ");
        c.append("cat " + RC_LOCAL + " 2>/dev/null | grep -e mmboot -e mmgrab | grep -v -E '" + SR_ERE + "' | wc -l; ");
        c.append("cat " + BOOT_SH + " " + BOOT_EXTRA_FILES + " 2>/dev/null | grep -e mmboot -e mmgrab | grep -E '" + SR_ERE + "' | wc -l; ");
        c.append("cat " + RC_LOCAL + " 2>/dev/null | grep -e mmboot -e mmgrab | grep -E '" + SR_ERE + "' | wc -l; ");
        c.append("ls " + PROBE_DIR + "/mmgrab.sh " + PROBE_DIR + "/mmboot.sh " + PROBE_DIR + "/mmconf 2>/dev/null | wc -l; ");
        c.append("ls " + LOG_DIR + "/base.txt " + LOG_DIR + "/live.jpg " + LOG_DIR + "/push.log 2>/dev/null | wc -l;");
        return c.toString();
    }

    /**
     * 解析 {@link #verifyStateCmd()} 的 8 行输出。
     *
     * @return 长度 8 的数组：{@code [procs, bootLines, extraLines, rcLines, mixedBootExtra, mixedRc, files, logs]}
     */
    private static int[] parseCleanVerify(String state) {
        int[] v = new int[9];
        String[] lines = splitLines(state).toArray(new String[0]);
        for (int i = 0; i < 8 && i < lines.length; i++) {
            v[i] = parseInt(firstInt(lines[i]));
        }
        // 第 9 位记录实际回读行数：不足 8 行说明统计命令未完整执行，
        // 一律不判 ok（否则缺行会被当成「残留为 0」而误报清除成功）。
        v[8] = lines.length;
        return v;
    }

    /**
     * 清除仪表侧本链路全部落地物（新版入口，语义与 {@link #clear(Context)} 一致）。
     *
     * <p>执行 {@code sh /data/p7assist/mminstall.sh --clean}（路径取自常量 {@code REMOTE_INSTALL}，
     * 不再使用 probe 子目录下的旧路径），解析其
     * {@code CLEAN item ...} 逐项明细与 {@code CLEAN verify grab=.. boot=.. files_left=.. autoboot=..}
     * 汇总行，最终返回结构化结果：{@code ok / files_left / autoboot / grab / boot / items / log}。
     * 脚本缺失或未返回 {@code ok=1 action=clean} 时退化为内联等价清理，并一律以回读结果判定。
     */
    public static Result cleanAll(Context ctx) {
        Result r = clear(ctx);
        r.stage = "clean_all";
        r.add("cleanAll done ok=" + r.ok + " reason=" + r.reason);
        return r;
    }

    /**
     * 解析 mminstall.sh --clean 的逐项回显。
     *
     * <p>明细行格式：{@code CLEAN item proc_mmboot gone} / {@code CLEAN item file_mmgrab.sh gone} /
     * {@code CLEAN item log_live.jpg gone} / {@code CLEAN item state_dir gone} /
     * {@code CLEAN item legacy_xxx gone}；汇总行格式：
     * {@code CLEAN verify grab=none boot=none files_left=0 autoboot=0}。
     */
    private static void parseCleanItems(Result r, String out) {
        if (out == null || out.length() == 0) {
            return;
        }
        final String mark = "CLEAN item ";
        for (String line : splitLines(out)) {
            int i = line.indexOf(mark);
            if (i >= 0) {
                String item = line.substring(i + mark.length()).trim();
                if (item.length() > 0) {
                    r.items.add(item);
                }
            }
        }
        String sGrab = sfield(out, "grab");
        String sBoot = sfield(out, "boot");
        if (sGrab.length() > 0) {
            r.grab = sGrab;
        }
        if (sBoot.length() > 0) {
            r.boot = sBoot;
        }
        String sLeft = sfield(out, "files_left");
        if (sLeft.length() > 0) {
            r.filesLeft = parseInt(sLeft);
        }
        String sAuto = sfield(out, "autoboot");
        if (sAuto.length() > 0) {
            r.autoboot = parseInt(sAuto);
        }
    }

    /** 停进程 + 删脚本 + 剥离自启行。 */
    public static Result uninstall(Context ctx) {
        Result r = new Result();
        r.stage = "uninstall";
        String ip = localIp();

        String probe = MeterRpc.exec(HOST, RPC_PROBE_CMD);
        if (!probe.contains(RPC_OK)) {
            // 错误码必须用常量：前端 mmErrText() 按 ERR_RPC_NO_REPLY 分档出文案，字面量会导致兜底成通用提示。
            return fail(r, "rpc", ERR_RPC_NO_REPLY,
                    "30510 不可用，无法还原（仪表需在线，raw=" + MeterRpc.lastRawLen + "）");
        }

        String out = MeterRpc.exec(HOST,
                "if [ -f " + REMOTE_INSTALL + " ]; then sh " + REMOTE_INSTALL + " --uninstall 2>&1; "
                        + "else echo UNINSTALL_SCRIPT_MISSING#; fi", 45000, MeterRpc.CONNECT_TIMEOUT_MS);
        for (String line : splitLines(out)) {
            r.add("uninstall| " + line);
        }

        // 兜底：停进程 + 删脚本（脚本缺失/半途中断时仍能收敛），自启行剥离交给 stripBootMm()。
        String clean = MeterRpc.exec(HOST,
                "for p in $(ps 2>/dev/null | grep -F " + PROBE_DIR + "/mm | grep -v grep | awk '{print $1}'); do kill -9 $p 2>/dev/null; done; "
                        + "sleep 1; "
                        + "rm -f " + PROBE_DIR + "/mmgrab.sh " + PROBE_DIR + "/mmboot.sh " + PROBE_DIR + "/mmconf " + PROBE_DIR + "/mminstall.sh; "
                        + "rm -f /data/sr/mmframe.sh /data/sr/mmstream.sh /data/sr/mmstream.pid; "
                        + "echo CLEAN_DONE#", 45000, MeterRpc.CONNECT_TIMEOUT_MS);
        r.add("cleanup| " + lineOf(clean));

        // 与 clear() 完全对齐：三处自启文件统一安全剥离（含 boot_extra.sh 与 rc.local）
        stripBootMm(r);

        // 判据与 clear() 六项一致（procs / bootLines / extraLines / rcLines / files / logs），
        // 避免出现「一键还原说成功、一键清除说残留」的口径分裂。
        String state = MeterRpc.exec(HOST, verifyStateCmd(), 30000, MeterRpc.CONNECT_TIMEOUT_MS);
        int[] v = parseCleanVerify(state);
        int procs = v[0];
        int bootLines = v[1];
        int extraLines = v[2];
        int rcLines = v[3];
        int files = v[6];
        int logs = v[7];
        r.mixedLeft = v[4] + v[5];
        r.bootBlockGone = bootLines == 0 && extraLines == 0 && rcLines == 0;
        r.filesLeft = files;
        r.autoboot = bootLines + extraLines + rcLines;
        r.add("verify procs=" + procs + " boot_lines=" + bootLines + " boot_extra_lines=" + extraLines
                + " rc_local_lines=" + rcLines + " mixed_skip=" + r.mixedLeft
                + " probe_files=" + files + " log_files=" + logs);
        boolean full = v[8] >= 8;
        r.ok = full && procs == 0 && bootLines == 0 && extraLines == 0 && rcLines == 0 && files == 0 && logs == 0;
        r.reason = r.ok ? "" : (full ? "residual" : "verify_incomplete");
        String mixedNote = r.mixedLeft > 0
                ? "；另有 " + r.mixedLeft + " 行 mm* 与 SR 混写、无法安全剥离，已保留（不影响链路还原）"
                : "";
        r.msg = r.ok
                ? "小地图链路已还原：进程已停、脚本已删、三处自启行（p7boot.sh / boot_extra.sh / rc.local）已剥离" + mixedNote
                : "还原不完整（procs=" + procs + " probe_files=" + files + " log_files=" + logs
                        + " boot_lines=" + bootLines + " boot_extra=" + extraLines + " rc_local=" + rcLines
                        + "），请重试" + mixedNote;
        r.host = ip;
        lastRestore = r;
        return r;
    }

    /** 只还原小地图（供 SR 一键还原的 scenario=mm 复用）。 */
    public static Result uninstallQuiet(Context ctx) {
        try {
            return uninstall(ctx);
        } catch (Throwable t) {
            Result r = new Result();
            r.ok = false;
            r.msg = "小地图还原异常：" + t;
            return r;
        }
    }

    /** 仪表侧链路状态（脚本 --status 输出原文）。 */
    public static String statusText() {
        String out = MeterRpc.exec(HOST,
                "if [ -f " + REMOTE_INSTALL + " ]; then sh " + REMOTE_INSTALL + " --status 2>&1; "
                        + "else echo STATUS ok=0 reason=not_installed; "
                        + "ls " + PROBE_DIR + " 2>/dev/null | tr '\\n' ' '; echo; fi",
                20000, MeterRpc.CONNECT_TIMEOUT_MS);
        return out == null ? "" : out;
    }

    /** 单帧自检：仪表侧立即抓一帧并回传大小/MD5（验证 root 读写 mem 正常）。 */
    public static Result selfTest(Context ctx) {
        Result r = new Result();
        r.stage = "selfcheck";
        String ip = localIp();
        r.host = ip;
        String out = MeterRpc.exec(HOST,
                "sh " + PROBE_DIR + "/mmgrab.sh --once --host " + ip + " --port " + RX_PORT + " 2>&1",
                30000, MeterRpc.CONNECT_TIMEOUT_MS);
        for (String line : splitLines(out)) {
            r.add("selftest| " + line);
        }
        r.selfcheck = out.contains("ONCE ok=1") ? "ok" : "fail";
        String bytes = sfield(out, "bytes");
        String md5 = sfield(out, "md5");
        r.ok = "ok".equals(r.selfcheck);
        r.reason = r.ok ? "" : (sfield(out, "reason").length() > 0 ? sfield(out, "reason") : "once_failed");
        r.msg = r.ok
                ? "自检通过：单帧 " + bytes + "B md5=" + md5
                : "自检失败：" + (r.reason.length() == 0 ? "无输出（脚本可能未部署）" : r.reason);
        return r;
    }

    /** 车机侧回连 IP：优先 172.20.x.x（与仪表同网段），其次站点本地地址。 */
    public static String localIp() {
        String fallback = "172.20.1.45";
        // 优先取「到仪表」的路由源地址：UDP connect 不会真的发包，但会选定出口网卡，
        // 避免车机同时存在 wlan / eth 时把 9999 回连地址报错。
        try {
            DatagramSocket ds = new DatagramSocket();
            ds.connect(InetAddress.getByName(HOST), MeterRpc.PORT);
            String u = ds.getLocalAddress().getHostAddress();
            ds.close();
            if (u != null && u.startsWith("172.20.")) {
                return u;
            }
        } catch (Throwable ignore) {
        }
        try {
            String siteLocal = "";
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) {
                return fallback;
            }
            for (NetworkInterface ni : Collections.list(nis)) {
                if (ni == null || !ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.indexOf(':') >= 0) {
                        continue;
                    }
                    if (ip.startsWith("172.20.")) {
                        return ip;
                    }
                    if (siteLocal.length() == 0 && (addr.isSiteLocalAddress() || ip.startsWith("192.168."))) {
                        siteLocal = ip;
                    }
                }
            }
            if (siteLocal.length() > 0) {
                return siteLocal;
            }
        } catch (Throwable t) {
            Log.w(TAG, "localIp failed: " + t);
        }
        return fallback;
    }

    // ------------------------------------------------------------------ utils

    private static Result fail(Result r, String stage, String reason, String msg) {
        r.ok = false;
        r.stage = stage;
        r.reason = reason == null ? "" : reason;
        r.msg = msg == null ? "" : msg;
        r.add("FAIL stage=" + stage + " reason=" + r.reason + " msg=" + r.msg);
        if ("install".equals(stage) || "boot".equals(stage) || "done".equals(stage)) {
            lastDeploy = r;
        }
        return r;
    }

    private static String lineOf(String text) {
        if (text == null) {
            return "";
        }
        String[] arr = text.replace('\r', '\n').split("\n");
        for (String s : arr) {
            if (s != null && s.trim().length() > 0) {
                return s.trim();
            }
        }
        return "";
    }

    private static String firstField(String text, String key) {
        String v = sfield(text, key);
        return v.length() == 0 ? "none" : v;
    }

    /** 从 "k=v" 形式输出里取某个键的值（首次出现）。 */
    public static String sfield(String text, String key) {
        if (text == null || key == null) {
            return "";
        }
        String needle = key + "=";
        int i = text.indexOf(needle);
        if (i < 0) {
            return "";
        }
        int start = i + needle.length();
        int end = start;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '#') {
                break;
            }
            end++;
        }
        return text.substring(start, end);
    }

    private static String firstInt(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            } else if (sb.length() > 0) {
                break;
            }
        }
        return sb.toString();
    }

    private static String firstToken(String text) {
        if (text == null) {
            return "";
        }
        String[] arr = text.trim().split("\\s+");
        return arr.length > 0 ? arr[0] : "";
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static List<String> splitLines(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null || text.length() == 0) {
            return out;
        }
        String[] arr = text.replace('\r', '\n').split("\n");
        for (String s : arr) {
            if (s != null && s.trim().length() > 0) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
    }

    private static String base64(byte[] data) {
        return android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
    }

    private static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                String h = Integer.toHexString(b & 0xFF);
                if (h.length() == 1) {
                    sb.append('0');
                }
                sb.append(h);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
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
                default:
                    if (c < 0x20) {
                        sb.append(" ");
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** UTF-8 编码辅助（供外部拼命令时使用）。 */
    public static byte[] utf8(String s) {
        return s.getBytes(UTF8);
    }
}
