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

    /**
     * beta71：前端仪表 SR 开关状态同步（打开/关闭）。
     *
     * <p>只有用户自己打开仪表 SR 时才启动帧率零检测，关闭即待机，不在后台空转敲仪表。
     */
    @JavascriptInterface
    public void setSrWatch(String on) {
        String s = on == null ? "" : on.trim();
        SrWatchdog.setWatch("1".equals(s) || "true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s));
    }

    /** beta71：当前看门狗是否判定 SR 异常（设置页按钮据此显示「异常」）。 */
    @JavascriptInterface
    public boolean srWatchAbnormal() {
        return SrWatchdog.isAbnormal();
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

    /* ==================================================================================
     * v2.2.31-sr-port：链路部署页 12 个控件的桥方法
     *   仪表连接配置（host / FTP 端口 / 账号 / PASV / 数据端口）、取数模式、srmon 开关、
     *   立即拉起、App 侧开机拉起开关。全部只读写本机配置或经 30510 发一条短命令。
     *   R4：这里没有任何「布置仪表自启」的动作 —— 开机拉起是 App 侧行为。
     * ================================================================================== */

    /** 当前 SR 链路配置快照（JSON）：host / ftp_port / user / pasv / recv_port / srmon_on / mode。 */
    @JavascriptInterface
    public String srCfg() {
        try {
            return SrChejiDeployer.cfgJson(ctx);
        } catch (Throwable t) {
            return "{\"error\":\"" + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** 保存仪表连接配置：host / FTP 端口 / 账号 / 是否 PASV；空值表示该项不改。 */
    @JavascriptInterface
    public String srSetConn(String host, String ftpPort, String user, String pasv) {
        return srSetConn(host, ftpPort, user, null, pasv);
    }

    /** beta39：链路传输模式查询/设置（auto=直连失败自动切 ADB 隧道；adb=强制隧道；direct=只直连）。 */
    @JavascriptInterface
    public String srLinkTunnel() {
        return "{\"mode\":\"" + AdbTunnel.mode() + "\",\"last_transport\":\""
                + AdbTunnel.lastTransport() + "\",\"last_error\":\""
                + SrChejiDeployer.jsonEsc(AdbTunnel.lastError()) + "\"}";
    }

    @JavascriptInterface
    public String srSetLinkTunnel(String mode) {
        AdbTunnel.setMode(mode);
        return srLinkTunnel();
    }

    /** beta38：恢复内置默认连接参数（host/FTP 端口/账号/密码/PASV），供排障与未来 UI 按钮调用。 */
    @JavascriptInterface
    public String srResetConn() {
        SrChejiDeployer.resetCfgConn(ctx);
        try {
            return SrChejiDeployer.cfgJson(ctx);
        } catch (Throwable t) {
            return "{\"error\":\"" + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /**
     * 保存仪表连接配置（含 FTP 密码）：host / FTP 端口 / 账号 / 密码 / 是否 PASV。
     * <p>对应车友部署页 #dpHost / #dpPort / #dpUser / #dpPass / #dpMode 五个控件；
     * 密码传空串表示保持已存值不变。</p>
     */
    @JavascriptInterface
    public String srSetConn(String host, String ftpPort, String user, String pass, String pasv) {
        try {
            int fp;
            try {
                fp = Integer.parseInt(ftpPort == null ? "" : ftpPort.trim());
            } catch (Throwable ignore) {
                fp = SrChejiDeployer.cfgFtpPort(ctx);
            }
            boolean pv = "1".equals(pasv) || "true".equalsIgnoreCase(pasv) || "on".equalsIgnoreCase(pasv);
            return SrChejiDeployer.setCfgConn(ctx, host, fp, user, pass, pv);
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** 保存车机接收端口（SR 帧数据端口，默认 7000）。 */
    @JavascriptInterface
    public String srSetRecvPort(String port) {
        try {
            int pv;
            try {
                pv = Integer.parseInt(port == null ? "" : port.trim());
            } catch (Throwable ignore) {
                pv = SrChejiDeployer.cfgRecvPort(ctx);
            }
            int v = SrChejiDeployer.setCfgRecvPort(ctx, pv);
            return "{\"ok\":true,\"recv_port\":" + v + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"" + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** srmon.on 开关（R3：默认不写；打开后下次部署/拉起走 mon 模式）。 */
    @JavascriptInterface
    public String srSetSrmon(String on) {
        boolean want = "1".equals(on) || "true".equalsIgnoreCase(on) || "on".equalsIgnoreCase(on);
        SrChejiDeployer.setCfgSrmonOn(ctx, want);
        return "{\"ok\":true,\"srmon_on\":" + SrChejiDeployer.cfgSrmonOn(ctx) + "}";
    }

    @JavascriptInterface
    public boolean srSrmonOn() {
        return SrChejiDeployer.cfgSrmonOn(ctx);
    }

    /** 取数模式：auto / fwd / mon / stream（auto=由仪表侧 srboot.sh 自行判定）。 */
    @JavascriptInterface
    public String srSetMode(String mode) {
        String v = SrChejiDeployer.setCfgSrMode(ctx, mode);
        return "{\"ok\":true,\"mode\":\"" + SrChejiDeployer.jsonEsc(v) + "\"}";
    }

    @JavascriptInterface
    public String srMode() {
        return SrChejiDeployer.cfgSrMode(ctx);
    }

    /**
     * 仪表 30510 通道探活（只读，不下发任何写操作、不改仪表任何状态）。
     *
     * <p>取数链路是否可用，取决于 30510 通道是否通；本方法只做 TCP 探活，
     * 返回 JSON：{ok, host, port, msg}。
     */
    @JavascriptInterface
    public String meterProbe() {
        String host = SrChejiDeployer.cfgHost(ctx);
        boolean ok = false;
        String msg;
        try {
            /* v2.3.0beta10：走 LinkCmd.probe（5s 短超时 + 共用串行闸门），
             * 旧实现 MeterRpc.probe 默认 30s 读超时且绕过闸门，异常时卡死 JS 桥线程 30s。 */
            ok = LinkCmd.probe(host);
            msg = ok ? "30510 通道正常，可下发仪表命令"
                    : "30510 不可达（请确认车机与仪表网络、超时 "
                      + LinkCmd.PROBE_TIMEOUT_MS + "ms）";
        } catch (Throwable t) {
            msg = "探活异常：" + t;
        }
        Log.i(TAG, "meterProbe host=" + host + " ok=" + ok);
        return "{\"ok\":" + ok
                + ",\"host\":\"" + SrChejiDeployer.jsonEsc(host)
                + "\",\"port\":" + MeterRpc.PORT
                + ",\"msg\":\"" + SrChejiDeployer.jsonEsc(msg) + "\"}";
    }

    /**
     * 立即拉起取数进程：经 30510 执行 {@code sh /data/sr/srboot.sh &}。
     *
     * <p>与部署尾部、仪表侧 s1 完全同一条命令，不写任何自启、不重启进程之外的副作用。
     * 返回 JSON：{ok, host, cmd, msg}；30510 不可达时 ok=false 并说明原因。
     */
    @JavascriptInterface
    public String srStartNow() {
        final String host = SrChejiDeployer.cfgHost(ctx);
        String srmonOn = SrChejiDeployer.cfgSrmonOn(ctx) ? "1" : "0";
        String mode = SrChejiDeployer.cfgSrMode(ctx);
        /* v2.3.0beta10：模式走 srboot.sh 位置参数，命令 23~30 字节（≤40B 硬约束）；
         * 旧实现 "SR_MODE=xxx sh ... >/dev/null 2>&1 &" 为 52~55 字节，超限。 */
        final String cmd = SrDeployer115.bootCmd(mode);
        /* v2.3.0beta10：探活与下发全部移到后台线程，JS 桥线程立即返回，避免 MeterRpc.probe 最长
         * 30s 阻塞导致 WebView 卡死；结果写日志，前端提示稍后点「检测 SR 状态」复核。 */
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!LinkCmd.probe(host)) {
                        Log.w(TAG, "startNow 30510 unreachable host=" + host);
                        return;
                    }
                    // beta24：与部署/自启共用 LinkCmd 闸门，避免「立即拉起」直连绕过 3s 间隔。
                    LinkCmd.R rr = LinkCmd.execBackground(cmd);
                    String out = rr == null ? "" : rr.out;
                    Log.i(TAG, "startNow host=" + host + " cmd=" + cmd + " out=" + out
                            + (rr != null ? (" gate=" + rr.brief()) : ""));
                } catch (Throwable t) {
                    Log.w(TAG, "startNow failed: " + t);
                }
            }
        }, "sr-start-now").start();
        return "{\"ok\":true,\"accepted\":true,\"host\":\"" + SrChejiDeployer.jsonEsc(host)
                + "\",\"cmd\":\"" + SrChejiDeployer.jsonEsc(cmd)
                + "\",\"srmon\":\"" + srmonOn + "\",\"mode\":\"" + SrChejiDeployer.jsonEsc(mode)
                + "\",\"msg\":\"已提交拉起指令（后台探测 30510 后下发），稍后点「检测 SR 状态」复核\"}";
    }

    /** App 侧「开机拉起」开关（R4：不是仪表自启，只是 App 启动时自动下发一次拉起）。 */
    @JavascriptInterface
    public String srSetAutoStart(String on) {
        boolean v = SrAutoStart.setEnabled(ctx, on);
        return "{\"ok\":true,\"auto_start\":" + v + "}";
    }

    @JavascriptInterface
    public boolean srAutoStartOn() {
        return SrAutoStart.enabled(ctx);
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
        sb.append(",\"host\":\"").append(SrChejiDeployer.jsonEsc(SrChejiDeployer.cfgHost(ctx))).append('"');
        sb.append(",\"ftp_port\":").append(SrChejiDeployer.cfgFtpPort(ctx));
        sb.append(",\"rpc_port\":").append(MeterRpc.PORT);
        sb.append(",\"recv_port\":").append(SrChejiDeployer.cfgRecvPort(ctx));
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

    /** 部署仪表 SR（后台线程执行，结论写入 lastResult 供前端轮询） */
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
                    /* v2.2.31-sr-port：host / 接收端口一律取前端配置，不再写死常量；
                     * FTP 端口 / 账号 / PASV 由 SrChejiDeployer.deploy 内部注入 SrDeployer115。 */
                    SrChejiDeployer.Result r = SrChejiDeployer.deploy(
                            ctx, SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgRecvPort(ctx),
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    Log.i(TAG, "deploy step " + no + " " + name + " " + detail + " ok=" + ok);
                                }
                            }, force);
                    lastResult = r.toJson();
                    /* v2.2.30：部署结论立刻写回缓存态。原来只能等 refreshDeployAsync 的 20s 节流刷新，
                     * 部署刚成功的那 20 秒里部署页仍显示「未部署」，用户会重复点部署。 */
                    sDeployedReal = Boolean.valueOf(r != null && r.ok);
                    sDeployVerifyMsg = (r == null || r.message == null) ? "部署结果无正文" : r.message;
                    sDeployCheckedAt = System.currentTimeMillis();
                } catch (Throwable t) {
                    Log.w(TAG, "deploy crash: " + t);
                    lastResult = "{\"ok\":false,\"stage\":\"CRASH\",\"message\":\""
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
                } finally {
                    running = false;
                }
            }
        }, "sr-cheji-deploy").start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"SR 部署已启动\"}";
    }

    /** 清除仪表 SR（停进程 → 删自启行 → 删 /data/sr 与 probe 下全版本 SR 件） */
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
                    /* v2.2.30：清除前先停看门狗，别放到清除成功之后。
                     * 看门狗每 15s 探一次、探不到就下发 s1 拉起取数进程；rs 删除过程中若它正好插进来，
                     * 就会删净脚本后冒出一个活进程，被 restore 的判据判成「清除失败：进程仍活着」——
                     * 这是自己跟自己打架造成的假故障。清除失败也不自动恢复探测：
                     * 此时脚本可能已被部分删除，恢复探测只会反复报异常，需要继续用时重新打开设置页开关即可。 */
                    SrWatchdog.setWatch(false);
                    SrChejiDeployer.Result r = SrChejiDeployer.restore(
                            ctx, SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgRecvPort(ctx),
                            new SrChejiDeployer.Callback() {
                                @Override
                                public void onStep(int no, String name, String detail, boolean ok) {
                                    Log.i(TAG, "restore step " + no + " " + name + " " + detail + " ok=" + ok);
                                }
                            }, "all", force);
                    lastResult = r.toJson();
                    /* v2.2.30：清除成功后必须把看门狗一起关掉。
                     * 脚本已经从仪表删干净，但设置页若还开着「仪表 SR」，看门狗仍会每 15s 探一次，
                     * 持续报「异常 / 帧率为零」，用户会以为清除失败或链路坏了 —— 这是典型的假故障。 */
                    if (r != null && r.ok) {
                        SrWatchdog.setWatch(false);
                        Log.i(TAG, "restore ok, sr watchdog turned off");
                        SrBridge.appendExternal(ctx, "[SR清除] 已同步关闭设置页「仪表 SR」看门狗（脚本已删，无需再探测）");
                        /* v2.2.30：清除成功后部署页状态必须跟着翻成「未部署」。
                         * 原来只写 lastResult，部署页那张状态卡靠 refreshDeployAsync 的 20s 节流刷新，
                         * 清完的这 20 秒里仍显示「已部署」，用户会以为没清掉、反复点移除。 */
                        sDeployedReal = Boolean.FALSE;
                        sDeployVerifyMsg = "未部署（仪表 SR 脚本已清除）";
                        sDeployCheckedAt = System.currentTimeMillis();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "restore crash: " + t);
                    lastResult = "{\"ok\":false,\"stage\":\"CRASH\",\"message\":\""
                            + SrChejiDeployer.jsonEsc(String.valueOf(t)) + "\"}";
                } finally {
                    running = false;
                }
            }
        }, "sr-cheji-restore").start();
        return "{\"ok\":true,\"accepted\":true,\"msg\":\"SR 链路移除已启动\"}";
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
                            ctx, SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgFtpPort(ctx));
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
