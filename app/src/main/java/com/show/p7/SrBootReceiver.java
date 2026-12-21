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
 * ② 延迟一段时间后经 {@link LinkSession} 闸门下发唯一短命令 {@link LinkCmd#CMD_STATUS}
 *    （{@code p7setup.sh u}）做一次只读探活。延迟的原因：仪表侧可能比车机晚开机，
 *    刚开机就去探活必然"进程不在"，留出仪表自启链完成的窗口。
 *
 * 注意：v1.2 起自愈链路（SrSelfHealer）已下线，本接收器不再触发任何直连 RPC、
 * 长命令或 base64 分片推送；探活仅一次只读短命令，且严格经会话闸门串行。
 * 本接收器不会向仪表写入任何开机自启项。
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
                    // v1.2 起不再调用 SrSelfHealer：开机只做一次只读短命令探活（p7setup.sh u）
                    LinkSession.sendOnce("boot-probe", LinkCmd.CMD_STATUS);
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
