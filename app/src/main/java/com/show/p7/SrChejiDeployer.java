package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 车友方案仪表部署器（v2.2.6-beta26）。
 *
 * 与既有链路完全隔离：
 *   - v1.2 起旧直连入口 SrDeployer / SrBinDeployer / FtpSrDeployer / SrSelfHealer / MmDeployer
 *     已整体下线，本类成为 SR 与小地图唯一的部署 / 还原实现（FTP 2221 投送 + 30510 短命令）
 *   - 灰度开关 sr_cheji_enable 默认关闭，未开启时 deploy()/restore() 直接拒绝
 *
 * 投送内容（v2.2.25-beta9 / 方案 B）：只取车友方案 SR v1.6.8 的仪表侧取数内核 1 件——
 *   srfwd Go 二进制（assets/sr_fwd/）。不再投 srfwd.sh 包装脚本，仪表侧没有任何
 *   while+wait 重拉壳：拉起 / 判活 / 重拉 / 停止全部由本 App 侧控制（30510 短命令 s1/t/u/rs），
 *   仪表侧链路口径越简单越稳。车友的启动/看门狗体系（srboot.sh / srwatch.sh / srmon.* /
 *   srbootinstall*）一律不投送、不拉起）
 * 落位目录：/data/sr/（FTP chroot 在 /data，故 FTP 侧路径为 sr/xxx）
 *
 * 通道约束（实测）：
 *   - 仪表 FTP 仅支持 MKD/SIZE/MDTM/STOR/RETR/LIST；DELE 回 550、SITE CHMOD 回 500
 *   - 因此 chmod 0755 与删除动作必须经 30510 管理通道执行 shell
 *   - 30510 不可用时：文件照传、自启走 p7boot.sh 兜底，需重启仪表生效
 *
 * 自启双保险：
 *   1) /etc/rc.d/rc.local 追加一行（30510 执行，需临时 remount rw）
 *   2) /data/p7assist/p7boot.sh 追加同一行（FTP 追加，失败回滚原文）
 */
public class SrChejiDeployer {

    private static final String TAG = "SrChejiDeployer";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /* ---------------- 灰度开关 ---------------- */

    private static final String PREFS = "sr_cheji_prefs";
    private static final String KEY_GATE = "sr_cheji_enable";

    /* 部署参数（前端链路部署页 12 个控件写入这里，deploy 时统一读取） */
    private static final String KEY_SRMON = "sr_cfg_srmon_on";
    private static final String KEY_MODE = "sr_cfg_mode";
    private static final String KEY_RECV_PORT = "sr_cfg_recv_port";
    private static final String KEY_HOST = "sr_cfg_host";
    private static final String KEY_FTP_PORT = "sr_cfg_ftp_port";
    private static final String KEY_FTP_USER = "sr_cfg_ftp_user";
    /** v2.2.31-sr-port：FTP 密码（对应车友部署页 input#dpPass，默认 p7@local） */
    private static final String KEY_FTP_PASS = "sr_cfg_ftp_pass";
    private static final String KEY_PASV = "sr_cfg_pasv";
    private static final String KEY_LINK_SR = "sr_cfg_link_sr";
    /** beta38：连接参数配置 schema；<1 时做一次性迁移，清掉旧版本隐藏配置页可能遗留的错误连接参数。 */
    private static final String KEY_CFG_SCHEMA = "sr_cfg_schema";
    private static final int CFG_SCHEMA = 1;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /* ================= v2.2.16：任务锁（租约 + 看门狗 + 强制接管） ================= */
    /** 租约超时：任何任务运行超过该时长视为僵死，自动释放，杜绝锁永久卡死 */
    public static final long LOCK_LEASE_MS = 300000L;

    private static volatile String sLockName = "";
    private static volatile long sLockStartAt = 0L;
    private static volatile int sLockTaken = 0;

    /** 看门狗最近一次自动释放的说明（含任务名与已运行时长），供前端展示 */
    static volatile String sLockNote = "";

    public static final class TaskLock {

        public static synchronized boolean acquire(String name, boolean force, StringBuilder why) {
            long now = System.currentTimeMillis();
            if (RUNNING.get()) {
                long run = sLockStartAt > 0 ? now - sLockStartAt : -1L;
                boolean expired = sLockStartAt > 0 && run > LOCK_LEASE_MS;
                if (!force && !expired) {
                    if (why != null) {
                        why.append("已有任务在进行中：").append(sLockName)
                                .append("（已运行 ").append(run < 0 ? 0 : run / 1000).append(" 秒）");
                    }
                    return false;
                }
                sLockTaken++;
                Log.w(TAG, "lock takeover(" + (expired ? "expired" : "force") + "): "
                        + sLockName + " run=" + run + "ms -> " + name);
            }
            RUNNING.set(true);
            sLockName = name;
            sLockStartAt = now;
            if (why != null) {
                why.setLength(0);
            }
            return true;
        }

        public static synchronized void release() {
            RUNNING.set(false);
            sLockName = "";
            sLockStartAt = 0L;
        }

        /** 强制中断并解锁，返回被中断任务的描述（空串表示本来就没有任务） */
        public static synchronized String forceRelease(String who) {
            if (!RUNNING.get()) {
                return "";
            }
            long run = sLockStartAt > 0 ? (System.currentTimeMillis() - sLockStartAt) / 1000 : 0L;
            String old = sLockName + "（已运行 " + run + " 秒）";
            RUNNING.set(false);
            sLockName = "";
            sLockStartAt = 0L;
            sLockNote = "已强制中断任务：「" + old + "」（操作者：" + who + "）";
            Log.w(TAG, "lock force released by " + who + ": " + old);
            return old;
        }

        /** 看门狗：租约到期自动释放 */
        public static synchronized void reap() {
            if (!RUNNING.get() || sLockStartAt <= 0) {
                return;
            }
            long run = System.currentTimeMillis() - sLockStartAt;
            if (run > LOCK_LEASE_MS) {
                long sec = run / 1000;
                sLockNote = "看门狗已自动释放超时任务：「" + sLockName + "」（已运行 " + sec
                        + " 秒，租约 " + (LOCK_LEASE_MS / 1000) + " 秒）";
                Log.w(TAG, "lock lease expired, auto release: " + sLockName + " run=" + run + "ms");
                RUNNING.set(false);
                sLockName = "";
                sLockStartAt = 0L;
            }
        }

        public static synchronized String info() {
            if (!RUNNING.get()) {
                return "\"locked\":false,\"lock_name\":\"\",\"lock_run_ms\":0,\"lock_lease_ms\":" + LOCK_LEASE_MS
                    + ",\"lock_note\":\"" + jsonEsc(sLockNote) + "\"";
            }
            long run = sLockStartAt > 0 ? System.currentTimeMillis() - sLockStartAt : 0L;
            return "\"locked\":true,\"lock_name\":\"" + jsonEsc(sLockName) + "\",\"lock_run_ms\":" + run
                    + ",\"lock_expired\":" + (run > LOCK_LEASE_MS)
                    + ",\"lock_lease_ms\":" + LOCK_LEASE_MS
                    + ",\"lock_takeovers\":" + sLockTaken
                    + ",\"lock_note\":\"" + jsonEsc(sLockNote) + "\"";
        }
    }

    /* ---------------- 仪表侧常量 ---------------- */

    /** 仪表落位目录（绝对路径） */
    public static final String LOCAL_DIR = "/data/sr";
    /** FTP 侧目录名（FTP chroot 在 /data） */
    public static final String FTP_DIR = "sr";
    /** 诊断用的取数内核相对路径（FTP chroot 在 /data） */
    public static final String SRFWD_REL = "sr/srfwd";
    public static final String SRFWDSH_REL = "sr/srfwd.sh";
    /** beta7 遗留：车友启动脚本相对路径，仅诊断/剥离历史残留时参考，本版不再投送 */
    public static final String SRBOOT_REL = "sr/srboot.sh";
    public static final String P7BOOT = "p7assist/p7boot.sh";
    public static final String P7BOOT_BAK = "p7assist/p7boot.sh.srchejibak";
    /** 系统级自启文件（只能经 30510 读写） */
    public static final String RC_LOCAL = "/etc/rc.d/rc.local";
    /** APK 内资源目录 */
    public static final String ASSET_DIR = SrDeployer115.ASSET_DIR;   // "sr_probe"
    /** 旧方案 B 的资产目录，R1 起废弃：仅遗留代码（deployLegacy / restoreLegacy）引用 */
    @Deprecated
    public static final String ASSET_DIR_LEGACY = "sr_fwd";

    /** beta7 遗留自启行（本版不再写入，仅用于从 beta7 升级时整行剥离） */
    public static final String BOOT_LINE =
            "[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 车机SR 开机自启（勿删）";
    /** beta7 遗留自启标记（行内出现该路径即视为残留，剥离时按此匹配） */
    public static final String MARK = "/data/sr/srboot.sh";

    /**
     * 投送清单（v2.2.31-sr-port / R1）：与 {@link SrDeployer115#SCRIPTS} 完全同源，
     * 12 件 = 11 脚本 + srfwd 二进制，落位 /data/sr/。
     *
     * <p>R1：统一到车友 v1.10.115 的 sr_probe 资产（srfwd 2883736B 版），旧 sr_fwd
     * 目录（srfwd 2818200B / v1.6.8）废弃，不再投送、不再校验。</p>
     *
     * <p>R4：绝不布置仪表开机自启 —— srbootinstall.sh 不在清单内，也不写 rc.local /
     * p7boot.sh；仪表侧拉起只走 30510 执行 {@code sh /data/sr/srboot.sh &}。</p>
     */
    public static final String[] FILES = SrDeployer115.SCRIPTS;

    /** srfwd 二进制期望大小与 SHA256（车友 v1.10.115 原件，打包自检防压缩/换行改写） */
    public static final long SRFWD_SIZE = 2883736L;
    public static final String SRFWD_SHA256 = "259aa4b1f0bbb73242ae7968a3644393989568171f6c17aa38a5a2b1fbe0b24d";

    /** 车机侧接收端口默认值（deploy 时写入 /data/sr/port；实际值优先取前端配置，见 {@link #cfgRecvPort}） */
    public static final int RECV_PORT = SrDeployer115.RECV_PORT_DEF;

