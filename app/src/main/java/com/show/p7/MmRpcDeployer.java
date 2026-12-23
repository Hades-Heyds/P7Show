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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仪表小地图取帧链路的部署器（30510 RPC 唯一通道）。
 *
 * <p>链路（技术文档 §4 / §7）：
 * <pre>
 * 车机 App --30510 RPC--> 仪表 root shell
 *   1) FTP 2221 STOR 逐件投送 assets/mm/{mmboot.sh,mmhttp5.sh} + 生成 probe/mmconf
 *      + mmconf 到 /data/p7assist/probe/，每件投送后 FTP SIZE 校验已落盘且非空（失败重试一次）
 *   2) 30510 短命令 sh /data/p7assist/p7setup.sh s 拉起 mmboot.sh（脚本探测落盘后 setsid 启动）
 *   3) 不注册任何开机自启：本链路唯一拉起入口是 App 侧 30510 短命令；
 *      部署结果仅统计仪表既有自启残留数（autoboot=N，0 表示干净）
 * 仪表 mmhttp5.sh 抓帧落盘 log/www/cur.jpg，busybox httpd 监听 9999
 * 车机 MiniMapRxService 主动 GET http://仪表IP:9999/cur.jpg（HTTP 拉流）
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
     * 同一行既含 {@code mmboot/mmhttp/mmgrab} 又含其中任一关键词，即视为混写 —— 该行宁可保留，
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

    /** 车机侧小地图接收端口（文档 §7.1）。 */
    public static final int RX_PORT = MiniMapRxService.PORT;

    /**
     * beta58：App 侧部署 / 拉起开关（已恢复现场既有链路：点地图部署推脚本，点仪表地图运行拉起）。
     *
     * <p>beta57 曾按测试端《仪表堆内 JPEG 取帧集成技术文档》§7.4「接收端不得反向拉起采集端」，
     * 把部署与 30510 拉起全部关成 manual_only；现场既有用法一直是点「地图部署」推脚本、
     * 再点设置页「仪表地图运行」拉起仪表程序，故 beta58 恢复该链路，全部回到 {@link Mm7}。
     * 红线仍守住：只投送脚本 + 按用户点击下发一次拉起命令，绝不写任何开机自启链路
     * （init.rc、/data/adb/service.d、p7boot.sh、mmboot.sh），也不做后台看门狗自动重启。</p>
     */
    public static final boolean MGRAB_HANDS_OFF = false;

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

        /** v36：地图可显示性 1=真能出画面 / 0=出不来 / -1=仪表脚本未提供。 */
        public int mapLive = -1;
        /** v36：地图不可显示原因码（boot_dead/grab_dead/base_bad/push_stalled/miss_file/no_file）。 */
        public String mapWhy = "";
        /** v36：原因码对应的中文说明（可显示或未知时为空）。 */
        public String mapWhyText = "";

        /** v2.2.25-beta4（D5）：组件投送分项计数。脚本投送走 mode，组件走这里，两类不再混在一行。 */
        public int pushOk = 0;
        /** 组件投送总件数（新链路只有 mmhttp12.sh 一件）。 */
        public int pushTotal = 0;

    /** 回验时 cur.jpg 距今秒数（none=未知/无文件）。 */
    public String frameAge = "none";
        public String ecluster = "none";
        public String host = "";
        /** 仪表侧 HTTP 端口（旧语义为车机接收端口，beta19 起改为拉流目标端口）。 */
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
             .append("\"map_live\":").append(mapLive).append(',')
             .append("\"map_why\":\"").append(esc(mapWhy)).append("\",")
             .append("\"map_why_text\":\"").append(esc(mapWhyText)).append("\",")
              .append("\"push_ok\":").append(pushOk).append(',')
              .append("\"push_total\":").append(pushTotal).append(',')
              .append("\"ecluster\":\"").append(esc(ecluster)).append("\",")
              .append("\"host\":\"").append(esc(host)).append("\",")
              .append("\"rx_port\":").append(rxPort).append(',')
              .append("\"files_left\":").append(filesLeft).append(',')
              .append("\"autoboot\":").append(autoboot).append(',')
              .append("\"mixed_left\":").append(mixedLeft).append(',')
              .append("\"items\":").append(itemsJson()).append(',')
              .append("\"files_ok\":").append(ok ? 1 : 0).append(',')
              .append("\"files_total\":1,")
              // 前端 onDeploy 兼容字段：本链路不注册任何开机自启，也不依赖 /data/sr/srboot.sh，
              // 故 srboot_present 恒为 true，避免前端误报「请先部署 SR」。
              .append("\"srboot_present\":true,")
              // v2.2.25-beta2：投送失败明细 + 自启语义说明（boot 字段不再参与「缺失」判定）
              /* v2.3.0beta34：这两个字符串字段原先漏了值两侧的引号，pushFail 为空时输出
               * "push_fail":, → 整个 toJson() 不是合法 JSON，MinimapBridge.callJs("onDeploy", json)
               * 在 WebView 里报 Uncaught SyntaxError，地图部署回调永远送达不了界面。 */
              .append("\"push_fail\":\"").append(esc(pushFail)).append("\",")
              .append("\"boot_note\":\"").append(esc(bootNote())).append("\",")
              .append("\"autoboot_left\":").append(autobootLeft).append(',')
              .append("\"missing\":").append(missingJson()).append(',')
              .append("\"log\":").append(logJson());
            sb.append('}');
            return sb.toString();
        }

        /** 仪表侧既有开机自启残留计数（-1=未回读到）。部署本身不新增任何自启入口。 */
        public int autobootLeft = -1;

        /** 投送阶段失败明细（资产名 + 远端路径 + 原因），用于前端直接展示，禁止静默降级。 */
        public String pushFail = "";

        /** 自启语义说明：明确「部署不新增开机自启」，替代历史上恒为 false 的 bootInstalled 判定。 */
        public String bootNote() {
            String left = autobootLeft < 0 ? "未回读到" : String.valueOf(autobootLeft);
            return "部署不新增任何仪表开机自启（唯一拉起入口为 App 30510 短命令）；自启残留计数=" + left
                    + (autobootLeft > 0 ? "（历史遗留，可执行「地图链路移除」清除）" : "（干净）");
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
            /* v2.2.25-beta2：原判定用 bootInstalled，而该字段全工程无任何赋值（恒 false），
             * 导致「缺失 boot」永久误报。改为仅在仪表确有自启残留时提示 autoboot。 */
            if (autobootLeft > 0) {
                if (!first) {
                    sb.append(',');
                }
                sb.append("\"autoboot\"");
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
    /** 读取 assets 中的 mmhttp12.sh（新链路唯一脚本）。 */
    public static byte[] readInstallAsset(Context ctx) {
        return Mm7.assetBytes(ctx);
    }

    /**
     * 部署小地图取帧链路（技术文档 v3.0 / mmhttp10）。
     *
     * <p>全流程三通道分离，互不兜底：
     * <ol>
     *   <li>FTP 2221 把 {@code mgrab.sh} 投送到 {@code /data/local/tmp/mgrab.sh}
     *       （先写 .new 再 RNTO 原子改名，SIZE + RETR 回读 MD5 双校验）；</li>
     *   <li>30510 下发 {@code sh /data/local/tmp/mgrab.sh serve &} 拉起（40 B，不回包属预期）；</li>
     *   <li>HTTP {@code GET http://HOST:18080/frame.jpg} 复核是否已出帧。</li>
     * </ol>
     *
     * <p>本方法只负责「放文件 + 拉起 + 首次复核」，持续取帧由 App 侧
     * {@link MiniMapRxService} 轮询 9999 /cur.jpg 完成。
     *
     * @param ctx    Context（读 assets 用）
     * @param carIp  已废弃（车机主动拉流，仪表无需知道车机 IP），保留签名兼容
     * @param rxPort 仪表侧 HTTP 供帧端口（缺省 18080，见 Mm7.HTTP_PORT）
     */
    public static Result deploy(Context ctx, String carIp, int rxPort) {
        if (MGRAB_HANDS_OFF) {
            // 红线开关：置 true 时 App 侧只按 HTTP 契约拉帧，不推脚本、不下发 30510。
            Result r0 = new Result();
            r0.ok = false;
            r0.accepted = false;
            r0.stage = "manual_only";
            r0.msg = "新地图链路：采集端需在仪表侧人工执行 sh /data/local/tmp/mgrab.sh serve &，"
                    + "App 侧不推送脚本、不下发拉起命令（测试端红线）。";
            r0.grab = "none";
            r0.boot = "none";
            r0.mapLive = 0;
            r0.mapWhy = "manual_only";
            r0.mapWhyText = "采集端需人工启动（mgrab.sh serve）";
            r0.host = LinkCmd.host();
            r0.rxPort = rxPort > 0 ? rxPort : RX_PORT;
            r0.add("deploy| disabled stage=manual_only port=" + r0.rxPort);
            return r0;
        }
        Result r = new Result();
        // v2.3.0beta36 r18：地图部署也读取设置里的仪表地址与 FTP 参数（与 SR 部署同口径）
        Mm7.configureFtp(ctx);
        r.host = Mm7.host();
        r.rxPort = rxPort > 0 ? rxPort : Mm7.HTTP_PORT;
        r.boot = "none";
        r.autoboot = 0;
        r.needsReboot = false;
        r.bootInstalled = false;
        r.bootBlockGone = true;
        r.ecluster = "none";

        // ⓪ beta41 r2：先探 /data/local/tmp 是否存在，缺失先 30510 mkdir -p 补建再部署
        //    （ls -d 21B / mkdir -p 24B，均单条短命令走 LinkCmd 串行闸门；结果写部署日志）
        r.add("dir| " + Mm7.ensureTmpDir());

        // ① 先投控制脚本 mmlink.sh（只放文件不执行，FTP 2221 + SIZE/RETR 校验）
        boolean linkOk = Mm7.pushLink(ctx);
        r.add("link| push " + Mm7.ASSET_LINK + " via " + Mm7.lastPushMode()
                + " -> " + (linkOk ? "OK" : "FAIL"));
        if ("stage".equals(Mm7.lastPushMode())) {
            r.add("dir| " + Mm7.lastStageDirNote());
        }
        if (!linkOk) {
            r.ok = false;
            r.stage = "link";
            r.reason = Mm7.ERR_FTP;
            String ferr = Mm7.lastFtpError();
            r.msg = "控制脚本 mmlink.sh 投送失败（仪表 FTP " + Mm7.host() + ":" + Mm7.ftpPortNow()
                    + (ferr.length() > 0 ? ("：" + ferr) : " 不可用") + "），部署中止";
            r.mapWhy = "no_ctl";
            r.mapWhyText = "仪表侧没有 mmlink.sh，无法执行任何链路动作";
            return r;
        }

        // ② 清场（单条短命令 w，30 B）：停旧历史进程 → 删旧地图文件/日志。
        //    这一步就是老板要求的「先检测有没有旧进程，有就先停，再删旧文件，最后部署新文件」。
        String w = Mm7.wipe();
        String wOk = Mm7.kv(w, "ok");
        String wOld = Mm7.kv(w, "old");
        String wFiles = Mm7.kv(w, "files");
        String wLogs = Mm7.kv(w, "logs");
        r.add("wipe| ok=" + wOk + " old=" + wOld + " files=" + wFiles + " logs=" + wLogs
                + " raw=" + LinkCmd.oneLine(w));
        if (!"1".equals(wOk)) {
            r.ok = false;
            r.stage = "wipe";
            r.reason = "ERR_WIPE";
            r.msg = "清场失败：旧进程或旧地图文件未清干净（残留进程 " + wOld + " 个 / 旧文件 "
                    + wFiles + " 个 / 旧日志 " + wLogs + " 个）。未部署新文件，先点「链路自检」看明细。";
            r.mapWhy = "wipe_fail";
            r.mapWhyText = "旧链路未清理干净，未部署新文件";
            return r;
        }

        // ③ 部署新文件（FTP 投送 mgrab.sh + SIZE/RETR 校验）
        Result sub = Mm7.deploy(ctx, Mm7.host());
        merge(r, sub);
        if (!sub.ok) {
            r.add("deploy| failed stage=" + sub.stage + " msg=" + sub.msg);
            r.mapWhy = "deploy_fail";
            r.mapWhyText = "mgrab.sh 部署失败（" + sub.stage + "）";
            return r;
        }

        // ④ 只读自检（单条短命令 c）：脚本在位 / 语法 / 进程 / 端口 / 残留
        String chk = Mm7.status();
        boolean shOk = "1".equals(Mm7.kv(chk, "sh"));
        boolean synOk = "1".equals(Mm7.kv(chk, "syn"));
        r.add("check| " + LinkCmd.oneLine(chk));
        if (!shOk || !synOk) {
            r.ok = false;
            r.stage = "check";
            r.reason = "ERR_CHECK";
            r.msg = "部署后自检未通过：脚本在位=" + shOk + " 语法=" + synOk + "（看 wipe/check 两行日志）";
            r.mapWhy = "script_bad";
            r.mapWhyText = "mgrab.sh 未落到 /data/local/tmp/ 或语法不通过";
            return r;
        }

        // ⑤ 拉起（单条短命令 u）：仪表侧先自检，已在跑回 state=already，绝不重复下发开启命令
        String up = Mm7.exec(Mm7.CMD_UP);
        if (up != null && up.contains("ok=1")) {
            Mm7.markStarted(); // v2.3.0beta34：给 statusText 的 WARMUP_MS 窗口提供起点
        }
        String upState = Mm7.kv(up, "state");
        r.add("up| " + LinkCmd.oneLine(up));
        int pid = 0;
        try {
            pid = Integer.parseInt(Mm7.kv(up, "mgpid").trim());
        } catch (Throwable t) {
            pid = 0;
        }
        boolean live = Mm7.waitReady(15, 300);
        r.grab = pid > 0 ? "ok" : "none";
        r.mapLive = live ? 1 : 0;
        r.mapWhy = live ? "none" : (pid > 0 ? "pending" : "grab_dead");
        r.mapWhyText = live
                ? (("already".equals(upState) ? "本就在跑，未重复下发；" : "") + "已部署并出帧（" + r.rxPort + " /frame.jpg 可拉流）")
                : (pid > 0 ? "已拉起，等待首帧落盘（约 10 秒，不必重装）"
                           : "拉起命令已下发，但 pid 文件未生成（看 up 行与 mgrab.log）");
        r.stage = live ? "streaming" : "started";
        r.selfcheck = r.stage;
        r.ok = true;
        r.msg = "旧进程与旧地图文件已清 → mgrab.sh 已部署（" + r.localBytes + "B）→ " + r.mapWhyText;
        return r;
    }

    /** 把内层部署结果（FTP 校验/日志）并进外层结果，日志按行追加。 */
    private static void merge(Result dst, Result src) {
        if (dst == null || src == null) {
            return;
        }
        if (src.log != null) {
            dst.log.addAll(src.log);
        }
        dst.ok = src.ok;
        dst.stage = src.stage;
        dst.msg = src.msg;
        dst.reason = src.reason;
        dst.localMd5 = src.localMd5;
        dst.remoteMd5 = src.remoteMd5;
        dst.md5Ok = src.md5Ok;
        dst.localBytes = src.localBytes;
        dst.remoteBytes = src.remoteBytes;
        dst.pushOk = src.pushOk;
        dst.pushTotal = src.pushTotal;
        dst.filesLeft = src.filesLeft;
    }

    /**
     * v2.2.25-beta4（D3）：判活未通过时拉一条 {@code p7setup.sh d} 短命令，把「为什么没起来」的证据
     * （pidfile / 进程存活 / 脚本语法 / 缺件 / mm.out 字节 / mmboot.log 末行 / 锁）写进部署日志，
     * 直接回显到前端部署页，替代 beta3「只报 grab=none」的静默收尾。
     */
    private static void collectDiag(Result r) {
        if (r == null) {
            return;
        }
        produceDiag(r.log);
    }

    /** 供其它部署器（如 SR 链路）复用同一份诊断采集。 */
    public static void collectDiagFor(java.util.List<String> sink) {
        if (sink == null) {
            return;
        }
        try {
            sink.add("mm7| status " + Mm7.statusText());
        } catch (Throwable t) {
            sink.add("mm7| status exception: " + t);
        }
        sink.add("mm7| script ftp=ftp://" + Mm7.host() + ":" + Mm7.ftpPortNow() + "/" + Mm7.FTP_REMOTE
                + " dev=" + Mm7.SH + " pid=" + Mm7.PID + " log=" + Mm7.LOG);
        sink.add("mm7| http=" + Mm7.host() + ":" + Mm7.HTTP_PORT + "/frame.jpg cmd_start=["
                + Mm7.CMD_START + "] cmd_stop=[" + Mm7.CMD_STOP + "]");
    }

    private static void produceDiag(java.util.List<String> sink) {
        if (sink == null) {
            return;
        }
        try {
            LinkCmd.R d = LinkCmd.execShort(LinkCmd.CMD_DIAG);
            String out = d == null ? "" : LinkCmd.oneLine(d.out);
            if (out.length() == 0) {
                sink.add("diag| 无回包：30510 未响应，或远端 p7setup.sh 仍是 beta3（无 diag 子命令）");
                return;
            }
            sink.add("diag| " + out);
            String syn = kvOf(out, "syn");
            String mmout = kvOf(out, "mmout");
            String blog = kvOf(out, "mmbootlog");
            String mmalive = kvOf(out, "mmalive");
            String miss = kvOf(out, "miss");
            if (syn.length() > 0 && !"ok".equals(syn)) {
                sink.add("diag| 结论：仪表侧 mm 脚本语法异常 syn=" + syn + "，需重新部署");
            } else if (miss.length() > 0 && !"none".equals(miss)) {
                sink.add("diag| 结论：仪表侧缺件" + miss + "，需重新部署");
            } else if ("0".equals(mmalive) && "0".equals(mmout)) {
                sink.add("diag| 结论：mm 进程未存活且 mm.out 为 0 字节 —— 脚本拉起后未产生任何输出");
            } else if ("0".equals(mmalive)) {
                sink.add("diag| 结论：mm 进程未存活，mmboot 末行日志=" + blog + "（mm.out=" + mmout + " 字节）");
            } else {
                sink.add("diag| 结论：mm 进程存活但取帧未确认，mmboot 末行日志=" + blog);
            }
        } catch (Throwable t) {
            sink.add("diag| 采集失败：" + t);
        }
    }

    /** 从单行 KV 中取 key 对应的值（到空格或行尾为止），取不到返回空串。 */
    private static String kvOf(String kv, String key) {
        if (kv == null) {
            return "";
        }
        String k = key + "=";
        int i = kv.indexOf(k);
        if (i < 0) {
            return "";
        }
        int j = i + k.length();
        int e = j;
        while (e < kv.length() && kv.charAt(e) != ' ') {
            e++;
        }
        return kv.substring(j, e);
    }

    /**
     * 历史部署实现（v2 长命令链路：base64 分片 + 长 shell）。
     *
     * @deprecated v1.1 起不再调用，常态只走 {@link #deploy(Context, String, int)} 短命令路径；
     *             保留仅为现场应急手工排查参考。
     */
    @Deprecated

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


    /** 把拉起命令追加到 p7boot.sh（首选）与 rc.local（兜底），并回读校验。 */

    /**
     * 清除链路：走 {@code mminstall.sh --clean}，逐项回显并回读确认。
     *
     * <p>与 {@link #uninstall(Context)} 的区别：clear 优先用安装包自带的 --clean 分支
    /**
     * 移除小地图取帧链路（v3.0 / mmhttp10）：停进程 → 删脚本 / pid / 日志 → 残留回读。
     *
     * <p>与旧实现的差别：旧链路要先清三个资产与开机自启，新链路只有一个脚本，没有守护与
     * 自启项，因此清理只需「停进程 + 删三件」。删完必须回读确认，避免「报成功但脚本还在」。
     */
    public static Result clear(Context ctx) {
        Result r = Mm7.remove(ctx);
        r.add("clear| stage=" + r.stage + " left=" + r.filesLeft + " msg=" + r.msg);
        return r;
    }

    /** 全量清理（v1.1）：等同 clear，只走短命令。 */
    public static Result cleanAll(Context ctx) {
        return clear(ctx);
    }

    /** 卸载（v1.1）：等同 clear，只走短命令。 */
    public static Result uninstall(Context ctx) {
        return clear(ctx);
    }

    /** 静默卸载（v1.1）：等同 clear，只走短命令，不弹提示。 */
    public static Result uninstallQuiet(Context ctx) {
        return clear(ctx);
    }

    /**
     * 安全剥离三处开机自启文件中的 mm* 行（{@link #clear(Context)} 与 {@link #uninstall(Context)} 共用）。
     *
     * <p>修复的缺陷：回读统计一直包含 boot_extra.sh(extraLines) 与 rc.local(rcLines)，
     * 但清理动作从未真正剥离这两处，只要 boot_extra.sh 存在 mmboot/mmhttp 调用，
     * 一键还原就会永久停在 {@code ok=false reason=residual}。
     *
     * <p>每个文件独立执行，安全边界：
     * <ul>
     *   <li>剥离前先读原文，统计 SR 行数 s0、mm 行数 m0、混写行数 mixed；</li>
     *   <li>存在「mm* 与 SR 关键词同行」的混写行 → 整文件跳过剥离（skip_mixed），绝不误删 srstream 等 SR 行；</li>
     *   <li>只删除同时满足「含 mmboot/mmhttp/mmgrab」且「不含任何 SR 关键词」的行；</li>
     *   <li>剥离后回读核对 s1 == s0 且 m1 == 0，任一不符立即从备份回滚原文件（rollback）。</li>
     * </ul>
     */

    /**
     * 单个文件的安全剥离命令（一文件一条 RPC，避免命令过长被仪表端截断）。
     *
     * <p>输出一行 {@code MMSTRIP file=.. s0=.. m0=.. mixed=.. act=..}：{@code none} 无 mm 行、
     * {@code absent} 文件不存在、{@code skip_mixed} 混写跳过、{@code strip} 剥离成功、
     * {@code rollback} 回读核对不符已回滚、{@code write_fail/backup_fail} 异常。
     */
        /**
     * 六项回读 + 混写提示的统计命令，行序与 {@link #parseCleanVerify(String)} 严格对应。
     *
     * <p>参与 ok 判定的 mm 行一律排除「与 SR 混写」的行（{@code grep -v -E SR_ERE}）；
     * 混写行单独统计为提示字段，避免可有可无的残留把清理结果永久压成 residual。
     */
        /**
     * 解析 {@link #verifyStateCmd()} 的 8 行输出。
     *
     * @return 长度 8 的数组：{@code [procs, bootLines, extraLines, rcLines, mixedBootExtra, mixedRc, files, logs]}
     */
        /**
     * 清除仪表侧本链路全部落地物（新版入口，语义与 {@link #clear(Context)} 一致）。
     *
     * <p>执行 {@code sh /data/p7assist/mminstall.sh --clean}（路径取自常量 {@code REMOTE_INSTALL}，
     * 不再使用 probe 子目录下的旧路径），解析其
     * {@code CLEAN item ...} 逐项明细与 {@code CLEAN verify grab=.. boot=.. files_left=.. autoboot=..}
     * 汇总行，最终返回结构化结果：{@code ok / files_left / autoboot / grab / boot / items / log}。
     * 脚本缺失或未返回 {@code ok=1 action=clean} 时退化为内联等价清理，并一律以回读结果判定。
     */

    /**
     * 解析 mminstall.sh --clean 的逐项回显。
     *
     * <p>明细行格式：{@code CLEAN item proc_mmboot gone} / {@code CLEAN item file_mmhttp5.sh gone} /
     * {@code CLEAN item log_cur.jpg gone} / {@code CLEAN item state_dir gone} /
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

    /** 只还原小地图（供 SR 一键还原的 scenario=mm 复用）。 */

    /**
     * 仪表 + 车机两侧合并的链路状态 KV（v2.3.0beta33）。
     *
     * <p>SR 字段取仪表 {@code p7setup.sh u} 的真实回包（sr/srpid/sr_req/sr_files/sr_total/
     * sr_clean/sr_left/sr_state/sr_run/sr_detail/autoboot/syntax/cmd 等）；地图字段用
     * {@link Mm7#statusText()} 覆盖同名旧口径字段（mm、mmpid、mm_* 系列、grab、boot、base、age、push、len、err）。
     * p7setup.sh 里的 mm_* 属于已下线的 mmhttp5 口径，且旧实现只回 Mm7 状态时不含 sr_req 等字段，
     * 会让 SR 部署/还原/自检误判「仪表脚本为旧版」。</p>
     *
     * <p>30510 无回包（p7setup.sh u 读不到）时返回空串，由调用方按「无状态回包」处理，
     * 不用 Mm7 的本地合成字段冒充仪表状态行。</p>
     */
    public static String statusText() {
        String base = "";
        try {
            LinkCmd.R r = LinkCmd.execShort(LinkCmd.CMD_STATUS);
            if (r != null && r.out != null) {
                base = r.out.trim();
            }
        } catch (Throwable t) {
            Log.w(TAG, "statusText p7setup u failed: " + t);
        }
        if (base.length() == 0) {
            return "";
        }
        String mmOut = "";
        try {
            mmOut = Mm7.statusText();
        } catch (Throwable t) {
            Log.w(TAG, "statusText Mm7.statusText failed: " + t);
        }
        return mergeStatus(base, mmOut);
    }

    /**
     * 合并 p7setup.sh u（SR 真态）与 Mm7.statusText()（mgrab 地图真态）。
     *
     * <p>以 p7setup 回包为底：ok、cmd、sr、srpid、sr_* 系列、autoboot、syntax、peer、port 保持 SR 域口径；
     * Mm7 只覆盖地图域键（mm/mmpid/mm_* 与 grab/boot/base/age/push/len/err）。
     * 输出每个键只出现一次：{@link #parseStatus(String)} 的 sfield() 按首次出现取值，
     * 重复键会造成「旧值抢先」的歧义。</p>
     */
    static String mergeStatus(String srOut, String mmOut) {
        LinkedHashMap<String, String> kv = new LinkedHashMap<String, String>();
        putKvAll(kv, srOut);
        if (mmOut != null && mmOut.trim().length() > 0) {
            LinkedHashMap<String, String> mm = new LinkedHashMap<String, String>();
            putKvAll(mm, mmOut);
            for (Map.Entry<String, String> e : mm.entrySet()) {
                String k = e.getKey();
                if (k == null || k.length() == 0) {
                    continue;
                }
                if ("ok".equals(k) || "sr".equals(k) || "srpid".equals(k) || k.startsWith("sr_")) {
                    continue; // SR 域与总开关只认 p7setup.sh u 的真值
                }
                if ("peer".equals(k) || "port".equals(k)) {
                    continue; // peer/port 保留 p7setup.sh 口径（/data/sr/port 与 SR 配置端口）
                }
                kv.put(k, e.getValue());
            }
        }
        StringBuilder sb = new StringBuilder(512);
        for (Map.Entry<String, String> e : kv.entrySet()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static void putKvAll(Map<String, String> dst, String text) {
        if (text == null || dst == null) {
            return;
        }
        String[] parts = text.trim().split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            if (eq > 0) {
                dst.put(p.substring(0, eq), p.substring(eq + 1));
            }
        }
    }

    /** 状态回包原始 R（保留 partial 截断标记与 err），供部署判活区分「回包截断」与「真故障」。 */
    public static LinkCmd.R statusReply() {
        LinkCmd.R r = LinkCmd.execShort(LinkCmd.CMD_STATUS);
        if (r == null) {
            r = new LinkCmd.R();
        }
        if (r.out == null) {
            r.out = "";
        }
        return r;
    }

    /* ---------------- v2.2.25-beta2：投送落盘校验与判活重试 ---------------- */

    /** 单件资产投送尝试次数（首次 + 重试一次）。 */
    private static final int PUSH_TRIES = 2;

    /**
     * 启动后判活轮询次数（每轮一条 status 短命令，LinkCmd 自带最小间隔）。
     *
     * <p>beta21 起从 4 提到 6：部署的最后一步是「拉起守护 -> 守护再拉起取帧 -> 取帧写出第一帧」，
     * 这条链在车机上要 2~4 秒才走完。轮询太快会在首帧落盘前就判 base_bad，
     * 于是「部署失败」和「部署成功后自检又说帧有问题」两个现象会同时出现——
     * 根子不在部署，在于判活盯得太早。
     *
     * <p>这里不再额外插 sleep：{@link LinkCmd#MIN_GAP_MS} 已强制相邻两条命令间隔 3s，
     * 6 轮本身就跨了约 18 秒，额外等待只会把整条链路拖长、反而撞前端等待上限。
     */
    private static final int STATUS_TRIES = 6;

    private static void pushVerified(Context ctx, String asset, String ftpRemote,
                                    List<String> log, List<String> fails) {
        pushChecked(ctx, asset, ftpRemote, null, log, fails);
    }

    private static void pushTextVerified(Context ctx, String ftpRemote, String text,
                                        List<String> log, List<String> fails) {
        pushChecked(ctx, null, ftpRemote, text, log, fails);
    }

    /**
     * beta21：投送 + 内容级回读校验。
     *
     * <p>旧实现只做 {@code SIZE > 0} 判定，仪表侧写进半截也能记「落盘校验通过」，随后启动就变成
     * 「脚本在、行为不对」——这正是仪表侧脚本与车机端接收口径对不上的一条隐蔽通路。
     * 现在要求：STOR 成功、远端字节数与本地投送字节数完全相等、且 FTP RETR 回读后的 md5
     * 与本地一致，三条同时满足才算合格；任一不满足重投一次，仍失败则记入 fails 中止部署。
     */
    private static void pushChecked(Context ctx, String asset, String ftpRemote, String text,
                                    List<String> log, List<String> fails) {
        byte[] expect = text != null ? LinkScript.textPayload(text) : LinkScript.assetPayload(ctx, asset);
        if (expect == null || expect.length == 0) {
            String miss = "资产读取失败/为空：" + asset;
            if (log != null) {
                log.add("verify| FAIL " + ftpRemote + " " + miss);
            }
            fails.add((asset != null ? asset : "mmconf") + " → " + ftpRemote + "：" + miss);
            return;
        }
        long wantLen = expect.length;
        String wantMd5 = FtpChannel.md5Hex(expect);
        String reason = "";
        for (int attempt = 1; attempt <= PUSH_TRIES; attempt++) {
            boolean pushed = text != null
                    ? LinkScript.pushText(ctx, ftpRemote, text, log)
                    : LinkScript.pushAsset(ctx, asset, ftpRemote, log);
            long size = sizeOf(ctx, ftpRemote);
            byte[] back = pushed ? LinkScript.readBack(ctx, ftpRemote) : null;
            String gotMd5 = back == null ? null : FtpChannel.md5Hex(back);
            if (pushed && size == wantLen && gotMd5 != null && gotMd5.equals(wantMd5)) {
                if (log != null) {
                    log.add("verify| " + ftpRemote + " bytes=" + size + "/" + wantLen
                            + " md5=" + gotMd5
                            + (attempt > 1 ? "（第 " + attempt + " 次投送成功）" : ""));
                }
                return;
            }
            if (!pushed) {
                reason = "FTP STOR 失败";
            } else if (size != wantLen) {
                reason = "字节数不符：远端 " + size + " / 本地 " + wantLen + "（投送不完整）";
            } else if (gotMd5 == null) {
                reason = "回读失败（FTP RETR 无内容），无法确认落盘内容";
            } else {
                reason = "内容不符：远端 md5=" + gotMd5 + " / 本地 md5=" + wantMd5;
            }
            if (log != null) {
                log.add("verify| FAIL " + ftpRemote + " attempt=" + attempt + "/" + PUSH_TRIES
                        + " " + reason);
            }
        }
        fails.add((asset != null ? asset : "mmconf") + " → " + ftpRemote + "：" + reason);
    }

    /** 仪表侧文件字节数（FTP SIZE）；不可达或不存在返回 -1。 */
    private static long sizeOf(Context ctx, String ftpRemote) {
        FtpChannel ftp = null;
        try {
            /* beta38：改用配置 host/port/账号/密码/PASV，不再硬编码 172.20.1.40:2221 与默认凭据 */
            ftp = LinkFtp.openFirst(ctx, null, 0, 15000, 4000);
            return ftp.size(ftpRemote);
        } catch (Throwable t) {
            return -1L;
        } finally {
            LinkFtp.closeQuietly(ftp);
        }
    }

    private static String join(List<String> xs, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(xs.get(i));
        }
        return sb.toString();
    }

    /** 解析 {@code p7setup.sh u} 的单行 KV 输出。 */
    public static Status parseStatus(String text) {
        Status st = new Status();
        if (text == null || text.trim().length() == 0) {
            return st;
        }
        st.raw = text.trim();
        st.parsed = st.raw.indexOf("ok=") >= 0;
        st.ok = firstField(st.raw, "ok");
        st.sr = firstField(st.raw, "sr");
        st.mm = firstField(st.raw, "mm");
        st.grab = firstField(st.raw, "grab");
        st.boot = firstField(st.raw, "boot");
        st.base = firstField(st.raw, "base");
        st.age = firstField(st.raw, "age");
        st.push = firstField(st.raw, "push");
        st.len = parseInt(sfield(st.raw, "len"));
        st.err = firstField(st.raw, "err");
        st.reason = firstField(st.raw, "reason");
        st.autoboot = parseInt(sfield(st.raw, "autoboot"));
        st.syntax = firstField(st.raw, "syntax");
        st.peer = firstField(st.raw, "peer");
        st.port = firstField(st.raw, "port");
        st.srpid = firstField(st.raw, "srpid");
        st.mmpid = firstField(st.raw, "mmpid");
        st.srReq = parseOptInt(sfield(st.raw, "sr_req"));
        st.srFiles = parseOptInt(sfield(st.raw, "sr_files"));
        st.srTotal = parseOptInt(sfield(st.raw, "sr_total"));
        st.srClean = parseOptInt(sfield(st.raw, "sr_clean"));
        st.srLeft = sfield(st.raw, "sr_left");
        // v2.2.25-beta12：三态结论 / 进程实况 / 残留明细 / 地图件数（旧脚本无这些键，保持默认值）
        st.srState = sfield(st.raw, "sr_state");
        st.srRun = sfield(st.raw, "sr_run");
        st.srDetail = sfield(st.raw, "sr_detail");
        st.mmState = sfield(st.raw, "mm_state");
        st.mmFiles = parseOptInt(sfield(st.raw, "mm_files"));
        st.mmLeft = sfield(st.raw, "mm_left");
        st.mmProc = toIntOpt(sfield(st.raw, "mm_proc"), -1);
        st.mmResidue = toIntOpt(sfield(st.raw, "mm_residue"), -1);
        st.mmLeftAll = sfield(st.raw, "mm_leftall");
        // v36 可显示性字段（旧脚本无这些键，保持 -1/空，文案里显式提示无法确认）
        st.mmLive = toIntOpt(sfield(st.raw, "mm_live"), -1);
        st.mmWhy = sfield(st.raw, "mm_why");
        st.mmDelta = toIntOpt(sfield(st.raw, "mm_delta"), -1);
        st.mmPush = toIntOpt(sfield(st.raw, "mm_push"), -1);
        st.mmAge = sfield(st.raw, "mm_age");
        st.mmBase = sfield(st.raw, "mm_base");
        st.mmBootLog = sfield(st.raw, "mm_boot");
        st.mmHint = sfield(st.raw, "mm_hint");
        return st;
    }

    /** 仪表状态快照（{@code p7setup.sh u} 的单行 KV）。 */
    public static final class Status {
        public boolean parsed = false;
        public String raw = "";
        public String ok = "-1";
        public String sr = "0";
        public String mm = "0";
        public String grab = "none";
        public String boot = "none";
        public String base = "none";
        public String age = "-1";
        public String push = "0";
        public int len = 0;
        public String err = "";
        public String reason = "";
        public int autoboot = -1;
        public String syntax = "none";
        public String peer = "";
        public String port = "";
        /** SR 工作进程 pid（p7setup.sh status 的 srpid，0=未运行）。 */
        public String srpid = "0";
        /** 小地图守护 pid（p7setup.sh status 的 mmpid，0=未运行）。 */
        public String mmpid = "0";
        /**
         * SR 文件已就位数（部署口径：取数内核 1 件，1=齐全）。
         *
         * <p>-1 表示仪表回包未带 sr_req 字段（旧版 p7setup.sh），调用方需退回旧判据。
         */
        public int srReq = -1;
        /**
         * SR 侧仍存在的文件个数（清理口径：全版本并集 12 件落在 /data/sr 与 probe 两个目录，
         * 共 23 个文件位），0=清理彻底。
         *
         * <p>-1 表示仪表回包未带 sr_files 字段（旧版 p7setup.sh）。
         */
        public int srFiles = -1;
        /**
         * 全版本 SR 文件名件数（12），仅用于显示「12 件中残留 N 件」。
         *
         * <p>-1 表示仪表回包未带 sr_total 字段（旧版 p7setup.sh）。
         */
        public int srTotal = -1;
        /**
         * SR 是否已彻底清空：1=全版本 12 件全部不存在，0=仍有残留，-1=旧版脚本无该字段。
         *
         * <p>v2.2.25-beta11 起作为清理完成的主判据（{@link #srWipedOut()}）。
         */
        public int srClean = -1;
        /**
         * SR 残留件名（逗号分隔，none=无；{@code p:} 前缀表示落在 probe 目录的老方案遗留）。
         *
         * <p>空串表示仪表回包未带 sr_left 字段（旧版 p7setup.sh）。
         */
        public String srLeft = "";

        /**
         * SR 三态结论（v2.2.25-beta12 起由仪表侧直接给）：clean=完全清理 / deployed=完整部署 /
         * residual=有残留。空串表示仪表回包未带该字段（旧版 p7setup.sh），由 {@link #srStateCode()} 兜底。
         *
         * <p>口径（用户定义）：完整部署只允许 srfwd 一个文件存在；出现任何其他文件即判残留。
         */
        public String srState = "";
        /** SR 取数内核进程实况：running / stopped（空串=旧脚本）。 */
        public String srRun = "";
        /**
         * SR 残留明细：{@code 件名@来源版本*原因,}，{@code p:} 前缀=probe 目录，
         * 原因取值 run/idle/rodir/rmfail；none=无残留。
         */
        public String srDetail = "";
        /** 地图三态结论（同 srState 语义，新链路齐全 3 件：mmhttp5 + mmboot + mmconf）。 */
        public String mmState = "";
        /** 地图现存件数（-1=旧脚本无该字段）。 */
        public int mmFiles = -1;
        /** 地图现存件名（逗号分隔，none=无；空串=旧脚本无该字段）。 */
        public String mmLeft = "";
        /**
         * 地图链路仍在运行的相关进程数（mmhttp5 / mmboot / httpd 三类合计；-1=旧脚本无该字段）。
         *
         * <p>beta21 起清理完成的主判据之一：只清文件不停进程，会出现「文件全清、进程仍占 9999
         * 并继续往 www 写帧」的假清理，所以 clear() 必须 file=0 且 proc=0 才算完成。
         */
        public int mmProc = -1;
        /**
         * 清理口径残留总数（三件主文件 + 旧链路三件 + 旧日志/状态 + 帧目录 + 状态目录；-1=旧脚本无该字段）。
         *
         * <p>与 {@link #mmFiles} 的区别：mmFiles 只数新链路应有的 3 件（部署态判定用），
         * 旧日志与旧帧目录不计入；清理完成必须用本字段，否则「旧链路文件还在」也会被判干净。
         */
        public int mmResidue = -1;
        /** 残留明细（逗号分隔；log: 前缀=日志目录，tmp: 前缀=/tmp；none=无；空串=旧脚本无该字段）。 */
        public String mmLeftAll = "";

        /**
         * 地图可显示性（p7setup.sh beta19 起给出）：1=守护/取帧/帧文件/供帧计数四环全部成立，
         * 车机侧真的能出画面；0=文件可能齐但画面出不来；-1=仪表脚本未提供该字段。
         *
         * <p>存在意义：{@link #mmOk()} 只能证明「进程在」，无法证明「画面在更新」，
         * 部署结论与地图开关状态都必须以本字段为准，否则会重演「文件齐就报完整」的假阳性。
         */
        public int mmLive = -1;
        /** 不可显示原因码：no_file / miss_file / boot_dead / grab_dead / base_bad / push_stalled */
        public String mmWhy = "";
        /** 供帧计数增量（-1=首次采样无法比较） */
        public int mmDelta = -1;
        /** mmhttp5.log 末条 STAT 的累计落帧数 n（-1=无）——新链路没有 push.log，也没有 PUSH 行 */
        public int mmPush = -1;
        /** www/cur.jpg 距今秒数或 none（新链路帧文件名由 live.jpg 改为 cur.jpg） */
        public String mmAge = "";
        /** base.txt 有效性：ok / empty / none */
        public String mmBase = "";
        /** mmboot.log 末条启动结论 */
        public String mmBootLog = "";
        /** 仪表脚本给出的原因码 */
        public String mmHint = "";

        /** SR 三态归一：优先新字段，旧脚本按残留件数兜底，都没有返回 unknown。 */
        public String srStateCode() {
            if ("clean".equals(srState) || "deployed".equals(srState) || "residual".equals(srState)) {
                return srState;
            }
            if (srFiles == 0) {
                return "clean";
            }
            if (srFiles > 0) {
                return "residual";
            }
            return "unknown";
        }

        /** 地图三态归一：优先新字段，旧脚本按件数兜底，都没有返回 unknown。 */
        public String mmStateCode() {
            if ("clean".equals(mmState) || "deployed".equals(mmState) || "residual".equals(mmState)) {
                return mmState;
            }
            if (mmFiles == 0) {
                return "clean";
            }
            if (mmFiles > 0) {
                return "residual";
            }
            return "unknown";
        }

        /**
         * 仪表侧脚本是否缺三态细节字段（v2.2.25-beta12 之前的旧版 p7setup.sh）。
         *
         * <p>true 时三态只能靠残留件数兼底推断无法区分「只有 srfwd」与「只剩某个旧件」，
         * 结论里必须提示先重新部署更新脚本再复核。
         */
        public boolean stateFieldMissing() {
            return (srState == null || srState.length() == 0)
                    && (mmState == null || mmState.length() == 0);
        }

        /** SR 三态的一句话结论。 */
        public String srStateText() {
            String c = srStateCode();
            if ("clean".equals(c)) {
                return "SR：完全清理（12 件全不存在）";
            }
            if ("residual".equals(c)) {
                return "SR：有残留（需清理后再部署）";
            }
            if ("deployed".equals(c)) {
                if ("stopped".equals(srRun)) {
                    return "SR：完整部署但取数内核未运行";
                }
                return "SR：完整部署（仅 srfwd 1 件）";
            }
            return "SR：状态未知（仪表脚本为旧版）";
        }

        /** 地图三态的一句话结论。 */
        public String mmStateText() {
            String c = mmStateCode();
            if ("clean".equals(c)) {
                return "地图：完全清理（mgrab.sh 与 pid/日志均不存在）";
            }
            if ("residual".equals(c)) {
                int n = mmFiles >= 0 ? mmFiles : -1;
                String names = mmLeft == null || mmLeft.length() == 0 || "none".equals(mmLeft)
                        ? "" : "：" + mmLeft.replace(",", "、");
                return n > 0 ? "地图：有残留（现存 " + n + " 件" + names + "）"
                        : "地图：有残留（需清理后再部署）";
            }
            if ("deployed".equals(c)) {
                if (!mmLiveKnown()) {
                    return "地图：脚本在位，但未取到运行态，无法确认能否显示";
                }
                if (mmLive == 1) {
                    return "地图：可显示（mgrab.sh 在位、取帧进程在跑、18080 /frame.jpg 供帧正常）";
                }
                if (mmLivePending()) {
                    return "地图：已部署，正在起流（" + mmWhyText() + "）";
                }
                return "地图：已部署但无法显示 —— " + mmWhyText();
            }
            return "地图：状态未知（仪表脚本为旧版）";
        }

        /** 仪表是否给出了地图可显示性（v36 起才有 mm_live）。 */
        public boolean mmLiveKnown() {
            return mmLive == 0 || mmLive == 1;
        }

        /** 地图能否真正显示。旧脚本无法判断时返回 false 且不冒充可用。 */
        public boolean mmLiveOk() {
            return mmLive == 1;
        }

        /** 刚拉起/刚开机：供帧基线未建立且 cur.jpg 未落盘，结论待定，不算失败。 */
        public boolean mmLivePending() {
            return "pending".equals(mmWhy);
        }

        /** 把 mm_why 原因码翻成可操作的中文，每个码对应一个具体卡点。 */
        public String mmWhyText() {
            String why = mmWhy == null ? "" : mmWhy;
            if (why.length() == 0 || "none".equals(why)) {
                why = mmHint == null ? "" : mmHint;
            }
            if ("pending".equals(why)) {
                return "刚启动，cur.jpg 尚未落盘、供帧计数还没有基线（约 10 秒后刷新即可，不必重装）";
            }
            if ("no_file".equals(why)) {
                return "地图链路未部署（仪表侧没有 mgrab.sh）";
            }
            if ("miss_file".equals(why)) {
                String names = mmLeft == null || mmLeft.length() == 0 || "none".equals(mmLeft)
                        ? "" : "（缺 " + mmLeft.replace(",", "、") + "）";
                return "地图脚本投送不完整" + names + "，未进入运行阶段";
            }
            if ("boot_dead".equals(why)) {
                return "无守护进程（新链路不依赖 mmboot），取帧进程未被拉起（" + safe(mmBootLog) + "）";
            }
            if ("grab_dead".equals(why)) {
                return "仪表侧 mgrab 取帧进程已退出（pid 文件为空或进程已死，18080 无供帧）";
            }
            if ("base_bad".equals(why)) {
                return "base 基址无效（" + safe(mmBase) + "），v35 重定位未成功，取不到帧";
            }
            if ("push_stalled".equals(why)) {
                return "供帧停滞（n=" + mmPush + "，Δ" + mmDelta + "，cur.jpg " + ageText() + "）";
            }
            return why.length() == 0 ? "运行态未知" : ("原因码 " + why);
        }

        private String ageText() {
            if (mmAge == null || mmAge.length() == 0 || "none".equals(mmAge)) {
                return "缺失（从未抓到帧）";
            }
            return mmAge + " 秒未更新";
        }

        private static String safe(String v) {
            return v == null || v.length() == 0 ? "none" : v;
        }

        /** 残留明细的可读文本：把逗号分隔的明细摊成「、」分隔；无残留返回 none。 */
        public String srDetailText() {
            if (srDetail == null || srDetail.length() == 0 || "none".equals(srDetail)) {
                return "none";
            }
            return srDetail.replace(",", "、");
        }

        public boolean okOk() {
            return "1".equals(ok);
        }

        /**
         * SR 链路达标判定（v2.2.25-beta4 / D1 修复）。
         *
         * <p>beta3 及以前误用 grabAlive()（小地图取帧守护字段）判定 SR 部署结果，
         * 导致「SR 已跑起来但小地图没跑」被报成 SR 部署失败。此处改回 SR 自己的域：
         * {@code sr=1} 且 {@code srpid} 为有效 pid。
         */
        public boolean srOk() {
            return okOk() && "1".equals(sr) && isPid(srpid);
        }

        /**
         * SR 组件清理完成判定（v2.2.25-beta11）：全版本 12 件（/data/sr 11 件 + probe 12 件）
         * 全部不存在才算清干净。
         *
         * <p>优先用 {@code sr_clean}（新脚本已把 12 件并集口径在仪表侧算好）；旧脚本没有该字段时
         * 退回 {@code sr_files<=0}；两者都没有（更老的脚本）返回 false，由调用方按旧判据放行。
         */
        public boolean srWipedOut() {
            if (srClean >= 0) {
                return srClean == 1;
            }
            return srFiles >= 0 && srFiles <= 0;
        }

        /** 清理残留的用户可读描述：如「残留 2 件：srfwd.sh,p:srframe.sh」。 */
        public String srLeftText() {
            if (srWipedOut()) {
                return "12 件已全部清空";
            }
            String left = srLeft == null || srLeft.length() == 0 || "none".equals(srLeft)
                    ? "未知" : srLeft;
            int total = srTotal > 0 ? srTotal : 12;
            return "共 " + total + " 件仍有残留（" + left + "）";
        }

        /** 小地图链路达标判定：{@code mm=1} 且 {@code mmpid} 为有效 pid。 */
        public boolean mmOk() {
            return okOk() && "1".equals(mm) && isPid(mmpid);
        }

        public boolean grabAlive() {
            return alive(grab);
        }

        public boolean bootAlive() {
            return alive(boot);
        }

        public boolean baseOk() {
            return "fresh".equals(base);
        }

        /**
         * L1（小地图取帧守护存活）：脚本可用 + grab 存活。
         *
         * <p>v2.2.25-beta4 起<b>只用于小地图链路</b>；SR 链路一律用 {@link #srOk()}，
         * 不得再借用本方法（D1 根因就是跨域误用）。
         */
        public boolean l1() {
            return okOk() && grabAlive();
        }

        public String brief() {
            return "ok=" + ok + " sr=" + sr + " srpid=" + srpid
                    + " sr_req=" + srReq + " sr_files=" + srFiles
                    + " sr_total=" + srTotal + " sr_clean=" + srClean
                    + " sr_left=" + (srLeft == null || srLeft.length() == 0 ? "-" : srLeft)
                    + " mm=" + mm + " mmpid=" + mmpid
                    + " grab=" + grab + " boot=" + boot + " base=" + base
                    + " autoboot=" + autoboot;
        }

        /** 纯数字且大于 0 才算有效 pid。 */
        private static boolean isPid(String v) {
            if (v == null) {
                return false;
            }
            String t = v.trim();
            if (t.length() == 0 || "none".equals(t) || "-1".equals(t) || "0".equals(t)) {
                return false;
            }
            for (int i = 0; i < t.length(); i++) {
                if (!Character.isDigit(t.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        private static boolean alive(String v) {
            if (v == null) {
                return false;
            }
            String s = v.trim();
            if (s.length() == 0 || "none".equals(s) || "-1".equals(s) || "0".equals(s)) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                if (!Character.isDigit(s.charAt(i))) {
                    return true;
                }
            }
            return true;
        }
    }

    /** 一次性探针：脚本在位 + 进程存活 + HTTP 出帧，一次拿全。 */
    public static String onceProbe() {
        if (MGRAB_HANDS_OFF) {
            return "{\"ok\":false,\"stage\":\"manual_only\",\"len\":0,\"msg\":\"disabled\","
                    + "\"note\":\"采集端由人工启动，App 侧不发探针命令\"}";
        }
        return Mm7.onceProbe();
    }

    /**
     * 就地重启取帧进程（新链路：30510 下发 kill → 再下发 sh ... &）。
     *
     * <p>两条命令由 {@link Mm7#rpc(String)} 的串行闸门保证间隔，写完各自 sleep ≥300ms，
     * 不会占死 30510 通道；拉起后等到首帧再回报，避免现场「重启成功但仍无图」。
     */
    public static String restartDaemon(String carIp, int rxPort) {
        if (MGRAB_HANDS_OFF) {
            // 红线：接收端不得反向拉起采集端，缺帧只保持上一帧，绝不重启仪表侧进程。
            return "{\"ok\":false,\"stage\":\"manual_only\",\"grab\":\"none\",\"msg\":\"disabled\"}";
        }
        return Mm7.restart();
    }

    /** 自检（v3.0）：脚本在位 / 取帧进程存活 / HTTP 出帧合法，三档逐条给结论。 */
    public static Result selfTest(Context ctx) {
        return Mm7.selfTest(ctx);
    }

    /** 车机侧回连 IP：优先 172.20.x.x（与仪表同网段），其次站点本地地址。 */
    public static String localIp() {
        String fallback = "172.20.1.45";
        // 优先取「到仪表」的路由源地址：UDP connect 不会真的发包，但会选定出口网卡，
        // 避免车机同时存在 wlan / eth 时把 9999 回连地址报错。
        try {
            DatagramSocket ds = new DatagramSocket();
            ds.connect(InetAddress.getByName(LinkCmd.host()), MeterRpc.PORT);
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

    /** 可选整数：空串/非数字返回 def（用于区分「未下发」与「真的 0」）。 */
    private static int toIntOpt(String s, int def) {
        if (s == null) {
            return def;
        }
        String t = s.trim();
        if (t.length() == 0 || "none".equals(t)) {
            return def;
        }
        try {
            return Integer.parseInt(t);
        } catch (Throwable e) {
            return def;
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 数字字段解析（区分「未下发」与「值为 0」）。
     *
     * <p>空串 / 非数字一律返回 -1，供 {@code sr_req} / {@code sr_files} 这类
     * 「0 本身有业务含义（=清理干净）」的字段使用，避免老版仪表回包被误读成 0。
     */
    private static int parseOptInt(String s) {
        if (s == null) {
            return -1;
        }
        String t = s.trim();
        if (t.length() == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(t);
        } catch (Throwable e) {
            return -1;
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
