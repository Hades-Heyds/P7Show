package com.show.p7;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import com.xpeng.p7show.FtpChannel;

/**
 * 车友方案部署桥（window.AndroidSrChejiBridge）—— v2.2.6-beta26。
 *
 * 与既有桥完全独立：
 *   AndroidSrBridge     仪表 SR 取数注入
 *   AndroidSrBinBridge  srbridge 二进制投送（beta23 灰度）
 *   AndroidSrChejiBridge 车友方案整套部署 + 一键还原（本类，灰度默认关闭）
 *
 * 灰度未开启时 status() 返回 gate=false，deploy()/restore() 返回 accepted=false。
 */
public class SrChejiBridge {

    private static final String TAG = "SrChejiBridge";

    private final Context ctx;
    private volatile String lastResult = "";
    private volatile boolean running = false;

    /* v2.2.15-mmsr：部署态真实校验（文件存在+MD5+自启入口+进程），杜绝"只写了一半也显示已部署" */
    private static volatile Boolean sDeployedReal = null;
    private static volatile long sDeployCheckedAt = 0L;
    private static volatile String sDeployVerifyMsg = "";
    /* v2.2.16：仪表诊断（异步执行，避免阻塞 WebView UI 线程） */
    private static final java.util.concurrent.atomic.AtomicBoolean DIAG_RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile String diagResult = null;
    private static volatile long diagStartMs = 0L;

    private static final java.util.concurrent.atomic.AtomicBoolean VERIFYING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public SrChejiBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    @JavascriptInterface
    public boolean gate() {
        return SrChejiDeployer.gateOn(ctx);
    }

    @JavascriptInterface
    public boolean setGate(String on) {
        boolean v = on != null && ("true".equalsIgnoreCase(on.trim()) || "1".equals(on.trim()));
        SrChejiDeployer.setGate(ctx, v);
        return SrChejiDeployer.gateOn(ctx);
    }

    /** 包内资产自检（不访问仪表） */
    @JavascriptInterface
    public String asset() {
        return SrChejiDeployer.assetInfoJson(ctx);
    }

