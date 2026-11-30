package com.show.p7;

import com.xpeng.p7show.FtpSrDeployer;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

/**
 * 仪表 SR 取数链路的 WebView 桥（技术文档 §7.1）。
 *
 * 与 AndroidAudioBridge / AndroidAdbBridge / AndroidMediaBridge / AndroidFloatBridge 并列注册，
 * JS 侧通过 window.AndroidSrBridge 调用：
 *   start()   启动 SrReceiverService（前台服务，监听 7000）
 *   stop()    停止接收服务
 *   status()  返回接收状态 + 最新帧摘要 + 部署状态
 *   deploy()  异步执行部署向导（探测 → 比对 → 投送 → 拉起 → 首帧判定）
 *   frame()   返回最新一帧的 SRFrame/v1 JSON 原文
 *
 * 收到帧后通过 evaluateJavascript 调 window.__SR.ingest(json)，走 index.html 既有渲染链路。
 */
public class SrBridge {

    private static final String TAG = "SrBridge";

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile WebView webView;
    /** 是否把外部帧注入网页（mock 演示模式下由 JS 侧丢弃，这里始终注入） */
    private volatile boolean injectEnabled = true;

    // 部署状态
    private volatile boolean deployRunning = false;
    private volatile String deployResultJson = "";
    private volatile Thread deployThread;
    /** 部署进度（供 status() 实时展示「第 N 步 · 已耗时」） */
    private volatile long deployStartMs = 0L;
    private volatile int deployStepNo = 0;
    private volatile String deployStepName = "";
    private volatile long injectedFrames = 0L;
    private volatile long lastInjectMs = 0L;

    public SrBridge(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /** 绑定 WebView，并注册帧回调（每收到一帧注入一次 window.__SR.ingest） */
    public void attach(WebView wv) {
        this.webView = wv;
        // v2.2.6-beta14：Activity 重建 / 进程重开后，WebView 就绪即兜底拉起接收服务（幂等）
        try {
            SrRuntime.ensureService(ctx);
        } catch (Throwable t) {
            Log.w("SrBridge", "ensureService failed: " + t);
        }
        SrReceiverService.setSink(new SrReceiverService.FrameSink() {
            @Override
            public void onSrFrame(SrFrame frame) {
                pushFrame(frame);
            }
        });
    }

    // ===================================================================================
    // 帧注入
    // ===================================================================================

    private void pushFrame(SrFrame frame) {
        if (!injectEnabled) return;
        final WebView wv = webView;
        if (wv == null) return;
        String json;
        try {
            json = frame.toJson();
        } catch (Throwable t) {
            Log.w(TAG, "toJson failed: " + t);
            return;
        }
        // U+2028 / U+2029 在 JS 字符串字面量中非法，提前转义
        json = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        final String js = "(function(){try{var s=window.__SR;if(s&&s.ingest){s.ingest(" + json
                + ");}}catch(e){}})();";
        injectedFrames++;
        lastInjectMs = System.currentTimeMillis();
        main.post(new Runnable() {
            @Override
            public void run() {
                WebView w = webView;
                if (w == null) return;
                try {
                    w.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "evaluateJavascript failed: " + t);
                }
            }
        });
    }

    // ===================================================================================
    // JS 桥方法
    // ===================================================================================

    @JavascriptInterface
    public String start() {
        try {
            Intent it = new Intent(ctx, SrReceiverService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(it);
            } else {
                ctx.startService(it);
            }
            Log.i(TAG, "start receiver service");
            return "{\"ok\":true,\"msg\":\"receiver started\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + esc(String.valueOf(t.getMessage())) + "\"}";
        }
    }

    @JavascriptInterface
    public String stop() {
        try {
            ctx.stopService(new Intent(ctx, SrReceiverService.class));
            return "{\"ok\":true,\"msg\":\"receiver stopped\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + esc(String.valueOf(t.getMessage())) + "\"}";
        }
    }

    @JavascriptInterface
    public String status() {
        String base = SrReceiverService.statusJson();
        StringBuilder sb = new StringBuilder(base.length() + 256);
        sb.append(base, 0, base.length() - 1);   // 去掉结尾 '}'
        sb.append(",\"injected\":").append(injectedFrames);
        sb.append(",\"last_inject_ms\":").append(lastInjectMs);
        sb.append(",\"deploy_running\":").append(deployRunning);
        sb.append(",\"deploy_step_no\":").append(deployStepNo);
        sb.append(",\"deploy_step\":\"").append(esc(deployStepName)).append('"');
        sb.append(",\"deploy_elapsed_ms\":")
                .append(deployRunning && deployStartMs > 0 ? (System.currentTimeMillis() - deployStartMs) : 0L);
        sb.append(",\"deploy_result\":");
        String dr = deployResultJson;
        sb.append(dr == null || dr.isEmpty() ? "null" : dr);
        sb.append(",\"healer\":").append(SrRuntime.healer().statusJson());
        sb.append('}');
        return sb.toString();
    }