    public static final int FTP_OPEN_TIMEOUT_MS = 8000;
    public static final int FTP_DATA_TIMEOUT_MS = 20000;
    public static final int RPC_TIMEOUT_MS = 25000;
    public static final String CHANNEL_FTP = "FTP";
    public static final String CHANNEL_30510 = "30510";

    /**
     * 还原 / 停止前需要 kill 的进程。方案 B 在跑的是 srfwd 二进制本体；
     * 其余各项是 beta8（srfwd.sh 包装）与 beta7 整包体系（srboot / srwatch / srstream /
     * srmon）的兼容清理，保证从旧版本升级过来时一次还原就能停干净。
     */
    private static final String[] SCRIPTS_FOR_KILL = {
            LOCAL_DIR + "/srfwd",
            LOCAL_DIR + "/srfwd.sh",
            LOCAL_DIR + "/srboot.sh",
            LOCAL_DIR + "/srwatch.sh",
            LOCAL_DIR + "/srstream.sh",
            LOCAL_DIR + "/srmon.sh"
    };

    /* ---------------- 对外接口 ---------------- */

    public interface Callback {
        void onStep(int no, String name, String detail, boolean ok);
    }

    public static final class Result {
        public boolean ok = false;
        public String stage = "INIT";
        public String message = "";
        public boolean needReboot = false;
        public String host = "";
        public String channel = "";
        public int filesOk = 0;
        public int filesTotal = FILES.length;
        public long srfwdSize = -1L;
        public String srfwdSha256 = "";
        public boolean rcOk = false;
        public int rcCount = -1;
        public boolean p7bootMark = false;
        public int procCount = -1;
        /** v1.10.115 对齐：拉起命令是否成功下发（30510 可用且拿到完整回帧，含 3s 后重试一次）。 */
        public boolean launched = false;
        /** v1.10.115 对齐：是否确认收到新鲜帧（最近一帧距今 &lt; 6s）；无帧时 ok 仍可为 true。 */
        public boolean frameFresh = false;
        /** v1.10.115 对齐：最近一帧距今毫秒数；-1 表示无帧/未检测。 */
        public long frameAgeMs = -1L;
        /** v1.10.115 对齐：本次实际使用的 FTP 数据模式（PASV/PORT）与账号。 */
        public String ftpMode = "";
        public String ftpAccount = "";
        public boolean filesGone = false;
        /**
         * 清理结果（v2.2.25-beta11）：全版本 SR 文件并集 12 件是否全部不存在。
         *
         * <p>true = /data/sr 11 件与 probe 12 件（23 个文件位）全部清空，SR 组件彻底干净。
         */
        public boolean srClean = false;
        /** 清理结果：残留情况文字描述（全清时为「12 件已全部清空」，否则列出残留件名）。 */
        public String srLeftText = "";
        /* ---- v2.2.25-beta12：自检三态结论 + 端口健康 ---- */
        /** SR 三态：clean=完全清理 / deployed=完整部署（仅 srfwd）/ residual=有残留 / unknown。 */
        public String srState = "unknown";
        /** SR 三态的一句话结论（含 srfwd 是否在跑）。 */
        public String srStateText = "";
        /** SR 残留明细（件名@来源版本*原因，、分隔）。 */
        public String srDetail = "none";
        /** 地图三态：clean / deployed（5 件齐）/ residual / unknown。 */
        public String mmState = "unknown";
        /** 地图三态的一句话结论（残留时含件名）。 */
        public String mmStateText = "";
        /** 地图可显示性：1=真能出画面 / 0=出不来 / -1=仪表脚本未提供（旧版）。 */
        public int mmLive = -1;
        /** 地图不可显示原因的可读解释（可显示或未知时为空）。 */
        public String mmWhyText = "";
        /** 地图不可显示的原因码：no_file/miss_file/boot_dead/grab_dead/base_bad/push_stalled/pending。 */
        public String mmWhy = "";
        /** 30510 端口健康：alive=正常 / slow=迟缓 / hung=已连上但无回包（卡死）/ closed=不通。 */
        public String portState = "unknown";
        /** 端口健康的一句话结论（含往返耗时与接收队列残留）。 */
        public String portText = "";
        /** 自检总结论：一段话说清 SR / 地图 / 端口三者状态。 */
        public String conclusion = "";
        /** 仪表侧脚本为旧版（三态只能靠件数兼底）。 */
        public boolean staleScript = false;
        /** 还原：srboot.sh 是否已按预期处理（删除 / 改写为仅地图） */
        public boolean srbootGone = false;
        /** 还原：小地图脚本是否已清空 */
        public boolean mmGone = false;
        /** 还原：/data/sr 剩余条目数（-1=未知） */
        public int dirCount = -1;
        /** 还原：小地图残留进程数（-1=未知） */
        public int mmProcCount = -1;
        /** 还原场景：all / sr / mm */
        public String scenario = "all";
        public long totalMs = 0L;
        public final List<String> logs = new ArrayList<>(32);

        void add(String line) {
            if (line == null) return;
            if (logs.size() < 200) logs.add(line);
            Log.i(TAG, line);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(768);
            sb.append('{');
            sb.append("\"ok\":").append(ok);
            sb.append(",\"stage\":\"").append(jsonEsc(stage)).append('"');
            sb.append(",\"message\":\"").append(jsonEsc(message)).append('"');
            sb.append(",\"need_reboot\":").append(needReboot);
            sb.append(",\"launched\":").append(launched);
            sb.append(",\"frame_fresh\":").append(frameFresh);
            sb.append(",\"frame_age_ms\":").append(frameAgeMs == Long.MAX_VALUE ? -1L : frameAgeMs);
            sb.append(",\"ftp_mode\":\"").append(jsonEsc(ftpMode)).append('"');
            sb.append(",\"ftp_account\":\"").append(jsonEsc(ftpAccount)).append('"');
            sb.append(",\"host\":\"").append(jsonEsc(host)).append('"');
            sb.append(",\"channel\":\"").append(jsonEsc(channel)).append('"');
            sb.append(",\"files_ok\":").append(filesOk);
            sb.append(",\"files_total\":").append(filesTotal);
            sb.append(",\"srfwd_size\":").append(srfwdSize);
            sb.append(",\"srfwd_sha256\":\"").append(jsonEsc(srfwdSha256)).append('"');
            sb.append(",\"rc_ok\":").append(rcOk);
            sb.append(",\"rc_count\":").append(rcCount);
            sb.append(",\"p7boot_mark\":").append(p7bootMark);
            sb.append(",\"proc_count\":").append(procCount);
            sb.append(",\"files_gone\":").append(filesGone);
            sb.append(",\"sr_clean\":").append(srClean);
            sb.append(",\"sr_left_text\":\"").append(jsonEsc(srLeftText)).append('"');
            sb.append(",\"sr_state\":\"").append(jsonEsc(srState)).append('"');
            sb.append(",\"sr_state_text\":\"").append(jsonEsc(srStateText)).append('"');
            sb.append(",\"sr_detail\":\"").append(jsonEsc(srDetail)).append('"');
            sb.append(",\"mm_state\":\"").append(jsonEsc(mmState)).append('"');
            sb.append(",\"mm_state_text\":\"").append(jsonEsc(mmStateText)).append('"');
            sb.append(",\"port_state\":\"").append(jsonEsc(portState)).append('"');
            sb.append(",\"port_text\":\"").append(jsonEsc(portText)).append('"');
            sb.append(",\"conclusion\":\"").append(jsonEsc(conclusion)).append('"');
            sb.append(",\"srboot_gone\":").append(srbootGone);
            sb.append(",\"mm_gone\":").append(mmGone);
            sb.append(",\"dir_count\":").append(dirCount);
            sb.append(",\"mm_proc_count\":").append(mmProcCount);
            sb.append(",\"scenario\":\"").append(jsonEsc(scenario)).append('"');
            sb.append(",\"total_ms\":").append(totalMs);
            sb.append(",\"logs\":[");
            for (int i = 0; i < logs.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(jsonEsc(logs.get(i))).append('"');
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /* ---------------- 灰度开关 ---------------- */

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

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

    /* ---------------- 部署参数配置（前端控件持久化） ---------------- */

    /** SR 链路独立开关（R2：只管 SR 侧，与地图链路开关互不牵连） */
    public static boolean linkSrOn(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_LINK_SR, true);
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean setLinkSrOn(Context ctx, boolean on) {
        try {
            prefs(ctx).edit().putBoolean(KEY_LINK_SR, on).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setLinkSrOn failed: " + t);
        }
        return linkSrOn(ctx);
    }

    /** srmon 取数开关（R3：默认 false —— 不写 srmon.on，走 fwd） */
    public static boolean cfgSrmonOn(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_SRMON, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setCfgSrmonOn(Context ctx, boolean on) {
        try {
            prefs(ctx).edit().putBoolean(KEY_SRMON, on).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setCfgSrmonOn failed: " + t);
        }
    }

    /** 取数模式：auto / fwd / mon / stream，非法值回落 auto */
    public static String cfgSrMode(Context ctx) {
        String m;
        try {
            m = prefs(ctx).getString(KEY_MODE, SrDeployer115.MODE_AUTO);
        } catch (Throwable t) {
            return SrDeployer115.MODE_AUTO;
        }
        return normMode(m);
    }

    public static String setCfgSrMode(Context ctx, String mode) {
        String m = normMode(mode);
        try {
            prefs(ctx).edit().putString(KEY_MODE, m).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setCfgSrMode failed: " + t);
        }
        return m;
    }

    private static String normMode(String m) {
        if (m == null) {
            return SrDeployer115.MODE_AUTO;
        }
        String v = m.trim().toLowerCase();
        if ("fwd".equals(v) || "mon".equals(v) || "stream".equals(v)) {
            return v;
        }
        return SrDeployer115.MODE_AUTO;
    }

    /** 车机接收端口（默认 7000；越界回落默认值） */
    public static int cfgRecvPort(Context ctx) {
        try {
            int p = prefs(ctx).getInt(KEY_RECV_PORT, RECV_PORT);
            return (p > 0 && p < 65536) ? p : RECV_PORT;
        } catch (Throwable t) {
            return RECV_PORT;
        }
    }

    public static int setCfgRecvPort(Context ctx, int port) {
        int p = (port > 0 && port < 65536) ? port : RECV_PORT;
        try {
            prefs(ctx).edit().putInt(KEY_RECV_PORT, p).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setCfgRecvPort failed: " + t);
        }
        /* v2.3.0beta10：取数帧端口变更后让接收服务按新端口重绑，否则仪表推到新端口、车机仍在 7000 听 */
        try {
            SrReceiverService.onRecvPortChanged();
        } catch (Throwable t) {
            Log.w(TAG, "notify recv port failed: " + t);
        }
        return p;
    }

    /**
     * beta38：主机地址规范化——去空白/scheme/路径/账号信息/合法端口，只保留主机名或 IP；
     * 为空或含非法字符时回退内置默认 172.20.1.40，避免旧值 "ftp://ip:2221" 之类送进 Socket 触发 UnknownHost。
     */
    static String normalizeHost(String raw) {
        String def = SrRuntime.DEFAULT_HOST;
        if (raw == null) {
            return def;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return def;
        }
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        if (!s.startsWith("[")) {
            int colon = s.indexOf(':');
            if (colon > 0) {
                String tail = s.substring(colon + 1);
                boolean digits = tail.length() > 0;
                for (int i = 0; i < tail.length(); i++) {
                    if (tail.charAt(i) < '0' || tail.charAt(i) > '9') {
                        digits = false;
                        break;
                    }
                }
                if (digits) {
                    s = s.substring(0, colon);
                }
            }
        }
        s = s.trim();
        if (s.isEmpty() || s.length() > 64) {
            return def;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_'
                    || c == ':' || c == '[' || c == ']';
            if (!ok) {
                return def;
            }
        }
        return s;
    }

    /** 仪表地址（默认取 SrRuntime 的 172.20.1.40）；beta38 起读取时规范化非法旧值。 */
    public static String cfgHost(Context ctx) {
        try {
            String h = prefs(ctx).getString(KEY_HOST, SrRuntime.DEFAULT_HOST);
            return normalizeHost(h);
        } catch (Throwable t) {
            return SrRuntime.DEFAULT_HOST;
        }
    }

    /**
     * beta38 一次性配置迁移：beta35 起连接配置页不再暴露可编辑控件，旧版本可能遗留错误的
     * host / FTP 端口 / 账号 / 密码 / PASV 值；首次运行本版本时统一恢复内置默认连接参数
     * （172.20.1.40 / 2221 / p7assist@xpeng / p7@local / PASV=true），其余业务开关保持不动。
     */
    public static void ensureCfgDefaults(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            SharedPreferences p = prefs(ctx);
            int schema = p.getInt(KEY_CFG_SCHEMA, 0);
            if (schema >= CFG_SCHEMA) {
                return;
            }
            p.edit()
                    .putString(KEY_HOST, SrRuntime.DEFAULT_HOST)
                    .putInt(KEY_FTP_PORT, 2221)
                    .putString(KEY_FTP_USER, FtpChannel.DEFAULT_USER)
                    .putString(KEY_FTP_PASS, FtpChannel.DEFAULT_PASS)
                    .putBoolean(KEY_PASV, true)
                    .putInt(KEY_CFG_SCHEMA, CFG_SCHEMA)
                    .apply();
            Log.i(TAG, "cfg migrate -> defaults host=" + SrRuntime.DEFAULT_HOST
                    + " ftp=2221 user=" + FtpChannel.DEFAULT_USER + " pasv=true");
        } catch (Throwable t) {
            Log.w(TAG, "ensureCfgDefaults failed: " + t);
        }
    }

    /** beta38：恢复默认连接参数（host / FTP 端口 / 账号 / 密码 / PASV），保留接收端口与模式等开关。 */
    public static void resetCfgConn(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            prefs(ctx).edit()
                    .putString(KEY_HOST, SrRuntime.DEFAULT_HOST)
                    .putInt(KEY_FTP_PORT, 2221)
                    .putString(KEY_FTP_USER, FtpChannel.DEFAULT_USER)
                    .putString(KEY_FTP_PASS, FtpChannel.DEFAULT_PASS)
                    .putBoolean(KEY_PASV, true)
                    .putInt(KEY_CFG_SCHEMA, CFG_SCHEMA)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "resetCfgConn failed: " + t);
        }
        try {
            LinkCmd.setHost(SrRuntime.DEFAULT_HOST);
        } catch (Throwable ignore) {
        }
        try {
            Mm7.configureFtp(ctx);
        } catch (Throwable ignore) {
        }
    }

