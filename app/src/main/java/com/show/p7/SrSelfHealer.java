package com.show.p7;

import android.content.Context;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 车机侧失联自愈（技术文档 §5.3）。
 *
 * 触发条件：连续 {@link #NO_FRAME_THRESHOLD_MS} 无新帧 → 经 RPC 30510 探活
 * `ps | grep -c '[s]rstream\.sh'`：
 *  - cnt > 0：仪表侧推流进程还在，说明是仪表侧取数/网络问题，不重拉（避免刷屏）；
 *  - cnt == 0：进程已被 OOM/SIGKILL 干掉，执行 `sh <部署目录>/srboot.sh` 重拉（目录取自 SrDeployer.PROBE_DIR）。
 *
 * 安全阀：
 * ① 仅在"已部署成功过"（{@link SrRuntime#isDeployedOnce()}）前提下生效，
 *    未部署环境（例如模拟器上没有仪表）完全不发 RPC，不刷屏、不空转；
 * ② 两次自愈最小间隔 {@link #MIN_HEAL_INTERVAL_MS}，且同一时刻只允许一个自愈任务在跑；
 * ③ 探活与重拉均走单线程守护线程池，不阻塞接收服务与 UI。
 */
public class SrSelfHealer {

    public static final String TAG = "SrSelfHealer";

    /** 连续无帧判定阈值（30 s） */
    public static final long NO_FRAME_THRESHOLD_MS = 30000L;
    /** 两次自愈的最小间隔（60 s），防频繁重拉 */
    public static final long MIN_HEAL_INTERVAL_MS = 60000L;
    /** 无帧巡检周期（15 s） */
    public static final long MONITOR_PERIOD_MS = 15000L;

    /** RPC 探活超时 */
    private static final int PROBE_TIMEOUT_MS = 15000;
    /** RPC 重拉超时（srboot.sh 内部最多等 60 s D-Bus，这里只保证下发不阻塞太久） */
    private static final int BOOT_TIMEOUT_MS = 25000;

    private volatile Context ctx;
    private ExecutorService exec;

    private final AtomicBoolean healing = new AtomicBoolean(false);
    private final AtomicLong lastHealAt = new AtomicLong(0L);
    private final AtomicLong lastFrameAt = new AtomicLong(0L);
    private final AtomicLong healCount = new AtomicLong(0L);
    private final AtomicLong skipCount = new AtomicLong(0L);
    private final AtomicLong lastIdleMs = new AtomicLong(0L);
    /** 跳过类日志节流时间戳：同类日志每 MIN_HEAL_INTERVAL_MS 至多一条，避免无帧巡检刷屏 */
    private final AtomicLong lastSkipLogAt = new AtomicLong(0L);

    private volatile String lastReason = "";
    private volatile String lastResult = "idle";

    /** 绑定 Context 并创建单线程执行器（幂等） */
    synchronized void attach(Context c) {
        if (c == null) {
            return;
        }
        ctx = c.getApplicationContext();
        if (exec == null) {
            exec = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "sr-selfheal");
                    t.setDaemon(true);
                    return t;
                }
            });
        }
    }

    /** 收到帧：刷新收帧时间，清空空闲计时 */
    public void onFrameReceived() {
        lastFrameAt.set(System.currentTimeMillis());
        lastIdleMs.set(0L);
    }

    /** 接收服务启动/重建时探活一次（同样受节流与"已部署"约束） */
    public void onServiceStart() {
        checkAlive();
    }

    /**
     * 无帧巡检：由 SrReceiverService 的监控线程每 {@link #MONITOR_PERIOD_MS} 调一次。
     * 返回本次判定的空闲毫秒数（无基准时返回 -1）。
     */
    public long checkAlive() {
        Context c = ctx;
        if (c == null) {
            return -1L;
        }
        long now = System.currentTimeMillis();
        long base = Math.max(lastFrameAt.get(), SrReceiverService.lastFrameMs());
        if (base <= 0L) {
            // 从未收到过帧：以部署完成时间兜底；部署流程本身负责首次拉起，这里不抢跑
            base = SrRuntime.deployedAtMs(c);
        }
        if (base <= 0L) {
            return -1L;
        }
        long idle = now - base;
        lastIdleMs.set(idle);
        if (idle > NO_FRAME_THRESHOLD_MS) {
            requestHeal("no_frame_" + idle + "ms");
        }
        return idle;
    }

    /** 跳过类日志节流闸门：true 表示本次允许输出日志并占用日志名额 */
    private boolean logGate() {
        long now = System.currentTimeMillis();
        long prev = lastSkipLogAt.get();
        if (prev > 0L && now - prev < MIN_HEAL_INTERVAL_MS) {
            return false;
        }
        return lastSkipLogAt.compareAndSet(prev, now);
    }

    /**
     * 发起自愈（带节流与单实例保护）。
     *
     * @return true 表示本次已受理并投递到执行线程
     */
    public boolean requestHeal(final String reason) {
        final Context c = ctx;
        if (c == null) {
            Log.w(TAG, "skip(" + reason + ")：未绑定 Context");
            return false;
        }
        if (!SrRuntime.isDeployedOnce()) {
            skipCount.incrementAndGet();
            lastResult = "skip: not deployed";
            if (logGate()) {
                Log.i(TAG, "skip(" + reason + ")：尚未部署成功过，自愈不生效（同类日志每 "
                        + (MIN_HEAL_INTERVAL_MS / 1000L) + " s 至多一条）");
            }
            return false;
        }
        long now = System.currentTimeMillis();
        long last = lastHealAt.get();
        if (last > 0L && now - last < MIN_HEAL_INTERVAL_MS) {
            skipCount.incrementAndGet();
            lastResult = "backoff: " + (now - last) + "ms";
            if (logGate()) {
                Log.i(TAG, "退避中(" + reason + ")：距上次自愈 " + (now - last) + " ms < "
                        + MIN_HEAL_INTERVAL_MS + " ms，跳过");
            }
            return false;
        }
        if (!healing.compareAndSet(false, true)) {
            skipCount.incrementAndGet();
            lastResult = "busy";
            if (logGate()) {
                Log.i(TAG, "上一个自愈任务未结束，跳过(" + reason + ")");
            }
            return false;
        }
        // 先占位时间戳，避免任务排队期间被重复触发
        lastHealAt.set(now);
        lastReason = reason;
        ExecutorService ex = exec;
        if (ex == null) {
            healing.set(false);
            lastResult = "error: no executor";
            return false;
        }
        final String host = SrRuntime.deployHost(c);
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doHeal(host, reason);
                } catch (Throwable t) {
                    lastResult = "error: " + t;
                    Log.w(TAG, "自愈异常(" + reason + "): " + t);
                } finally {
                    healing.set(false);
                }
            }
        });
        return true;
    }

    /** 探活 + 重拉（在自愈线程执行） */
    private void doHeal(String host, String reason) {
        int cnt = SrDeployer.countStreamProcess(host);
        if (cnt > 0) {
            lastResult = "skip: srstream alive(" + cnt + ")";
            Log.i(TAG, "探活(" + reason + ")：仪表侧 srstream.sh 存活(count=" + cnt + ")，不重拉");
            return;
        }
        Log.w(TAG, "探活(" + reason + ")：仪表侧 srstream.sh 缺失(count=" + cnt + ")，执行自愈 sh "
                + SrDeployer.PROBE_DIR + "/srboot.sh");
        SrRpcClient.RpcResult boot = SrRpcClient.exec(host,
                "sh " + SrDeployer.PROBE_DIR + "/srboot.sh", BOOT_TIMEOUT_MS);
        healCount.incrementAndGet();
        int after = SrDeployer.countStreamProcess(host);
        lastResult = boot.ok ? ("heal: rpc_ok, srstream=" + after) : ("heal: rpc_fail(" + boot.error + ")");
        Log.i(TAG, "自愈完成(" + reason + ")：rpc=" + (boot.ok ? "OK" : boot.error)
                + "，srstream.sh count=" + after + "（累计自愈 " + healCount.get() + " 次）");
    }

    /** 调试/验收观测用 */
    public String statusJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"deployed\":").append(SrRuntime.isDeployedOnce()).append(',');
        sb.append("\"healing\":").append(healing.get()).append(',');
        sb.append("\"heal_count\":").append(healCount.get()).append(',');
        sb.append("\"skip_count\":").append(skipCount.get()).append(',');
        sb.append("\"last_heal_at\":").append(lastHealAt.get()).append(',');
        sb.append("\"last_idle_ms\":").append(lastIdleMs.get()).append(',');
        sb.append("\"no_frame_threshold_ms\":").append(NO_FRAME_THRESHOLD_MS).append(',');
        sb.append("\"min_interval_ms\":").append(MIN_HEAL_INTERVAL_MS).append(',');
        sb.append("\"last_reason\":\"").append(lastReason.replace("\"", "'")).append("\",");
        sb.append("\"last_result\":\"").append(lastResult.replace("\"", "'")).append("\"");
        sb.append('}');
        return sb.toString();
    }
}
