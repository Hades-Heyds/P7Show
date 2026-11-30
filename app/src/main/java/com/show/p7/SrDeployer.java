package com.show.p7;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 仪表侧脚本包部署向导（技术文档 §5.1 / §5.2 / §5.4）。
 *
 * 七步流程：
 * ① 环境自检（ping / TCP 30510 / TCP 2221）；
 * ② 检查已部署（6 个脚本 md5 + p7boot.sh 内自启入口是否存在）；
 * ③ 投送脚本包（srparse.awk / srframe.sh / srstream.sh / srboot.sh / srbootinstall.sh / srwatch.sh）；
 * ④ 安装开机自启（RPC 执行 srbootinstall.sh，回执必须含 VERIFY: count=1）；
 * ⑤ 拉起推流（统一走 srboot.sh，复用其幂等与等 D-Bus 逻辑）；
 * ⑥ 启动车机侧接收服务；
 * ⑦ 15 s 内首帧判定。
 *
 * force=true 时忽略"已部署"判定，强制重投全部脚本并重跑自启安装。
 * 安全边界：绝不重写仪表 p7boot.sh（只由 srbootinstall.sh 原地追加一行），绝不上传 p7assist.new。
 */
public class SrDeployer {

    public static final String TAG = "SrDeployer";

    /**
     * 仪表侧部署目录候选（按序探测，第一个 mkdir + 哨兵 __TOK 通过者胜出）。
     * 30510 daemon 非 root 时 /data 下无法建子目录，故把最可能可写的 /data/local/tmp 放最前。
     */
    public static final String[] PROBE_CANDIDATES = {
            "/data/local/tmp/p7srprobe",
            "/data/local/tmp/p7assist/probe",
            "/tmp/p7srprobe",
            "/data/p7assist/probe"
    };
    /** 历史默认目录（仅作兜底值，实际部署目录由候选探测决定） */
    public static final String PROBE_DIR_DEFAULT = "/data/p7assist/probe";
    /** 本次部署实际选定的目录；探测成功后赋值，脚本投送 / exec / 日志 / 拉起全部引用它 */
    public static volatile String PROBE_DIR = PROBE_DIR_DEFAULT;
    /** 实际日志目录（随选定目录推导，供首帧失败时 tail 使用） */
    public static volatile String PROBE_LOG_DIR = "/data/p7assist/log";
    /** PROBE_DIR 是否已被证实可用（上次部署成功或本次探测通过），决定候选探测顺序 */
    private static volatile boolean probeDirConfirmed = false;
    /** 仪表侧开机引导脚本（只追加，不重写） */
    public static final String P7BOOT = "/data/p7assist/p7boot.sh";
    /** 内置脚本资源目录（assets 下） */
    public static final String ASSET_DIR = "sr_probe";
    /** 六个脚本，顺序即投送顺序 */
    public static final String[] FILES = {
            "srparse.awk", "srframe.sh", "srstream.sh",
            "srboot.sh", "srbootinstall.sh", "srwatch.sh"
    };
    /**
     * p7boot.sh 中自启入口的特征串（srbootinstall.sh 与这里必须一致）。
     * 改用不含目录的 "srboot.sh"：部署目录可能落在 /data/local/tmp，特征串不能再绑死 probe 路径。
     */
    public static final String AUTOSTART_MARK = "srboot.sh";
    /** base64 单块字符数：压小到 1200，规避仪表侧命令长度上限与单帧截断 */
    public static final int CHUNK_CHARS = 1200;
    /** 单文件投送失败后的整体重投次数（不含首次） */
    private static final int PUSH_RETRY = 2;
    /** 单块写入失败后的原块重发次数 */
    private static final int PUSH_CHUNK_RETRY = 2;
    /** 投送阶段 RPC 写保持时长（ms）：命令条数多，缩短以免部署总时长失控 */
    private static final int PUSH_HOLD_MS = 500;
    /** 投送阶段 RPC 读超时（ms） */
    private static final int PUSH_READ_TIMEOUT_MS = 8000;
    /** 探针类命令的空闲超时（ms）：800 ms 会在分片之间提前 break，导致 stdout 丢失被误判为无回包 */
    private static final int PROBE_IDLE_MS = 3000;
    /** 探针类命令的读总超时（ms） */
    private static final int PROBE_READ_TIMEOUT_MS = 15000;
    /** 探针类命令的写保持时长（ms） */
    private static final int PROBE_HOLD_MS = 500;
    /** 部署总超时兜底（ms），超时立即落失败结果，避免前端永久停在「部署中…」 */
    private static final long DEPLOY_TIMEOUT_MS = 120000L;
    /** 首帧判定超时 */
    public static final int FIRST_FRAME_TIMEOUT_MS = 15000;
    /** 自启安装 RPC 超时 */
    private static final int INSTALL_TIMEOUT_MS = 25000;
    /** 拉起（srboot.sh）RPC 超时 */
    private static final int BOOT_TIMEOUT_MS = 25000;

    public interface Progress {
        void onStep(String stage, String detail, boolean ok);
    }

    // ===================================================================================
    // 结果
    // ===================================================================================

