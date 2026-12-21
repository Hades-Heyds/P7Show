package com.show.p7;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * window.AndroidSrBridge —— 仪表 SR 链路 JS 桥（v1.2 短命令收敛版）。
 *
 * <p>改造要点（与 v1.1 及以前的关键差异）：
 * <ul>
 *   <li>JS 接口名与方法签名完全保持不变：start / stop / status / frame / deploy /
 *       deployWithForce / deployLog / setInject / assets。前端 assets/index.html 既有调用点无需改动。</li>
 *   <li>内部实现不再包含 SrRpcClient 直连 exec、base64 分片推送、长命令拼串，也不再引用
 *       SrDeployer / FtpSrDeployer。全部委托 {@link SrChejiDeployer}（FTP 2221 投送
 *       p7assist/probe 脚本）与 {@link LinkCmd}（30510 唯一短命令出口 s/t）。</li>
 *   <li>不存在任何写仪表开机自启的代码路径（rc.local / p7boot.sh / boot_extra.sh / srboot* 只删不写）。</li>
 * </ul>
 */
public class SrBridge {
    private static final String TAG = "SrBridge";
    private static final String LOG_NAME = "sr_deploy.log";
    private static final StringBuilder LOG_BUF = new StringBuilder(4096);

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile WebView webView;
    private volatile boolean injectEnabled = true;
    private volatile long injectedFrames = 0L;
    private volatile long lastInjectMs = 0L;
    private volatile boolean deployRunning = false;
    private volatile String deployResultJson = "";
    private volatile long deployStartMs = 0L;
    private volatile int deployStepNo = 0;
    private volatile String deployStepName = "";

