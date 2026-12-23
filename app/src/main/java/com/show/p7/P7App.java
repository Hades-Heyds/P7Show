package com.show.p7;

import android.app.Application;
import android.util.Log;

/**
 * v2.2.6-beta14 新增：进程级 SR 接收服务保活入口。
 *
 * 背景：SR 接收服务（7000 端口）原先只由前端 JS 调用 openSR() → AndroidSrBridge.start() 拉起，
 * 一旦进程被回收（用户退出 App / 系统回收），重开 App 若页面未触发该动作，就再也收不到 SR 帧。
 *
 * 本类在进程创建时（早于任何 Activity / WebView）就确保：
 * ① SrRuntime 初始化（读取已部署标记，绑定自愈器）；
 * ② 接收服务在跑（已在跑则幂等返回）。
 */
public class P7App extends Application {

    private static final String TAG = "P7App";

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            SrRuntime.init(this);
        } catch (Throwable t) {
            Log.w(TAG, "SrRuntime.init failed: " + t);
        }
        try {
            /* beta39：初始化 ADB shell 隧道（复用本机 ADB 授权，供直连被 UID 拦截的车机回退） */
            AdbTunnel.init(this);
        } catch (Throwable t) {
            Log.w(TAG, "AdbTunnel.init failed: " + t);
        }
        try {
            /* beta38：一次性连接配置迁移（清理旧版隐藏连接控件遗留的错误地址/端口/账号/密码/PASV） */
            SrChejiDeployer.ensureCfgDefaults(this);
        } catch (Throwable t) {
            Log.w(TAG, "ensureCfgDefaults failed: " + t);
        }
        try {
            /* v2.3.0beta10：短命令出口按已保存的仪表地址初始化 */
            LinkCmd.setHost(SrChejiDeployer.cfgHost(this));
        } catch (Throwable t) {
            Log.w(TAG, "LinkCmd.setHost failed: " + t);
        }
        try {
            /* beta36 r18：地图部署 FTP 参数也使用设置里的仪表地址/端口/账号/密码/PASV */
            Mm7.configureFtp(this);
        } catch (Throwable t) {
            Log.w(TAG, "Mm7.configureFtp failed: " + t);
        }
        try {
            /* v1.0：注入 context 供 LinkSession 投送 /data/p7assist/p7setup.sh */
            LinkSession.init(this);
        } catch (Throwable t) {
            Log.w(TAG, "LinkSession.init failed: " + t);
        }
        try {
            boolean ok = SrRuntime.ensureService(this);
            Log.i(TAG, "Application onCreate, ensureService=" + ok);
        } catch (Throwable t) {
            Log.w(TAG, "ensureService failed: " + t);
        }
    }
}
