package com.show.p7;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;

import java.util.List;

/**
 * v2.2.25-beta71：仪表 SR 帧率零检测看门狗。
 *
 * <p>业务口径（老板要求）：
 * <ol>
 *   <li>只在「用户自己打开了仪表 SR」时才监控，关闭状态一律不介入；</li>
 *   <li>帧率连续为 0 满半分钟 → 向 30510 通道重新下发一次「打开 SR」短命令；</li>
 *   <li>下发后重新计半分钟，仍无帧再下发一次，最多 3 次；</li>
 *   <li>3 次之后转仪表侧状态检测：看 SR 文件在不在、取数进程起没起；</li>
 *   <li>文件缺件或进程没起来 → 设置页仪表 SR 按钮显示「异常」，具体原因写进
 *       链路部署页的日志窗（与 SrBridge 同一条 sr_deploy.log，前端只有一个读取来源）。</li>
 * </ol>
 *
 * <p>帧率来源：{@link SrReceiverService#frameCount()}（7000 端口收到的 SR 帧累计计数），
 * 计数不涨即视为帧率为零，不做任何时序抽样，也不引入延时兜底。
 */
public class SrWatchdog {

    private static final String TAG = "SrWatchdog";

    /** 内部探测周期：15s 看一次计数，窗口判断由 ZERO_WINDOW_MS 决定。 */
    private static final long PROBE_PERIOD_MS = 15000L;

    /** 判零窗口：连续 30s 计数不涨＝帧率为零（对应「半分钟再检测一次」）。 */
    private static final long ZERO_WINDOW_MS = 30000L;

    /** 最多重新下发 3 次打开指令，之后转仪表状态检测。 */
    private static final int MAX_REOPEN = 3;

    /** 状态检测的最小间隔，避免 3 次失败后每轮都去敲仪表。 */
    private static final long DIAG_GAP_MS = 30000L;

    private static SrWatchdog sInst;

