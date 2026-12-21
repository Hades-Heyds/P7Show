package com.show.p7;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v2.2.25-beta6：主页 SR / 地图按钮的「链路开关」桥（window.AndroidLinkToggle）。
 *
 * <p>职责边界：本类只管<b>仪表侧链路</b>（SR 链路 srstream.sh / 小地图链路 mmboot.sh）的
 * 拉起、停止与就绪判定，不负责车机侧渲染——渲染开关由前端
 * （{@code window.__SR.open/close}、{@code window.__MINIMAP_VIEW.enable}）在收到本桥
 * 的「就绪」回调后再打开，从而保证「仪表进程真的起来了才显示为开」。</p>
 *
 * <p>全部为「一条命令一次 RPC」的短命令，遵守 30510 串行约束：</p>
 * <ul>
 *   <li>打开：{@code p7setup.sh s1}（仅 SR）/ {@code s2}（仅小地图）→ 轮询 {@code u} 直到
 *       {@code srpid}/{@code mmpid} 有效；</li>
 *   <li>关闭：{@code p7setup.sh t1} / {@code t2} → 轮询 {@code u} 直到对应 pid 归零；</li>
 *   <li>自检：页面加载时调用 {@link #query(String)}，按 pid 决定按钮初始为开还是关。</li>
 * </ul>
 *
 * <p>JS 调用约定：所有方法立即返回 {@code {"ok":true,"async":true}}，真实结果通过
 * {@code window.__LINKTOGGLE.onState(json)}（自检）与
 * {@code window.__LINKTOGGLE.onActionResult(json)}（开关动作）异步回传，
 * 绝不在 JavaBridge 线程上做阻塞等待，避免卡住 WebView 的 JS 主线程。</p>
 */
public class LinkToggleBridge {

    private static final String TAG = "LinkToggle";

    /** 打开时等待仪表进程就绪的上限（含脚本补投与 30510 串行排队）。 */
    private static final long OPEN_WAIT_MS = 30000L;
    /** 关闭时等待进程退出的上限。 */
    private static final long CLOSE_WAIT_MS = 12000L;
    /** 两次状态查询之间的间隔（LinkCmd 内部另有 3s 串行闸门）。 */
    private static final long POLL_GAP_MS = 1500L;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile WebView webView;

    private final AtomicBoolean busySr = new AtomicBoolean(false);
    private final AtomicBoolean busyMm = new AtomicBoolean(false);
    /** beta37：历史版本进程清理（检测/清理共用一个闸门，防连点重复下发）。 */
    private final AtomicBoolean busyPurge = new AtomicBoolean(false);

    /** beta35 r7：最近一次「打开地图链路」的发起时刻；供 MinimapBridge 在用户拉起窗口内暂停自愈/后台状态刷新，避免旧状态的 auto-heal 把刚拉起的 mgrab 又 stop/start 一遍。 */
    private static volatile long sLastMmOpenAt = 0L;
    /** beta35 r8：mm 的 open/close 任务是否在途（含 30510 排队）；在途期间禁止 MinimapHeal 写操作。 */
    private static volatile boolean sMmOpenBusy = false;

    public static long lastMmOpenAt() {
        return sLastMmOpenAt;
    }

    public static boolean isMmOpenBusy() {
        return sMmOpenBusy;
    }

    public LinkToggleBridge(Context c) {
        this.ctx = c.getApplicationContext();
    }

    /** 绑定承载页面的 WebView，用于把异步结果回吐给前端。 */
    public void attach(WebView wv) {
        this.webView = wv;
    }

    // ==================================================================================
    // JS 接口
    // ==================================================================================

    /** 自检：查询当前两条链路状态，结果走 {@code onState} 回调。 */
    @JavascriptInterface
    public String query(String tag) {
        final String t = (tag == null || tag.length() == 0) ? "query" : tag;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    LinkCmd.R r = safeExec(LinkCmd.CMD_STATUS, "selfcheck-" + t);
                    /* v2.2.25-beta30（mm7）：仪表侧 p7setup.sh 的 mm 字段随旧链路下线而失效，
                     * 这里用小地图新链路（mmhttp10）真态覆盖 mm / mmpid / mm_* 相关键；
                     * SR 键（sr / srpid）仍沿用 p7setup.sh u 的口径，两侧互不影响。 */
                    push("onState", stateJson(t, mergeMmStatus(r), "", ""));
                } catch (Throwable th) {
                    // beta35：后台线程未捕获异常会直接杀进程；这里兜底只记录并回一个空态
                    Log.w(TAG, "query failed tag=" + t + ": " + th);
                    try {
                        push("onState", stateJson(t, null, "", ""));
                    } catch (Throwable ignore) {
                    }
                }
            }
        }, "linktoggle-q-" + t).start();
        return ack(t);
    }

    /** 打开指定链路：{@code which="sr"} 或 {@code "mm"}。结果走 {@code onActionResult}。 */
    @JavascriptInterface
    public String open(String which) {
        String tag = norm(which);
        if ("mm".equals(tag)) {
            sLastMmOpenAt = System.currentTimeMillis();
        }
        if (!claim(tag)) {
            return "{\"ok\":false,\"async\":true,\"busy\":true,\"which\":\"" + tag + "\"}";
        }
        if ("mm".equals(tag)) {
            sMmOpenBusy = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doOpen(tag);
                } catch (Throwable t) {
                    Log.w(TAG, "open failed: " + t);
                    push("onActionResult", resultJson(tag, "open", false, 0, "", "", "异常:" + t));
                } finally {
                    release(tag);
                }
            }
        }, "linktoggle-open-" + tag).start();
        return ack(tag);
    }

    /** 关闭指定链路：{@code which="sr"} 或 {@code "mm"}。结果走 {@code onActionResult}。 */
    @JavascriptInterface
    public String close(String which) {
        String tag = norm(which);
        if (!claim(tag)) {
            return "{\"ok\":false,\"async\":true,\"busy\":true,\"which\":\"" + tag + "\"}";
        }
        if ("mm".equals(tag)) {
            sMmOpenBusy = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doClose(tag);
                } catch (Throwable t) {
                    Log.w(TAG, "close failed: " + t);
                    push("onActionResult", resultJson(tag, "close", false, 0, "", "", "异常:" + t));
                } finally {
                    release(tag);
                }
            }
        }, "linktoggle-close-" + tag).start();
        return ack(tag);
    }

    /**
     * beta37：清理仪表侧历史版本取帧进程（只保留最新 mmhttp12.sh）。
     *
     * <p>{@code mode="scan"} 只检测不动手；其余（含 null / ""）执行清理。两者的结果都走
     * {@code window.__LINKTOGGLE.onPurge(json)}，与 open/close 的 {@code onActionResult}
     * 完全隔离，避免误改仪表进程开关的状态机。
     */
    @JavascriptInterface
    public String purge(String mode) {
        final boolean scan = "scan".equals(mode);
        final String m = scan ? "scan" : "kill";
        if (!busyPurge.compareAndSet(false, true)) {
            return "{\"ok\":false,\"async\":true,\"busy\":true,\"mode\":\"" + m + "\"}";
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    LinkPurge.Result r = scan ? LinkPurge.scan(ctx) : LinkPurge.purge(ctx);
                    push("onPurge", purgeJson(r));
                } catch (Throwable t) {
                    Log.w(TAG, "purge failed: " + t);
                    push("onPurge", "{\"ok\":false,\"mode\":\"" + m + "\",\"msg\":\"异常:" + esc(String.valueOf(t)) + "\"}");
                } finally {
                    busyPurge.set(false);
                }
            }
        }, "linkpurge-" + m).start();
        return "{\"ok\":true,\"async\":true,\"mode\":\"" + m + "\"}";
    }

    private static String purgeJson(LinkPurge.Result r) {
        if (r == null) {
            return "{\"ok\":false,\"msg\":\"无结果\"}";
        }
        StringBuilder sb = new StringBuilder(640);
        sb.append("{\"ok\":").append(r.ok)
            .append(",\"mode\":\"").append(r.scan ? "scan" : "kill").append('"')
            .append(",\"deployed\":").append(r.deployed)
            .append(",\"deployNote\":\"").append(esc(r.deployNote)).append('"')
            .append(",\"scanned\":").append(r.scanned)
            .append(",\"oldn\":").append(r.oldn)
            .append(",\"killed\":").append(r.killed)
            .append(",\"fail\":").append(r.fail)
            .append(",\"hdn\":").append(r.hdn)
            .append(",\"keep\":").append(r.keep)
            .append(",\"keepOk\":").append(r.keepOk)
            .append(",\"newPid\":").append(r.newPid)
            .append(",\"note\":\"").append(esc(r.note)).append('"')
            .append(",\"all\":\"").append(esc(r.all)).append('"')
            .append(",\"old\":\"").append(esc(r.old)).append('"')
            .append(",\"msg\":\"").append(esc(r.msg)).append('"')
            .append(",\"raw\":\"").append(esc(r.raw)).append('"')
            .append('}');
        return sb.toString();
    }

    // ==================================================================================
    // 打开 / 关闭
    // ==================================================================================

    private void doOpen(String tag) {
        boolean sr = "sr".equals(tag);

        /*
         * beta59 硬性流程：点开之前先自检「仪表侧这项功能是不是已经在跑」，只发一条 30 字节
         * 只读短命令；已经在跑就直接复用，绝不再下发开启命令（避免重复拉起把 18080/端口占满）。
         *
         *   小地图 → sh /data/local/tmp/mmlink.sh c（只读自检，回 mg/mgpid/port/old/files）
         *   SR     → sh /data/p7assist/p7setup.sh u   （只读状态，回 srpid）
         */
        if (sr) {
            LinkCmd.R pre = safeExec(LinkCmd.CMD_STATUS, "pre-open-sr");
            String preOut = pre == null ? "" : pre.out;
            int pid0 = pidOf(preOut, tag);
            if (pid0 > 0) {
                push("onActionResult", resultJson(tag, "open", true, pid0, preOut,
                        "自检：SR 已在运行，未重复下发开启命令", ""));
                return;
            }
        } else {
            String preOut = Mm7.status();
            int pid0 = parsePid(Mm7.kv(preOut, "mgpid"));
            String old0 = Mm7.kv(preOut, "old");
            boolean clean = old0.length() == 0 || "0".equals(old0);
            if (pid0 > 0 && clean) {
                push("onActionResult", resultJson(tag, "open", true, pid0, preOut,
                        "自检：mgrab 已在运行，未重复下发开启命令", ""));
                return;
            }
            // 未在跑，或仪表里还挂着历史 mmhttp 进程：一条 u 由脚本先清场再拉起，内部自带去重
            String up = Mm7.exec(Mm7.CMD_UP);
            if (up != null && up.contains("ok=1")) {
                Mm7.markStarted(); // v2.3.0beta34：提醒窗口起点，避免拉起瞬间被判 push_stalled
            }
            int pidMm = parsePid(Mm7.kv(up, "mgpid"));
            String state = Mm7.kv(up, "state");
            // beta35 r8：启动回包已带 mgpid，不再补发 mmlink c（onceProbe），省下一条 30510 命令及其 3s 间隔
            String lastMm = up;
            boolean ok = "1".equals(Mm7.kv(up, "ok")) && pidMm > 0;
            push("onActionResult", resultJson(tag, "open", ok, Math.max(pidMm, 0), lastMm,
                    "state=" + (state.length() == 0 ? "none" : state),
                    ok ? "" : ("mgrab 未起来：" + LinkCmd.oneLine(up))));
            return;
        }

        String cmdStart = LinkCmd.CMD_START_SR;
        String want = "start_sr";
        String note = "";

        LinkCmd.R r = safeExec(cmdStart, "start-" + tag);
        // 仪表侧脚本若还是旧版（不认识 s1，会回 usage 或空），补投一次再重试
        if (!want.equals(LinkCmd.kv(r == null ? "" : r.out, "cmd"))) {
            String dep;
            try {
                LinkScript.Result d = LinkScript.deploy(ctx);
                dep = d == null ? "null" : d.summary();
            } catch (Throwable t) {
                dep = "err:" + t;
            }
            note = "script=" + dep;
            Log.i(TAG, "open| 脚本补投 " + dep);
            r = safeExec(cmdStart, "start-" + tag + "-retry");
        }

        long t0 = System.currentTimeMillis();
        int pid = 0;
        int fails = 0;
        String last = "";
        // beta35 r8：s1 回包已带 srpid（cmd=start_sr sr=1 pid=.. srpid=..），已就绪就不再轮询 u，省掉多条 30510 命令
        if (r != null) {
            last = r.out == null ? "" : r.out;
            pid = pidOf(last, tag);
        }
        if (pid <= 0) while (System.currentTimeMillis() - t0 < OPEN_WAIT_MS) {
            LinkCmd.R u = safeExec(LinkCmd.CMD_STATUS, "poke-open-" + tag);
            last = u == null ? "" : u.out;
            if (u != null && u.err.length() == 0 && u.ok) {
                fails = 0;
                pid = pidOf(u.out, tag);
                if (pid > 0) {
                    break;
                }
            } else {
                fails++;
                if (fails >= 2) {
                    break;   // 30510 连续不通，不再空等
                }
            }
            sleep(POLL_GAP_MS);
        }

        if (pid > 0) {
            push("onActionResult", resultJson(tag, "open", true, pid, last, note, ""));
        } else if (sr) {
            /* v2.2.30：设置页「仪表 SR」开关 = 下发拉起仪表 SR 程序。
             * 原来失败只有一句「等待仪表进程超时」，用户不知道是脚本没部署还是程序起不来。
             * 判据必须跟 SrChejiDeployer / p7setup.sh verify 对齐：SR 只认 1 件取数内核 srfwd
             * （sr=1 就位且可执行 / sr=0 缺失），12 件是全版本清理并集（SR_WIPE_CNT），
             * 只用来说明「历史残留还有几件」，不能拿来判「脚本不完整」。 */
            /* v2.2.30 修正：status 单行里的 sr 字段是「进程活没活」的 0/1（p7setup.sh run_state），
             * 不是「脚本在不在」。旧文案把 sr=0 解释成「仪表上没有 srfwd、请先部署」，于是在
             * 「脚本已部署好、开关没打开」这种正常场景下也会让人先去重投脚本，开关看起来坏了。
             * 脚本是否就位要看 sr_req（1/0）与 sr_state（clean/deployed/residual）。 */
            int req = kvInt(last, "sr_req", -1);
            int left = kvInt(last, "sr_files", -1);
            int total = kvInt(last, "sr_total", -1);
            String srState = LinkCmd.kv(last, "sr_state");
            String srRun = LinkCmd.kv(last, "sr_run");
            String srVal = LinkCmd.kv(last, "sr");
            String srPidTxt = LinkCmd.kv(last, "srpid");
            String msg;
            if (fails >= 2) {
                msg = "仪表 30510 无响应，无法下发拉起仪表 SR 程序；请确认整车已上电、通道连通后重试";
            } else if (req == 0) {
                msg = "仪表上没有 SR 取数内核 srfwd（sr_req=0，sr_state="
                        + (srState.length() > 0 ? srState : "unknown") + "），程序无从拉起，"
                        + "请先到链路部署页点「SR 部署」"
                        + (left > 0 ? ("（另有 " + left + (total > 0 ? "/" + total : "") + " 件历史 SR 文件残留，建议先「SR 链路移除」清干净再部署）") : "");
            } else if (req > 0) {
                msg = "仪表取数内核 srfwd 已在（sr_req=" + req + "，sr_state="
                        + (srState.length() > 0 ? srState : "unknown") + "）但程序没起来（srpid="
                        + (srPidTxt.length() > 0 ? srPidTxt : "?") + "，sr_run="
                        + (srRun.length() > 0 ? srRun : "unknown") + "），多为 srfwd 丢了执行权限或仪表锁竞争；"
                        + "可到链路部署页重跑一次「SR 部署」再打开本开关，或稍后重试";
            } else {
                msg = "仪表状态里没有 sr_req / sr_state 字段（仪表脚本为旧版），无法判断 SR 是否已部署"
                        + (srVal.length() > 0 ? ("（仅知进程态 sr=" + srVal + "）") : "") + "；"
                        + "请先到链路部署页点一次「SR 部署」（会同时刷新仪表脚本），再打开本开关";
            }
            push("onActionResult", resultJson(tag, "open", false, 0, last, note, msg));
        } else {
            String msg = fails >= 2 ? "仪表 30510 无响应" : "等待仪表进程超时";
            push("onActionResult", resultJson(tag, "open", false, 0, last, note, msg));
        }
    }

    private void doClose(String tag) {
        boolean sr = "sr".equals(tag);

        // 同样先自检：已经停了就直接回报成功，不再补发停止命令。
        if (sr) {
            LinkCmd.R pre = safeExec(LinkCmd.CMD_STATUS, "pre-close-sr");
            String preOut = pre == null ? "" : pre.out;
            if (pre != null && pre.ok && pidOf(preOut, tag) <= 0) {
                push("onActionResult", resultJson(tag, "close", true, 0, preOut,
                        "自检：SR 本就没在运行，未下发停止命令", ""));
                return;
            }
        } else {
            String preOut = Mm7.status();
            if (parsePid(Mm7.kv(preOut, "mgpid")) <= 0) {
                push("onActionResult", resultJson(tag, "close", true, 0, preOut,
                        "自检：mgrab 本就没在运行，未下发停止命令", ""));
                return;
            }
            String down = Mm7.exec(Mm7.CMD_DOWN);
            int pidMm = parsePid(Mm7.kv(down, "mgpid"));
            boolean okMm = "1".equals(Mm7.kv(down, "ok")) && pidMm <= 0;
            String lastMm = Mm7.onceProbe();
            push("onActionResult", resultJson(tag, "close", okMm, Math.max(pidMm, 0), lastMm,
                    "killed=" + Mm7.kv(down, "killed"),
                    okMm ? "" : ("mgrab 进程未退出：" + LinkCmd.oneLine(down))));
            return;
        }

        String cmdStop = LinkCmd.CMD_STOP_SR;
        String want = "stop_sr";
        String note = "";

        LinkCmd.R r = safeExec(cmdStop, "stop-" + tag);
        if (!want.equals(LinkCmd.kv(r == null ? "" : r.out, "cmd"))) {
            String dep;
            try {
                LinkScript.Result d = LinkScript.deploy(ctx);
                dep = d == null ? "null" : d.summary();
            } catch (Throwable t) {
                dep = "err:" + t;
            }
            note = "script=" + dep;
            r = safeExec(cmdStop, "stop-" + tag + "-retry");
        }

        long t0 = System.currentTimeMillis();
        int pid = -1;
        String last = "";
        while (System.currentTimeMillis() - t0 < CLOSE_WAIT_MS) {
            LinkCmd.R u = safeExec(LinkCmd.CMD_STATUS, "poke-close-" + tag);
            last = u == null ? "" : u.out;
            if (u != null && u.ok && u.err.length() == 0) {
                pid = pidOf(u.out, tag);
                if (pid <= 0) {
                    break;
                }
            }
            sleep(POLL_GAP_MS);
        }

        boolean ok = pid <= 0;
        push("onActionResult", resultJson(tag, "close", ok, Math.max(pid, 0), last, note,
            ok ? "" : "仪表进程未退出"));
    }

    /** 解析 pid 字符串（空/非数字一律 0）。 */
    private static int parsePid(String v) {
        try {
            return Integer.parseInt(v == null ? "" : v.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** v2.2.30：从单行 KV 回包里取整数，键缺失或值非法返回 def（用于 sr_left_cnt / sr_total）。 */
    private static int kvInt(String out, String key, int def) {
        try {
            String v = LinkCmd.kv(out == null ? "" : out, key);
            if (v == null) {
                return def;
            }
            v = v.trim();
            if (v.length() == 0) {
                return def;
            }
            return Integer.parseInt(v);
        } catch (Throwable t) {
            return def;
        }
    }

    // ==================================================================================
    // 内部工具
    // ==================================================================================

    private static String norm(String which) {
        return "mm".equals(which) ? "mm" : "sr";
    }

    private boolean claim(String tag) {
        return "mm".equals(tag) ? busyMm.compareAndSet(false, true) : busySr.compareAndSet(false, true);
    }

    private void release(String tag) {
        if ("mm".equals(tag)) {
            busyMm.set(false);
            sMmOpenBusy = false;
            sLastMmOpenAt = System.currentTimeMillis();
        } else {
            busySr.set(false);
        }
    }

    private static LinkCmd.R safeExec(String cmd, String kind) {
        try {
            return LinkCmd.execShort(cmd);
        } catch (Throwable t) {
            Log.w(TAG, "execShort failed kind=" + kind + " " + t);
            return null;
        }
    }

    /**
     * v2.2.25-beta30（mm7）：用 mmhttp10 链路真态覆盖旧脚本回包里的地图字段，SR 字段原样保留。
     *
     * <p>仪表侧 p7setup.sh 仍负责 SR 链路，但它返回的 {@code mm}/{@code mmpid}/{@code mm_*} 属于
     * 已下线的 mmhttp5 口径，直接使用会让按钮误判，因此这里重新拼一份 KV 交给 stateJson。</p>
     */
    private static LinkCmd.R mergeMmStatus(LinkCmd.R r) {
        String mmOut;
        try {
            mmOut = Mm7.statusText();
        } catch (Throwable t) {
            Log.w(TAG, "mergeMmStatus failed: " + t);
            return r;
        }
        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
        putKv(m, r == null ? "" : r.out, false);
        putKv(m, mmOut, true);
        StringBuilder sb = new StringBuilder((r == null ? 0 : r.out.length()) + mmOut.length() + 16);
        for (java.util.Map.Entry<String, String> e : m.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append(' ');
        }
        LinkCmd.R merged = new LinkCmd.R();
        merged.out = sb.toString().trim();
        merged.ok = r != null && r.ok;
        merged.err = r == null ? "" : r.err;
        merged.cmd = r == null ? "" : r.cmd;
        merged.empty = merged.out.length() == 0;
        return merged;
    }

    /** 把单行 KV 拆进 map；{@code isMm=true} 时跳过 SR 键与 ok（避免覆盖 SR 侧结论）。 */
    private static void putKv(java.util.Map<String, String> m, String out, boolean isMm) {
        if (out == null || out.length() == 0) {
            return;
        }
        for (String tok : out.trim().split("\\s+")) {
            int i = tok.indexOf('=');
            if (i <= 0) {
                continue;
            }
            String k = tok.substring(0, i);
            if (isMm && ("ok".equals(k) || k.startsWith("sr"))) {
                continue;
            }
            m.put(k, tok.substring(i + 1));
        }
    }

    /** 原因码 → 中文一句话（与 MmRpcDeployer.Status.mmWhyText 同口径）。 */
    static String whyText(String why, String out) {
        String w = why == null ? "" : why;
        if ("no_file".equals(w)) {
            return "地图组件未部署";
        }
        if ("miss_file".equals(w)) {
            String miss = out == null ? "" : LinkCmd.kv(out, "mm_miss");
            return miss.length() == 0 ? "地图组件投送不完整" : "地图组件缺失 " + miss;
        }
        if ("boot_dead".equals(w)) {
            return "mgrab 无守护进程（新链路不依赖 mmboot），取帧进程未被拉起";
        }
        if ("grab_dead".equals(w)) {
            return "mgrab 取帧进程未运行（脚本在位但 pid 文件为空）";
        }
        if ("base_bad".equals(w)) {
            return "落盘帧尺寸非法（应在 1000~60000 字节）";
        }
        if ("pending".equals(w)) return "刚启动，首帧尚未落盘（稍后刷新即可）";
    if ("push_stalled".equals(w)) {
            String push = out == null ? "" : LinkCmd.kv(out, "mm_push");
            String age = out == null ? "" : LinkCmd.kv(out, "mm_age");
            return "供帧停滞（n=" + (push.length() == 0 ? "-1" : push)
                    + "，cur.jpg " + (age.length() == 0 ? "未知" : age + "s") + "）";
        }
        if (w.length() == 0 || "none".equals(w)) {
            return "";
        }
        return "原因码 " + w;
    }

    private static int pidOf(String out, String tag) {
        String v = LinkCmd.kv(out, "sr".equals(tag) ? "srpid" : "mmpid");
        try {
            int p = Integer.parseInt(v.trim());
            return p > 0 ? p : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private String ack(String tag) {
        return "{\"ok\":true,\"async\":true,\"which\":\"" + esc(tag) + "\"}";
    }

    private String stateJson(String tag, LinkCmd.R r, String note, String msg) {
        String out = r == null ? "" : r.out;
        String err = r == null ? "null-r" : r.err;
        boolean ok = r != null && r.ok && err.length() == 0;
        int srPid = pidOf(out, "sr");
        int mmPid = pidOf(out, "mm");
        StringBuilder sb = new StringBuilder(320);
        sb.append('{');
        sb.append("\"tag\":\"").append(esc(tag)).append("\",");
        sb.append("\"ok\":").append(ok).append(',');
        sb.append("\"srpid\":").append(srPid).append(',');
        sb.append("\"mmpid\":").append(mmPid).append(',');
        sb.append("\"sr\":").append(LinkCmd.kv(out, "sr").length() == 0 ? "-1" : num(LinkCmd.kv(out, "sr"))).append(',');
        sb.append("\"mm\":").append(LinkCmd.kv(out, "mm").length() == 0 ? "-1" : num(LinkCmd.kv(out, "mm"))).append(',');
        // v36：把「地图是否真能显示」一并回给前端，开关按钮不能只看 mmpid 判开/关
        String live = LinkCmd.kv(out, "mm_live");
        String why = LinkCmd.kv(out, "mm_why");
        sb.append("\"mm_live\":").append(live.length() == 0 ? "-1" : num(live)).append(',');
        sb.append("\"mm_why\":\"").append(esc(why)).append("\",");
        sb.append("\"mm_why_text\":\"").append(esc(whyText(why, out))).append("\",");
        sb.append("\"mm_push\":").append(num(LinkCmd.kv(out, "mm_push"))).append(',');
        sb.append("\"mm_delta\":").append(num(LinkCmd.kv(out, "mm_delta"))).append(',');
        sb.append("\"mm_age\":\"").append(esc(LinkCmd.kv(out, "mm_age"))).append("\",");
        sb.append("\"err\":\"").append(esc(err)).append("\",");
        sb.append("\"msg\":\"").append(esc(msg)).append("\",");
        sb.append("\"note\":\"").append(esc(note)).append("\",");
        sb.append("\"raw\":\"").append(esc(LinkCmd.oneLine(out))).append('"');
        sb.append('}');
        return sb.toString();
    }

    private String resultJson(String tag, String action, boolean success, int pid,
                              String raw, String note, String msg) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"which\":\"").append(esc(tag)).append("\",");
        sb.append("\"action\":\"").append(esc(action)).append("\",");
        sb.append("\"success\":").append(success).append(',');
        sb.append("\"pid\":").append(pid).append(',');
        sb.append("\"msg\":\"").append(esc(msg)).append("\",");
        sb.append("\"note\":\"").append(esc(note)).append("\",");
        sb.append("\"raw\":\"").append(esc(LinkCmd.oneLine(raw))).append('"');
        sb.append('}');
        return sb.toString();
    }

    private static String num(String v) {
        try {
            return String.valueOf(Integer.parseInt(v.trim()));
        } catch (Throwable t) {
            return "-1";
        }
    }

    private void push(final String fn, final String json) {
        final WebView w = webView;
        if (w == null) {
            Log.w(TAG, "push " + fn + " 丢弃：WebView 未绑定 " + json);
            return;
        }
        final String js = "(function(){try{var t=window.__LINKTOGGLE;if(t&&typeof t." + fn
            + "==='function'){t." + fn + "(" + json + ");}}catch(e){}})();";
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    w.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "evaluateJavascript failed: " + t);
                }
            }
        });
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(' ');
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