    public static final class DeployResult {
        public boolean ok = false;
        public String message = "";
        public final List<String> steps = new ArrayList<String>();
        public long firstFrameWaitMs = -1L;
        public long totalMs = 0L;
        /** 本次部署实际使用的仪表侧目录（候选探测结果） */
        public String deployDir = "";

        void step(String s) {
            steps.add(s);
            Log.i(TAG, s);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(1024);
            sb.append('{');
            sb.append("\"ok\":").append(ok).append(',');
            sb.append("\"message\":\"").append(esc(message)).append("\",");
            sb.append("\"first_frame_wait_ms\":").append(firstFrameWaitMs).append(',');
            sb.append("\"total_ms\":").append(totalMs).append(',');
            sb.append("\"deploy_dir\":\"").append(esc(deployDir)).append("\",");
            sb.append("\"steps\":[");
            for (int i = 0; i < steps.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(esc(steps.get(i))).append('"');
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    // ===================================================================================
    // 主流程
    // ===================================================================================

    public static DeployResult deploy(Context ctx, String host, String peerIp, int port, Progress cb) {
        return deploy(ctx, host, peerIp, port, false, cb);
    }

    public static DeployResult deploy(Context ctx, String host, String peerIp, int port,
                                      boolean force, Progress cb) {
        long t0 = System.currentTimeMillis();
        final long deadline = t0 + DEPLOY_TIMEOUT_MS;
        DeployResult r = new DeployResult();
        logReset(ctx);   // 覆盖写 files/sr_deploy.log，并挂上 RPC trace
        String devHost = (host == null || host.isEmpty()) ? SrRpcClient.DEFAULT_HOST : host;
        String peer = (peerIp == null || peerIp.isEmpty()) ? "172.20.1.45" : peerIp;
        int listenPort = port <= 0 ? SrReceiverService.PORT : port;

        SrRuntime.init(ctx);
        report(r, cb, "probe", "部署开始" + (force ? "（force：强制重装）" : ""), true);

        // ---------- ① 环境自检 ----------
        boolean pingOk = SrRpcClient.pingHost(devHost, 2000);
        report(r, cb, "probe", "ping " + devHost + " → " + (pingOk ? "OK" : "FAIL"), pingOk);
        if (!pingOk) {
            // isReachable 在某些车机网络栈上会因 ICMP 被拦而误报，用 RPC 端口做二次确认
            boolean rpcPortQuick = SrRpcClient.probeTcp(devHost, SrRpcClient.RPC_PORT, 2000);
            if (!rpcPortQuick) {
                r.ok = false;
                r.message = "车机→仪表网络不通（ping 与 30510 均失败），请检查 " + devHost
                        + " 同网段连通性与仪表是否上电";
                r.totalMs = System.currentTimeMillis() - t0;
                return r;
            }
            report(r, cb, "probe", "ping 无回包但 30510 可连，按网络可用继续", true);
        }

        boolean rpcOk = SrRpcClient.probeTcp(devHost, SrRpcClient.RPC_PORT, 3000);
        report(r, cb, "probe", "TCP " + devHost + ":" + SrRpcClient.RPC_PORT + " → " + (rpcOk ? "OK" : "FAIL"), rpcOk);
        if (!rpcOk) {
            r.ok = false;
            r.message = "仪表命令通道 30510 不可连，p7assist daemon 未就绪";
            r.totalMs = System.currentTimeMillis() - t0;
            return r;
        }
        boolean ftpOk = SrRpcClient.probeTcp(devHost, SrRpcClient.FTP_PORT, 2000);
        report(r, cb, "probe", "TCP " + devHost + ":" + SrRpcClient.FTP_PORT + " → "
                + (ftpOk ? "OK" : "不可用（可选通道，忽略）"), true);

        // ---------- ② 定位既有部署目录（候选顺序里第一个含 srboot.sh 的） ----------
        locateExistingDir(devHost, r, cb);

        // ---------- ③ 检查已部署（6 脚本 md5 + 自启入口） ----------
        StringBuilder md5Line = new StringBuilder();
        int sameCount = 0;
        for (int i = 0; i < FILES.length; i++) {
            String name = FILES[i];
            String remote = remoteMd5(devHost, name);
            String local = assetMd5(ctx, name);
            boolean same = remote.length() > 0 && remote.equalsIgnoreCase(local);
            if (same) {
                sameCount++;
            }
            if (i > 0) {
                md5Line.append(", ");
            }
            md5Line.append(name).append(same ? "=一致" : (remote.isEmpty() ? "=缺失" : "=不一致"));
        }
        boolean scriptsSame = sameCount == FILES.length;
        report(r, cb, "check", "脚本 md5 比对（" + sameCount + "/" + FILES.length + "）：" + md5Line, true);

        int bootCnt = countAutostart(devHost);
        boolean autostartInstalled = bootCnt > 0;
        report(r, cb, "check", "自启入口检查：p7boot.sh 中 '" + AUTOSTART_MARK + "' 数量=" + bootCnt
                + (autostartInstalled ? "（已安装）" : "（未安装）"), true);

        boolean needPush = force || !scriptsSame || !autostartInstalled;

        // ---------- ③ 投送脚本包 ----------
        if (needPush) {
            if (System.currentTimeMillis() > deadline) {
                return timeoutResult(r, cb, t0, "push", "脚本投送（准备阶段）");
            }
            String dirErr = ensureProbeDir(devHost, r, cb);
            if (dirErr != null) {
                r.ok = false;
                r.message = "脚本投送失败：" + dirErr;
                report(r, cb, "push", r.message, false);
                r.totalMs = System.currentTimeMillis() - t0;
                return r;
            }
            for (int i = 0; i < FILES.length; i++) {
                String name = FILES[i];
                if (System.currentTimeMillis() > deadline) {
                    return timeoutResult(r, cb, t0, "push", "脚本投送（已完成 "
                            + i + "/" + FILES.length + "，正卡在 " + name + "）");
                }
                String err = pushOne(ctx, devHost, name, r, cb);
                if (err != null) {
                    r.ok = false;
                    r.message = "脚本投送失败：" + name + "：" + err;
                    report(r, cb, "push", r.message, false);
                    r.totalMs = System.currentTimeMillis() - t0;
                    return r;
                }
            }
        } else {
            report(r, cb, "push", "6 个脚本 md5 全部一致且自启已安装，跳过投送", true);
        }

        // ---------- ④ 安装开机自启（srbootinstall.sh，校验 VERIFY: count=1） ----------
        if (System.currentTimeMillis() > deadline) {
            return timeoutResult(r, cb, t0, "autostart", "开机自启安装");
        }
        String autostartNote = "";
        if (!force && autostartInstalled && scriptsSame) {
            report(r, cb, "autostart", "自启入口已存在（p7boot.sh 未被改写），跳过安装", true);
        } else {
            SrRpcClient.RpcResult inst = SrRpcClient.exec(devHost,
                    "sh " + PROBE_DIR + "/srbootinstall.sh", INSTALL_TIMEOUT_MS);
            String instOut = inst.output.trim().replace('\n', ' ');
            report(r, cb, "autostart", "执行 srbootinstall.sh → " + (inst.ok ? instOut : inst.error), inst.ok);
            boolean verified = inst.ok && inst.output.contains("VERIFY: count=1");
            if (!verified) {
                // 降级：自启写不进 p7boot.sh（无 root 或不在可写目录）不阻塞主链路，继续投送与首帧验证
                String manual = "echo 'sh " + PROBE_DIR + "/srboot.sh &' >> " + P7BOOT;
                autostartNote = "；自启动未安装（需 root 或手动固化），可手动执行：" + manual;
                logLine("WARN 自启动未安装：" + (inst.ok ? instOut : inst.error) + "；手动命令：" + manual);
                report(r, cb, "autostart", "自启动未安装（需 root 或手动固化），继续投送与首帧验证", false);
            } else {
                report(r, cb, "autostart", "自启入口安装成功并已校验（VERIFY: count=1）", true);
            }
        }

        // 脚本与自启均已就位：标记"已部署成功过"，此后失联自愈才生效
        SrRuntime.markDeployed(ctx, devHost);

        // ---------- ⑤ 拉起推流（统一走 srboot.sh） ----------
        if (System.currentTimeMillis() > deadline) {
            return timeoutResult(r, cb, t0, "start", "拉起推流");
        }
        int runningCount = countStreamProcess(devHost);
        report(r, cb, "start", "ps | grep -c '[s]rstream.sh' → " + runningCount, true);
        if (needPush && runningCount > 0) {
            // 脚本刚被更新，必须重启推流进程才能生效（否则旧进程还在跑旧逻辑）
            SrRpcClient.RpcResult kill = SrRpcClient.exec(devHost, "pkill -f [s]rstream.sh");
            report(r, cb, "start", "脚本已更新，终止旧 srstream.sh 进程 → " + (kill.ok ? "OK" : kill.error), kill.ok);
            sleepQuiet(800);
        }

        SrRpcClient.RpcResult bootRpc = SrRpcClient.exec(devHost,
                "sh " + PROBE_DIR + "/srboot.sh", BOOT_TIMEOUT_MS);
        sleepQuiet(1200);
        int afterStart = countStreamProcess(devHost);
        boolean streamAlive = afterStart > 0;
        report(r, cb, "start", "执行 srboot.sh（幂等拉起 + 等 D-Bus）→ "
                        + (bootRpc.ok ? "OK" : bootRpc.error)
                        + "；ps | grep -c '[s]rstream.sh' → " + afterStart
                        + (streamAlive ? "（进程存活 / 已在运行）" : "（无进程，继续等首帧）"),
                streamAlive);

        // ---------- ⑥ 启动车机侧接收服务 ----------
        boolean svcOk = startReceiverService(ctx);
        report(r, cb, "service", "启动 SrReceiverService → " + (svcOk ? "OK" : "FAIL"), svcOk);

        // ---------- ⑦ 首帧判定 ----------
        if (System.currentTimeMillis() > deadline) {
            return timeoutResult(r, cb, t0, "first-frame", "首帧判定");
        }
        long waitStart = System.currentTimeMillis();
        long firstFrameAt = -1L;
        while (System.currentTimeMillis() - waitStart < FIRST_FRAME_TIMEOUT_MS) {
            if (SrReceiverService.lastFrameMs() >= waitStart) {
                firstFrameAt = System.currentTimeMillis() - waitStart;
                break;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        r.firstFrameWaitMs = firstFrameAt;
        if (firstFrameAt >= 0) {
            report(r, cb, "first-frame", "首帧到达，用时 " + firstFrameAt + " ms → 部署成功", true);
            r.ok = true;
            r.message = "部署成功：部署目录 " + PROBE_DIR + "，6 脚本就位、端到端已出帧（用时 "
                    + firstFrameAt + " ms）" + autostartNote;
        } else {
            // 排障：读仪表侧推流日志与开机日志（路径随选定部署目录）
            SrRpcClient.RpcResult log = SrRpcClient.exec(devHost,
                    "tail -3 " + PROBE_LOG_DIR + "/srstream.out 2>/dev/null");
            String logOut = log.output.trim().replace('\n', ' ');
            SrRpcClient.RpcResult blog = SrRpcClient.exec(devHost,
                    "tail -5 " + PROBE_LOG_DIR + "/boot.log 2>/dev/null");
            String blogOut = blog.output.trim().replace('\n', ' ');
            report(r, cb, "first-frame", "15 s 内未收到首帧；srstream.out 尾部：" + logOut
                    + "；boot.log 尾部：" + blogOut, false);
            r.ok = false;
            if (!bootRpc.ok) {
                r.message = "srboot.sh 执行失败（" + bootRpc.error + "），15 s 内未收到首帧";
            } else if (!streamAlive) {
                r.message = "srboot.sh 已下发但仪表侧无 srstream.sh 进程（可能 /tmp/dbus_env 未就绪或脚本权限异常），"
                        + "15 s 内未收到首帧，请查看仪表 " + PROBE_LOG_DIR + "/boot.log";
            } else {
                r.message = "仪表侧 srstream.sh 已存活但 15 s 内未收到首帧，"
                        + "请检查 172.20.1.45:7000 连通性与 gdbus 出帧情况（见 "
                        + PROBE_LOG_DIR + "/srstream.out）";
            }
            r.message = r.message + autostartNote;
        }
        r.totalMs = System.currentTimeMillis() - t0;
        return r;
    }

    // ===================================================================================
    // 单个脚本投送
    // ===================================================================================

    // ===================================================================================
    // 部署日志（files/sr_deploy.log，单次部署覆盖写）
    // ===================================================================================

    private static volatile java.io.File logFile = null;

    private static String stamp() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS",
                java.util.Locale.US);
        return f.format(new java.util.Date());
    }

    /** 开始新一轮部署日志：覆盖写，并挂上 RPC 追踪 */
    public static void logReset(Context ctx) {
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "sr_deploy.log");
            logFile = f;
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false);
            fos.write((stamp() + " === 部署开始（日志覆盖写）===\n").getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Throwable t) {
            logFile = null;
        }
        SrRpcClient.setTrace(new SrRpcClient.Trace() {
            @Override
            public void onRpc(String cmd, SrRpcClient.RpcResult x) {
                String c = cmd == null ? "" : cmd.replace('\r', ' ').replace('\n', ' ');
                if (c.length() > 160) c = c.substring(0, 160) + "…";
                logLine("RPC  " + c);
                logLine("     → " + (x == null ? "null" : x.brief())
                        + (x == null || x.rawHead.isEmpty() ? "" : "  rawHead=" + x.rawHead));
            }
        });
    }

