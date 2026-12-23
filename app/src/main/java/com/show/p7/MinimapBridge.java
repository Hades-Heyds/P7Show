package com.show.p7;

import android.app.Activity;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 仪表小地图 JS 桥（window.AndroidMinimapBridge）。
 *
 * <p>beta19 起，小地图取图链路改为<b>仪表 HTTP 供帧 + 车机主动拉流</b>：
 * <pre>
 * 仪表 30510 RPC（MmRpcDeployer）
 *   → 落盘 /data/p7assist/probe/{mmhttp5.sh,mmboot.sh,mmconf} + 开机自启
 *   → mmhttp5.sh 抓 ECluster 帧落盘 log/www/cur.jpg，busybox httpd 监听 9999
 *   → App MiniMapRxService 主动 GET http://172.20.1.40:9999/cur.jpg（三层校验 + MD5 去重）
 *   → 本桥 base64 后注入 window.__MINIMAP.onFrame
 * </pre>
 *
 * <p>旧链路（仪表 mmgrab.sh nc 回推 → 车机 ServerSocket 9999 被动收帧）已整体下线，
 * 不与新链路并存：本机不再监听 9999，避免与拉流目标端口语义混淆。
 *
 * <p>旧链路（FTP 投送 / 7000 MMF 帧 / 7003 独立流）在小地图上已全部弃用。
 *
 * <p>注意：供 JS 调用的方法必须带 {@code @JavascriptInterface}，否则 Android 4.2+ 下
 * WebView 看不到这些方法，前端会误判"桥缺失"。
 */
public final class MinimapBridge {

    public static final String TAG = "MinimapBridge";

    private static final String JS_OBJ = "window.__MINIMAP";

    /** 仪表侧 HTTP 端口（= MiniMapRxService.PORT = 18080）。旧链路里它是本机监听端口。 */
    public static final int PORT = MiniMapRxService.PORT;

    private static final int MIN_INTERVAL_SEC = 1;

    /** 快速模式最小推送间隔（毫秒）；startFast 生效，start(int sec) 语义不变。 */
    private static final int MIN_INTERVAL_MS = 50;

    /** 相同画面（md5 相同）的去重窗口：startFast 生效时用 800ms（静态画面不再压到 1 帧/5s）。 */
    private static final long DEDUP_FAST_MS = 800L;

    /** 相同画面的去重窗口：start(int sec) 老路径沿用 5000ms，保持老前端行为不变。 */
    private static final long DEDUP_SLOW_MS = 5000L;

    /** 投递模式：http=只通知前端 seq 变化，图像走 127.0.0.1:9998；js=base64+evaluateJavascript 降级。 */
    private static final String MODE_HTTP = "http";
    private static final String MODE_JS = "js";
    private static final int MAX_INTERVAL_SEC = 60;
    private static final int DEFAULT_INTERVAL_SEC = 1;

    /** 忙锁租约：超过该时长视为上次任务挂死，自动释放。 */
    private static final long BUSY_LEASE_MS = 300000L;

    /**
     * beta67：自愈 REDEPLOY 持有任务锁的独立租约。
     *
     * <p>自愈投送本身是一次完整部署（FTP 2221 逐件投送 + 30510 拉起），正常几十秒结束；
     * 但绝不能用 {@link #BUSY_LEASE_MS}（5 分钟）算——自愈的起点发生在后台巡检里，
     * 用户在窗口期内点“地图部署”只会拿到「任务进行中：minimap auto-heal」。
     * 这里给自愈单独的 2.5 分钟租约，超时即由 reapBusyLease 回收。
     */
    private static final long HEAL_LEASE_MS = 150000L;

    /** 手动部署等待自愈的容忍上限：自愈持锁超过该时长视为卡死，手动部署强制接管（手动优先）。 */
    private static final long HEAL_STEAL_MS = 60000L;

    /** 真实部署状态缓存有效期（30510 串行通道，避免高频探测）。 */
    private static final long VERIFY_TTL_MS = 60000L;

    private final Activity activity;
    private final WebView webView;

    private final AtomicBoolean deploying = new AtomicBoolean(false);
    private final AtomicBoolean restoring = new AtomicBoolean(false);
    private volatile long deployStartMs;
    private volatile long restoreStartMs;
    private volatile String busyLeaseNote = "";
    /**
     * beta67：任务锁代际。手动部署强制接管自愈的锁后，自愈线程退出时不得再清锁
     * （否则会把新手动任务的锁清掉，导致并发投送）。
     */
    private final AtomicInteger deployGen = new AtomicInteger(0);

    private volatile boolean pushing = true;
    private volatile int intervalSec = DEFAULT_INTERVAL_SEC;

    /** 实际生效的推送间隔（毫秒）。start → sec*1000，startFast → 毫秒直给。 */
    private volatile int intervalMs = DEFAULT_INTERVAL_SEC * 1000;

    /** 相同画面去重窗口（毫秒）：startFast 生效时为 DEDUP_FAST_MS，start(sec) 为 DEDUP_SLOW_MS。 */
    private volatile long dedupMs = DEDUP_FAST_MS;

    /** 投递模式，默认 http（只通知 seq，图像走本地 HTTP 端点）。 */
    private volatile String deliverMode = MODE_HTTP;
    private volatile String lastMd5 = "";
    private volatile long lastPushMs;
    private volatile int pushedFrames;
    private volatile int droppedSame;
    private volatile int mmSeq;

    private volatile Boolean deployedReal;
    private volatile long deployCheckedAt;
    private volatile String deployVerifyMsg = "";
    private volatile String lastDeployText = "";
    private volatile String lastStatusText = "";
    /** 自愈状态机最近一次判定快照（JSON）。 */
    private volatile String lastHealJson = "";
    /** 最近一次 {@code --once} 原始输出，交给下一轮自愈判定分类（NOFRAME/NOPROC）。 */
    private volatile String onceText = "";
    /** 自愈巡检定时器（v2 §必改 2）：驱动 --status 轮询 + 退避自愈，不依赖前端轮询。 */
    private Handler healHandler;
    /** 自愈巡检周期：15s（文档 §必改 2 的退避起点）。 */
    private static final long HEAL_TICK_MS = 15000L;
    /** v1.0：15s 常态巡检总开关，固定关闭（保留代码供现场应急手动打开）。 */
    private static final boolean HEAL_WATCH_ENABLED = false;

