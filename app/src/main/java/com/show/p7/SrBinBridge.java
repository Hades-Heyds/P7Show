package com.show.p7;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;

/**
 * window.AndroidSrBinBridge —— 仪表 SR 二进制部署桥（v1.2 短命令收敛版）。
 *
 * <p>历史：v2.2.6-beta23 引入，走 SrBinDeployer（nc 回连 + base64 分片 + 30510 长命令）投送
 * srbridge 二进制，灰度默认关闭。</p>
 *
 * <p>现状：srbridge 二进制与分片推送链路已整体下线（assets/sr_bin 已删除），本类保留是为了
 * 不破坏 {@code window.AndroidSrBinBridge} 这个既有 JS 接口名——若前端或外部脚本仍在调用，
 * 方法名与返回结构保持可用。内部实现与 {@link SrBridge} 完全一致，委托
 * {@link SrChejiDeployer}（FTP 2221 投送 p7assist/probe 脚本）+ {@link LinkCmd}（30510 唯一短命令出口），
 * 不再包含 SrBinDeployer / SrRpcClient 直连 exec、base64 分片、nc 回连或任何写开机自启的逻辑。</p>
 */
public class SrBinBridge {
    private static final String TAG = "SrBinBridge";

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private volatile int stepNo = 0;
    private volatile String stepName = "";
    private volatile String lastResultJson = "";

    public SrBinBridge(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /** 灰度开关：v1.2 起恒为通道可用状态（短命令通道默认开启），返回值语义与旧版一致。 */
    @JavascriptInterface
    public String gate() {
        return "{\"ok\":true,\"on\":" + SrChejiDeployer.gateOn(ctx)
                + ",\"asset\":" + SrChejiDeployer.assetInfoJson(ctx) + "}";
    }

    @JavascriptInterface
    public String setGate(String on) {
        boolean v = "1".equals(on) || "true".equalsIgnoreCase(on) || "on".equalsIgnoreCase(on);
        try {
            SrChejiDeployer.setGate(ctx, v);
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + SrBridge.jsonEsc(String.valueOf(t)) + "\"}";
        }
        return "{\"ok\":true,\"on\":" + SrChejiDeployer.gateOn(ctx) + "}";
    }

    /** 资产信息（v1.2 起只有 p7assist/probe 脚本 + srfwd + link/p7setup.sh）。 */
    @JavascriptInterface
    public String asset() {
        try {
            return SrChejiDeployer.assetInfoJson(ctx);
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + SrBridge.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    @JavascriptInterface
    public String status() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":true,\"gate\":").append(SrChejiDeployer.gateOn(ctx));
        sb.append(",\"channel\":\"linkcmd\"");
        sb.append(",\"running\":").append(running || SrChejiDeployer.isRunning());
        sb.append(",\"step_no\":").append(stepNo);
        sb.append(",\"step_name\":\"").append(SrBridge.jsonEsc(stepName)).append('"');
        sb.append('}');
        return sb.toString();
    }

    @JavascriptInterface
    public String lastResult() {
        return lastResultJson == null || lastResultJson.isEmpty()
                ? "{\"ok\":false,\"msg\":\"尚无部署记录\"}" : lastResultJson;
    }

    /** 部署：与 AndroidSrBridge.deploy 同一条 FTP + 短命令链路（异步，立即返回 accepted）。 */
    @JavascriptInterface
    public String deploy() {
        if (!SrChejiDeployer.gateOn(ctx)) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"通道灰度开关已关闭\"}";
        }
        if (running || SrChejiDeployer.isRunning()) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"SR 部署已在进行中\"}";
        }
        running = true;
        stepNo = 0;
        stepName = "启动中";
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                SrChejiDeployer.Result r;
                try {
                    r = SrChejiDeployer.deploy(ctx, SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgRecvPort(ctx),
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    stepNo = no;
                                    String s = name == null ? "" : name;
                                    if (detail != null && !detail.isEmpty()) {
                                        s = s + ":" + detail;
                                    }
                                    stepName = s;
                                }
                            }, false);
                } catch (Throwable e) {
                    Log.w(TAG, "deploy crashed: " + e);
                    SrChejiDeployer.Result f = new SrChejiDeployer.Result();
                    f.ok = false;
                    f.stage = "CRASH";
                    f.message = "部署线程异常：" + e;
                    r = f;
                }
                lastResultJson = r.toJson();
                stepName = r.ok ? "完成" : ("失败 · " + r.stage);
                running = false;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Log.i(TAG, "deploy done ok=" + lastResultJson.contains("\"ok\":true"));
                    }
                });
            }
        }, "srbin-deploy");
        t.setDaemon(true);
        t.start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"SR 部署已启动（短命令通道）\"}";
    }
}