    public static void logLine(String line) {
        java.io.File f = logFile;
        if (f == null) return;
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            fos.write((stamp() + " " + line + "\n").getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Throwable ignore) {
        }
    }

    /** 读取部署日志（供界面「查看日志」展示），最多 200 KB */
    public static String readLog(Context ctx) {
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "sr_deploy.log");
            if (!f.exists()) return "（暂无日志：部署尚未执行）";
            long len = f.length();
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(len, 204800)];
            int off = 0;
            while (off < buf.length) {
                int n = fis.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            fis.close();
            String txt = new String(buf, 0, off, "UTF-8");
            return len > buf.length ? ("（仅显示末尾 200 KB）\n" + txt) : txt;
        } catch (Throwable t) {
            return "读取日志失败：" + t;
        }
    }

    // ===================================================================================
    // 探针：命令执行 + 原始回包落日志
    // ===================================================================================

    private static SrRpcClient.RpcResult runProbe(String host, String cmd) {
        SrRpcClient.RpcResult x = SrRpcClient.exec(host, cmd, PROBE_READ_TIMEOUT_MS,
                PROBE_HOLD_MS, PROBE_IDLE_MS);
        return x;
    }

    /** 有回包但 stdout 解析为空：说明不是权限问题，而是回包解析/超时问题 */
    private static boolean noReply(SrRpcClient.RpcResult x) {
        return x.ok && x.output.trim().isEmpty();
    }

    /** 回包描述，用于失败文案与日志 */
    private static String describe(SrRpcClient.RpcResult x) {
        if (!x.ok) return "通道失败：" + oneLine(x.error);
        if (x.output.trim().isEmpty()) {
            return "命令无回包（30510），原始回包 " + x.rawLen + " 字节："
                    + oneLine(x.rawHead.isEmpty() ? "(空)" : x.rawHead);
        }
        return oneLine(x.output);
    }

    /** 诊断结论单行摘要（uid / 只读 / 剩余空间）；候选全部不可写时必须原样压进失败提示 */
    private static volatile String diagSummary = "";

    /**
     * 探测前诊断：id（uid）/ mount /data（ro 还是 rw）/ df -k /data（剩余空间）/ ls -ld /data/p7assist。
     * 每条原始回包写日志并上报界面，结论压成一行存入 diagSummary。
     */
    private static void diagProbeDir(String host, DeployResult r, Progress cb) {
        logLine("---- 诊断开始 ----");

        // ① id：判断当前 daemon 是否 root
        SrRpcClient.RpcResult idr = runProbe(host, "id 2>&1");
        String uidLine = idr.output.trim();
        logLine("DIAG id  →  " + idr.brief() + (uidLine.isEmpty() ? "" : "  out=" + oneLine(uidLine)));
        report(r, cb, "diag", "id → " + oneLine(uidLine.isEmpty() ? describe(idr) : uidLine), idr.ok);

        // ② mount /data：判断是否只读挂载
        SrRpcClient.RpcResult mnt = runProbe(host, "mount 2>/dev/null | grep -E \" /data \" 2>&1");
        String mountLine = mnt.output.trim();
        logLine("DIAG mount | grep -E \" /data \"  →  " + mnt.brief()
                + (mountLine.isEmpty() ? "" : "  out=" + oneLine(mountLine)));
        report(r, cb, "diag", "mount /data → " + oneLine(mountLine.isEmpty() ? describe(mnt) : mountLine), mnt.ok);

        // ③ df -k /data：判断是否空间不足
        SrRpcClient.RpcResult dfr = runProbe(host, "df -k /data 2>/dev/null | tail -1 2>&1");
        String dfLine = dfr.output.trim();
        logLine("DIAG df -k /data | tail -1  →  " + dfr.brief()
                + (dfLine.isEmpty() ? "" : "  out=" + oneLine(dfLine)));
        report(r, cb, "diag", "df /data → " + oneLine(dfLine.isEmpty() ? describe(dfr) : dfLine), dfr.ok);

        // ④ ls -ld /data/p7assist：看 daemon 目录属主与权限
        SrRpcClient.RpcResult p7 = runProbe(host, "ls -ld /data/p7assist 2>&1");
        String p7Line = p7.output.trim();
        logLine("DIAG ls -ld /data/p7assist  →  " + p7.brief()
                + (p7Line.isEmpty() ? "" : "  out=" + oneLine(p7Line)));
        report(r, cb, "diag", "ls -ld /data/p7assist → " + oneLine(p7Line.isEmpty() ? describe(p7) : p7Line), p7.ok);

        // ---------- 结论：三项压成一行 ----------
        String uidTok = "uid=未知";
        java.util.regex.Matcher um = java.util.regex.Pattern.compile("uid=(\\d+)").matcher(uidLine);
        if (um.find()) {
            uidTok = um.group(1).equals("0") ? "uid=0(root)" : "uid=" + um.group(1) + "(非root)";
        }
        String roTok;
        if (mountLine.isEmpty()) {
            roTok = "/data 挂载未知";
        } else {
            String low = mountLine.toLowerCase();
            boolean ro = low.contains(" ro,") || low.contains("(ro") || low.contains(" ro)");
            roTok = ro ? "/data ro(只读)" : "/data rw";
        }
        String freeTok = "剩余未知";
        if (!dfLine.isEmpty()) {
            String[] cols = dfLine.trim().split("\\s+");
            if (cols.length >= 4) freeTok = "剩余 " + cols[3] + "K";
        }
        String p7Tok = p7Line.isEmpty() ? "/data/p7assist 未知"
                : (p7Line.contains("No such") ? "/data/p7assist 不存在" : "/data/p7assist " + oneLine(p7Line));
        diagSummary = uidTok + "，" + roTok + "，" + freeTok;
        logLine("DIAG 结论：" + diagSummary + "；" + p7Tok);
        logLine("---- 诊断结束 ----");
    }

    /** 候选目录对应的日志目录：统一放在候选目录下的 log 子目录（脚本侧同样按自身目录推导，保证双边一致） */
    private static String logDirFor(String dir) {
        return dir.endsWith("/") ? dir + "log" : dir + "/log";
    }

    /**
     * 单个候选目录探测：mkdir -p → 写哨兵文件 → cat 回读，必须显式见到 __TOK 才算可用。
     * 回包丢失时用 ls 复核（避免把「无回包」误判成不可写）。
     */
    private static boolean tryCandidateDir(String host, String dir, DeployResult r, Progress cb,
                                           int idx, int total) {
        SrRpcClient.RpcResult mk = runProbe(host,
                "mkdir -p " + dir + " 2>&1 && echo __MKOK || echo __MKFAIL");
        boolean mkOk = mk.ok && mk.output.contains("__MKOK");
        if (!mkOk && noReply(mk)) {
            SrRpcClient.RpcResult ls = runProbe(host, "ls -ld " + dir + " 2>&1");
            mkOk = ls.ok && ls.output.contains(dir) && ls.output.trim().startsWith("d");
        }
        logLine("CAND[" + idx + "/" + total + "] mkdir -p " + dir + "  →  "
                + (mkOk ? "__MKOK" : mk.brief()));
        if (!mkOk) {
            report(r, cb, "push", "候选 " + idx + "/" + total + "：" + dir
                    + " → 目录创建失败（" + describe(mk) + "）", false);
            return false;
        }

        // 哨兵：写入 + 回读，必须显式见到 __TOK
        String tok = dir + "/.p7probe_tok";
        SrRpcClient.RpcResult tp = runProbe(host,
                "echo __TOK > " + tok + " 2>&1 && cat " + tok + " 2>&1");
        boolean tokOk = tp.ok && tp.output.contains("__TOK");
        if (!tokOk && noReply(tp)) {
            SrRpcClient.RpcResult ls = runProbe(host, "ls -l " + tok + " 2>&1");
            tokOk = ls.ok && ls.output.contains(".p7probe_tok");
        }
        logLine("CAND[" + idx + "/" + total + "] 哨兵 " + tok + "  →  "
                + (tokOk ? "__TOK" : tp.brief()));
        runProbe(host, "rm -f " + tok + " 2>&1");
        report(r, cb, "push", "候选 " + idx + "/" + total + "：" + dir + " → "
                + (tokOk ? "可写（__TOK）" : "不可写（" + describe(tp) + "）"), tokOk);
        return tokOk;
    }

    /**
     * 一次 RPC 定位「已部署过的目录」：按候选顺序找第一个含 srboot.sh 的目录，
     * 命中即绑定并标记为已证实可用，避免每次部署都因 md5 比对打错目录而全量重投。
     */
    private static void locateExistingDir(String host, DeployResult r, Progress cb) {
        StringBuilder sh = new StringBuilder("for d in");
        for (int i = 0; i < PROBE_CANDIDATES.length; i++) {
            sh.append(' ').append(PROBE_CANDIDATES[i]);
        }
        sh.append("; do if [ -f \"$d/srboot.sh\" ]; then echo \"FOUND:$d\"; break; fi; done 2>/dev/null");
        SrRpcClient.RpcResult x = runProbe(host, sh.toString());
        String out = x.output;
        int at = out.indexOf("FOUND:");
        if (at >= 0) {
            String dir = out.substring(at + 6).trim();
            int nl = dir.indexOf('\n');
            if (nl >= 0) dir = dir.substring(0, nl).trim();
            if (dir.length() > 0) {
                PROBE_DIR = dir;
                PROBE_LOG_DIR = logDirFor(dir);
                probeDirConfirmed = true;
                logLine("LOCATE 已有部署目录：" + dir);
                report(r, cb, "check", "已有部署目录：" + dir, true);
                return;
            }
        }
        logLine("LOCATE 未发现已有部署目录（" + x.brief() + "），将按候选顺序新建");
    }

    /**
     * 投送前准备：诊断 → 逐个候选 mkdir -p + 哨兵 __TOK → 第一个可用者选定为本次部署目录。
     * 不再硬写 /data/p7assist/probe（非 root daemon 在 /data 下无法建子目录），
     * 选定后 PROBE_DIR / PROBE_LOG_DIR 全链路动态引用。
     *
     * @return null 表示已选定可用目录；否则为可直接展示的失败原因（含三项诊断结论）
     */
    private static String ensureProbeDir(String host, DeployResult r, Progress cb) {
        diagProbeDir(host, r, cb);

        // 候选顺序：已被证实可用的目录优先（上次部署成功过），其余严格按 PROBE_CANDIDATES 原序
        List<String> order = new ArrayList<String>();
        if (probeDirConfirmed && PROBE_DIR != null && PROBE_DIR.length() > 0) {
            order.add(PROBE_DIR);
        }
        for (int i = 0; i < PROBE_CANDIDATES.length; i++) {
            if (!order.contains(PROBE_CANDIDATES[i])) {
                order.add(PROBE_CANDIDATES[i]);
            }
        }
        logLine("候选目录顺序：" + joinPath(order));

        for (int i = 0; i < order.size(); i++) {
            String cand = order.get(i);
            if (tryCandidateDir(host, cand, r, cb, i + 1, order.size())) {
                PROBE_DIR = cand;
                PROBE_LOG_DIR = logDirFor(cand);
                probeDirConfirmed = true;
                r.deployDir = cand;
                logLine("OK 部署目录选定：" + cand + "（日志目录 " + PROBE_LOG_DIR + "）");
                report(r, cb, "push", "部署目录：" + cand + "（日志 " + PROBE_LOG_DIR + "）", true);
                return null;
            }
        }

        // ---------- 全部候选不可用：把三项诊断结论压成一行 ----------
        r.deployDir = "";
        String msg = "全部候选不可写：" + (diagSummary.isEmpty() ? "诊断无回包" : diagSummary)
                + "；已尝试 " + order.size() + " 个候选：" + joinPath(order)
                + "。请确认仪表 30510 daemon 是否以 root 运行，或换用可写目录（/data/local/tmp）";
        logLine("FAIL " + msg);
        report(r, cb, "push", msg, false);
        return msg;
    }

    /** 用 " / " 连接候选路径，便于日志与界面一行展示 */
    private static String joinPath(List<String> xs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(xs.get(i));
        }
        return sb.toString();
    }

    /**
     * 单个脚本投送：base64 无换行分块写入 → 逐块长度校验 → 解码 → chmod 755 → sha256/md5 校验。
     * 任一步失败按块重发，整体失败重投最多 PUSH_RETRY 次。
     *
     * @return null 表示成功；否则为精准失败原因（文件/块号/原因）
     */
    private static String pushOne(Context ctx, String host, String name, DeployResult r, Progress cb) {
        byte[] data = readAsset(ctx, name);
        if (data == null || data.length == 0) {
            report(r, cb, "push", "读取内置资源失败：" + name, false);
            return "读取内置资源失败（assets/" + ASSET_DIR + "/" + name + "）";
        }
        String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
        String target = PROBE_DIR + "/" + name;
        String b64Path = target + ".b64";
        String localSha = SrRpcClient.sha256Hex(data);
        String localMd5 = SrRpcClient.md5Hex(data);
        int total = b64.length();
        int chunkCount = (total + CHUNK_CHARS - 1) / CHUNK_CHARS;
        String lastErr = "未知原因";

        for (int attempt = 0; attempt <= PUSH_RETRY; attempt++) {
            if (attempt > 0) {
                report(r, cb, "push", name + " 第 " + attempt + " 次重投（上次失败：" + lastErr + "）", false);
                sleepQuiet(300);
            }
            SrRpcClient.exec(host, "rm -f " + b64Path + " 2>&1", PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);

            int idx = 0;
            int chunkNo = 0;
            boolean writeOk = true;
            int expectLen = 0;
            while (idx < total) {
                int end = Math.min(idx + CHUNK_CHARS, total);
                String chunk = b64.substring(idx, end);
                chunkNo++;
                int want = end;
                // 单引号包裹（base64 字符集不含单引号），并用 __WFAIL 让写入失败可见（exec 只按有无回包判 ok）
                String writeCmd = "printf %s '" + chunk + "' >> " + b64Path + " 2>&1 || echo __WFAIL";
                SrRpcClient.RpcResult w = SrRpcClient.exec(host, writeCmd, PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
                if (!w.ok || w.output.contains("__WFAIL")) {
                    writeOk = false;
                    lastErr = "第 " + chunkNo + "/" + chunkCount + " 块写入失败（"
                            + (w.ok ? oneLine(w.output) : w.error) + "）";
                    break;
                }
                int real = remoteFileSize(host, b64Path);
                if (real != want) {
                    // 长度不符（命令被截断/部分写入）：截断回本块之前再重发，最多 PUSH_CHUNK_RETRY 次
                    boolean fixed = false;
                    for (int retry = 0; retry < PUSH_CHUNK_RETRY && !fixed; retry++) {
                        SrRpcClient.exec(host, "head -c " + expectLen + " " + b64Path + " > " + b64Path
                                + ".t 2>/dev/null && mv -f " + b64Path + ".t " + b64Path,
                                PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
                        SrRpcClient.RpcResult rw = SrRpcClient.exec(host, writeCmd,
                                PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
                        if (!rw.ok || rw.output.contains("__WFAIL")) {
                            continue;
                        }
                        if (remoteFileSize(host, b64Path) == want) {
                            fixed = true;
                        }
                    }
                    if (!fixed) {
                        writeOk = false;
                        lastErr = "第 " + chunkNo + "/" + chunkCount + " 块长度校验不符（期望 " + want
                                + " B，实际 " + remoteFileSize(host, b64Path) + " B），重发 "
                                + PUSH_CHUNK_RETRY + " 次仍不符";
                        break;
                    }
                }
                expectLen = want;
                idx = end;
            }
            if (!writeOk) {
                continue;
            }

            // 解码 + 权限（显式哨兵，不依赖 $(...) 命令替换）
            SrRpcClient.RpcResult dec = SrRpcClient.exec(host,
                    "base64 -d " + b64Path + " > " + target + " 2>/dev/null || echo __DFAIL",
                    PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
            if (!dec.ok || dec.output.contains("__DFAIL")) {
                lastErr = "base64 解码失败（" + chunkCount + " 块 / " + total + " 字符）："
                        + oneLine(dec.ok ? dec.output : dec.error);
                continue;
            }
            SrRpcClient.exec(host, "chmod 755 " + target + " 2>&1 || echo __CFAIL",
                    PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);

            // 落盘校验：sha256 优先，不可用时回退 md5（避免只依赖单条工具的可用性）
            String rSha = remoteHash(host, target, "sha256sum", 64);
            String rMd5 = remoteHash(host, target, "md5sum", 32);
            boolean same = (rSha.length() > 0 && rSha.equalsIgnoreCase(localSha))
                    || (rSha.length() == 0 && rMd5.length() > 0 && rMd5.equalsIgnoreCase(localMd5));
            if (same) {
                SrRpcClient.exec(host, "rm -f " + b64Path + " 2>&1", PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
                report(r, cb, "push", name + " 投送完成（" + chunkCount + " 块 / " + data.length
                        + " B）sha256 仪表=" + (rSha.length() > 0 ? rSha : "(不可用)")
                        + " 内置=" + localSha + " → 一致", true);
                return null;
            }
            lastErr = "内容校验不符（sha256 仪表=" + (rSha.length() > 0 ? rSha : "(不可用)")
                    + " 内置=" + localSha + "；md5 仪表=" + (rMd5.length() > 0 ? rMd5 : "(不可用)")
                    + " 内置=" + localMd5 + "）";
        }

        report(r, cb, "push", name + " 投送失败，已重投 " + PUSH_RETRY + " 次：" + lastErr, false);
        return lastErr + "；已重投 " + PUSH_RETRY + " 次";
    }

    /** 仪表侧文件字节数；取不到返回 -1 */
    private static int remoteFileSize(String host, String path) {
        SrRpcClient.RpcResult res = SrRpcClient.exec(host,
                "wc -c < " + path + " 2>/dev/null", PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
        return res.ok ? parseCount(res.output) : -1;
    }

    /** 仪表侧哈希（cut 定长截取，避免 awk $1 与引号在传输层被误解）；取不到返回空串 */
    private static String remoteHash(String host, String path, String tool, int hexLen) {
        SrRpcClient.RpcResult res = SrRpcClient.exec(host,
                tool + " " + path + " 2>/dev/null | cut -c1-" + hexLen,
                PUSH_READ_TIMEOUT_MS, PUSH_HOLD_MS, PROBE_IDLE_MS);
        String out = res.ok ? res.output.trim() : "";
        return out.matches("[0-9a-fA-F]{" + hexLen + "}") ? out : "";
    }

    /** 部署总超时兜底：落失败结果并明确卡在哪一阶段 */
    private static DeployResult timeoutResult(DeployResult r, Progress cb, long t0,
                                              String stage, String where) {
        r.ok = false;
        r.message = "部署超时（" + (DEPLOY_TIMEOUT_MS / 1000) + " s）：卡在「" + where
                + "」（阶段 " + stage + "），已耗时 " + (System.currentTimeMillis() - t0)
                + " ms；请检查车机与仪表间 30510 通道是否稳定后重试";
        report(r, cb, stage, r.message, false);
        r.totalMs = System.currentTimeMillis() - t0;
        return r;
    }

    /** 压成单行并限长，便于放进 steps 与前端提示 */
    private static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > 160 ? t.substring(0, 160) + "…" : t;
    }


    // ===================================================================================
    // 仪表侧查询
    // ===================================================================================

    private static String remoteMd5(String host, String name) {
        return remoteHash(host, PROBE_DIR + "/" + name, "md5sum", 32);
    }

    /** p7boot.sh 中自启入口出现次数 */
    public static int countAutostart(String host) {
        SrRpcClient.RpcResult res = SrRpcClient.exec(host,
                "grep -c " + AUTOSTART_MARK + " " + P7BOOT + " 2>/dev/null");
        return parseCount(res.ok ? res.output : "");
    }

    /** 仪表侧 srstream.sh 进程数 */
    public static int countStreamProcess(String host) {
        SrRpcClient.RpcResult res = SrRpcClient.exec(host,
                "ps 2>/dev/null | grep srstream.sh | grep -v grep | wc -l");
        return parseCount(res.ok ? res.output : "");
    }

    /** 从 grep -c 输出里取最后一个整数 */
    static int parseCount(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        String[] lines = text.trim().split("\\s+");
        for (int i = lines.length - 1; i >= 0; i--) {
            try {
                return Integer.parseInt(lines[i].trim());
            } catch (NumberFormatException ignore) {
                // 继续往前找
            }
        }
        return 0;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean startReceiverService(Context ctx) {
        try {
            Intent it = new Intent(ctx, SrReceiverService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(it);
            } else {
                ctx.startService(it);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startReceiverService failed: " + t);
            return false;
        }
    }

    // ===================================================================================
    // 内置资源
    // ===================================================================================

    static byte[] readAsset(Context ctx, String name) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_DIR + "/" + name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "readAsset " + name + " failed: " + t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    public static String assetMd5(Context ctx, String name) {
        byte[] data = readAsset(ctx, name);
        return data == null ? "" : SrRpcClient.md5Hex(data);
    }

    // ===================================================================================
    // 工具
    // ===================================================================================

    private static void report(DeployResult r, Progress cb, String stage, String detail, boolean ok) {
        r.step("[" + stage + "] " + detail);
        if (cb != null) {
            try {
                cb.onStep(stage, detail, ok);
            } catch (Throwable t) {
                Log.w(TAG, "progress callback error: " + t);
            }
        }
    }

    static String esc(String s) {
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
                    sb.append(c);
            }
        }
        return sb.toString();
    }
}
