package com.show.p7;

import android.app.Activity;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 仪表小地图 JS 桥（window.AndroidMinimapBridge）。
 *
 * <p>v2.2.17-mmrpc 起，小地图取图链路统一为"仪表 30510 RPC 部署 + 车机 TCP 9999 被动收帧"：
 * <pre>
 * 仪表 30510 RPC（MmRpcDeployer）
 *   → 落盘 /data/p7assist/probe/{mmgrab.sh,mmboot.sh,mmconf} + 开机自启
 *   → mmgrab.sh 常驻抓帧，nc 回推车机
 *   → App MiniMapRxService 监听 TCP 9999，SOI/EOI 裁剪 + MD5 去重
 *   → 本桥 base64 后注入 window.__MINIMAP.onFrame
 * </pre>
 *
 * <p>旧链路（FTP 投送 / 7000 MMF 帧 / 7003 独立流）在小地图上已全部弃用。
 *
 * <p>注意：供 JS 调用的方法必须带 {@code @JavascriptInterface}，否则 Android 4.2+ 下
 * WebView 看不到这些方法，前端会误判"桥缺失"。
 */
public final class MinimapBridge {

    public static final String TAG = "MinimapBridge";

    private static final String JS_OBJ = "window.__MINIMAP";

    /** 车机侧接收端口（= MiniMapRxService.PORT = 9999）。 */
    public static final int PORT = MiniMapRxService.PORT;

    private static final int MIN_INTERVAL_SEC = 1;

    /** 快速模式最小推送间隔（毫秒）；startFast 生效，start(int sec) 语义不变。 */
    private static final int MIN_INTERVAL_MS = 100;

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

    /** 真实部署状态缓存有效期（30510 串行通道，避免高频探测）。 */
    private static final long VERIFY_TTL_MS = 15000L;

    private final Activity activity;
    private final WebView webView;

    private final AtomicBoolean deploying = new AtomicBoolean(false);
    private final AtomicBoolean restoring = new AtomicBoolean(false);
    private volatile long deployStartMs;
    private volatile long restoreStartMs;
    private volatile String busyLeaseNote = "";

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

    public MinimapBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        bindSink();
        try {
            MiniMapRxService.start(activity);
        } catch (Throwable t) {
            Log.w(TAG, "auto start rx failed: " + t);
        }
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

    /** 开流：启动 9999 接收服务，并把后续帧推给页面（秒级节流，语义不变）。 */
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
            o.put("meter", MmRpcDeployer.HOST);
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
                String text;
                try {
                    text = MmRpcDeployer.statusText();
                } catch (Throwable t) {
                    text = "status_probe_failed:" + t;
                }
                lastStatusText = text;
                boolean up = text.contains("grab=") && !text.contains("grab=none");
                deployedReal = Boolean.valueOf(up);
                deployCheckedAt = System.currentTimeMillis();
                deployVerifyMsg = up ? "仪表侧 mmgrab 运行中" : pickGrabMsg(text);
                pushState();
            }
        }, "mm-probe").start();
        return "{\"accepted\":true}";
    }

    /** 部署：30510 上传 + 安装 + 自启（异步，进度走 onState / status 轮询）。 */
    @JavascriptInterface
    public String deploy() {
        if (!acquire(deploying)) {
            return "{\"accepted\":false,\"busy\":true,\"msg\":\"" + jstr("任务进行中：" + busyLeaseNote) + "\"}";
        }
        deployStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap deploy";
        final String carIp = MmRpcDeployer.localIp();
        new Thread(new Runnable() {
            @Override
            public void run() {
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
                lastDeployText = r.toJson();
                deployedReal = Boolean.valueOf(r.ok);
                deployCheckedAt = System.currentTimeMillis();
                deployVerifyMsg = r.msg == null ? "" : r.msg;
                deploying.set(false);
                busyLeaseNote = "";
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
     * 清除链路：停仪表侧 mmgrab/mmboot、删 probe 脚本与 log 现场、剥离开机自启，并回读确认。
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

    /** 还原：停进程 + 删脚本 + 剥离自启行（异步）。 */
    @JavascriptInterface
    public String restore() {
        if (!acquire(restoring)) {
            return "{\"accepted\":false,\"busy\":true,\"msg\":\"" + jstr("任务进行中：" + busyLeaseNote) + "\"}";
        }
        restoreStartMs = System.currentTimeMillis();
        busyLeaseNote = "minimap restore";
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

    /** 超过租约的忙锁自动释放，避免 UI 永久卡在"部署中"。 */
    private void reapBusyLease() {
        long now = System.currentTimeMillis();
        if (deploying.get() && deployStartMs > 0 && now - deployStartMs > BUSY_LEASE_MS) {
            deploying.set(false);
            deployStartMs = 0;
            busyLeaseNote = "deploy 超时释放";
            deployVerifyMsg = "上次部署超时（>5 分钟），已释放任务锁";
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
        return "仪表侧未检出 mmgrab 进程（脚本可能未拉起，看 /data/p7assist/log/mmboot.log）";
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
        deployCheckedAt = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String text = MmRpcDeployer.statusText();
                    lastStatusText = text;
                    boolean up = text.contains("grab=") && !text.contains("grab=none");
                    deployedReal = Boolean.valueOf(up);
                    if (!up) {
                        deployVerifyMsg = pickGrabMsg(text);
                    }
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
            o.put("deployed", deployedNow());
            o.put("deployed_real", deployedReal != null && deployedReal.booleanValue());
            o.put("deployed_known", deployedReal != null);
            o.put("deploy_msg", deployVerifyMsg == null ? "" : deployVerifyMsg);
            o.put("deploy_running", deploying.get());
            o.put("restore_running", restoring.get());
            o.put("meter", MmRpcDeployer.HOST);
            o.put("meter_dir", MmRpcDeployer.PROBE_DIR);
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