    public SrBridge(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /** 绑定 WebView：注册帧注入通道，并确保 7000 接收服务在位（车机侧，与仪表无关）。 */
    public void attach(WebView wv) {
        this.webView = wv;
        try {
            SrRuntime.ensureService(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "ensureService failed: " + t);
        }
        try {
            SrReceiverService.setSink(new SrReceiverService.FrameSink() {
                @Override
                public void onSrFrame(SrFrame frame) {
                    pushFrame(frame);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "setSink failed: " + t);
        }
    }

    private void pushFrame(SrFrame frame) {
        if (!injectEnabled || frame == null) {
            return;
        }
        final WebView wv = webView;
        if (wv == null) {
            return;
        }
        String json;
        try {
            json = frame.toJson();
        } catch (Throwable t) {
            Log.w(TAG, "toJson failed: " + t);
            return;
        }
        if (json == null || json.isEmpty()) {
            return;
        }
        json = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        final String js = "(function(){try{var s=window.__SR;if(s&&s.ingest){s.ingest(" + json + ");}}catch(e){}})();";
        injectedFrames++;
        lastInjectMs = System.currentTimeMillis();
        main.post(new Runnable() {
            @Override
            public void run() {
                WebView w = webView;
                if (w == null) {
                    return;
                }
                try {
                    w.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "evaluateJavascript failed: " + t);
                }
            }
        });
    }

    // ==================================================================================
    // JS 接口
    // ==================================================================================

    /**
     * 拉起 SR：启动车机侧 7000 接收服务 + 经 30510 下发唯一短命令 {@code p7setup.sh s1}。
     *
     * <p>beta21 口径修正：旧实现下发 {@code s}（整链路启动），会把仪表小地图一并拉起，
     * 与「主页 SR 按钮只控 SR」的 {@link LinkToggleBridge#CMD_START_SR} 口径不一致；
     * 现统一为 {@code s1}，只起 SR 链路，另一条链路状态由用户自己的入口决定。
     */
    @JavascriptInterface
    public String start() {
        boolean svc = false;
        String err = "";
        try {
            svc = SrRuntime.ensureService(ctx);
        } catch (Throwable t) {
            err = String.valueOf(t);
            Log.w(TAG, "start ensureService failed: " + t);
        }
        try {
            LinkSession.sendOnce("sr-start", LinkCmd.CMD_START_SR);
        } catch (Throwable t) {
            err = err + " cmd:" + t;
            Log.w(TAG, "start cmd failed: " + t);
        }
        return "{\"ok\":true,\"service\":" + svc + ",\"cmd\":\"s1\",\"err\":\"" + jsonEsc(err) + "\"}";
    }

    /**
     * v2.2.25-beta6：只启动车机侧 7000 接收服务，<b>不下发链路短命令</b>。
     *
     * <p>仪表侧链路已由主页 SR 按钮经 {@code LinkToggleBridge} 单独拉起（{@code p7setup.sh s1}），
     * 这里只负责把车机侧接收链路（SrReceiverService）挂上，避免旧 {@link #start()} 里的
     * {@code p7setup.sh s} 顺手把仪表小地图也拉起来。</p>
     */
    @JavascriptInterface
    public String recv() {
        boolean svc = false;
        String err = "";
        try {
            svc = SrRuntime.ensureService(ctx);
        } catch (Throwable t) {
            err = String.valueOf(t);
            Log.w(TAG, "recv ensureService failed: " + t);
        }
        return "{\"ok\":true,\"service\":" + svc + ",\"cmd\":\"recv\",\"err\":\"" + jsonEsc(err) + "\"}";
    }

    /** 停止 SR：停车机侧接收服务 + 经 30510 下发短命令 {@code p7setup.sh t1}（只停 SR，不动小地图）。 */
    @JavascriptInterface
    public String stop() {
        String err = "";
        try {
            ctx.stopService(new Intent(ctx, SrReceiverService.class));
        } catch (Throwable t) {
            err = String.valueOf(t);
            Log.w(TAG, "stop service failed: " + t);
        }
        try {
            LinkSession.sendOnce("sr-stop", LinkCmd.CMD_STOP_SR);
        } catch (Throwable t) {
            err = err + " cmd:" + t;
            Log.w(TAG, "stop cmd failed: " + t);
        }
        return "{\"ok\":true,\"cmd\":\"t1\",\"err\":\"" + jsonEsc(err) + "\"}";
    }

    /** 状态：车机侧接收服务状态 + 注入计数 + 最近一次短命令回执。 */
    @JavascriptInterface
    public String status() {
        String base = "";
        try {
            base = SrReceiverService.statusJson();
        } catch (Throwable t) {
            Log.w(TAG, "statusJson failed: " + t);
        }
        StringBuilder sb = new StringBuilder(512);
        if (base != null && base.length() > 1 && base.endsWith("}")) {
            sb.append(base, 0, base.length() - 1);
        } else {
            sb.append("{\"ok\":false");
        }
        sb.append(",\"bridge\":\"linkcmd\"");
        sb.append(",\"inject\":").append(injectEnabled);
        sb.append(",\"frames\":").append(injectedFrames);
        sb.append(",\"last_inject_ms\":").append(lastInjectMs);
        sb.append(",\"deploy_running\":").append(deployRunning);
        sb.append(",\"deploy_step_no\":").append(deployStepNo);
        sb.append(",\"deploy_step\":\"").append(jsonEsc(deployStepName)).append('"');
        sb.append(",\"healer\":{\"ok\":true,\"disabled\":true,\"note\":\"v1.2 起自愈链路随 SrSelfHealer 下线\"}");
        try {
            LinkCmd.R r = LinkCmd.last();
            if (r != null) {
                sb.append(",\"last_cmd\":\"").append(jsonEsc(r.cmd)).append('"');
                sb.append(",\"last_cmd_ok\":").append(r.ok);
                sb.append(",\"last_cmd_ms\":").append(r.ms);
                sb.append(",\"last_cmd_out\":\"").append(jsonEsc(LinkCmd.oneLine(r.out))).append('"');
            }
        } catch (Throwable ignore) {
        }
        sb.append('}');
        return sb.toString();
    }

    /** 最新一帧（调试用）。 */
    @JavascriptInterface
    public String frame() {
        try {
            SrFrame f = SrReceiverService.latest();
            if (f == null) {
                return "{\"ok\":false,\"msg\":\"暂无帧\"}";
            }
            return f.toJson();
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    @JavascriptInterface
    public String deploy() {
        return deployWithForce(false);
    }

    @JavascriptInterface
    public String deployWithForce(boolean force) {
        if (deployRunning || SrChejiDeployer.isRunning()) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"SR 部署已在进行中\"}";
        }
        deployRunning = true;
        deployResultJson = "";
        deployStepNo = 0;
        deployStepName = "启动中";
        deployStartMs = System.currentTimeMillis();
        logReset();
        logLine("=== 短命令部署开始 force=" + force + "（FTP 投送 + 30510 s/u）===");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                SrChejiDeployer.Result r;
                try {
                    r = SrChejiDeployer.deploy(ctx, SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgRecvPort(ctx),
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    deployStepNo = no;
                                    String s = name == null ? "" : name;
                                    if (detail != null && !detail.isEmpty()) {
                                        s = s + "：" + detail;
                                    }
                                    deployStepName = s.length() > 180 ? s.substring(0, 180) : s;
                                    logLine("STEP " + no + " " + deployStepName);
                                }
                            }, force);
                } catch (Throwable e) {
                    Log.w(TAG, "deploy crashed: " + e);
                    SrChejiDeployer.Result f = new SrChejiDeployer.Result();
                    f.ok = false;
                    f.stage = "CRASH";
                    f.message = "部署线程异常：" + e;
                    r = f;
                }
                for (String line : r.logs) {
                    logLine("    " + line);
                }
                deployResultJson = r.toJson();
                logLine("=== 部署结束 ok=" + r.ok + " stage=" + r.stage
                        + " 耗时=" + (System.currentTimeMillis() - deployStartMs) + "ms ===");
                deployStepName = r.ok ? "完成" : ("失败 · " + r.stage);
                deployRunning = false;
                pushDeployResult(deployResultJson);
            }
        }, "sr-deploy");
        t.setDaemon(true);
        t.start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"SR 部署已启动\"}";
    }

    /** 部署日志（前端 srDeployLogRead 读取文本）。 */
    @JavascriptInterface
    public String deployLog() {
        synchronized (LOG_BUF) {
            if (LOG_BUF.length() > 0) {
                return LOG_BUF.toString();
            }
        }
        try {
            File f = new File(ctx.getFilesDir(), LOG_NAME);
            if (!f.exists()) {
                return "";
            }
            byte[] b = new byte[(int) Math.min(f.length(), 65536)];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int n = in.read(b);
                if (n <= 0) {
                    return "";
                }
                return new String(b, 0, n, "UTF-8");
            } finally {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "deployLog read failed: " + t);
            return "";
        }
    }

    @JavascriptInterface
    public String setInject(boolean on) {
        injectEnabled = on;
        return "{\"ok\":true,\"inject\":" + injectEnabled + "}";
    }

    /** 包内资产（v1.2 起只有 p7assist/probe 脚本 + srfwd + link/p7setup.sh）。 */
    @JavascriptInterface
    public String assets() {
        try {
            return SrChejiDeployer.assetInfoJson(ctx);
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    // ==================================================================================
    // 内部工具
    // ==================================================================================

    private void pushDeployResult(final String json) {
        final WebView wv = webView;
        if (wv == null || json == null || json.isEmpty()) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView w = webView;
                    if (w == null) {
                        return;
                    }
                    w.evaluateJavascript("(function(){try{var s=window.__SR;if(s&&s.onDeployResult){s.onDeployResult("
                            + json + ");}}catch(e){}})();", null);
                } catch (Throwable t) {
                    Log.w(TAG, "pushDeployResult failed: " + t);
                }
            }
        });
    }

    /**
     * beta71：供外部模块（SR 帧率看门狗）写入同一条部署日志。
     *
     * <p>链路部署页日志窗只认 {@link #deployLog()} 一个来源，看门狗的检测结论若另开文件，
     * 现场就得两头对照；这里统一并入 sr_deploy.log，保证「部署 + 异常原因」一条时间线。
     */
    public static void appendExternal(Context c, String line) {
        if (line == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String s = "[" + (now / 1000) + "] " + line + "\n";
        synchronized (LOG_BUF) {
            LOG_BUF.append(s);
            if (LOG_BUF.length() > 48000) {
                LOG_BUF.delete(0, LOG_BUF.length() - 40000);
            }
        }
        if (c == null) {
            return;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(new File(c.getFilesDir(), LOG_NAME), true);
            out.write(s.getBytes("UTF-8"));
            out.flush();
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignore) {
                    // 关闭失败不影响日志内容
                }
            }
        }
    }

    private static void logReset() {
        synchronized (LOG_BUF) {
            LOG_BUF.setLength(0);
        }
    }

    private void logLine(String line) {
        if (line == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String s = "[" + (now / 1000) + "] " + line + "\n";
        synchronized (LOG_BUF) {
            LOG_BUF.append(s);
            if (LOG_BUF.length() > 48000) {
                LOG_BUF.delete(0, LOG_BUF.length() - 40000);
            }
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(new File(ctx.getFilesDir(), LOG_NAME), true);
            out.write(s.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignore) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    static String jsonEsc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