    /** FTP 端口（默认 2221） */
    public static int cfgFtpPort(Context ctx) {
        try {
            int p = prefs(ctx).getInt(KEY_FTP_PORT, 2221);
            return (p > 0 && p < 65536) ? p : 2221;
        } catch (Throwable t) {
            return 2221;
        }
    }

    /** FTP 账号（默认 p7assist@xpeng） */
    public static String cfgFtpUser(Context ctx) {
        try {
            String u = prefs(ctx).getString(KEY_FTP_USER, "p7assist@xpeng");
            return (u == null || u.trim().isEmpty()) ? "p7assist@xpeng" : u.trim();
        } catch (Throwable t) {
            return "p7assist@xpeng";
        }
    }

    /**
     * FTP 密码：默认 p7@local；beta38 起区分「未配置」与「显式配置为空密码」：
     * prefs 无该 key → 默认密码；有该 key 且为空串 → 显式空密码（供 root/空密码等账号使用）。
     */
    public static String cfgFtpPass(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            if (!p.contains(KEY_FTP_PASS)) {
                return FtpChannel.DEFAULT_PASS;
            }
            String v = p.getString(KEY_FTP_PASS, "");
            return v == null ? "" : v;
        } catch (Throwable t) {
            return FtpChannel.DEFAULT_PASS;
        }
    }

    /** PASV 被动模式（默认 true；false 时走 PORT 主动模式） */
    public static boolean cfgPasv(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_PASV, true);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 一次性写入仪表连接配置（地址 / FTP 端口 / 账号 / PASV），密码保持原值 */
    public static String setCfgConn(Context ctx, String host, int ftpPort, String user, boolean pasv) {
        return setCfgConn(ctx, host, ftpPort, user, null, pasv);
    }

    /**
     * 一次性写入仪表连接配置（地址 / FTP 端口 / 账号 / 密码 / PASV）。
     * <p>v2.2.31-sr-port：对齐车友部署页 5 个连接控件（#dpHost / #dpPort / #dpUser /
     * #dpPass / #dpMode）。beta38：pass=null 表示保持已有密码；pass="" 表示显式配置空密码。</p>
     */
    public static String setCfgConn(Context ctx, String host, int ftpPort, String user, String pass, boolean pasv) {
        String h = normalizeHost(host);
        int fp = (ftpPort > 0 && ftpPort < 65536) ? ftpPort : 2221;
        String u = (user == null || user.trim().isEmpty()) ? FtpChannel.DEFAULT_USER : user.trim();
        try {
            android.content.SharedPreferences.Editor ed = prefs(ctx).edit()
                    .putString(KEY_HOST, h)
                    .putInt(KEY_FTP_PORT, fp)
                    .putString(KEY_FTP_USER, u)
                    .putBoolean(KEY_PASV, pasv)
                    .putInt(KEY_CFG_SCHEMA, CFG_SCHEMA);
            if (pass != null) ed.putString(KEY_FTP_PASS, pass);
            ed.apply();
        } catch (Throwable t) {
            Log.w(TAG, "setCfgConn failed: " + t);
        }
        /* v2.3.0beta10：短命令出口同步到最新仪表地址，避免自定义 host 后短命令仍打默认地址 */
        try {
            LinkCmd.setHost(h);
        } catch (Throwable ignore) {
        }
        try {
            Mm7.configureFtp(ctx);   // beta36 r18：地图部署同步新配置
        } catch (Throwable ignore) {
        }
        return "{\"host\":\"" + jsonEsc(h) + "\",\"ftpPort\":" + fp
                + ",\"user\":\"" + jsonEsc(u) + "\",\"pasv\":" + pasv
                + ",\"recvPort\":" + cfgRecvPort(ctx) + ",\"mode\":\"" + cfgSrMode(ctx)
                + "\",\"srmon\":" + cfgSrmonOn(ctx) + "}";
    }

    /** 当前配置快照（供前端初始化控件；pass 明文回显，与车友 #dpPass 行为一致） */
    public static String cfgJson(Context ctx) {
        return "{\"host\":\"" + jsonEsc(cfgHost(ctx)) + "\",\"ftpPort\":" + cfgFtpPort(ctx)
                + ",\"user\":\"" + jsonEsc(cfgFtpUser(ctx)) + "\",\"pass\":\"" + jsonEsc(cfgFtpPass(ctx))
                + "\",\"pasv\":" + cfgPasv(ctx)
                + ",\"recvPort\":" + cfgRecvPort(ctx) + ",\"mode\":\"" + cfgSrMode(ctx)
                + "\",\"srmon\":" + cfgSrmonOn(ctx) + ",\"linkSr\":" + linkSrOn(ctx) + "}";
    }

    public static boolean isRunning() {
        TaskLock.reap();
        return RUNNING.get();
    }

    /* ---------------- 资源读取 ---------------- */

