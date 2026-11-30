package com.show.p7;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

/**
 * srbridge 二进制部署的 WebView 桥（v2.2.6-beta23 灰度）。
 *
 * <p>与 {@link SrBridge}（AndroidSrBridge）并列注册为 window.AndroidSrBinBridge，独立存在是为了
 * 完全隔离风险：既有 SR 渲染、接收服务与 FTP 脚本部署链路不受本桥影响；灰度开关默认关闭，
 * 需显式 {@link #setGate(String)} 打开后 {@link #deploy()} 才会真正下发命令。
 *
 * <p>JS 侧接口：
 * <ul>
 *   <li>gate() / setGate("true") —— 读取 / 设置灰度开关</li>
 *   <li>asset() —— 包内二进制大小 + SHA256 自检</li>
 *   <li>deploy() —— 异步执行（返回 accepted），进度与结果走 status()/lastResult()</li>
 *   <li>status() / lastResult() —— 运行状态与最近一次结果 JSON</li>
 * </ul>
 */
public class SrBinBridge {

    private static final String TAG = "SrBinBridge";

    private final Context ctx;

    private volatile boolean running = false;
    private volatile String lastJson = "";
    private volatile int stepNo = 0;
    private volatile String stepName = "";
    private volatile long startMs = 0L;

    public SrBinBridge(Context context) {
        this.ctx = context.getApplicationContext();
    }

    @JavascriptInterface
    public String gate() {
        return "{\"ok\":true,\"on\":" + SrBinDeployer.gateOn(ctx)
                + ",\"asset\":" + SrBinDeployer.assetInfoJson(ctx) + "}";
    }

    /** 灰度开关；接受 "true"/"1"/"on"/"yes" 视为开启 */
    @JavascriptInterface
    public String setGate(String on) {
        boolean v = "true".equalsIgnoreCase(on) || "1".equals(on)
                || "on".equalsIgnoreCase(on) || "yes".equalsIgnoreCase(on);
        SrBinDeployer.setGate(ctx, v);
        Log.i(TAG, "setGate -> " + v);
        return gate();
    }

    @JavascriptInterface
    public String asset() {
        return SrBinDeployer.assetInfoJson(ctx);
    }

    @JavascriptInterface
    public String status() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":true,\"gate\":").append(SrBinDeployer.gateOn(ctx));
        sb.append(",\"running\":").append(running);
        sb.append(",\"step_no\":").append(stepNo);
        sb.append(",\"step_name\":\"").append(SrBinDeployer.jsonEsc(stepName)).append('"');
        sb.append(",\"elapsed_ms\":").append(startMs <= 0 ? 0 : (System.currentTimeMillis() - startMs));
        sb.append(",\"last_result\":").append(lastJson.isEmpty() ? "null" : lastJson);
        sb.append('}');
        return sb.toString();
    }

    @JavascriptInterface
    public String lastResult() {
        return lastJson.isEmpty() ? "null" : lastJson;
    }

    @JavascriptInterface
    public String deploy() {
        if (!SrBinDeployer.gateOn(ctx)) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"灰度开关未开启（srbin_enable=false）\"}";
        }
        if (running || SrBinDeployer.isRunning()) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"srbridge 部署已在进行中\"}";
        }
        running = true;
        lastJson = "";
        stepNo = 0;
        stepName = "启动中";
        startMs = System.currentTimeMillis();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                SrBinDeployer.Result r;
                try {
                    r = SrBinDeployer.deploy(ctx, new SrBinDeployer.Callback() {
                        @Override
                        public void onStep(int no, String name, String detail, boolean ok) {
                            stepNo = no;
                            stepName = (name == null ? "" : name)
                                    + (detail == null || detail.isEmpty() ? "" : "：" + detail);
                            if (stepName.length() > 180) {
                                stepName = stepName.substring(0, 180);
                            }
                        }
                    });
                } catch (Throwable t2) {
                    Log.w(TAG, "deploy crashed: " + t2);
                    SrBinDeployer.Result f = new SrBinDeployer.Result();
                    f.ok = false;
                    f.stage = "CRASH";
                    f.message = "部署线程异常：" + t2;
                    r = f;
                }
                lastJson = r.toJson();
                stepName = r.ok ? "完成" : ("失败 · " + r.stage);
                running = false;
                Log.i(TAG, "deploy done ok=" + r.ok + " stage=" + r.stage + " msg=" + r.message);
            }
        }, "srbin-deploy");
        t.setDaemon(true);
        t.start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"srbridge 部署已启动\"}";
    }
}
