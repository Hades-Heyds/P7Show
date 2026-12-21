package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * App 侧「开机拉起」—— v2.2.31-sr-port（决策 R4 的具体落地）。
 *
 * <p><b>这不是仪表自启。</b>P7Show 绝不向仪表写任何自启入口：
 * <ul>
 *   <li>不写 /etc/rc.d/rc.local 自启行；</li>
 *   <li>不改 /data/p7assist/p7boot.sh；</li>
 *   <li>不投送、不执行 srbootinstall.sh（该件已从 assets/sr_probe 剔除）。</li>
 * </ul>
 * 仪表侧唯一的拉起路径是 App 经 30510 执行 {@code sh /data/sr/srboot.sh &}。
 * 本类做的是：<b>车机 App 自己启动时</b>，若用户打开了「开机拉起」开关、且曾部署过 SR，
 * 就自动补发一次这条短命令 —— 仪表开机顺序与网络就绪时间不可控，靠仪表自启既不可靠也违反 R4。
 *
 * <p>成对关系：车友 v1.10.115 用 {@code SrNative$7.run → SrAutoStart.tryStart}；P7Show 侧
 * 由 MainActivity 在 WebView 就绪后调用 {@link #tryStart(Context)}，语义一致。
 */
public final class SrAutoStart {

    private static final String TAG = "SrAutoStart";

    /** 独立 prefs：只放 App 侧拉起开关，不与部署锁、灰度开关混在一处。 */
    private static final String PREF = "sr_auto_start";
    private static final String KEY_ENABLED = "enabled";

    /** 同进程只补发一次，避免 Activity 重建 / 多次 onResume 反复敲仪表。 */
    private static volatile boolean sTried = false;

    private SrAutoStart() {
    }

    /** 开关是否打开（默认关闭：R4 口径下不默认敲仪表）。 */
    public static boolean enabled(Context ctx) {
        try {
            SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREF, Context.MODE_PRIVATE);
            return sp.getBoolean(KEY_ENABLED, false);
        } catch (Throwable t) {
            Log.w(TAG, "enabled: " + t);
            return false;
        }
    }

    /** 设置开关；返回设置后的真实值。 */
    public static boolean setEnabled(Context ctx, String on) {
        boolean v = "1".equals(on) || "true".equalsIgnoreCase(on) || "on".equalsIgnoreCase(on);
        try {
            ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_ENABLED, v).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setEnabled: " + t);
        }
        return enabled(ctx);
    }

    public static boolean setEnabled(Context ctx, boolean on) {
        return setEnabled(ctx, on ? "1" : "0");
    }

    /**
     * App 启动时补发一次拉起。
     *
     * <p>前置条件全部满足才动作：①开关打开；②曾成功部署过（{@link SrRuntime#isDeployedOnce()}）；
     * ③30510 可达。任一不满足只写日志，不骚扰仪表、不弹任何提示。
     */
    public static void tryStart(final Context ctx) {
        if (ctx == null || sTried) return;
        if (!enabled(ctx)) {
            Log.i(TAG, "auto start off, skip");
            return;
        }
        if (!SrRuntime.isDeployedOnce()) {
            Log.i(TAG, "never deployed, skip auto start");
            return;
        }
        sTried = true;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String host = SrChejiDeployer.cfgHost(app);
                    LinkCmd.setHost(host);
                    if (!LinkCmd.probe(host)) {
                        Log.i(TAG, "30510 unreachable, skip auto start: " + host);
                        sTried = false;   // 通道恢复后（如 Activity 重建）仍可再试一次
                        return;
                    }
                    /* v2.3.0beta10：模式走 srboot.sh 位置参数，23~30 字节（≤40B）；旧 SR_MODE 前缀 52~55 字节超限 */
                    String cmd = SrDeployer115.bootCmd(SrChejiDeployer.cfgSrMode(app));
                    // beta24：与部署拉起共用 LinkCmd 闸门，避免开机自启直连绕过 3s 间隔。
                    LinkCmd.R rr = LinkCmd.execBackground(cmd);
                    String out = rr == null ? "" : rr.out;
                    Log.i(TAG, "auto start sent: " + cmd + " out=" + out
                            + (rr != null ? (" gate=" + rr.brief()) : ""));
                } catch (Throwable t) {
                    sTried = false;
                    Log.w(TAG, "auto start failed: " + t);
                }
            }
        }, "sr-autostart").start();
    }

    /** 仅测试用：重置「已尝试」标记。 */
    static void reset() {
        sTried = false;
    }
}
