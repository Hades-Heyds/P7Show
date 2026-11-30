package com.show.p7;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 车机侧开机自启（技术文档 §5.6）。
 *
 * 车机启动完成后：
 * ① 拉起 SrReceiverService（START_STICKY 前台服务，被回收后自行重建）；
 * ② 确认 BOOT_COMPLETED 语义后，延迟一段时间触发一次自愈探活
 *    （{@link SrSelfHealer#requestHeal(String)}）。延迟的原因：仪表侧可能比车机晚开机，
 *    刚开机就去探活必然"进程不在"，直接重拉容易和仪表自身 p7boot.sh 抢跑，
 *    因此留出仪表自启链完成的窗口；且自愈器自带 60 s 节流，不会刷屏。
 *
 * 注意：自愈只在"曾经部署成功过"（SrRuntime.isDeployedOnce()）的前提下生效，
 * 首次开机 / 未部署环境不会发任何 RPC。
 */
public class SrBootReceiver extends BroadcastReceiver {

    private static final String TAG = "SrBootReceiver";

    /** 开机后等仪表自启链跑完再探活的延迟 */
    private static final long HEAL_DELAY_MS = 20000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "android.intent.action.LOCKED_BOOT_COMPLETED".equals(action);
        if (!boot) {
            return;
        }
        final Context app = context.getApplicationContext();
        try {
            Intent it = new Intent(app, SrReceiverService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(it);
            } else {
                app.startService(it);
            }
            Log.i(TAG, "boot completed(" + action + "), SrReceiverService started");
        } catch (Throwable t) {
            Log.w(TAG, "start on boot failed: " + t);
        }

        // 自愈器初始化（读 prefs 判断是否曾部署成功）
        SrRuntime.init(app);
        if (!SrRuntime.isDeployedOnce()) {
            Log.i(TAG, "尚未部署成功过，跳过开机自愈探活");
            return;
        }
        final PendingResult pending = goAsync();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(HEAL_DELAY_MS);
                    SrRuntime.healer().requestHeal("boot_completed");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    Log.w(TAG, "boot heal failed: " + e);
                } finally {
                    try {
                        pending.finish();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }, "sr-boot-heal");
        t.setDaemon(true);
        t.start();
    }
}