    /** 后台刷新真实部署态（20s 节流，绝不阻塞 status 轮询） */
    private void refreshDeployAsync() {
        long now = System.currentTimeMillis();
        if (sDeployCheckedAt != 0 && now - sDeployCheckedAt < 20000L) return;
        if (!VERIFYING.compareAndSet(false, true)) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SrChejiDeployer.Result r = SrChejiDeployer.inspect(ctx);
                    sDeployedReal = Boolean.valueOf(r != null && r.ok);
                    sDeployVerifyMsg = r == null ? "探测无结果" : (r.message == null ? "" : r.message);
                } catch (Throwable t) {
                    sDeployVerifyMsg = "探测异常：" + t;
                    Log.w(TAG, "verify deploy: " + t);
                } finally {
                    sDeployCheckedAt = System.currentTimeMillis();
                    VERIFYING.set(false);
                }
            }
        }, "sr-cheji-verify").start();
    }

    @JavascriptInterface
    public String status() {
        try {
            return statusBody();
        } catch (Throwable t) {
            Log.w(TAG, "status crash: " + t);
            return "{\"deployed\":false,\"deployed_known\":true,\"deployed_msg\":\"状态读取异常："
                    + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\",\"gate\":false,\"running\":false"
                    + ",\"lock\":{\"locked\":false,\"lock_name\":\"\",\"lock_run_ms\":0,\"lock_lease_ms\":0,\"lock_expired\":false}}";
        }
    }

    private String statusBody() {
        refreshDeployAsync();
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"deployed\":").append(sDeployedReal != null && sDeployedReal.booleanValue());
        sb.append(",\"deployed_known\":").append(sDeployedReal != null);
        sb.append(",\"deployed_msg\":").append(SrChejiDeployer.jsonEsc(sDeployVerifyMsg));
        sb.append(",\"deployed_checked_ms\":").append(sDeployCheckedAt);
        sb.append(",\"gate\":").append(SrChejiDeployer.gateOn(ctx));
        sb.append(",\"running\":").append(running || SrChejiDeployer.isRunning());
        sb.append(",\"lock\":{").append(SrChejiDeployer.TaskLock.info()).append('}');
        sb.append(",\"host\":\"").append(FtpChannel.DEFAULT_HOST).append('"');
        sb.append(",\"ftp_port\":").append(FtpChannel.DEFAULT_PORT);
        sb.append(",\"rpc_port\":").append(SrRpcClient.RPC_PORT);
        sb.append(",\"recv_port\":").append(SrChejiDeployer.RECV_PORT);
        sb.append(",\"files\":").append(SrChejiDeployer.FILES.length);
        sb.append(",\"version\":\"2.2.16-diagnose\"");
        sb.append(",\"last_result\":").append(lastResult.isEmpty() ? "null" : safeJson(lastResult));
        sb.append('}');
        return sb.toString();
    }

    @JavascriptInterface
    public String lastResult() {
        return lastResult;
    }

    @JavascriptInterface
    public String inspect() {
        try {
            return SrChejiDeployer.inspect(ctx).toJson();
        } catch (Throwable t) {
            return "{\"ok\":false,\"message\":\"inspect 异常：" + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** 部署车友 SR（后台线程执行，进度由 status().last_result 之外的 result 回传） */
    @JavascriptInterface
    public String deploy() {
        return deploy(false);
    }

    /** v2.2.16：force=true 时强制接管陈旧的部署/还原锁 */
    @JavascriptInterface
    public String deploy(boolean force) {
        if (!SrChejiDeployer.gateOn(ctx)) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"灰度开关未开启（sr_cheji_enable）\"}";
        }
        SrChejiDeployer.TaskLock.reap();
        if (force) {
            String old = SrChejiDeployer.TaskLock.forceRelease("bridge-deploy-force");
            running = false;
            Log.w(TAG, "deploy force takeover: " + old);
        } else if (running || SrChejiDeployer.isRunning()) {
            return "{\"ok\":false,\"accepted\":false,\"busy\":true,"
                    + SrChejiDeployer.TaskLock.info() + ",\"msg\":\"已有任务在进行中\"}";
        }
        running = true;
        lastResult = "";
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SrChejiDeployer.Result r = SrChejiDeployer.deploy(
                            ctx, FtpChannel.DEFAULT_HOST, FtpChannel.DEFAULT_PORT,
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    Log.i(TAG, "deploy step " + no + " " + name + " " + detail + " ok=" + ok);
                                }
                            }, force);
                    lastResult = r.toJson();
                } catch (Throwable t) {
                    Log.w(TAG, "deploy crash: " + t);
                    lastResult = "{\"ok\":false,\"stage\":\"CRASH\",\"message\":\""
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
                } finally {
                    running = false;
                }
            }
        }, "sr-cheji-deploy").start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"车友方案部署已启动\"}";
    }

    /** 一键还原（停进程 → 删自启行 → 删 /data/sr） */
    @JavascriptInterface
    public String restore() {
        return restore(false);
    }

    /** v2.2.16：force=true 时强制接管陈旧锁，锁被占用也能还原 */
    @JavascriptInterface
    public String restore(boolean force) {
        if (!SrChejiDeployer.gateOn(ctx)) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"灰度开关未开启（sr_cheji_enable）\"}";
        }
        SrChejiDeployer.TaskLock.reap();
        if (force) {
            String old = SrChejiDeployer.TaskLock.forceRelease("bridge-restore-force");
            running = false;
            Log.w(TAG, "restore force takeover: " + old);
        } else if (running || SrChejiDeployer.isRunning()) {
            return "{\"ok\":false,\"accepted\":false,\"busy\":true,"
                    + SrChejiDeployer.TaskLock.info() + ",\"msg\":\"已有任务在进行中\"}";
        }
        running = true;
        lastResult = "";
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SrChejiDeployer.Result r = SrChejiDeployer.restore(
                            ctx, FtpChannel.DEFAULT_HOST, FtpChannel.DEFAULT_PORT,
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    Log.i(TAG, "restore step " + no + " " + name + " " + detail + " ok=" + ok);
                                }
                            }, "all", force);
                    lastResult = r.toJson();
                } catch (Throwable t) {
                    Log.w(TAG, "restore crash: " + t);
                    lastResult = "{\"ok\":false,\"stage\":\"CRASH\",\"message\":\""
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
                } finally {
                    running = false;
                }
            }
        }, "sr-cheji-restore").start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"车友方案还原已启动\"}";
    }

    /** v2.2.16：无参别名，兼容 WebView 仅支持零参调用的场景 */
    @JavascriptInterface
    public String deployForce() {
        return deploy(true);
    }

    /** v2.2.16：无参别名，锁被占用时强制接管后还原 */
    @JavascriptInterface
    public String restoreForce() {
        return restore(true);
    }

    /* ================= v2.2.16：强制中断并解锁 + 仪表诊断 ================= */

    /** 强制中断并解锁：清掉僵死的任务锁，让部署/还原按钮立即可用 */
    @JavascriptInterface
    public String forceUnlock() {
        String old = SrChejiDeployer.TaskLock.forceRelease("js-force-unlock");
        running = false;
        boolean still = SrChejiDeployer.isRunning();
        return "{\"ok\":true,\"released\":" + (!old.isEmpty())
                + ",\"released_task\":\"" + SrChejiDeployer.jsonEsc(old) + "\""
                + ",\"still_locked\":" + still
                + ",\"lock\":{" + SrChejiDeployer.TaskLock.info() + "}"
                + ",\"msg\":\"" + SrChejiDeployer.jsonEsc(old.isEmpty() ? "当前没有占用中的任务锁" : "已强制解锁：" + old) + "\"}";
    }

    /** 仪表诊断（异步）：LIST /data、LIST /data/sr、逐文件 SIZE、p7boot.sh/srboot.sh 尾部、端口探活 */
    @JavascriptInterface
    public String diagnose() {
        if (!DIAG_RUNNING.compareAndSet(false, true)) {
            return "{\"ok\":true,\"accepted\":true,\"running\":true,\"msg\":\"诊断已在执行中\"}";
        }
        diagResult = "";
        diagStartMs = System.currentTimeMillis();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String json;
                try {
                    SrChejiDeployer.Result r = SrChejiDeployer.diagnose(
                            ctx, FtpChannel.DEFAULT_HOST, FtpChannel.DEFAULT_PORT);
                    json = r.toJson();
                } catch (Throwable t) {
                    Log.w(TAG, "diagnose crash: " + t);
                    json = "{\"ok\":false,\"stage\":\"DIAG_CRASH\",\"message\":\"诊断异常："
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
                } finally {
                    DIAG_RUNNING.set(false);
                }
                diagResult = json;
            }
        }, "sr-cheji-diag").start();
        return "{\"ok\":true,\"accepted\":true,\"running\":true,\"msg\":\"诊断已启动\"}";
    }

    /** 诊断结果轮询：未完成返回空串 */
    @JavascriptInterface
    public String diagResult() {
        String s = diagResult;
        if (s == null) return "";
        if (!DIAG_RUNNING.get()) diagResult = null;
        return s;
    }

    @JavascriptInterface
    public String diagState() {
        long ms = diagStartMs > 0 ? (System.currentTimeMillis() - diagStartMs) : 0L;
        return "{\"running\":" + DIAG_RUNNING.get() + ",\"elapsed_ms\":" + ms + "}";
    }

    /** 仅接受合法 JSON 对象，否则降级成转义字符串，避免破坏整体 status JSON */
    private static String safeJson(String s) {
        String t = s == null ? "" : s.trim();
        if (t.startsWith("{") && t.endsWith("}")) return t;
        return "\"" + SrChejiDeployer.jsonEsc(t) + "\"";
    }
}