    static byte[] readAsset(Context ctx, String name) throws IOException {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_DIR + "/" + name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignore) {
                }
            }
        }
    }

    /**
     * 脚本统一 LF：仪表 busybox 的 sh/awk 遇到 CRLF 会报 "not found" 或语法错误。
     * srfwd 是 ELF 二进制，严禁做任何字符处理，必须字节原样投送。
     */
    private static byte[] scriptBytes(byte[] raw) {
        boolean hasCr = false;
        for (byte b : raw) {
            if (b == '\r') {
                hasCr = true;
                break;
            }
        }
        if (!hasCr) return raw;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
        for (byte b : raw) {
            if (b != '\r') bos.write(b);
        }
        return bos.toByteArray();
    }

    public static String assetInfoJson(Context ctx) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"dir\":\"").append(ASSET_DIR).append('"');
        sb.append(",\"files\":").append(FILES.length);
        long size = -1L;
        String sha = "";
        String err = "";
        try {
            byte[] bin = readAsset(ctx, "srfwd");
            size = bin.length;
            sha = FtpChannel.md5Hex(bin);
        } catch (Throwable t) {
            err = String.valueOf(t.getMessage());
        }
        sb.append(",\"srfwd_size\":").append(size);
        sb.append(",\"srfwd_md5\":\"").append(jsonEsc(sha)).append('"');
        sb.append(",\"srfwd_expect_size\":").append(SRFWD_SIZE);
        sb.append(",\"srfwd_expect_sha256\":\"").append(SRFWD_SHA256).append('"');
        sb.append(",\"size_ok\":").append(size == SRFWD_SIZE);
        if (!err.isEmpty()) sb.append(",\"error\":\"").append(jsonEsc(err)).append('"');
        sb.append('}');
        return sb.toString();
    }

    /* ---------------- 部署 ---------------- */

    public static Result deploy(Context ctx, String host, int port, Callback cb) {
        return deploy(ctx, host, port, cb, false);
    }

    /**
     * 部署 SR 链路（v1.1 短命令版）：FTP 2221 投送 + {@code p7setup.sh s}/{@code u}。
     *
     * <p>FTP 不支持 STOR 时只写日志、不回退 30510 base64 分片，流程继续。
     */
    public static Result deploy(Context ctx, String host, int port, Callback cb, boolean force) {
        long t0 = System.currentTimeMillis();
        final Result r = new Result();
        r.host = host;
        r.stage = "DEPLOY";
        r.channel = CHANNEL_FTP;
        r.scenario = "sr";
        boolean srmonOn = cfgSrmonOn(ctx);
        String srMode = cfgSrMode(ctx);
        /* v2.3.0beta10：用户显式部署前复位 30510 熔断计数并同步仪表地址 */
        MeterRpc.rearm();
        LinkCmd.setHost(host);
        /* 仪表连接参数按前端配置注入 115 部署器（端口 / 账号 / PASV） */
        SrDeployer115.ftpPort = cfgFtpPort(ctx);
        SrDeployer115.ftpUser = cfgFtpUser(ctx);
        SrDeployer115.ftpPass = cfgFtpPass(ctx);
        SrDeployer115.ftpPasv = cfgPasv(ctx);
        r.add("链路| 车友 v1.10.115 部署链路（12 件全量 + PASV 优先 + 逐件回读校验）");
        r.add("参数| 仪表 " + host + ":" + SrDeployer115.ftpPort + "，账号 " + SrDeployer115.ftpUser
                + "，PASV=" + SrDeployer115.ftpPasv + "，接收端口 " + port
                + "，取数模式 " + srMode + "，srmon.on=" + (srmonOn ? "写" : "不写"));
        SrDeployer115.Result v = SrDeployer115.deploy(ctx, host, port, srmonOn, srMode,
                new SrDeployer115.Sink() {
            @Override
            public void log(String msg) {
                r.add("v115> " + msg);
            }
        });
        for (String s : v.steps) {
            r.add("v115| " + s);
        }
        for (String s : v.errors) {
            r.add("v115! " + s);
        }
        for (String s : v.warnings) {
            r.add("v115~ " + s);
        }
        /* v1.10.115 对齐：ok 以部署器最终结论为准（投送/回读/在位校验 + 拉起命令是否成功下发），
         * 不再用 errors 非空一票否决（告警不阻断），帧状态作为独立字段透出。 */
        r.ok = v.ok;
        r.stage = v.stage;
        r.channel = CHANNEL_30510.equals(v.channel) ? CHANNEL_30510 : CHANNEL_FTP;
        r.filesOk = v.fileOk;
        r.filesTotal = v.fileTotal;
        r.needReboot = v.needReboot;
        r.procCount = v.frameFresh ? 1 : -1;
        r.launched = v.launched;
        r.frameFresh = v.frameFresh;
        r.frameAgeMs = v.frameAgeMs;
        r.ftpMode = v.ftpMode;
        r.ftpAccount = v.ftpAccount;
        r.conclusion = v.conclusion;
        r.message = v.conclusion;
        /* v2.3.0beta10：部署成功必须落「已部署」标记 —— SrAutoStart.tryStart / SrBootReceiver
         * 都以 SrRuntime.isDeployedOnce() 为前置条件，旧实现从未调用 markDeployed，
         * 导致部署页「开机拉起（App 侧）」开关永远不生效。 */
        if (r.ok) {
            try {
                SrRuntime.markDeployed(ctx, host);
            } catch (Throwable t) {
                Log.w(TAG, "markDeployed failed: " + t);
            }
        }
        return finish(r, t0, cb);
    }

    /**
     * 旧部署实现（v1.1 短命令版，保留备查，正常流程不再走到）：
     * FTP 2221 投送 + p7setup.sh s/u。
     *
     * @deprecated v2.2.31-sr-port 起全量走 {@link SrDeployer115}（R1：12 件 sr_probe 资产），
     *             本方法仅作历史对照，调用它会回到旧的 1 件 sr_fwd 口径，禁止在生产路径使用。
     */
    @Deprecated
    public static Result deployLegacy(Context ctx, String host, int port, Callback cb, boolean force) {
        Result r = new Result();
        r.stage = "DEPLOY";
        r.host = host;
        r.scenario = "sr";
        long t0 = System.currentTimeMillis();
        try {
            if (cb != null) {
                cb.onStep(1, "投送链路脚本", "FTP " + cfgFtpPort(ctx) + " 优先；不支持 STOR 时只记日志", true);
            }
            LinkScript.Result sp = LinkScript.deploy(ctx);
            if (sp != null) {
                if (sp.steps != null) {
                    for (String s : sp.steps) {
                        r.logs.add("script| " + s);
                    }
                }
                r.logs.add("script| mode=" + sp.mode + " bytes=" + sp.bytes + " " + sp.note);
                if ("already".equals(sp.mode)) {
                    r.logs.add("script| 说明：mode=already 指远端 p7setup.sh 与本地逐字节一致、本次未重传，"
                            + "仍做了语法与回读校验；它表示「已是最新」，不是「跳过部署」");
                } else if ("ftp".equals(sp.mode)) {
                    r.logs.add("script| 说明：mode=ftp 指本次已把 p7setup.sh 整份重传并校验落盘");
                }
                if (!"ftp".equals(sp.mode)) {
                    r.logs.add("script| 未走 FTP STOR，按设计只记日志、不回退 base64 分片，流程继续");
                }
            }
            /* v2.2.25-beta9（方案 B）：只投送车友方案的仪表侧取数内核 1 件（srfwd 二进制）到 /data/sr/。
             * 不投 srfwd.sh，仪表侧不跑任何 while+wait 重拉壳，控制权全部留在 App 侧。
             * 部署完成标准 = 1 件就位（仪表 sr_req=1）且链路在跑。 */
            String[][] assets = {
                    {"sr_fwd/srfwd", "sr/srfwd"},
            };
            List<String> up = new ArrayList<String>();
            int okCount = 0;
            for (String[] a : assets) {
                boolean ok;
                if (a[0].endsWith("srfwd")) {
                    ok = LinkScript.pushBinaryAsset(ctx, a[0], a[1], up);
                } else {
                    ok = LinkScript.pushAsset(ctx, a[0], a[1], up);
                }
                if (ok) {
                    okCount++;
                }
            }
            for (String s : up) {
                r.logs.add("push| " + s);
            }
            /* /data/sr/port 记录 App 实际接收端口，p7setup.sh s1 会先读它再作为位置参数
             * 传给 srfwd.sh（避免今后改端口后仪表仍按 7000 回连）；写失败只记日志，不影响链路。 */
            boolean portOk = LinkScript.pushText(ctx, "sr/port", RECV_PORT + "\n", up);
            if (!portOk) {
                r.logs.add("port| 写入 sr/port 失败，仪表将使用默认端口 7000");
            }
            r.filesOk = okCount;
            r.filesTotal = assets.length;
            if (cb != null) {
                cb.onStep(2, "投送 SR 运行文件",
                        okCount + "/" + assets.length + " 成功（失败只记日志，不回退分片）",
                        okCount == assets.length);
            }
            /* v2.2.30：部署只做一件事 —— 把 SR 脚本投送到仪表 /data/sr，不在部署里自动拉起取数进程。
             * 拉起 / 停止统一由设置页「仪表 SR」开关下发（s1 / t1 → p7setup.sh start_one sr / stop_one sr），
             * 与链路部署页「部署脚本 / 清除脚本 / 自检」的职责严格分开：
             *   链路部署页「SR 部署」   → 只投送脚本
             *   链路部署页「SR 链路移除」→ 只清除脚本
             *   链路部署页「链路自检」   → 只校验脚本是否就位、取数进程是否在跑
             *   设置页「仪表 SR」开关    → 拉起 / 停止仪表侧 SR 取数程序
             * 若部署前取数内核已在跑（用户已打开开关），保持不动并如实说明，绝不停掉它。 */
            /* 用户显式部署：先复位熔断计数，否则通道一旦判定异常，连状态都读不回来。 */
            MeterRpc.rearm();
            MmRpcDeployer.Status s = MmRpcDeployer.parseStatus(MmRpcDeployer.statusText());
            r.logs.add("status| " + s.brief());
            /* v2.2.25-beta4（D1）：SR 结果只认 SR 自己的域（sr=1 且 srpid 有效）。
             * beta3 误用 l1()（= grabAlive()，小地图取帧守护），SR 正常但小地图未跑时会误报失败。
             * v2.2.30：部署完成标准 = 取数内核 1 件（srfwd）就位（仪表 sr_req=1），不再要求「链路在跑」，
             * 因为本轮起「在跑」由设置页开关负责，部署与拉起解耦。 */
            boolean filesReady = s.srReq == assets.length;
            boolean runningNow = s.parsed && s.srOk();
            r.ok = s.parsed && filesReady;
            r.stage = r.ok ? "DONE" : "VERIFY";
            r.add("口径| 部署判据 = 取数内核 1 件（srfwd）就位即成功，不含是否已拉起（拉起由设置页「仪表 SR」开关下发 s1）");
            r.add("口径| 清除/自检判据 = 全版本 SR 并集 12 件全部不存在（/data/sr 11 件 + probe 12 件）");
            if (r.ok) {
                r.message = "部署完成：SR 脚本 " + s.srReq + "/" + assets.length
                        + " 件已投送到仪表 /data/sr（sr=" + s.sr + " autoboot=" + s.autoboot
                        + (s.autoboot == 0 ? "，无开机自启" : "，有 " + s.autoboot + " 行历史开机自启残留（不影响本次部署，想清掉可点「SR 链路移除」）")
                        + "），本次不自动拉起取数进程；"
                        + (runningNow
                        ? "取数进程当前已在运行（srpid=" + s.srpid + "），无需重复打开设置页开关"
                        : "请到设置页打开「仪表 SR」开关拉起取数进程"
                                + "（FTP 投送不带执行权限，所以首次拉起前点「链路自检」会显示「脚本不可执行」，"
                                + "开一次开关即自动补 0755，属正常现象，不是部署失败）");
            } else if (!s.parsed) {
                r.message = "部署失败：30510 无状态回包，无法确认脚本是否落位（详见日志；请确认仪表在线、"
                        + "30510 通道可用后重试）";
            } else if (!filesReady) {
                r.message = s.srReq < 0
                        ? "部署失败：仪表状态里没有 sr_req 字段（仪表脚本为旧版），无法确认 srfwd 是否落位；"
                                + "请先重投仪表脚本（本操作已投送 LinkScript，若仍缺失请检查 FTP " + cfgFtpPort(ctx) + " 与 /data/sr 写权限）"
                        : "部署失败：SR 脚本仅 " + s.srReq + "/" + assets.length
                                + " 件就位到仪表 /data/sr（sr_req 口径见 p7setup.sh verify），sr=" + s.sr
                                + "（详见日志）";
                MmRpcDeployer.collectDiagFor(r.logs);
            } else {
                r.message = "部署失败：sr=" + s.sr + " srpid=" + s.srpid
                        + " syntax=" + s.syntax + "（详见日志；grab=" + s.grab + " 属小地图链路，与 SR 无关）";
                MmRpcDeployer.collectDiagFor(r.logs);
            }
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.message = "部署异常：" + t;
            r.logs.add("exception| " + t);
        }
        r.totalMs = System.currentTimeMillis() - t0;
        if (cb != null) {
            cb.onStep(3, "校验落位", r.message, r.ok);
            cb.onStep(4, "完成", r.message, r.ok);
        }
        /* v2.2.30：部署结论必须落到 sr_deploy.log —— 用户要求「成功/失败都要在日志说明」，
         * 只回传前端 lastResult 会随 App 重启丢失，落盘后 pullNative 仍能看到本次结论。 */
        SrBridge.appendExternal(ctx, "[SR部署] " + (r.ok ? "成功" : "失败") + "：" + r.message
                + "（耗时 " + r.totalMs + "ms" + (r.ok ? "" : "，失败环节 " + r.stage) + "）");
        return r;
    }

    /* ---------------- 一键还原 ---------------- */

    public static Result restore(Context ctx, String host, int port, Callback cb) {
        return restore(ctx, host, port, cb, "all");
    }

    /**
     * 真实回滚：停进程 → 删投送文件 → 还原 p7boot.sh → 处理 srboot.sh 自启 → 清 rc.local → 回读终检。
     *
     * scenario=all：SR 链路 + 小地图链路全部还原
     * scenario=sr ：只还原 SR；小地图若仍在部署，把 srboot.sh 改写成只含小地图拉起块，地图继续可用
     * scenario=mm ：只还原小地图（走 LinkCmd.CMD_RESTORE_MM，即 p7setup.sh rm，SR 脚本与自启不动）
     *
     * 每一步都回读校验；任一步不通过即 ok=false，并把失败环节写入 stage / message，
     * 禁止"删了几个文件就报成功"。
     */
    public static Result restore(Context ctx, String host, int port, Callback cb, String scenario) {
        return restore(ctx, host, port, cb, scenario, false);
    }

    /**
     * 一键还原（v1.1 短命令版）：只发一条 {@code p7setup.sh rs}，脚本内一次完成
     * 「停进程 → 删投送文件 → 撤四处开机自启（rc.local 行 / p7boot.sh 段 / boot_extra.sh / srboot 入口）」，
     * 再用一条 {@code p7setup.sh u} 复核，全程无长命令、不会堵死 30510。
     */
    public static Result restore(Context ctx, String host, int port, Callback cb, String scenario, boolean force) {
        if ("mm".equals(scenario)) {
            return restoreMm(ctx, host, cb);
        }
        long t0 = System.currentTimeMillis();
        final Result r = new Result();
        r.host = host;
        r.stage = "RESTORE";
        r.scenario = scenario == null ? "all" : scenario;
        r.add("链路| 已切换到车友 v1.10.115 还原链路（srbootuninstall.sh 卸自启 → srstop.sh 停进程清文件 → SRSTOP_DONE 复查）");
        /* 用户显式还原同样视为一次复位机会（beta3 熔断解除入口）。 */
        MeterRpc.rearm();
        LinkCmd.setHost(host);
        /* v2.3.0beta10：还原也要按前端连接配置注入 FTP 参数（旧实现漏注入，改过端口/密码后还原必失败） */
        SrDeployer115.ftpPort = cfgFtpPort(ctx);
        SrDeployer115.ftpUser = cfgFtpUser(ctx);
        SrDeployer115.ftpPass = cfgFtpPass(ctx);
        SrDeployer115.ftpPasv = cfgPasv(ctx);
        SrDeployer115.Result v = SrDeployer115.restore(ctx, host, new SrDeployer115.Sink() {
            @Override
            public void log(String msg) {
                r.add("v115> " + msg);
            }
        });
        for (String s : v.steps) {
            r.add("v115| " + s);
        }
        for (String s : v.errors) {
            r.add("v115! " + s);
        }
        r.ok = v.ok;
        r.stage = v.stage;
        r.channel = v.channel == null || v.channel.isEmpty() ? CHANNEL_30510 : v.channel;
        r.srbootGone = v.ok;
        r.conclusion = v.conclusion;
        r.message = v.conclusion;
        return finish(r, t0, cb);
    }

    /** 旧还原实现（p7setup.sh rs 单条短命令版，保留备查，正常流程不再走到）。 */
    public static Result restoreLegacy(Context ctx, String host, int port, Callback cb, String scenario, boolean force) {
        if ("mm".equals(scenario)) {
            return restoreMm(ctx, host, cb);
        }
        Result r = new Result();
        r.stage = "RESTORE";
        r.host = host;
        r.scenario = scenario == null ? "all" : scenario;
        long t0 = System.currentTimeMillis();
        try {
            if (cb != null) {
                cb.onStep(1, "一键还原 SR", "单条短命令 p7setup.sh rs", true);
            }
            /* 用户显式还原同样视为一次复位机会（beta3 熔断解除入口）。 */
            MeterRpc.rearm();
            /* v2.2.30：清除前先记一次原状。仪表本来就没有 SR 脚本时，rs 跑完同样是
             * sr=0 + sr_clean=1，若直接报「12 件已全部删除」会让人以为刚才真的删掉了东西。 */
            MmRpcDeployer.Status sb = MmRpcDeployer.parseStatus(MmRpcDeployer.statusText());
            boolean wasClean = sb.parsed && "0".equals(sb.sr) && sb.srWipedOut();
            r.logs.add("before| " + sb.brief());
            LinkCmd.R a = LinkCmd.execShort(LinkCmd.CMD_RESTORE_SR);
            String aOut = a == null ? "" : a.out;
            r.logs.add("cmd| " + LinkCmd.oneLine(aOut));
            if (cb != null) {
                cb.onStep(1, "一键还原 SR", LinkCmd.oneLine(aOut), a != null && a.ok);
            }
            MmRpcDeployer.Status s = MmRpcDeployer.parseStatus(MmRpcDeployer.statusText());
            r.logs.add("verify| " + s.brief());
            if (cb != null) {
                cb.onStep(2, "复核", s.brief(), s.parsed);
            }
            /* v2.2.25-beta11：清理完成标准 = 全版本 SR 文件并集 12 件（/data/sr 11 件 + probe 12 件，
             * 共 23 个文件位）全部不存在 + 进程已停 + 开机自启无残留。
             * 判据取仪表侧 sr_clean（脚本内按同一份清单算好），旧脚本没有该字段时退回 sr_files<=0。
             * 12 件 = srfwd / srfwd.sh / srboot.sh / srbootinstall.sh / srbootuninstall.sh /
             *       srwatch.sh / srmon.sh / srmon.awk / srstream.sh / srframe.sh / srparse.awk /
             *       probe_version。 */
            boolean srWiped = s.srWipedOut();
            r.srClean = srWiped;
            r.srLeftText = s.srLeftText();
            r.filesGone = "0".equals(s.sr) && srWiped;
            r.srbootGone = s.autoboot == 0;
            r.rcOk = s.autoboot == 0;
            r.rcCount = s.autoboot;
            r.p7bootMark = s.autoboot == 0;
            r.procCount = "0".equals(s.sr) ? 0 : 1;
            /* v2.2.30：清除成功的判据收回到用户语义 —— 「仪表上的 SR 脚本已清掉、取数进程已停」。
             * 原来把 autoboot==0 也算进 ok，rc.local / p7boot 里若还有旧吊起行没删掉（分区只读、
             * 或行被别的逻辑改写），哪怕 12 件脚本全删净、进程已停，界面也报「清除失败」，
             * 与仪表侧 p7setup.sh 的口径相反（脚本里 autoboot 只写 note、不改 ok）。
             * 现在自启残留只作提示，不阻塞清除结论。 */
            r.ok = s.parsed && "0".equals(s.sr) && srWiped;
            r.stage = r.ok ? "DONE" : "VERIFY";
            /* v2.2.30：清除失败必须说清是哪一类，否则「sr=，共 12 件仍有残留」会把人引到错方向：
             * 通道不通时根本没执行删除，跟「删了但没删干净」是两回事。 */
            if (r.ok) {
                String autoNote = (s.autoboot == 0
                        ? "开机自启残留=0（自启行已清掉）"
                        : ("开机自启残留=" + s.autoboot + " 行未清掉，多为 rc.local / p7boot 分区只读，"
                                + "不影响本次脚本清除，需要彻底清可再点一次「SR 链路移除」"));
                r.message = wasClean
                        ? ("清除完成：仪表原本就已是干净状态（/data/sr 下 12 件 SR 脚本均不存在，取数进程未运行），"
                                + "本次没有需要删除的文件；" + autoNote + "；需要用时点「SR 部署」投送脚本")
                        : ("清除完成：仪表 /data/sr 下全版本 12 件 SR 脚本已全部删除，取数进程已停（sr=" + s.sr
                                + "）；" + autoNote + "；需要再用时重新点「SR 部署」");
            } else if (!s.parsed) {
                r.message = "清除失败：仪表 30510 无状态回包，删除命令未获确认（清除必须经 30510 下发）；"
                        + "请确认仪表在线、30510 通道通畅后，再点一次「SR 链路移除」";
            } else if (!srWiped) {
                r.message = "清除失败：12 件并未全部删掉 —— " + r.srLeftText + "（sr=" + s.sr
                        + "，sr_files=" + s.srFiles + "）；可再点一次「SR 链路移除」重试";
            } else {
                /* 走到这里只剩一种可能：脚本 12 件已删净，但取数进程还在跑（sr=1）。
                 * 原来这段文案写「脚本已删但仍有残留项 … autoboot=0 才算清除干净」，与实际原因无关。 */
                r.message = "清除失败：SR 脚本已删净，但仪表取数进程仍活着（sr=" + s.sr
                        + "，可能是进程在删除前一刻被设置页「仪表 SR」重新拉起）；"
                        + "请到设置页关闭「仪表 SR」开关后再点一次「SR 链路移除」";
            }
            r.add("验收| " + (srWiped
                    ? "全版本 12 件已全部清空（/data/sr 11 件 + probe 12 件 = 23 个文件位均不存在）"
                    : "仍有残留：" + r.srLeftText + "，sr_files=" + s.srFiles
                            + "（12 件全部不存在才算清除干净）"));
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.message = "还原异常：" + t;
            r.logs.add("exception| " + t);
        }
        r.totalMs = System.currentTimeMillis() - t0;
        if (cb != null) {
            cb.onStep(3, "完成", r.message, r.ok);
        }
        /* v2.2.30：清除结论同样落盘，用户要求「清除成功/失败都要在日志说明」。 */
        SrBridge.appendExternal(ctx, "[SR清除] " + (r.ok ? "成功" : "失败") + "：" + r.message
                + "（耗时 " + r.totalMs + "ms" + (r.ok ? "" : "，失败环节 " + r.stage) + "）");
        return r;
    }

    /** 只还原小地图：经 LinkCmd.CMD_RESTORE_MM（p7setup.sh rm）停 mm 进程 + 删 mm 脚本，SR 链路保持不动 */
    /** 只还原小地图（v1.1：单条短命令 {@code p7setup.sh rm}），SR 链路保持不动。 */
    private static Result restoreMm(Context ctx, String host, Callback cb) {
        Result r = new Result();
        r.stage = "RESTORE_MM";
        r.host = host;
        r.scenario = "mm";
        long t0 = System.currentTimeMillis();
        try {
            /* beta38：用户显式还原小地图入口同样复位熔断计数 */
            MeterRpc.rearm();
            LinkCmd.setHost(host);
            if (cb != null) {
                cb.onStep(1, "还原小地图", "单条短命令 p7setup.sh rm", true);
            }
            LinkCmd.R a = LinkCmd.execShort(LinkCmd.CMD_RESTORE_MM);
            r.logs.add("cmd| " + LinkCmd.oneLine(a == null ? "" : a.out));
            MmRpcDeployer.Status s = MmRpcDeployer.parseStatus(MmRpcDeployer.statusText());
            r.logs.add("verify| " + s.brief());
            r.mmGone = "0".equals(s.mm);
            r.mmProcCount = "0".equals(s.mm) ? 0 : 1;
            r.ok = s.parsed && "0".equals(s.mm);
            r.stage = r.ok ? "DONE" : "VERIFY";
            r.message = r.ok
                    ? "小地图已还原：mm=" + s.mm + " 自启残留=" + s.autoboot
                    : "小地图还原未达预期：mm=" + s.mm + "（详见日志）";
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.message = "小地图还原异常：" + t;
            r.logs.add("exception| " + t);
        }
        r.totalMs = System.currentTimeMillis() - t0;
        if (cb != null) {
            cb.onStep(2, "完成", r.message, r.ok);
        }
        return r;
    }

    /* ---------------- 还原辅助（全部带回读校验） ---------------- */

    /** 30510 可用时的删除命令：SR 文件 + 小地图文件 + pid/port/日志/状态目录，最后尝试 rmdir */

    /** 杀进程（可选含小地图）：模式串拆开写，避免把执行本命令的 sh 自己匹配进来杀掉 */

    /** 进程回读：SRPROC_n（SR 链路）+ MMPROC_n（小地图/桥） */

    /** 30510 不可用时的兜底：逐个 FTP DELE，再回读 SIZE 确认真的没了 */
    private static boolean ftpDelAll(FtpChannel ftp, boolean withMm, Result r) {
        List<String> todo = new ArrayList<>(32);
        for (String n : FILES) todo.add(FTP_DIR + "/" + n);
        String[] runtime = {"port", "srmon.on", "srfwd.pid", "srfwd_sh.pid", "srwatch.pid", ".dbus_env", ".wtest"};
        for (String n : runtime) todo.add(FTP_DIR + "/" + n);
        if (withMm) {
            todo.add(FTP_DIR + "/mmframe.sh");
            todo.add(FTP_DIR + "/mmstream.sh");
            todo.add(FTP_DIR + "/mmstream.pid");
            todo.add(FTP_DIR + "/srboot.sh.mmbak");
        }
        int gone = 0;
        for (String path : todo) {
            try {
                ensureFtp(ftp);
                boolean del = ftp.del(path);
                long sz = -1L;
                try {
                    sz = ftp.size(path);
                } catch (Throwable ignore) {
                }
                if (sz < 0) {
                    gone++;
                } else {
                    r.add("✗ " + path + " 仍在（del=" + del + " size=" + sz + "）");
                }
            } catch (Throwable t) {
                r.add("✗ 删除 " + path + " 异常：" + safe(t));
            }
        }
        r.add("FTP 删除 " + gone + "/" + todo.size());
        return gone == todo.size();
    }

    /**
     * 还原 p7boot.sh：优先用 srchejibak 备份回写，无备份则按行剥离；
     * 回读确认不残留 MARK 与旧注释标记，残留即返回 true（表示仍脏）。
     */

    /**
     * srboot.sh 处理（v1.2 起一律删除，不再改写保留任何拉起块）：
     * 无论 scenario 是 all / sr / mm，都只删除 srboot.sh 与其备份，回读 SIZE&lt;0 确认。
     *
     * <p>设计约束：任何代码路径都不得向仪表写入开机自启，因此历史上"改写为只含小地图拉起块"
     * 的分支（依赖 MmDeployer.mmOnlyBoot / BOOT_MARK）已整体移除；小地图同样不再自启，
     * 两条链路的启动都只由 App 短命令 {@code p7setup.sh s} 触发。</p>
     */
    private static boolean handleSrboot(FtpChannel ftp, Result r) {
        String[] targets = {
                FTP_DIR + "/srboot.sh",
                FTP_DIR + "/srboot.sh.mmbak",
                FTP_DIR + "/srboot.sh.srchejibak"
        };
        boolean gone = true;
        for (String path : targets) {
            try {
                ensureFtp(ftp);
                ftp.del(path);
                long sz = -1L;
                try {
                    sz = ftp.size(path);
                } catch (Throwable ignore) {
                }
                if (sz >= 0) {
                    gone = false;
                    r.add("✗ " + path + " 仍存在（size=" + sz + "）");
                }
            } catch (Throwable t) {
                if (ftpExists(ftp, path)) {
                    gone = false;
                    r.add("✗ 删除 " + path + " 失败：" + safe(t));
                }
            }
        }
        r.add(gone ? "✓ srboot.sh 与自启备份已删除" : "✗ srboot.sh 删除不完整");
        return gone;
    }

    private static void ensureFtp(FtpChannel ftp) throws IOException {
        if (!ftp.isOpen()) ftp.open(FTP_OPEN_TIMEOUT_MS);
        ftp.setDataTimeout(FTP_DATA_TIMEOUT_MS);
    }

    private static boolean ftpExists(FtpChannel ftp, String remote) {
        try {
            ensureFtp(ftp);
            return ftp.size(remote) >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 部署自检（不写仪表，仅校验包内资产） */
    /* ---------------- v2.2.16：仪表诊断（一键取证，供截图反馈） ---------------- */

    public static Result diagnose(Context ctx, String host, int port) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        r.host = host;
        r.stage = "DIAG";
        r.channel = CHANNEL_FTP;
        FtpChannel ftp = null;
        try {
            r.add("===== 仪表诊断 " + host + " =====");
            r.add("连接配置：host=" + cfgHost(ctx) + " ftp=" + cfgFtpPort(ctx)
                    + " user=" + cfgFtpUser(ctx) + " pasv=" + cfgPasv(ctx));
            r.add("探活 " + port + "(FTP)=" + (probeTcp(host, port, 800) ? "开" : "不通")
                    + " ｜ 30510(RPC)=" + (probeTcp(host, MeterRpc.PORT, 800) ? "开" : "不通")
                    + " ｜ 7000(抓帧)=" + (probeTcp(host, RECV_PORT, 800) ? "开" : "不通"));
            ftp = LinkFtp.openFirst(ctx, host, port, 15000, 8000);
            r.add("FTP 连接成功：" + trim(ftp.lastResponse()));
            diagList(ftp, r, ".", "/data");
            diagList(ftp, r, "sr", "/data/sr");
            diagSizes(ftp, r, "sr", "/data/sr");
            long p7 = diagFile(ftp, r, P7BOOT, "/data/p7assist/p7boot.sh");
            long srf = diagFile(ftp, r, SRFWD_REL, LOCAL_DIR + "/srfwd");
            long srs = diagFile(ftp, r, SRFWDSH_REL, LOCAL_DIR + "/srfwd.sh");
            /* 方案 B：判定只看 srfwd 1 件；srfwd.sh 存在只说明存量机上还有 beta8 遗留（不参与判定） */
            r.ok = srf > 0;
            String legacy = srs > 0 ? "；srfwd.sh SIZE=" + srs + " 为 beta8 遗留，方案 B 不再使用" : "";
            if (r.ok) {
                r.message = "诊断完成：取数内核已落地（srfwd SIZE=" + srf + "，/data/sr）" + legacy
                        + "，可继续部署小地图";
            } else {
                r.message = "诊断完成：取数内核未落地（srfwd SIZE=" + srf + "），SR 链路不可能在跑；"
                        + "上方 LIST /data 与 /data/sr 清单为仪表真实内容";
            }
            r.add("p7boot.sh SIZE=" + p7 + " ｜ srfwd SIZE=" + srf
                    + (srs > 0 ? " ｜ srfwd.sh SIZE=" + srs + "(遗留)" : ""));
        } catch (Throwable t) {
            r.stage = "DIAG_FTP";
            r.message = "诊断失败（FTP 层）：" + safe(t) + " ｜ 原始应答："
                    + (ftp == null ? "" : trim(ftp.lastResponse()));
            r.add(r.message);
        } finally {
            if (ftp != null) {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                }
            }
            r.totalMs = System.currentTimeMillis() - t0;
        }
        return r;
    }

    private static void diagList(FtpChannel ftp, Result r, String remoteDir, String label) {
        try {
            java.util.List<String> ls = ftp.list(remoteDir);
            r.add("--- LIST " + label + " → 应答码 " + ftp.lastCode() + "，共 " + ls.size() + " 行 ---");
            if (ls.isEmpty()) {
                r.add("  （空目录）");
            }
            for (int i = 0; i < ls.size() && i < 40; i++) {
                r.add("  " + ls.get(i));
            }
            if (ls.size() > 40) {
                r.add("  ... 其余 " + (ls.size() - 40) + " 行省略 ...");
            }
        } catch (Throwable t) {
            r.add("--- LIST " + label + " 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()) + " ---");
        }
    }

    /** 列出目录下每个文件的真实 SIZE（逐个 SIZE 命令，失败保留原始应答） */
    private static void diagSizes(FtpChannel ftp, Result r, String remoteDir, String label) {
        r.add("--- 逐文件 SIZE " + label + " ---");
        try {
            java.util.List<String> ls = ftp.list(remoteDir);
            int cnt = 0;
            for (String line : ls) {
                String name = listName(line);
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
                long sz = -1;
                String note = "";
                try {
                    sz = ftp.size(remoteDir + "/" + name);
                    if (sz < 0) note = " ｜ 应答：" + trim(ftp.lastResponse());
                } catch (Throwable t) {
                    note = " ｜ 异常：" + safe(t);
                }
                r.add("  " + name + "  SIZE=" + (sz < 0 ? "读取失败" : (sz + " 字节")) + note);
                cnt++;
                if (cnt >= 40) {
                    r.add("  ... 条目过多，其余省略 ...");
                    break;
                }
            }
            if (cnt == 0) r.add("  （目录为空或无法解析 LIST 行）");
        } catch (Throwable t) {
            r.add("  逐文件 SIZE 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
        }
    }

    /** 从 LIST 行里取文件名（兼容 Unix 风格 9 列与简单 2 列） */
    private static String listName(String line) {
        if (line == null) return "";
        String s = line.trim();
        if (s.isEmpty()) return "";
        String[] parts = s.split("\\s+");
        if (parts.length == 0) return "";
        return parts[parts.length - 1];
    }

    private static long diagFile(FtpChannel ftp, Result r, String remote, String label) {
        long sz = -1L;
        try {
            sz = ftp.size(remote);
        } catch (Throwable t) {
            r.add("SIZE " + label + " 异常：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
            return -1L;
        }
        r.add("文件 " + label + " → SIZE=" + sz + (sz <= 0 ? "（不存在或不可读）" : ""));
        if (sz <= 0) {
            return sz;
        }
        try {
            byte[] b = ftp.retr(remote);
            String txt = new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
            String[] ln = txt.split("\n");
            int from = Math.max(0, ln.length - 20);
            r.add("  ---- " + label + " 尾部 " + (ln.length - from) + "/" + ln.length + " 行 ----");
            for (int i = from; i < ln.length; i++) {
                r.add("  | " + ln[i].replace("\r", ""));
            }
        } catch (Throwable t) {
            r.add("  RETR " + label + " 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
        }
        return sz;
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() > 160 ? t.substring(0, 160) + "..." : t;
    }

    /** 端口探活超时：30510 建连上限（岚岚快到能区分“不通”与“慢”）。 */
    public static final int PORT_PROBE_TIMEOUT_MS = 3000;
    /** 往返超过该阈值即判定端口迟缓（ms）。 */
    public static final long PORT_SLOW_MS = 3000L;

    /**
     * 30510 端口健康探测结果（v2.2.25-beta12）。
     */
    public static final class PortHealth {
        public boolean tcpOk = false;
        public long connectMs = -1L;
        public boolean rpcOk = false;
        public long rttMs = -1L;
        public int listen = -1;
        public int est = -1;
        public int syn = -1;
        public int rxq = -1;
        /** 脚本侧 verdict：ok / dead / stuck / heavy（空串=未取到）。 */
        public String verdict = "";
        /** alive / slow / hung / closed */
        public String state = "unknown";
        public String text = "";
        public String raw = "";
    }

    /**
     * 探测 30510 管理通道是否卡死（v2.2.25-beta12）。三级判据：
     * <ol>
     *   <li>TCP 三次握手能不能在 {@link #PORT_PROBE_TIMEOUT_MS} 内建立 —— 建不起来判 closed；</li>
     *   <li>建起来后发一条最短命令 {@code p7setup.sh p}，能不能拿到回包 —— 拿不到判 hung（卡死）；</li>
     *   <li>回包里的 rxq/syn 与往返耗时 —— 有半截请求滞留或明显变慢判 slow。</li>
     * </ol>
     * 全程只读，不写入、不改配置。
     */
    public static PortHealth probePortHealth(String host, int port) {
        PortHealth ph = new PortHealth();
        long t0 = System.currentTimeMillis();
        ph.tcpOk = probeTcp(host, port, PORT_PROBE_TIMEOUT_MS);
        ph.connectMs = System.currentTimeMillis() - t0;
        if (!ph.tcpOk) {
            ph.state = "closed";
            /* beta38：30510 的探活实际是 echo 应用层哨兵（5s 读超时），不是 TCP 建连；
             * 旧文案一律写「TCP 建连 800ms 失败」会把忙/读超时误报成端口关闭，这里如实区分。 */
            LinkCmd.R pr = LinkCmd.last();
            String pe = (pr != null && pr.err != null && pr.err.length() > 0) ? pr.err : "";
            ph.text = "30510 探活失败（echo 无有效回包" + (pe.length() > 0 ? ("：" + pe) : "")
                    + "；host=" + host + ":" + port
                    + "；可能为连接被拒/不可达/读超时/仪表忙，不一定是端口关闭）";
            return ph;
        }
        long t1 = System.currentTimeMillis();
        LinkCmd.R a = null;
        try {
            a = LinkCmd.execShort(LinkCmd.CMD_PORT);
        } catch (Throwable t) {
            ph.raw = "exception: " + safe(t);
        }
        ph.rttMs = System.currentTimeMillis() - t1;
        String out = a == null ? "" : a.out;
        if (ph.raw.length() == 0) {
            ph.raw = out;
        }
        ph.listen = intField(out, "listen");
        ph.est = intField(out, "est");
        ph.syn = intField(out, "syn");
        ph.rxq = intField(out, "rxq");
        ph.rpcOk = a != null && a.ok && out.indexOf("cmd=port") >= 0;
        long rpcMs = a != null && a.ms > 0 ? a.ms : ph.rttMs;
        if (!ph.rpcOk) {
            ph.state = "hung";
            String ae = (a != null && a.err != null && a.err.length() > 0) ? a.err : "";
            ph.text = "30510 命令无有效回包（已等 " + ph.rttMs + "ms，读取上限 "
                    + LinkCmd.SO_TIMEOUT_MS + "ms" + (ae.length() > 0 ? ("；" + ae) : "")
                    + "；可能为仪表忙/脚本占用或通道异常）";
            return ph;
        }
        String pv = MmRpcDeployer.sfield(out, "verdict");
        ph.verdict = pv == null ? "" : pv;
        boolean slow = rpcMs >= PORT_SLOW_MS || ph.rxq > 0 || ph.syn > 0
                || "stuck".equals(ph.verdict) || "heavy".equals(ph.verdict);
        ph.state = slow ? "slow" : "alive";
        StringBuilder sb = new StringBuilder(140);
        sb.append(slow ? "30510 响应迟缓" : "30510 正常");
        sb.append("（往返 ").append(rpcMs).append("ms");
        if (ph.listen >= 0) sb.append("，listen ").append(ph.listen);
        if (ph.est >= 0) sb.append("，est ").append(ph.est);
        if (ph.syn >= 0) sb.append("，syn ").append(ph.syn);
        if (ph.rxq >= 0) sb.append("，rxq ").append(ph.rxq);
        sb.append("）");
        if (ph.rxq > 0) {
            sb.append("，接收队列有 ").append(ph.rxq).append(" 个滞留请求（卡死先兆）");
        }
        if ("stuck".equals(ph.verdict)) {
            sb.append("，车机侧判定通道已堵（verdict=stuck）");
        } else if ("heavy".equals(ph.verdict)) {
            sb.append("，连接堆积偏多（verdict=heavy）");
        } else if ("dead".equals(ph.verdict)) {
            sb.append("，车机侧未见 30510 监听（verdict=dead，请复核）");
        }
        ph.text = sb.toString();
        return ph;
    }

    /** 保留旧入口：默认目标为当前配置的仪表地址（默认 172.20.1.40）。 */
    public static Result inspect(Context ctx) {
        return inspect(ctx, LinkCmd.host(), MeterRpc.PORT);
    }

    /**
     * 自检（v2.2.25-beta12）：包内资产 + SR/地图三态结论 + 30510 端口健康。
     *
     * <p>v2.2.31-sr-port 口径（R1/R4）：完整部署 = 仪表 /data/sr/ 下恰好存在 12 件
     * （{@link SrDeployer115#SCRIPTS}，11 脚本 + srfwd），多一件或少一件都算异常。
     * 件数与件名由仪表侧 p7setup.sh 的 sr_left_cnt / sr_total 给出，App 侧只做口径核对。
     * 结论仍按「完全清理 / 有残留 / 完整部署」三态输出，残留时附件名与原因。
     */
    public static Result inspect(Context ctx, String host, int port) {
        Result r = new Result();
        r.host = host == null ? "-" : host;
        r.channel = CHANNEL_30510;
        r.stage = "INSPECT";
        long t0 = System.currentTimeMillis();

        /* 1) 包内资产 */
        int okCnt = 0;
        for (String name : FILES) {
            try {
                byte[] b = readAsset(ctx, name);
                if ("srfwd".equals(name)) {
                    r.srfwdSize = b.length;
                    r.srfwdSha256 = sha256OrEmpty(b);
                }
                if (b.length > 0) {
                    okCnt++;
                    r.add("✓ " + name + " " + b.length + "B");
                } else {
                    r.add("✗ " + name + " 空文件");
                }
            } catch (IOException e) {
                r.add("✗ " + name + " 读取失败：" + safe(e));
            }
        }
        r.filesOk = okCnt;
        boolean assetsOk = okCnt == FILES.length && r.srfwdSize == SRFWD_SIZE;
        r.add("|包内资产 " + okCnt + "/" + FILES.length + " 件（v1.10.115 / sr_probe）"
                + "，srfwd " + r.srfwdSize + "B（期望 " + SRFWD_SIZE + "B）");

        /* 2) 仪表侧三态（先探端口，端口不通就不再追加一条必然超时的命令） */
        PortHealth ph = probePortHealth(r.host, port);
        r.portState = ph.state;
        r.portText = ph.text;
        r.add("|端口 " + ph.state + "：" + ph.text);
        if (ph.raw.length() > 0) {
            r.add("|port_raw " + oneLine(ph.raw));
        }

        if ("closed".equals(ph.state) || "hung".equals(ph.state)) {
            /* 端口不通或卡死时不再发 status：必然等到超时，直接给三态未知并把原因写清。 */
            boolean hung = "hung".equals(ph.state);
            String why = hung ? "仪表 30510 卡死（连上不回包）" : "仪表 30510 不通";
            r.srState = "unknown";
            r.mmState = "unknown";
            r.srStateText = "SR：状态未知（" + why + "，无法判定三态）";
            r.mmStateText = "地图：状态未知（" + why + "，无法判定三态）";
        } else {
            MmRpcDeployer.Status s = null;
            try {
                s = MmRpcDeployer.parseStatus(MmRpcDeployer.statusText());
                r.add("|status " + s.brief());
            } catch (Throwable t) {
                r.add("✗ 仪表状态读取异常：" + safe(t));
            }
            if (s != null && s.parsed) {
                r.srState = s.srStateCode();
                r.srStateText = s.srStateText();
                r.srDetail = s.srDetailText();
                r.mmState = s.mmStateCode();
                r.mmStateText = s.mmStateText();
                r.mmLive = s.mmLive;
                r.mmWhyText = s.mmLiveKnown() ? s.mmWhyText() : "";
                r.mmWhy = s.mmLiveKnown() ? (s.mmWhy == null ? "" : s.mmWhy) : "";
                r.srClean = s.srWipedOut();
                r.srLeftText = s.srLeftText();
                r.staleScript = s.stateFieldMissing();
                r.filesGone = "0".equals(s.sr) && r.srClean;
                r.procCount = "0".equals(s.sr) ? 0 : 1;
            } else {
                r.srState = "unknown";
                r.mmState = "unknown";
                r.srStateText = "SR：状态未知（仪表未回状态行，无法判定三态）";
                r.mmStateText = "地图：状态未知（仪表未回状态行）";
            }
        }
        r.add("|SR " + r.srState + "：" + r.srStateText);
        r.add("|地图 " + r.mmState + "：" + r.mmStateText);

        /* 3) 结论 */
        r.conclusion = buildConclusion(r);
        /* v2.2.30：链路部署页只讲 SR。本页三个按钮（SR 部署 / SR 链路移除 / 链路自检）针对的都是仪表 SR 脚本，
         * 所以 inspect 的 ok 只由 SR 域与 30510 通道决定，不再被小地图（mmState / mmLive）拖成 false ——
         * 早期版本把 mmDisplayOk 也并进 ok，仪表里没装地图时即便 SR 已完整部署，部署页也显示「未部署」，
         * 用户会反复重装，这正是「状态永远不对」的主因之一。地图情况仍写入 conclusion 供参考。 */
        boolean srStateKnown = !"unknown".equals(r.srState);
        boolean portOk = "alive".equals(ph.state);
        /* v2.2.30 修正（部署态 ≠ 清理态）：只有 deployed（仅 srfwd 1 件在位）才算「已部署」。
         * 旧写法 srClean = !"residual" 把 clean（12 件全不存在）也当成 ok，于是点完「SR 链路移除」
         * 清干净后，refreshDeployAsync 过 20s 再探一次又把部署页状态卡翻回「已部署（脚本已就位）」，
         * 与清除结果自相矛盾，用户会以为清除没生效。现在 clean 一律 ok=false，
         * 具体是「完全清理」还是「有残留」由 conclusion/srStateText 如实说明。 */
        boolean srDeployed = "deployed".equals(r.srState);
        /* 部署态判据（脚本化后的口径）：deployed 表示 12 件齐备且取数进程在跑。
         * clean / residual / unknown 一律 ok=false，避免「清除后又跳回已部署」。 */
        r.ok = assetsOk && srStateKnown && portOk && srDeployed;
        r.message = r.conclusion;
        r.stage = r.ok ? "DONE" : "VERIFY";
        r.add((r.ok ? "RESULT OK：" : "RESULT FAIL：") + r.conclusion);
        r.totalMs = System.currentTimeMillis() - t0;
        return r;
    }

    /** 把 SR / 地图 / 端口 三者状态拼成一句话结论（残留时带件名与原因）。 */
    static String buildConclusion(Result r) {
        StringBuilder sb = new StringBuilder(280);
        sb.append(r.srStateText == null || r.srStateText.length() == 0 ? "SR：状态未知" : r.srStateText);
        String d = r.srDetail;
        if ("residual".equals(r.srState) && d != null && d.length() > 0 && !"none".equals(d)) {
            sb.append("（残留明细：")
                    .append(d.replace("*", "·").replace(",", "、"))
                    .append("）");
        }
        sb.append("；").append(r.mmStateText == null || r.mmStateText.length() == 0 ? "地图：状态未知" : r.mmStateText);
        sb.append("；").append(r.portText == null || r.portText.length() == 0 ? "30510：未探测" : r.portText);
        if (r.staleScript) {
            sb.append("。注：仪表侧 p7setup.sh 为旧版（未带三态细节字段），"
                    + "残留与完整部署只能按件数推断，请先重新部署更新脚本后复核");
        }
        return sb.toString();
    }

    /* ---------------- 仪表 shell 命令 ---------------- */

    /** 按 /proc/PID/cmdline 精确匹配 argv 杀进程；仪表 ps 不输出完整命令行，不能用 ps|grep */




    /** rc.local 追加自启行（幂等，临时 remount rw），输出 RCCNT_n */

    /** rc.local 移除自启行（幂等），输出 RCCNT_n */

    /** 删除文本中所有含自启标记的行（含历史两行格式的旧标记） */

    /* ---------------- 工具 ---------------- */


    private static Result finish(Result r, long t0, Callback cb) {
        r.totalMs = System.currentTimeMillis() - t0;
        step(cb, 0, r.ok ? "完成" : ("失败 · " + r.stage), r.message, r.ok);
        r.add((r.ok ? "RESULT OK：" : "RESULT FAIL：") + r.message);
        return r;
    }

    private static void step(Callback cb, int no, String name, String detail, boolean ok) {
        if (cb == null) return;
        try {
            cb.onStep(no, name, detail, ok);
        } catch (Throwable ignore) {
        }
    }




    /**
     * 端口探活。
     *
     * <p>2221 / 7000 只做 TCP 连通判断；<b>30510 一律不裸 connect</b>（beta3）：30510 是单连接
     * 串行服务，裸建连再关闭会占它的串行槽，被仪表侧记成一次无效在途请求。30510 统一走
     * {@link LinkCmd#probe}，与正式命令共用同一把闸门、同一把锁，并受 MeterRpc 熔断约束。
     */
    private static boolean probeTcp(String host, int port, int timeoutMs) {
        if (port == MeterRpc.PORT) {
            return LinkCmd.probe(host);
        }
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "(无输出)";
        String t = s.trim().replace("\r", "");
        int nl = t.indexOf('\n');
        if (nl > 0) t = t.substring(0, nl) + " …";
        if (t.length() > 180) t = t.substring(0, 180) + "…";
        return t.isEmpty() ? "(无输出)" : t;
    }


    private static String safe(Throwable t) {
        if (t == null) return "unknown";
        String m = String.valueOf(t.getMessage());
        return t.getClass().getSimpleName() + (m.isEmpty() ? "" : ": " + m);
    }

    /** 解析回包中 PREFIXn 形式的计数（取最后一次出现），解析不到返回 -1。 */
    /** 从 KV 行里取整数值；缺失或非数字返回 -1。 */
    static int intField(String text, String key) {
        String v = MmRpcDeployer.sfield(text, key);
        if (v == null || v.length() == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static int countOf(String out, String prefix) {
        if (out == null || prefix == null || prefix.length() == 0) {
            return -1;
        }
        int at = out.lastIndexOf(prefix);
        if (at < 0) {
            return -1;
        }
        int i = at + prefix.length();
        int j = i;
        while (j < out.length() && Character.isDigit(out.charAt(j))) {
            j++;
        }
        if (j == i) {
            return -1;
        }
        try {
            return Integer.parseInt(out.substring(i, j));
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 字节数组 SHA-256（十六进制小写），失败返回空串。 */
    static String sha256OrEmpty(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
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
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }
}