    @JavascriptInterface
    public String frame() {
        SrFrame f = SrReceiverService.latest();
        if (f == null) return "null";
        try {
            return f.toJson();
        } catch (Throwable t) {
            return "null";
        }
    }

    /** 立即返回 accepted，完成后结果写入 status().deploy_result */
    @JavascriptInterface
    public String deploy() {
        return startDeploy(false);
    }

    /** 读取本次部署日志（files/sr_deploy.log），供设置抽屉「查看日志」展示与复制 */
    @JavascriptInterface
    public String deployLog() {
        String txt = SrDeployer.readLog(ctx);
        return txt;
    }

    /** force=true 强制重装（忽略"已部署"判定，重投全部脚本并重跑自启安装） */
    @JavascriptInterface
    public String deployWithForce(boolean force) {
        return startDeploy(force);
    }

    private String startDeploy(final boolean force) {
        if (deployRunning) {
            return "{\"ok\":false,\"accepted\":false,\"msg\":\"deploy already running\"}";
        }
        deployRunning = true;
        deployResultJson = "";
        deployStartMs = System.currentTimeMillis();
        deployStepNo = 0;
        deployStepName = "启动中";
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                deployViaFtp(force);
            }
        }, "sr-deploy");
        t.setDaemon(true);
        deployThread = t;
        t.start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"deploy started\",\"force\":" + force + "}";
    }


    /** FTP 通道部署（30510 RPC 已废弃）：后台执行，结果写入 deploy_result */
    private void deployViaFtp(final boolean force) {
        final long t0 = System.currentTimeMillis();
        try { SrDeployer.logReset(ctx); } catch (Throwable ignore) { }
        SrDeployer.logLine("=== FTP 通道部署开始 force=" + force + " ===");

        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(120000L); } catch (InterruptedException ie) { return; }
                synchronized (SrBridge.this) {
                    if (!deployRunning) return;
                    deployRunning = false;
                    deployStartMs = 0L;
                    deployStepName = "部署超时（120s）";
                    deployResultJson = "{\"ok\":false,\"message\":\"部署超时（120s 未完成）\",\"needReboot\":false,"
                            + "\"details\":[\"✗ FTP 通道超时，请检查仪表 172.20.1.40:2221 连通性\"]}";
                    deployThread = null;
                    SrDeployer.logLine("FAIL 部署超时（120s）");
                }
                pushDeployResult();
            }
        }, "sr-deploy-timeout");
        watchdog.setDaemon(true);
        watchdog.start();

        FtpSrDeployer.Callback cb = new FtpSrDeployer.Callback() {
            @Override public void onProgress(int percent, String step) {
                synchronized (SrBridge.this) {
                    deployStepNo++;
                    String d = step == null ? "" : step.replace('\r', ' ').replace('\n', ' ').trim();
                    if (d.length() > 60) d = d.substring(0, 60) + "…";
                    int pct = percent < 0 ? 0 : (percent > 100 ? 100 : percent);
                    deployStepName = pct + "% · " + d;
                }
            }
        };

        FtpSrDeployer.Result r;
        try {
            r = new FtpSrDeployer().deploy(ctx, SrRpcClient.DEFAULT_HOST, SrRpcClient.FTP_PORT, cb);
        } catch (Throwable t) {
            Log.w(TAG, "ftp deploy failed: " + t);
            r = new FtpSrDeployer.Result();
            r.ok = false;
            r.message = "FTP 部署异常：" + t;
            r.needReboot = false;
            r.details.add("✗ 通道异常 " + t);
        }

        long totalMs = System.currentTimeMillis() - t0;
        synchronized (SrBridge.this) {
            deployRunning = false;
            deployStartMs = 0L;
            deployResultJson = buildDeployJson(r, totalMs);
            String m = r.message == null ? "" : r.message;
            if (!r.ok) {
                deployStepName = m.length() > 80 ? m.substring(0, 80) + "…" : m;
            } else {
                deployStepName = "文件已就位，等待重启仪表";
            }
            SrDeployer.logLine("=== FTP 部署结束 ok=" + r.ok + " 耗时=" + totalMs + "ms ===");
            for (String line : r.details) SrDeployer.logLine("    " + line);
            deployThread = null;
        }
        pushDeployResult();
    }

    /** 构造 deploy_result JSON（ok / message / needReboot / details / steps） */
    private String buildDeployJson(FtpSrDeployer.Result r, long totalMs) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":").append(r.ok)
          .append(",\"message\":\"").append(jsonEsc(r.message == null ? "" : r.message))
          .append("\",\"needReboot\":").append(r.needReboot)
          .append(",\"total_ms\":").append(totalMs)
          .append(",\"deploy_dir\":\"p7assist/probe\"")
          .append(",\"details\":[");
        for (int i = 0; i < r.details.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(jsonEsc(r.details.get(i))).append('"');
        }
        sb.append("],\"steps\":[");
        for (int i = 0; i < r.details.size(); i++) {
            String d = r.details.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"stage\":\"ftp\",\"desc\":\"").append(jsonEsc(d))
              .append("\",\"ok\":").append(!d.startsWith("✗")).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') b.append("\\\"");
            else if (c == '\\') b.append("\\\\");
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c == '\t') b.append("\\t");
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    private void pushDeployResult() {
        final WebView wv = webView;
        if (wv == null) return;
        final String js = "(function(){try{if(window.__SR&&window.__SR.onDeploy)window.__SR.onDeploy("
                + deployResultJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                + ");}catch(e){}})();";
        main.post(new Runnable() {
            @Override public void run() {
                try { wv.evaluateJavascript(js, null); } catch (Throwable ignore) { }
            }
        });
    }

    /** 阻塞式部署（调用方须位于后台线程） */
    public FtpSrDeployer.Result deployBlocking(String host, String peerIp, int port) {
        String h = (host == null || host.isEmpty()) ? SrRpcClient.DEFAULT_HOST : host;
        return new FtpSrDeployer().deploy(ctx, h, SrRpcClient.FTP_PORT, null);
    }

    private SrDeployer.DeployResult runDeploy(String host, String peerIp, int port, boolean force) {
        SrDeployer.DeployResult r;
        SrDeployer.Progress progress = new SrDeployer.Progress() {
            @Override
            public void onStep(String stage, String detail, boolean ok) {
                deployStepNo++;
                String d = detail == null ? "" : detail.replace('\r', ' ').replace('\n', ' ').trim();
                if (d.length() > 60) d = d.substring(0, 60) + "…";
                deployStepName = stage + " · " + d + (ok ? "" : "（失败）");
            }
        };
        try {
            r = SrDeployer.deploy(ctx, host, peerIp, port, force, progress);
        } catch (Throwable t) {
            Log.w(TAG, "deploy failed: " + t);
            r = new SrDeployer.DeployResult();
            r.ok = false;
            r.message = "部署异常：" + t;
        }
        deployResultJson = r.toJson();
        SrDeployer.logLine("=== 部署结束 ok=" + r.ok + " msg=" + (r.message == null ? "" : r.message)
                + " 总耗时=" + r.totalMs + "ms ===");
        deployRunning = false;
        deployStartMs = 0L;
        if (!r.ok && r.message != null && !r.message.isEmpty()) {
            deployStepName = r.message.length() > 80 ? r.message.substring(0, 80) + "…" : r.message;
        }
        deployThread = null;
        // 通知前端（页面若已就绪）
        final WebView wv = webView;
        if (wv != null) {
            final String js = "(function(){try{if(window.__SR&&window.__SR.onDeploy)window.__SR.onDeploy("
                    + deployResultJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                    + ");}catch(e){}})();";
            main.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        wv.evaluateJavascript(js, null);
                    } catch (Throwable ignore) {
                    }
                }
            });
        }
        return r;
    }

    /** 供前端关闭注入（例如切回 mock 演示时省掉 evaluateJavascript 开销） */
    @JavascriptInterface
    public String setInject(boolean on) {
        injectEnabled = on;
        return "{\"ok\":true,\"inject\":" + on + "}";
    }

    /** 检查内置脚本资源是否齐全（前端可据此判断 APK 版本是否正确） */
    @JavascriptInterface
    public String assets() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"dir\":\"").append(SrDeployer.ASSET_DIR).append("\",\"files\":{");
        for (int i = 0; i < SrDeployer.FILES.length; i++) {
            String name = SrDeployer.FILES[i];
            String md5 = SrDeployer.assetMd5(ctx, name);
            if (i > 0) sb.append(',');
            sb.append('"').append(name).append("\":");
            sb.append(md5.isEmpty() ? "null" : "\"" + md5 + "\"");
        }
        sb.append("}}");
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c < 0x20) sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }
}