    public MinimapBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        bindSink();
        // beta19：HTTP 拉流方案——车机主动拉仪表 9999 的 cur.jpg，目标地址必须显式注入。
        // 旧链路是仪表回连车机、本机 ServerSocket 被动收帧，所以过去不需要这一步。
        try {
            /* beta38：地图 HTTP 帧源使用配置的仪表地址（原先固定 172.20.1.40，换地址后取不到图） */
            MiniMapRxService.setRemote(LinkCmd.host(), PORT);
        } catch (Throwable t) {
            Log.w(TAG, "set remote failed: " + t);
        }
        try {
            MiniMapRxService.start(activity);
        } catch (Throwable t) {
            Log.w(TAG, "auto start rx failed: " + t);
        }
        // v1.0 §7.1：取消 15s 常态巡检。链路是否可用改由数据面收帧自证
        // （MiniMapRxService/SrReceiverService 收帧即证明），会话级只发「开/关」两次 RPC。
        startHealWatch();
    }

    /** 注册帧回调：MiniMapRxService → 本桥。 */
    private void bindSink() {
        try {
            MiniMapRxService.setSink(new MiniMapRxService.FrameSink() {
                @Override
                public void onFrame(byte[] jpeg, long atMs, String peer) {
                    onRxFrame(jpeg, atMs, peer);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "bindSink failed: " + t);
        }
    }

    /**
     * 收帧入口：节流 + MD5 去重 + base64 注入。
     *
     * <p>v2.2.22 起这是<b>降级/调试路径</b>：页面前端默认用
     * {@code <img src="http://127.0.0.1:9998/latest.jpg?t=seq">} 直取最新帧，
     * 由 Chromium 网络栈下载解码，不再吃 base64 + evaluateJavascript 的 UI 线程开销。
     * 页面可通过 {@code window.__MINIMAP.setTransport('base64')} 回落到这里。
     */
    public void onRxFrame(byte[] jpeg, long atMs, String peer) {
        if (jpeg == null || jpeg.length == 0) {
            return;
        }
        try {
            if (!pushing) {
                return;
            }
            long now = System.currentTimeMillis();
            long gap = now - lastPushMs;
            if (gap < intervalMs) {
                return;
            }
            String md5 = MiniMapRxService.lastMd5();
            if (md5 != null && md5.length() > 0 && md5.equals(lastMd5) && gap < dedupMs) {
                droppedSame++;
                return;
            }
            lastMd5 = md5 == null ? "" : md5;
            lastPushMs = now;
            pushedFrames++;
            mmSeq++;

            if (!MODE_JS.equals(deliverMode)) {
                // http 模式：不构造 base64、不调 evaluateJavascript，只轻量通知前端 seq/md5/ms，
                // 图像由页面 <img src="http://127.0.0.1:9998/latest.jpg?t=seq"> 自行拉取。
                StringBuilder meta = new StringBuilder(128);
                meta.append('{')
                    .append("\"seq\":").append(MiniMapRxService.latestSeq()).append(',')
                    .append("\"md5\":\"").append(lastMd5).append("\",")
                    .append("\"ms\":").append(Math.max(0L, now - atMs))
                    .append('}');
                callJs("onFrameMeta", meta.toString());
                return;
            }

            String b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP);
            StringBuilder js = new StringBuilder(b64.length() + 256);
            js.append('{')
              .append("\"dataUrl\":\"data:image/jpeg;base64,").append(b64).append("\",")
              .append("\"md5\":\"").append(lastMd5).append("\",")
              .append("\"size\":").append(jpeg.length).append(',')
              .append("\"ms\":").append(Math.max(0L, now - atMs)).append(',')
              .append("\"at\":").append(atMs).append(',')
              .append("\"seq\":").append(mmSeq).append(',')
              .append("\"addr\":\"").append(jstr(peer == null ? "" : peer)).append('"')
              .append('}');
            callJs("onFrame", js.toString());
        } catch (Throwable t) {
            Log.w(TAG, "onRxFrame failed: " + t);
        }
    }

    // ------------------------------------------------------------ JS 接口

    /**
     * 切换投递模式：{@code "http"}（默认，仅通知 seq，图像走本机 HTTP）或 {@code "js"}（base64 降级）。
     *
     * <p>{@code js} 模式下维持旧的 base64 + {@code evaluateJavascript} 链路，供调试或
     * WebView 不允许明文回环时使用；{@code http} 模式下不再构造 base64、也不再调
     * {@code evaluateJavascript} 传图，只回调 {@code onFrameMeta}。
     */
    @JavascriptInterface
    public String setDeliverMode(String mode) {
        String m = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.US);
        if (!MODE_JS.equals(m) && !MODE_HTTP.equals(m)) {
            m = MODE_HTTP;
        }
        deliverMode = m;
        lastMd5 = "";
        pushState();
        JSONObject o = new JSONObject();
        try {
            o.put("accepted", true);
            o.put("deliver_mode", m);
            o.put("http_base", httpBase());
            o.put("interval_ms", intervalMs);
            o.put("dedup_ms", dedupMs);
        } catch (Throwable ignore) {
            // ignore
        }
        return o.toString();
    }

    /**
     * 快速模式开流：按毫秒粒度节流（默认 200ms ≈ 5fps），去重窗口切到 800ms。
     *
     * <p>与 {@link #start(int)} 的差别只在钳位下限：这里允许 100ms 起，
     * 供前端把帧率提到 5fps。start(int sec) 的秒级语义保持不变，老前端不受影响。
     */
    @JavascriptInterface
    public String startFast(int ms) {
        try {
            int m = ms;
            if (m < MIN_INTERVAL_MS) {
                m = MIN_INTERVAL_MS;
            }
            if (m > MAX_INTERVAL_SEC * 1000) {
                m = MAX_INTERVAL_SEC * 1000;
            }
            intervalMs = m;
            dedupMs = DEDUP_FAST_MS;
            pushing = true;
            lastMd5 = "";
            try { MiniMapRxService.setPollMs(m); } catch (Throwable ignore) { }   // beta35：仅地图显示打开时提到 80ms
            MiniMapRxService.start(activity);
            pushState();
            JSONObject o = new JSONObject();
            o.put("accepted", true);
            o.put("channel", "mmrx-" + PORT);
            o.put("interval_ms", m);
            o.put("dedup_ms", dedupMs);
            o.put("http", httpBase());
            o.put("deliver_mode", deliverMode);
            o.put("running", MiniMapRxService.isRunning());
            return o.toString();
        } catch (Throwable t) {
            Log.w(TAG, "startFast failed: " + t);
            return "{\"accepted\":false}";
        }
    }

    /** 本机 HTTP 取帧端点基址（页面用它拼 latest.jpg?t=seq）。 */
    @JavascriptInterface
    public String httpBase() {
        return "http://127.0.0.1:" + MiniMapRxService.HTTP_PORT;
    }

    /** 最新帧序号（页面用它做 ?t= 防缓存，无需额外状态轮询）。 */
    @JavascriptInterface
    public int latestSeq() {
        return (int) MiniMapRxService.latestSeq();
    }

    /** 开流：启动 HTTP 拉流服务（拉仪表 9999 的 cur.jpg），并把后续帧推给页面（秒级节流，语义不变）。 */
    @JavascriptInterface
    public String start(int sec) {
        try {
            int s = sec;
            if (s < MIN_INTERVAL_SEC) {
                s = MIN_INTERVAL_SEC;
            }
            if (s > MAX_INTERVAL_SEC) {
                s = MAX_INTERVAL_SEC;
            }
            intervalSec = s;
            intervalMs = s * 1000;
            dedupMs = DEDUP_SLOW_MS;
            pushing = true;
            lastMd5 = "";
            try { MiniMapRxService.setPollMs(intervalMs); } catch (Throwable ignore) { }
            MiniMapRxService.start(activity);
            pushState();
            JSONObject o = new JSONObject();
            o.put("accepted", true);
            o.put("channel", "mmrx-" + PORT);
            o.put("interval_sec", s);
            o.put("dedup_ms", dedupMs);
            o.put("http", httpBase());
            o.put("deliver_mode", deliverMode);
            o.put("running", MiniMapRxService.isRunning());
            return o.toString();
        } catch (Throwable t) {
            Log.w(TAG, "start failed: " + t);
            return "{\"accepted\":true}";
        }
    }

    /** 停推：停止向页面推帧，接收服务继续常驻以便随时恢复。 */
    @JavascriptInterface
    public String stop() {
        try {
            pushing = false;
            try { MiniMapRxService.setPollMs(250); } catch (Throwable ignore) { }
            pushState();
            return "{\"stopped\":true,\"service_running\":" + MiniMapRxService.isRunning() + "}";
        } catch (Throwable t) {
            return "{\"stopped\":true}";
        }
    }

    /** 完整状态：接收统计 + 部署真实状态 + 忙锁信息。 */
    @JavascriptInterface
    public String status() {
        try {
            JSONObject o = new JSONObject("{" + MiniMapRxService.statusFields() + "}");
            o.put("pushing", pushing);
            o.put("interval_sec", intervalSec);
            o.put("interval_ms", intervalMs);
            o.put("dedup_ms", dedupMs);
            o.put("deliver_mode", deliverMode);
            o.put("http_base", httpBase());
            o.put("http_port", MiniMapRxService.HTTP_PORT);
            o.put("http_seq", MiniMapRxService.latestSeq());
            o.put("http_err", MiniMapRxService.httpErr());
            o.put("http_bind_fails", MiniMapRxService.httpBindFails());
            o.put("pushed", pushedFrames);
            o.put("dropped_same", droppedSame);
            o.put("channel", "mmrx-" + PORT);
            o.put("deployed", deployedNow());
            o.put("deployed_real", deployedReal != null && deployedReal.booleanValue());
            o.put("deployed_known", deployedReal != null);
            o.put("deploy_checked_ms", deployCheckedAt == 0 ? 0L : (System.currentTimeMillis() - deployCheckedAt));
            o.put("deploy_msg", deployVerifyMsg == null ? "" : deployVerifyMsg);
            o.put("deploy_running", deploying.get());
            o.put("restore_running", restoring.get());
            reapBusyLease();
            o.put("deploy_busy_ms", deploying.get() && deployStartMs > 0 ? (System.currentTimeMillis() - deployStartMs) : 0L);
            o.put("restore_busy_ms", restoring.get() && restoreStartMs > 0 ? (System.currentTimeMillis() - restoreStartMs) : 0L);
            o.put("busy_lease_ms", BUSY_LEASE_MS);
            o.put("busy_lease_note", busyLeaseNote == null ? "" : busyLeaseNote);
            o.put("meter", LinkCmd.host());
            o.put("meter_dir", MmRpcDeployer.PROBE_DIR);
            o.put("meter_conf", MmRpcDeployer.CONF);
            o.put("rpc_port", MeterRpc.PORT);
            o.put("car_ip", MmRpcDeployer.localIp());
            o.put("deploy_result", outDeployJson());
            o.put("meter_state", lastStatusText == null ? "" : lastStatusText);
            refreshDeployStateAsync();
            return o.toString();
        } catch (Throwable t) {
            Log.w(TAG, "status failed: " + t);
            return "{\"running\":" + MiniMapRxService.isRunning() + ",\"deployed\":false,"
                    + "\"deployed_real\":false,\"deployed_known\":true,"
                    + "\"deploy_msg\":\"" + jstr("状态读取异常：" + t) + "\"}";
        }
    }

    /** 读仪表侧链路状态（30510，异步）。 */
    @JavascriptInterface
    public String probe() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String text;
                    final long snapAt = System.currentTimeMillis();
                    try {
                        // v2.3.0beta33：地图链路只看 mgrab（Mm7）状态；MmRpcDeployer.statusText() 现为
                        // p7setup.sh u（SR 域）+ Mm7 地图域合并版，其 ok 是 p7setup 的 ok=1，不能作地图判据。
                        text = Mm7.statusText();
                    } catch (Throwable t) {
                        text = "status_probe_failed:" + t;
                    }
                    lastStatusText = text;
                    // v2 §10：--status 第二行是「分号 + 空格」分隔，按空格切会得到 "none;"；
                    // grab/boot 一律按 != none 判活，禁止硬编码比 "running"（运行态取值未经实测）。
                    MmRpcDeployer.Status st = MmRpcDeployer.parseStatus(text);
                    boolean up = st.l1();
                    deployedReal = Boolean.valueOf(up);
                    deployCheckedAt = System.currentTimeMillis();
                    deployVerifyMsg = up ? ("仪表侧 mgrab 运行中 " + st.brief()) : healMsg(st, text);
                    autoHeal(st, snapAt);
                    pushState();
                } catch (Throwable th) {
                    // beta35：兜底后台线程异常，避免偶发状态解析/回调异常把进程带崩
                    Log.w(TAG, "probe failed: " + th);
                }
            }
        }, "mm-probe").start();
        return "{\"accepted\":true}";
    }

    /** 启动自愈巡检（15s 一次，内部按指数退避节流）。
     *  v1.0 起<b>默认关闭</b>：请改用 {@link LinkSession}（数据面自证 + 会话级开/关两次 RPC）。 */
    private void startHealWatch() {
        if (!HEAL_WATCH_ENABLED) {
            Log.i(TAG, "heal watch disabled (v1.0: 数据面自证 + 会话级 RPC)");
            return;
        }
        try {
            if (healHandler != null) {
                return;
            }
            healHandler = new Handler(Looper.getMainLooper());
            healHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        refreshDeployStateAsync();
                    } catch (Throwable t) {
                        Log.w(TAG, "heal watch tick failed: " + t);
                    }
                    if (healHandler != null) {
                        healHandler.postDelayed(this, HEAL_TICK_MS);
                    }
                }
            }, HEAL_TICK_MS);
        } catch (Throwable t) {
            Log.w(TAG, "startHealWatch failed: " + t);
        }
    }

    /** 停止自愈巡检（页面销毁时调用）。 */
    public void stopHealWatch() {
        try {
            if (healHandler != null) {
                healHandler.removeCallbacksAndMessages(null);
                healHandler = null;
            }
        } catch (Throwable ignore) {
            // ignore
        }
    }

    /**
     * 自愈驱动（v2 §必改 2）。
     *
     * <p>由 {@link #probe()} / {@link #refreshDeployStateAsync()} 周期调用，内部按指数退避
     * （15s→30s→60s→120s→240s→上限 300s）节流，并只做「就地重启守护 / 基准重建」，
     * <b>不再每 15 秒整包重装</b>（重装不修复开机入口，是本次死循环的成因）。
     */
    private void autoHeal(final MmRpcDeployer.Status st, final long snapAt) {
        if (MinimapHeal.busy() || deploying.get() || restoring.get()) {
            return;
        }
        // beta31（测试端 v2 §5.1 / §5.2）：熔断状态与界面状态一律不得冻结取图。
        // 取图线程不在就无条件拉起——这条与 30510 通道是否健康、是否熔断完全解耦。
        if (!MiniMapRxService.isRunning()) {
            try {
                MiniMapRxService.start(activity);
                pushing = true;
                Log.i(TAG, "heal| rx_restart=1 reason=not_running");
            } catch (Throwable ignore) {
                // ignore
            }
        }
        // 取图侧连续失败 5 次会置位探针请求，这里用一条只读命令确认通道是否真的不可用，
        // 探针结果（heal| probe_ok=）是熔断能否恢复的唯一依据。
        if (MiniMapRxService.consumeProbeRequest()) {
            /* beta38：探活目标改为配置的仪表地址（原先硬编码 172.20.1.40），并走 LinkCmd 统一闸门
             * （3s 间隔 + 5s echo 短超时 + 串行），避免直连 MeterRpc 绕过闸门与超时过长。 */
            final String probeIp = LinkCmd.host();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean ok = LinkCmd.probe(probeIp);
                    Log.i(TAG, "heal| probe_ok=" + (ok ? 1 : 0) + " host=" + probeIp);
                    if (ok) {
                        MeterRpc.resetConnStreak();
                        MeterRpc.resetEmptyStreak();
                        MinimapHeal.reset(activity);
                    }
                }
            }, "mm-rx-probe").start();
        }
        final String onceOut = onceText;
        onceText = "";
        MinimapHeal.Tick t = MinimapHeal.tick(activity, st, onceOut);
        lastHealJson = MinimapHeal.stateJson(activity);
        Log.i(TAG, "heal| action=" + t.action + " note=" + t.note);
        // beta35 r7：用户刚点了「打开地图」（主页按钮/设置页开关）时，状态快照可能是拉起前的旧值；
        // 此时禁止自愈再下发 restart/rebuild/redeploy（实测 19:03 曾把刚拉起的 mgrab 10583 又 stop 掉，
        // 多等 10~30s 才显示）。只更新展示状态，等预热窗口过去后由下一轮探测重新判定。
        boolean healAction = t.action != MinimapHeal.Action.HEALTHY
                && t.action != MinimapHeal.Action.IDLE
                && t.action != MinimapHeal.Action.WAIT_VIEW;
        if (healAction) {
            long lastOpenAt = LinkToggleBridge.lastMmOpenAt();
            long sinceOpen = System.currentTimeMillis() - lastOpenAt;
            boolean staleSnap = lastOpenAt > 0L && snapAt > 0L && snapAt <= lastOpenAt;
            boolean openBusy = LinkToggleBridge.isMmOpenBusy();
            if (staleSnap || openBusy || (sinceOpen >= 0 && sinceOpen < 30000L) || Mm7.inWarmup()) {
                Log.i(TAG, "heal| skip action=" + t.action + " staleSnap=" + staleSnap
                        + " openBusy=" + openBusy + " mm_open_ago=" + sinceOpen
                        + " warmup=" + Mm7.inWarmup());
                if (st != null) {
                    deployVerifyMsg = healMsg(st, lastStatusText);
                }
                return;
            }
        }
        if (t.action == MinimapHeal.Action.HEALTHY || t.action == MinimapHeal.Action.IDLE) {
            return;
        }
        if (t.action == MinimapHeal.Action.WAIT_VIEW) {
            deployVerifyMsg = t.note;
            return;
        }
        if (t.action == MinimapHeal.Action.STOP_NEED_METER_REBOOT
                || t.action == MinimapHeal.Action.STOP_FRAME_UNAVAILABLE) {
            // STOP_FRAME_UNAVAILABLE 仅由仪表侧 ERR=NOFRAME（取不到画面缓冲，如充电界面）
            // 连续超限触发；mmhttp10 的 SAME hold（内容相同不重写文件）不算 NOFRAME，
            // 这里也不会因画面静止停取图或触发自愈重启。
            // beta31：停手只约束「仪表侧写操作」（部署/重启守护），**不再**停掉取图线程。
            // 取图是纯 HTTP 只读，30510 不通与 9999 取图没有因果关系；旧版本在这里让界面
            // 呈现「隔几分钟跳一次 / 彻底死帧」，根因就是取图被一并冻结。
            // 同时熔断不再要求用户重启仪表——探针通过即自动恢复（见 MinimapHeal.tick）。
            deployVerifyMsg = t.note;
            MinimapHeal.dumpError(activity, "stop:" + t.action, "", t.note);
            Log.w(TAG, "heal| stop_write_only action=" + t.action + " rx_running="
                    + MiniMapRxService.isRunning());
            try {
                final String note = t.note;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(activity, note, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable ignore) {
                // ignore
            }
            callJs("onHeal", "{\"stopped\":true,\"writeBlocked\":true,\"action\":\"" + t.action
                    + "\",\"reason\":\"" + jstr(t.note) + "\"}");
            return;
        }
        if (!acquire(deploying)) {
            return;
        }
        MinimapHeal.setBusy(true);
        // beta67 修复点 1：自愈抢到锁后必须登记开始时间。
        // 旧实现只置 busyLeaseNote 不写 deployStartMs，导致 reapBusyLease() 因
        // 「deployStartMs > 0」不成立而永远不回收这把锁——自愈一旦异常滞留，
        // 锁就永久泄漏，之后每次手动部署都收到「任务进行中：minimap auto-heal」。
        final int healGen = deployGen.incrementAndGet();
        deployStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap auto-heal";
        final String carIp = MmRpcDeployer.localIp();
        final MinimapHeal.Action act = t.action;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String stage = "heal:" + act;
                try {
                    if (act == MinimapHeal.Action.REDEPLOY) {
                        MmRpcDeployer.Result r = doDeploySync(carIp);
                        if (r.ok) {
                            try {
                                MiniMapRxService.start(activity);
                                pushing = true;
                            } catch (Throwable ignore) {
                                // ignore
                            }
                        }
                        callJs("onDeploy", r.toJson());
                    } else if (act == MinimapHeal.Action.RESTART_DAEMON) {
                        String out = MmRpcDeployer.restartDaemon(carIp, PORT);
                        MmRpcDeployer.Status s2 = MmRpcDeployer.parseStatus(out);
                        boolean alive = s2.grabAlive();
                        MinimapHeal.onTier1Result(activity, alive);
                        if (!alive) {
                            MinimapHeal.dumpError(activity, stage, "restartDaemon", out);
                        }
                    } else if (act == MinimapHeal.Action.REBUILD_BASE) {
                        // 档2：先 --once 验证取帧能力，可用则重建基准后重启守护；
                        // 失败则把原始输出留给下一轮判定，由 §13 区分 NOFRAME 视图豁免。
                        String once = MmRpcDeployer.onceProbe();
                        MmRpcDeployer.Status os = MmRpcDeployer.parseStatus(once);
                        boolean frameOk = "1".equals(os.ok)
                                && os.len >= MiniMapRxService.MIN_JPEG && os.len <= MiniMapRxService.MAX_JPEG;
                        if (frameOk) {
                            String out = MmRpcDeployer.restartDaemon(carIp, PORT);
                            MmRpcDeployer.Status s2 = MmRpcDeployer.parseStatus(out);
                            boolean alive = s2.grabAlive();
                            MinimapHeal.onTier1Result(activity, alive);
                            if (!alive) {
                                MinimapHeal.dumpError(activity, stage, "restartDaemon", out);
                            }
                        } else {
                            onceText = once;
                            MinimapHeal.onTier1Result(activity, false);
                            MinimapHeal.dumpError(activity, stage, "once", once);
                        }
                    }
                } catch (Throwable e) {
                    MinimapHeal.dumpError(activity, stage, "", "exception:" + e);
                    MinimapHeal.onTier1Result(activity, false);
                } finally {
                    MinimapHeal.setBusy(false);
                    // beta67：仅当锁仍属本次自愈世代时释放；若期间已被手动部署接管，
                    // 这里再 set(false) 会把新任务的锁清掉，导致两个 Fg 投送并发。
                    if (healGen == deployGen.get()) {
                        deploying.set(false);
                        deployStartMs = 0;
                        busyLeaseNote = "";
                    } else {
                        Log.i(TAG, "auto-heal gen " + healGen + " stale, lock taken over by deploy");
                    }
                    pushState();
                }
            }
        }, "mm-heal").start();
    }

    /** 同步执行一次完整部署（手动 deploy 与自愈重投共用）；失败现场全文落盘。 */
    private MmRpcDeployer.Result doDeploySync(String carIp) {
        MmRpcDeployer.Result r;
        try {
            MmRpcDeployer.setInterval(intervalMs / 1000.0);
            r = MmRpcDeployer.deploy(activity, carIp, PORT);
        } catch (Throwable t) {
            r = new MmRpcDeployer.Result();
            r.ok = false;
            r.stage = "exception";
            r.msg = "部署异常：" + t;
        }
        if (r.ok) {
            MinimapHeal.onDeploySuccess(activity);
        } else {
            MinimapHeal.dumpError(activity, "deploy:" + r.stage, "deploy", r.toJson());
        }
        return r;
    }

    /** 状态提示：区分「未部署」与「未存活」（v2 §必改 1）。 */
    private String healMsg(MmRpcDeployer.Status st, String raw) {
        if (st == null || !st.parsed) {
            return pickGrabMsg(raw);
        }
        if (!st.okOk()) {
            return "安装器不可用（ok=" + st.ok + "），需重新部署";
        }
        // v36：进程全在位也可能画面不动（base 无效、推流停滞），先按可显示性定位卡点
        if (st.mmLivePending()) {
            return "地图正在起流：" + st.mmWhyText();
        }
        if (st.mmLiveKnown() && !st.mmLiveOk()) {
            return "地图无法显示：" + st.mmWhyText();
        }
        if (!st.grabAlive()) {
            return "grab=" + st.grab + "，取帧进程未存活（将按档1 就地重启，不整包重装）";
        }
        if (!st.bootAlive()) {
            return "boot=" + st.boot + "，守护未存活（将按档1 重启）";
        }
        if (!st.baseOk()) {
            return "base=" + st.base + "，帧基准缺失（将重建，非致命）";
        }
        if (!st.mmLiveKnown()) {
            return "进程均在位，但仪表脚本未提供运行态字段（旧版 p7setup.sh），"
                    + "无法确认画面是否在更新，建议重新部署地图以更新脚本";
        }
        return "地图可显示（n=" + st.mmPush + "，Δ" + st.mmDelta + "，cur.jpg " + st.mmAge + "）";
    }

    /**
     * 前端上报当前是否导航/行驶视图（v2 §13：充电界面不渲染小地图）。
     *
     * <p>未上报时按「导航视图」保守处理，避免把真实故障当视图问题永久豁免。
     */
    @JavascriptInterface
    public String setNavView(boolean nav) {
        MinimapHeal.setNavView(nav);
        return "{\"ok\":true,\"nav_view\":" + nav + "}";
    }

    /** 解除「需重启仪表」停手状态（用户手动操作后调用）。 */
    @JavascriptInterface
    public String resetHeal() {
        MinimapHeal.reset(activity);
        return "{\"ok\":true,\"heal\":" + MinimapHeal.stateJson(activity) + "}";
    }

    /**
     * 部署：FTP 2221 投送 mm 组件（逐件落盘校验，失败重试一次）+ 30510 短命令 {@code p7setup.sh s}
     * 拉起 mmboot（异步，进度走 onState / status 轮询）。
     *
     * <p>本链路<b>不写任何仪表开机自启</b>：唯一拉起入口是 App 的 30510 短命令；
     * 部署结果只统计仪表既有自启残留数（autoboot），不新增也不修改自启项。
     */
    @JavascriptInterface
    public String deploy() {
        if (!acquire(deploying)) {
            // beta67 修复点 2：手动部署优先。持有者是自愈且已超过 HEAL_STEAL_MS 时，
            // 说明自愈卡住（自愈内部有 while 重试，异常时可能长时间不退），强制接管任务锁；
            // 未超阈值则按「排队」回包（带 retry_ms），前端据此提示并自动重试，不再报“部署失败”。
            String holder = busyLeaseNote == null ? "" : busyLeaseNote;
            long heldMs = deployStartMs > 0 ? (System.currentTimeMillis() - deployStartMs) : 0L;
            if (deploying.get() && holder.indexOf("auto-heal") >= 0 && heldMs > HEAL_STEAL_MS) {
                Log.w(TAG, "deploy steal: auto-heal held " + heldMs + "ms, take over lock");
                deployGen.incrementAndGet();
                deploying.set(false);
                deployStartMs = 0;
                busyLeaseNote = "";
                if (!acquire(deploying)) {
                    return busyJson();
                }
                Log.i(TAG, "deploy steal ok");
            } else {
                return busyJson();
            }
        }
        final int myGen = deployGen.incrementAndGet();
        deployStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap deploy";
        // beta36 r18：用户手动点「地图部署」时先复位 30510 熔断锁，避免之前一次偶发连接失败导致永远 channel-broken
        MeterRpc.rearm();
        try {
            MiniMapRxService.setRemote(LinkCmd.host(), PORT);
        } catch (Throwable ignore) {
        }
        final String carIp = MmRpcDeployer.localIp();
        new Thread(new Runnable() {
            @Override
            public void run() {
                MmRpcDeployer.Result r = doDeploySync(carIp);
                lastDeployText = r.toJson();
                deployedReal = Boolean.valueOf(r.ok);
                deployCheckedAt = System.currentTimeMillis();
                deployVerifyMsg = r.msg == null ? "" : r.msg;
                if (myGen == deployGen.get()) {
                    deploying.set(false);
                    deployStartMs = 0;
                    busyLeaseNote = "";
                }
                if (r.ok) {
                    try {
                        MiniMapRxService.start(activity);
                        pushing = true;
                    } catch (Throwable ignore) {
                    }
                }
                for (String line : r.log) {
                    Log.i(TAG, "deploy| " + line);
                }
                callJs("onDeploy", r.toJson());
                pushState();
            }
        }, "mm-deploy").start();
        return "{\"accepted\":true,\"stage\":\"started\",\"car_ip\":\"" + jstr(carIp) + "\"}";
    }

    /** 自检：仪表侧立即抓一帧，验证 root 读 ECluster 内存正常。 */
    /**
     * 清除链路：停仪表侧 mmhttp5/mmboot、删 probe 脚本与 log 现场（含 www/cur.jpg）、剥离开机自启，并回读确认。
     *
     * <p>清除后重新点「部署」即可干净重装。与 {@link #restore()} 的区别是这里只针对
     * 小地图链路，不碰 SR 相关组件。
     */
    @JavascriptInterface
    public String clear() {
        if (!acquire(deploying)) {
            JSONObject o = new JSONObject();
            try {
                o.put("accepted", false);
                o.put("busy", true);
                o.put("msg", "任务进行中：" + busyLeaseNote);
            } catch (Throwable ignore) {
                // ignore
            }
            return o.toString();
        }
        busyLeaseNote = "minimap clear";
        /* beta38：用户显式清理入口复位熔断计数（否则熔断后还原/清理操作本身也被拦截） */
        MeterRpc.rearm();
        new Thread(new Runnable() {
            @Override
            public void run() {
                MmRpcDeployer.Result r;
                try {
                    r = MmRpcDeployer.clear(activity);
                } catch (Throwable t) {
                    r = new MmRpcDeployer.Result();
                    r.ok = false;
                    r.stage = "exception";
                    r.msg = "清除异常：" + t;
                }
                lastDeployText = r.toJson();
                deployVerifyMsg = r.msg == null ? "" : r.msg;
                deployCheckedAt = System.currentTimeMillis();
                if (r.ok) {
                    deployedReal = Boolean.FALSE;
                }
                deploying.set(false);
                busyLeaseNote = "";
                for (String line : r.log) {
                    Log.i(TAG, "clear| " + line);
                }
                callJs("onClear", r.toJson());
                pushState();
            }
        }, "mm-clear").start();
        JSONObject o = new JSONObject();
        try {
            o.put("accepted", true);
            o.put("stage", "started");
        } catch (Throwable ignore) {
            // ignore
        }
        return o.toString();
    }

    /**
     * 清除链路（结构化版）：与 {@link #clear()} 同一把忙锁，禁止与 deploy 并发。
     *
     * <p>走后台线程调用 {@link MmRpcDeployer#cleanAll(android.content.Context)}，
     * 执行 {@code mminstall.sh --clean} 并回读校验；终态只回调一次 {@code onClean}，
     * 结果字段：{@code ok / files_left / autoboot / grab / boot / items / msg / reason}。
     * 复用小地图任务锁与 {@code BUSY_LEASE_MS} 租约，超过 5 分钟自动释放，避免按钮永久卡死。
     */
    @JavascriptInterface
    public String cleanMinimap() {
        if (!acquire(deploying)) {
            JSONObject busy = new JSONObject();
            try {
                busy.put("accepted", false);
                busy.put("busy", true);
                busy.put("msg", "任务进行中：" + busyLeaseNote);
            } catch (Throwable ignore) {
                // ignore
            }
            return busy.toString();
        }
        deployStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap clean";
        /* beta38：用户显式清理入口复位熔断计数 */
        MeterRpc.rearm();
        new Thread(new Runnable() {
            @Override
            public void run() {
                MmRpcDeployer.Result r;
                try {
                    r = MmRpcDeployer.cleanAll(activity);
                } catch (Throwable t) {
                    r = new MmRpcDeployer.Result();
                    r.ok = false;
                    r.stage = "exception";
                    r.reason = "exception";
                    r.msg = "清除异常：" + t;
                }
                lastDeployText = r.toJson();
                deployVerifyMsg = r.msg == null ? "" : r.msg;
                deployCheckedAt = System.currentTimeMillis();
                if (r.ok) {
                    deployedReal = Boolean.FALSE;
                    lastStatusText = "";
                }
                deploying.set(false);
                deployStartMs = 0;
                busyLeaseNote = "";
                for (String line : r.log) {
                    Log.i(TAG, "clean| " + line);
                }
                callJs("onClean", r.toJson());
                pushState();
            }
        }, "mm-cleanall").start();
        JSONObject o = new JSONObject();
        try {
            o.put("accepted", true);
            o.put("stage", "started");
            o.put("action", "clean");
        } catch (Throwable ignore) {
            // ignore
        }
        return o.toString();
    }

    @JavascriptInterface
    public String selfTest() {
        /* beta38：用户显式自检入口复位熔断计数 */
        MeterRpc.rearm();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    MmRpcDeployer.Result r = MmRpcDeployer.selfTest(activity);
                    lastDeployText = r.toJson();
                    deployVerifyMsg = r.msg;
                    deployCheckedAt = System.currentTimeMillis();
                    callJs("onSelfTest", r.toJson());
                    pushState();
                } catch (Throwable t) {
                    Log.w(TAG, "selfTest failed: " + t);
                }
            }
        }, "mm-selftest").start();
        return "{\"accepted\":true}";
    }

    /**
     * v2.2.25-beta3：链路自检（只读）。
     *
     * <p>下发一条 31 字节短命令 {@code sh /data/p7assist/p7setup.sh v}，解析仪表实际部署状态：
     * SR 取数链路 {@code sr=ok|part|none}（缺失项 {@code sr_miss}）、地图链路
     * {@code mm=ok|part|none}（缺失项 {@code mm_miss}）。结果经
     * {@code window.__MINIMAP.onLinkSelfCheck(json)} 回推前端「链路部署」页日志框。</p>
     *
     * <p>本入口与地图部署/还原任务互不复用锁，纯读不写仪表文件，不新增开机自启路径。</p>
     */
    @JavascriptInterface
    public String linkSelfCheck() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    LinkSelfCheck.R r = LinkSelfCheck.run();
                    callJs("onLinkSelfCheck", withRxEvidence(r.toJson()));
                } catch (Throwable t) {
                    Log.w(TAG, "linkSelfCheck failed: " + t);
                    callJs("onLinkSelfCheck", "{\"ok\":false,\"err\":\""
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}");
                }
            }
        }, "link-selfcheck").start();
        return "{\"accepted\":true}";
    }

    /**
     * v36 端到端证据：仪表侧 {@code mm_live=1} 只证明「仪表在推」，不证明「车机真收到」。
     *
     * <p>本方法把车机接收侧事实（接收服务是否在听、累计收帧数、最近一帧距今毫秒）并入自检
     * JSON，供前端在「仪表在推 + 本机在听 + 却收不到帧」时点明是 9999 网络/端口问题，
     * 而不是笼统报「完整」。</p>
     */
    private String withRxEvidence(String json) {
        try {
            JSONObject o = new JSONObject(json);
            boolean running = MiniMapRxService.isRunning();
            int frames = MiniMapRxService.frames();
            long lastMs = MiniMapRxService.lastFrameMs();
            long now = System.currentTimeMillis();
            long ageMs = lastMs > 0 ? (now - lastMs) : -1L;
            // 8 秒未取到完整帧即视为断流：mmhttp10 静止时走 SAME hold、不重写 cur.jpg，
            // 但每轮 HTTP 200 + 完整 JPEG（SOI..EOI）仍会刷新 lastFrameMs，故本判据只反映
            // 「有没有取到帧」，与画面内容是否变化无关，不会因画面静止误报断流。
            boolean fresh = lastMs > 0 && ageMs >= 0 && ageMs <= 8000L;
            o.put("rx_running", running);
            o.put("rx_frames", frames);
            o.put("rx_last_ms", lastMs);
            o.put("rx_age_ms", ageMs);
            o.put("rx_fresh", fresh);
            String msg = "";
            if (!running) {
                msg = "本机接收服务未启动（未开小地图），无法判断画面是否到达";
            } else if (frames <= 0) {
                msg = "已按 HTTP 拉流但一帧都没拿到：仪表 18080 的 frame.jpg 取不到（mgrab 没起 / 网络不通 / 端口被拦）";
            } else if (!fresh) {
                msg = "本机最近一帧已 " + (ageMs / 1000) + " 秒未更新：推流断在仪表或链路上";
            }
            o.put("rx_msg", msg);
            return o.toString();
        } catch (Throwable t) {
            Log.w(TAG, "withRxEvidence failed: " + t);
            return json;
        }
    }

    /** 还原：停进程 + 删脚本 + 剥离自启行（异步）。 */
    @JavascriptInterface
    public String restore() {
        if (!acquire(restoring)) {
            return busyJson();
        }
        restoreStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap restore";
        /* beta38：用户显式还原入口复位熔断计数 */
        MeterRpc.rearm();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    MmRpcDeployer.Result r = MmRpcDeployer.uninstall(activity);
                    lastStatusText = "";
                    deployedReal = Boolean.valueOf(false);
                    deployCheckedAt = System.currentTimeMillis();
                    deployVerifyMsg = r.msg;
                    lastDeployText = r.toJson();
                    if (r.ok) {
                        pushing = false;
                        MiniMapRxService.stop(activity);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "restore failed: " + t);
                } finally {
                    restoring.set(false);
                    busyLeaseNote = "";
                    callJs("onRestore", lastDeployText == null ? "{\"ok\":false}" : lastDeployText);
                    pushState();
                }
            }
        }, "mm-restore").start();
        return "{\"accepted\":true,\"stage\":\"started\"}";
    }

    // ------------------------------------------------------------ 内部逻辑

    private boolean acquire(AtomicBoolean lock) {
        if (deploying.get() || restoring.get()) {
            reapBusyLease();
            if (deploying.get() || restoring.get()) {
                return false;
            }
        }
        return lock.compareAndSet(false, true);
    }

    /**
     * 任务锁持有者的租约：自愈（minimap auto-heal）用 {@link #HEAL_LEASE_MS}，
     * 其余（手动部署 / 清理 / 还原）用 {@link #BUSY_LEASE_MS}。
     */
    private static long leaseMs(String note) {
        if (note != null && note.indexOf("auto-heal") >= 0) {
            return HEAL_LEASE_MS;
        }
        return BUSY_LEASE_MS;
    }

    /**
     * 忙锁被占用时的统一回包：把「排队」与「失败」分开。
     *
     * <p>旧实现只返回 {@code accepted:false, busy:true}，前端 index.html 把 busy 一律当失败，
     * 于是自愈抢锁期间点部署必然弹出「地图部署失败：任务进行中：minimap auto-heal」。
     * 现在多带 {@code holder / held_ms / retry_ms}，前端按“排队 N 秒后自动重试”处理。
     */
    private String busyJson() {
        String holder = busyLeaseNote == null ? "" : busyLeaseNote;
        long heldMs = deployStartMs > 0 ? (System.currentTimeMillis() - deployStartMs) : 0L;
        long retryMs = leaseMs(holder) - heldMs;
        if (retryMs < 5000L) {
            retryMs = 5000L;
        }
        if (retryMs > 60000L) {
            retryMs = 60000L;
        }
        String msg = "任务进行中：" + holder + "（已 " + (heldMs / 1000L) + " 秒，约 "
                + (retryMs / 1000L) + " 秒后可重试）";
        return "{\"accepted\":false,\"busy\":true,\"busy_kind\":\"queued\",\"holder\":\"" + jstr(holder)
                + "\",\"held_ms\":" + heldMs + ",\"retry_ms\":" + retryMs
                + ",\"msg\":\"" + jstr(msg) + "\"}";
    }

    /** 超过租约的忙锁自动释放，避免 UI 永久卡在"部署中"。 */
    private void reapBusyLease() {
        long now = System.currentTimeMillis();
        if (deploying.get() && deployStartMs > 0 && now - deployStartMs > leaseMs(busyLeaseNote)) {
            boolean wasHeal = busyLeaseNote != null && busyLeaseNote.indexOf("auto-heal") >= 0;
            deploying.set(false);
            deployStartMs = 0;
            busyLeaseNote = wasHeal ? "auto-heal 超时释放" : "deploy 超时释放";
            deployVerifyMsg = wasHeal
                    ? "上次自愈投送超时（>" + (HEAL_LEASE_MS / 1000L) + " 秒），已释放任务锁"
                    : "上次部署超时（>5 分钟），已释放任务锁";
            Log.w(TAG, "reap busy lease: heal=" + wasHeal);
        }
        if (restoring.get() && restoreStartMs > 0 && now - restoreStartMs > BUSY_LEASE_MS) {
            restoring.set(false);
            restoreStartMs = 0;
            busyLeaseNote = "restore 超时释放";
        }
    }

    private boolean deployedNow() {
        return deployedReal != null && deployedReal.booleanValue();
    }

    private Object outDeployJson() {
        if (lastDeployText == null || lastDeployText.length() == 0) {
            return JSONObject.NULL;
        }
        try {
            return new JSONObject(lastDeployText);
        } catch (Throwable t) {
            return JSONObject.NULL;
        }
    }

    private String pickGrabMsg(String text) {
        if (text == null || text.length() == 0) {
            return "30510 无应答：仪表离线或通道不可用";
        }
        if (text.contains("not_installed")) {
            return "仪表侧未安装小地图脚本（/data/p7assist/probe 为空）";
        }
        return "仪表侧未检出 mgrab 取帧进程（看 /data/local/tmp/mgrab/mgrab.log）";
    }

    /** 异步刷新真实部署状态（TTL 15s）。 */
    private void refreshDeployStateAsync() {
        long now = System.currentTimeMillis();
        if (deployCheckedAt != 0 && now - deployCheckedAt < VERIFY_TTL_MS) {
            return;
        }
        if (deploying.get() || restoring.get()) {
            return;
        }
        // beta35 r8：用户打开/关闭地图链路的在途窗口 + 完成后 30s 内不做后台仪表状态刷新，
        // 把 30510 闸门让给 CMD_UP / d 等用户命令，避免启动期把闸门排满。
        long sinceOpen = System.currentTimeMillis() - LinkToggleBridge.lastMmOpenAt();
        if (LinkToggleBridge.isMmOpenBusy() || (sinceOpen >= 0 && sinceOpen < 30000L)) {
            return;
        }
        deployCheckedAt = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final long snapAt = System.currentTimeMillis();
                    // v2.3.0beta33：同上，地图链路态只取 Mm7.statusText()
                    String text = Mm7.statusText();
                    lastStatusText = text;
                    MmRpcDeployer.Status st = MmRpcDeployer.parseStatus(text);
                    boolean up = st.l1();
                    deployedReal = Boolean.valueOf(up);
                    if (!up) {
                        deployVerifyMsg = healMsg(st, text);
                    }
                    autoHeal(st, snapAt);
                    pushState();
                } catch (Throwable t) {
                    Log.w(TAG, "refresh failed: " + t);
                }
            }
        }, "mm-refresh").start();
    }

    /** 车机系统地图包名（用户实车确认：小鹏原生地图）。 */
    public static final String MAP_PKG = "com.xiaopeng.montecarlo";

    /** 打开车机系统地图（点桌面小地图模块时调用）。返回 JSON（ok/via/pkg/msg），失败不抛异常。 */
    @JavascriptInterface
    public String openSystemMap() {
        String target = MAP_PKG;
        StringBuilder diag = new StringBuilder();
        android.content.pm.PackageManager pm = activity.getPackageManager();

        // ① 标准 launch Intent（targetSdk 36 需 manifest 中 <queries> 声明该包才可见）
        try {
            android.content.Intent li = pm.getLaunchIntentForPackage(target);
            if (li != null) {
                li.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(li);
                return mapResult(true, "launchIntent", target, "");
            }
            diag.append("launchIntent:null ");
        } catch (Throwable t) {
            diag.append("launchIntent:").append(t.getClass().getSimpleName()).append(' ');
        }

        // ② setPackage + MAIN/LAUNCHER（显式限定包名，启动不受查询过滤影响）
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            it.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
            it.setPackage(target);
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(it);
            return mapResult(true, "setPackage", target, "");
        } catch (Throwable t) {
            diag.append("setPackage:").append(t.getClass().getSimpleName()).append(' ');
        }

        // ③ 枚举包内 Activity 逐个显式启动
        try {
            android.content.pm.PackageInfo pi = pm.getPackageInfo(target,
                    android.content.pm.PackageManager.GET_ACTIVITIES);
            if (pi != null && pi.activities != null && pi.activities.length > 0) {
                int n = Math.min(pi.activities.length, 24);
                for (int i = 0; i < n; i++) {
                    String act = pi.activities[i].name;
                    try {
                        android.content.Intent ex = new android.content.Intent(android.content.Intent.ACTION_MAIN);
                        ex.setComponent(new android.content.ComponentName(target, act));
                        ex.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        activity.startActivity(ex);
                        return mapResult(true, "component:" + act, target, "");
                    } catch (Throwable t2) {
                        diag.append(act).append(':').append(t2.getClass().getSimpleName()).append(' ');
                    }
                }
            } else {
                diag.append("activities:none ");
            }
        } catch (Throwable t) {
            diag.append("pkgInfo:").append(t.getClass().getSimpleName()).append(' ');
        }

        return mapResult(false, "", target,
                "无法打开车机地图，请确认已安装 " + target + " [" + diag.toString().trim() + "]");
    }

    private String mapResult(boolean ok, String via, String pkg, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("via", via == null ? "" : via);
            o.put("pkg", pkg == null ? "" : pkg);
            o.put("msg", msg == null ? "" : msg);
            return o.toString();
        } catch (Throwable t) {
            return ok ? "{\"ok\":true}" : "{\"ok\":false}";
        }
    }

    private void pushState() {
        try {
            JSONObject o = new JSONObject();
            o.put("running", MiniMapRxService.isRunning());
            o.put("port", PORT);
            o.put("channel", "mmrx-" + PORT);
            o.put("pushing", pushing);
            o.put("interval_sec", intervalSec);
            o.put("frames_rx", MiniMapRxService.frames());
            o.put("bad_frames", MiniMapRxService.bad());
            o.put("last_frame_ms", MiniMapRxService.lastFrameMs());
            o.put("last_frame_bytes", MiniMapRxService.lastBytes());
            // v36：车机接收侧新鲜度（端到端是否真到达），前端可据此提示网络/端口问题
            long rxLast = MiniMapRxService.lastFrameMs();
            long rxAge = rxLast > 0 ? (System.currentTimeMillis() - rxLast) : -1L;
            o.put("rx_age_ms", rxAge);
            o.put("rx_fresh", rxLast > 0 && rxAge >= 0 && rxAge <= 8000L);
            o.put("deployed", deployedNow());
            o.put("deployed_real", deployedReal != null && deployedReal.booleanValue());
            o.put("deployed_known", deployedReal != null);
            o.put("deploy_msg", deployVerifyMsg == null ? "" : deployVerifyMsg);
            o.put("deploy_running", deploying.get());
            o.put("restore_running", restoring.get());
            o.put("meter", LinkCmd.host());
            o.put("meter_dir", MmRpcDeployer.PROBE_DIR);
            // v2 §14：raw=0 连续计数与最近一次原始回包长度，供前端提示「需重启仪表」
            o.put("rpc_raw_len", MeterRpc.lastRawLen);
            o.put("rpc_empty_streak", MeterRpc.emptyStreak());
            o.put("heal", MinimapHeal.stateJson(activity));
            o.put("heal_msg", deployVerifyMsg == null ? "" : deployVerifyMsg);
            o.put("last_once", onceText == null ? "" : onceText);
            callJs("onState", o.toString());
        } catch (Throwable t) {
            Log.w(TAG, "pushState failed: " + t);
        }
    }

    /** 调 window.__MINIMAP.&lt;fn&gt;(json)；桥未就绪时静默跳过。 */
    private void callJs(final String fn, final String json) {
        if (webView == null || fn == null || json == null) {
            return;
        }
        final String js = "(function(){try{var F=" + JS_OBJ + ";if(F&&typeof F." + fn
                + "==='function'){F." + fn + "(" + json + ");}}catch(e){}})();";
        webView.post(new Runnable() {
            @Override
            public void run() {
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "eval failed: " + t);
                }
            }
        });
    }

    private static String jstr(String s) {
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
                        sb.append(' ');
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