    private final Context ctx;
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());

    private boolean started = false;

    /** 用户是否打开了仪表 SR（前端 ltApply 处同步过来）。 */
    private volatile boolean armed = false;

    private volatile int reopenCount = 0;
    private volatile long lastCount = -1L;
    private volatile long lastChangeAt = 0L;
    private volatile long lastDiagAt = 0L;

    private final java.util.concurrent.atomic.AtomicBoolean probing = new java.util.concurrent.atomic.AtomicBoolean(false);

    private volatile boolean abnormal = false;
    private volatile String abnormalMsg = "";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // beta35：看门狗探测会走 30510 短命令（LinkCmd 串行闸门 + 最长 12s 超时 + LinkSelfCheck），
            // 绝不能在主线程执行——18:14/18:20 实车两次 ANR（Input dispatching timed out 5s）即此处阻塞所致。
            // main Handler 只负责定时调度，探测放到独立后台线程。
            try {
                if (armed && probing.compareAndSet(false, true)) {
                    try {
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    probe();
                                } catch (Throwable t) {
                                    Log.w(TAG, "probe failed: " + t);
                                } finally {
                                    probing.set(false);
                                }
                            }
                        }, "sr-watchdog-probe").start();
                    } catch (Throwable t) {
                        probing.set(false);
                        Log.w(TAG, "probe spawn failed: " + t);
                    }
                }
            } finally {
                main.postDelayed(this, PROBE_PERIOD_MS);
            }
        }
    };

    public SrWatchdog(Context ctx, WebView webView) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
        this.webView = webView;
    }

    /** 安装单例（MainActivity 启动时调用一次）。 */
    public static synchronized SrWatchdog install(Context ctx, WebView webView) {
        if (sInst == null) {
            sInst = new SrWatchdog(ctx, webView);
        }
        return sInst;
    }

    /** 前端仪表 SR 开关状态同步入口。 */
    public static void setWatch(boolean on) {
        SrWatchdog inst = sInst;
        if (inst != null) {
            inst.arm(on);
        }
    }

    public static boolean isAbnormal() {
        SrWatchdog inst = sInst;
        return inst != null && inst.abnormal;
    }

    public void start() {
        if (started) {
            return;
        }
        started = true;
        main.postDelayed(tick, PROBE_PERIOD_MS);
    }

    /** 开关切换：打开时重置计数与重试次数，关闭时清异常态。 */
    private void arm(boolean on) {
        armed = on;
        reopenCount = 0;
        lastCount = -1L;
        lastChangeAt = System.currentTimeMillis();
        lastDiagAt = 0L;
        if (!on) {
            abnormal = false;
            abnormalMsg = "";
            pushState("off", "SR 监控待机（仪表 SR 已关闭）");
            return;
        }
        // 帧率来源是本机 7000 接收端；接收端没起来时计数恒为 0，先把它拉起来再监控。
        try {
            SrRuntime.ensureService(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "ensureService failed: " + t);
        }
        pushState("watch", "SR 帧率监控中");
        log("仪表 SR 已打开：开始帧率监控，连续 30s 无新帧将重新下发打开指令（最多 " + MAX_REOPEN + " 次）");
    }

    private void probe() {
        if (!armed) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!SrReceiverService.isRunning()) {
            // 接收端没起来时 frameCount 恒为 0，此时下发打开指令没有意义，先记一次日志。
            if (now - lastChangeAt >= ZERO_WINDOW_MS && reopenCount == 0) {
                log("SR 本机接收端（" + SrReceiverService.listenPort() + "）未运行，帧率监控暂停");
                lastChangeAt = now;
            }
            return;
        }
        long count = SrReceiverService.frameCount();
        if (lastCount < 0) {
            lastCount = count;
            lastChangeAt = now;
            return;
        }
        if (count != lastCount) {
            lastCount = count;
            lastChangeAt = now;
            if (reopenCount > 0) {
                reopenCount = 0;
                log("SR 帧率已恢复，重下发计数清零");
            }
            if (abnormal) {
                abnormal = false;
                abnormalMsg = "";
                pushState("ok", "SR 帧率恢复正常");
            }
            return;
        }
        if (now - lastChangeAt < ZERO_WINDOW_MS) {
            return;
        }
        onZero(now);
    }

    /** 帧率为零的处理：先重下发打开指令，3 次无果后转仪表状态检测。 */
    private void onZero(long now) {
        if (reopenCount < MAX_REOPEN) {
            reopenCount++;
            String tail;
            try {
                LinkCmd.R r = LinkCmd.execShort(LinkCmd.CMD_START_SR);
                if (r == null) {
                    tail = "短命令未下发（长度或串联校验未通过）";
                } else if (r.err == null || r.err.length() == 0) {
                    tail = "已下发";
                } else {
                    tail = "下发异常：" + r.err;
                }
            } catch (Throwable t) {
                tail = "下发异常：" + t;
            }
            log("SR 帧率为零（连续 30s 无新帧），第 " + reopenCount + "/" + MAX_REOPEN
                    + " 次向 30510 通道重新下发打开 SR 指令：" + tail);
            lastChangeAt = now;
            pushState("zero", "SR 帧率为零，正在重新下发打开指令（" + reopenCount + "/" + MAX_REOPEN + "）");
            return;
        }
        diagnose(now);
    }

    /** 3 次重下发仍无帧：检测仪表侧 SR 文件与取数进程，异常才在按钮上亮「异常」。 */
    private void diagnose(long now) {
        if (now - lastDiagAt < DIAG_GAP_MS) {
            lastChangeAt = now;
            return;
        }
        lastDiagAt = now;
        lastChangeAt = now;
        LinkSelfCheck.R r;
        try {
            r = LinkSelfCheck.run();
        } catch (Throwable t) {
            log("仪表状态检测失败：" + t);
            return;
        }
        if (r == null) {
            log("仪表状态检测无结果（回包为空）");
            return;
        }
        if (!r.ok) {
            String why = r.err == null || r.err.length() == 0 ? "未知原因" : r.err;
            log("仪表状态检测无回包：" + why);
            setAbnormal("检测无回包");
            return;
        }
        List<String> miss = r.srMiss;
        boolean fileBad = miss != null && !miss.isEmpty();
        String pid = r.srPid == null ? "" : r.srPid.trim();
        boolean procBad = pid.length() == 0 || "none".equals(pid) || "0".equals(pid);

        log("SR 连续 " + MAX_REOPEN + " 次重新下发仍无帧，仪表状态检测：文件 " + r.srLabel()
                + "；取数进程" + r.srRunText() + "（pid " + (pid.length() == 0 ? "none" : pid) + "）");

        if (fileBad) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < miss.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(miss.get(i));
            }
            log("原因：仪表侧 SR 缺文件（" + miss.size() + " 件）：" + sb);
            setAbnormal("缺文件 " + miss.size() + " 件");
            return;
        }
        if (procBad) {
            log("原因：SR 文件齐全，但仪表侧取数进程没起来（pid 空）");
            setAbnormal("进程没起来");
            return;
        }
        log("原因：SR 文件齐全、取数进程在跑，帧率为零不是部署问题（查仪表端是否在输出 / 7000 端口链路）");
        if (abnormal) {
            abnormal = false;
            abnormalMsg = "";
            pushState("ok", "SR 文件与进程正常，仅无帧");
        }
    }

    private void setAbnormal(String msg) {
        abnormal = true;
        abnormalMsg = msg == null ? "" : msg;
        pushState("abnormal", abnormalMsg);
    }

    private void log(String line) {
        try {
            SrBridge.appendExternal(ctx, "[SR看门狗] " + line);
        } catch (Throwable t) {
            Log.w(TAG, "log failed: " + t);
        }
    }

    /** 把状态推给前端：设置页仪表 SR 按钮与链路部署页日志窗都读这里。 */
    private void pushState(String state, String msg) {
        if (webView == null) {
            return;
        }
        final String js = "window.__SR_WATCH&&window.__SR_WATCH.onState("
                + "{\"state\":\"" + SrChejiDeployer.jsonEsc(state) + "\""
                + ",\"abnormal\":" + abnormal
                + ",\"msg\":\"" + SrChejiDeployer.jsonEsc(msg == null ? "" : msg) + "\""
                + ",\"reopen\":" + reopenCount + "});";
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "pushState failed: " + t);
                }
            }
        });
    }
}
