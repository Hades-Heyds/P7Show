package com.show.p7;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/**
 * SR 链路运行时共享状态（技术文档 §5.3 / §5.6）。
 *
 * 职责：
 * ① 持有 SrSelfHealer 单例，供 SrDeployer / SrReceiverService / SrBootReceiver 共享；
 * ② 持久化"是否已部署成功过"与仪表地址，作为自愈前置条件（重启后仍有效）。
 */
public final class SrRuntime {

    public static final String TAG = "SrRuntime";

    /** SharedPreferences 文件名 */
    public static final String PREF = "sr_runtime";
    /** 已部署成功过 */
    public static final String KEY_DEPLOYED = "deployed_once";
    /** 最近一次部署完成时间（wall clock ms） */
    public static final String KEY_DEPLOY_AT = "deployed_at";
    /** 仪表地址 */
    public static final String KEY_HOST = "dev_host";

    private static final String DEFAULT_HOST = "172.20.1.40";

    private static SrSelfHealer sHealer;
    private static volatile boolean sDeployed = false;
    private static boolean sLoaded = false;

    private SrRuntime() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /**
     * 幂等初始化：读取持久化的部署状态并绑定自愈器 Context。
     * 可在任意入口（Application / Service / Receiver / Bridge）反复调用。
     */
    public static synchronized void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context app = ctx.getApplicationContext();
        if (!sLoaded) {
            try {
                SharedPreferences p = prefs(app);
                sDeployed = p.getBoolean(KEY_DEPLOYED, false);
            } catch (Throwable t) {
                Log.w(TAG, "load prefs failed: " + t);
            }
            sLoaded = true;
        }
        if (sHealer == null) {
            sHealer = new SrSelfHealer();
        }
        sHealer.attach(app);
    }

    /** 获取自愈器单例（未 init 时返回未绑定实例，其内部会安全跳过） */
    public static synchronized SrSelfHealer healer() {
        if (sHealer == null) {
            sHealer = new SrSelfHealer();
        }
        return sHealer;
    }

    /** 标记"已部署成功过"，开启自愈前置条件 */
    public static synchronized void markDeployed(Context ctx, String host) {
        sDeployed = true;
        String h = (host == null || host.isEmpty()) ? DEFAULT_HOST : host;
        try {
            prefs(ctx).edit()
                    .putBoolean(KEY_DEPLOYED, true)
                    .putLong(KEY_DEPLOY_AT, System.currentTimeMillis())
                    .putString(KEY_HOST, h)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "save deployed flag failed: " + t);
        }
        Log.i(TAG, "deployed=true host=" + h);
    }

    public static boolean isDeployedOnce() {
        return sDeployed;
    }

    /** 最近一次部署完成时间，用于"部署后从未收到帧"场景的失联判定基准 */
    public static long deployedAtMs(Context ctx) {
        if (ctx == null) {
            return 0L;
        }
        try {
            return prefs(ctx).getLong(KEY_DEPLOY_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static String deployHost(Context ctx) {
        if (ctx == null) {
            return DEFAULT_HOST;
        }
        try {
            String h = prefs(ctx).getString(KEY_HOST, DEFAULT_HOST);
            return (h == null || h.isEmpty()) ? DEFAULT_HOST : h;
        } catch (Throwable t) {
            return DEFAULT_HOST;
        }
    }

    /**
     * v2.2.6-beta14：进程级确保 7000 接收服务在运行（不依赖任何 UI/JS 动作）。
     *
     * 修复「App 退出进程后重新打开就读不到 SR」：原先只在前端 openSR() 里调 start，
     * 进程被回收后若页面未触发该动作（或 WebView 尚未就绪），监听永远起不来。
     */
    public static boolean ensureService(Context ctx) {
        if (ctx == null) {
            return false;
        }
        if (SrReceiverService.isRunning()) {
            return true;
        }
        Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        try {
            Intent i = new Intent(app, SrReceiverService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
            Log.i("SrRuntime", "ensureService: startForegroundService dispatched");
            return true;
        } catch (Throwable t) {
            Log.w("SrRuntime", "ensureService startForegroundService failed: " + t + ", fallback startService");
            try {
                app.startService(new Intent(app, SrReceiverService.class));
                return true;
            } catch (Throwable t2) {
                Log.e("SrRuntime", "ensureService fallback failed: " + t2);
                return false;
            }
        }
    }
}
