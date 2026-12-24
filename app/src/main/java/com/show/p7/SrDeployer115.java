package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * SR 链路部署器 v1.10.115（车友方案移植）。
 *
 * <p>来源：车友 {@code SRViewer_v1.10.115} 的 {@code 07_部署链路_SrDeployer.java}，
 * 按 P7Show 既有基础设施（{@link FtpChannel} 投送 + {@link MeterRpc} 30510 短命令）重写。</p>
 *
 * <p>与旧 {@link SrChejiDeployer} 的差别（也就是这次替换要解决的四件事）：</p>
 * <ol>
 *   <li>投送 12 件全量脚本（含 srkill.sh / srstop.sh / srfwd 二进制），不再只投 srfwd 一件；</li>
 *   <li>FTP 走 {@code {PASV,PORT} × {配置账号, root/""}} 组合重试，每组新建连接并做
 *       {@code sr/.wtest} 写读删校验；</li>
 *   <li>每个文件投送后立刻 RETR 回读比对字节并逐件统计不一致数（不中途 abort），
 *       末尾再逐件 {@code SIZE>0} 复核，有不一致才失败；</li>
 *   <li>停旧进程走专用 srkill.sh；拉起走 30510 {@code sh /data/sr/srboot.sh [mode] &}，
 *       帧状态以最近一帧 6s 新鲜度为准（{@link SrReceiverService#waitForFrames(long)}），
 *       还原走 srbootuninstall.sh + srstop.sh，并以结果文件里的 SRSTOP_DONE 作为复查证据。</li>
 * </ol>
 *
 * <p>通道优先级：30510 直连（免重启生效）→ 无通道时只投送不拉起，等 30510 可达后由用户点「立即拉起」。
 * <p>R4：绝不布置仪表开机自启（不写 rc.local / p7boot.sh / 不调用 srbootinstall.sh），
 * 仪表侧拉起只有一条路径 —— App 经 30510 执行 {@code sh /data/sr/srboot.sh &}。
 * 本地 adb 兜底在 P7Show 里由 {@link AdbClient} 承担，但其连接目标是车机 8020，
 * 不能代替仪表 shell 执行 srboot，故这里不使用，只在结论里如实说明。</p>
 */
public final class SrDeployer115 {

    private static final String TAG = "SrDeployer115";

    /** 仪表侧落盘目录（shell 视角） */
    public static final String SHELL_DIR = "/data/sr";
    /** 仪表侧落盘目录（FTP 视角，FTP 根 = /data） */
    public static final String FTP_DIR = "sr";
    /** APK 资产目录 */
    public static final String ASSET_DIR = "sr_probe";

    /**
     * 投送清单：12 件（11 脚本 + 1 二进制），与仪表侧 p7setup.sh 的 SR_REQ 集合逐字一致。
     * v2.2.31-sr-port：剔除 srbootinstall.sh —— 该件是「写仪表开机自启」的安装器，
     * 按用户决策 R4（绝不布置仪表开机自启）不再投送；仪表侧拉起只走经 30510 的
     * "sh /data/sr/srboot.sh &"。历史遗留的 srbootinstall.sh 由 p7setup.sh 清理口径擦除。
     */
    public static final String[] SCRIPTS = {
            "srboot.sh", "srbootuninstall.sh", "srwatch.sh",
            "srfwd.sh", "srstream.sh", "srframe.sh", "srparse.awk",
            "srmon.sh", "srmon.awk", "srstop.sh", "srkill.sh",
            "srfwd"
    };

    /** ELF 二进制，严禁做 CRLF 归一 */
    private static final String BIN_SRFWD = "srfwd";

    /**
     * 拉起仪表侧取数：经 30510 下发 {@code sh /data/sr/srboot.sh [mode] &}。
     *
     * <p>v2.3.0beta10：30510 短命令硬约束 ≤ 40 字节，旧实现用 {@code SR_MODE=xxx } 前缀 +
     * {@code >/dev/null 2>&1 &} 拼出 52~55 字节命令，违反约束（长命令会被截断/不执行，
     * 显式档位因此形同失效）。现在模式改走 srboot.sh 位置参数（auto 时 23B，最长 stream 30B），
     * srboot.sh 入口自行 setsid 并把输出重定向到 /dev/null，不再需要命令行重定向。</p>
     */
    public static String bootCmd(String mode) {
        String m = mode == null ? "" : mode.trim().toLowerCase();
        boolean explicit = "fwd".equals(m) || "mon".equals(m) || "stream".equals(m);
        return "sh " + SHELL_DIR + "/srboot.sh" + (explicit ? " " + m : "") + " &";
    }

    /** 仪表侧统一控制脚本（p7setup.sh）相对 FTP 根的路径与资产路径 */
    public static final String P7SETUP_FTP = "p7assist/p7setup.sh";
    public static final String P7SETUP_ASSET = "link/p7setup.sh";

    public static final String PORT_FILE = "port";
    /** srmon 开关：文件存在即按 mon 模式取数。R3 起默认不写，由前端勾选决定 */
    public static final String MON_FLAG = "srmon.on";
    /** 取数模式文件：srboot.sh 落盘 fwd/mon/stream，状态页与自检读同一份 */
    public static final String MODE_FILE = "mode";
    /** 模式 auto：不下发 SR_MODE，交仪表侧按 fwd → mon → stream 自动判定 */
    public static final String MODE_AUTO = "auto";
    public static final String RESTORE_RESULT = "/data/.sr_restore_result";

    public static final int RECV_PORT_DEF = 7000;
    public static final int RPC_PORT = 30510;

    /* 仪表连接参数：由 SrChejiDeployer 在 deploy 前按前端配置注入，
     * 默认值即仪表出厂口径（172.20.1.40:2221 / p7assist@xpeng / PASV）。 */
    public static volatile int ftpPort = FtpChannel.DEFAULT_PORT;
    public static volatile String ftpUser = FtpChannel.DEFAULT_USER;
    public static volatile String ftpPass = FtpChannel.DEFAULT_PASS;
    public static volatile boolean ftpPasv = true;
    public static final int FTP_OPEN_TIMEOUT_MS = 8000;
    public static final int FTP_DATA_TIMEOUT_MS = 20000;
    /** 拉起后等待帧的总时长（对齐 SRViewer SrDeployer.waitForFrames(25000L)） */
    public static final long WAIT_FRAME_MS = 25000L;
    /** 帧新鲜阈值：最近一帧距今 &lt; 6000ms 视为新鲜（对齐 SRViewer） */
    public static final long FRAME_FRESH_MS = 6000L;
    public static final long RESTORE_TIMEOUT_MS = 40000L;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private SrDeployer115() {
    }

    /* ================= 结果与回调 ================= */

    public interface Sink {
        void log(String msg);
    }

    public static class Result {
        public boolean ok;
        public String stage = "";
        public String channel = "";
        public final List<String> steps = new ArrayList<String>();
        public final List<String> errors = new ArrayList<String>();
        public final List<String> warnings = new ArrayList<String>();
        public String conclusion = "";
        public long t0 = System.currentTimeMillis();
        public int fileOk;
        public int fileTotal = SCRIPTS.length;
        public int verifyBad;
        /** 拉起命令是否成功下发（30510 可用且拿到完整回帧，含重试一次）。 */
        public boolean launched;
        /** 25s 内是否确认收到新鲜帧（最近一帧距今 < 6s）。 */
        public boolean frameFresh;
        /** 最近一帧距今毫秒数；无帧为 {@link Long#MAX_VALUE}。 */
        public long frameAgeMs = Long.MAX_VALUE;
        /** 兼容旧字段：已确认在收帧（= frameFresh）。 */
        public boolean pulled;
        /** 对齐 SRViewer Result.needReboot：未确认帧新鲜时为 true；ok 仍可为 true。 */
        public boolean needReboot;
        /** 本次成功通道的数据模式（PASV/PORT）与账号。 */
        public String ftpMode = "";
        public String ftpAccount = "";

        public void step(String name, String detail, boolean stepOk) {
            steps.add((stepOk ? "[OK] " : "[FAIL] ") + name
                    + (detail == null || detail.isEmpty() ? "" : " — " + detail));
            if (!stepOk) {
                ok = false;
                errors.add(name + ":" + detail);
            }
        }

        /** 非致命告警：只记录，不影响 ok（P7Show 扩展项失败不阻断 SR 部署）。 */
        public void warn(String name, String detail) {
            String line = name + (detail == null || detail.isEmpty() ? "" : " — " + detail);
            warnings.add(line);
            steps.add("[WARN] " + line);
        }

        public long costMs() {
            return System.currentTimeMillis() - t0;
        }
    }

    /* ================= 1. 部署 ================= */

    /** 兼容旧调用：默认口径（不写 srmon.on、模式自动判定） */
    public static Result deploy(Context ctx, String host, int peerPort, Sink cb) {
        return deploy(ctx, host, peerPort, false, MODE_AUTO, cb);
    }

    /**
     * 部署 SR 链路（v1.10.115 对齐版）：
     * <ol>
     *   <li>FTP 按 {@code {PASV,PORT} × {配置账号, root/""}} 逐组合登录并验证 {@code sr}、
     *       {@code sr/log} 可建、{@code sr/.wtest} 写读删一致；</li>
     *   <li>扩展项：投送 p7setup.sh（失败只告警，不阻断 SR 部署）；30510 可用时预建目录、
     *       投 srkill.sh 并停旧进程；</li>
     *   <li>12 件逐件 delete → put → SITE CHMOD 493(755) → get 比对，统计不一致数；</li>
     *   <li>写 {@code sr/port}（纯数字无换行）并回读校验；srmon.on 按勾选写入或删除历史文件；</li>
     *   <li>有不一致即失败；否则 30510 可用时下发 {@code bootCmd}（检查回包/熔断，失败 3s 后重试一次）；</li>
     *   <li>拉起后 {@code waitForFrames(25000)}：最近一帧 &lt; 6s 为新鲜；无帧仍 ok=true 仅提示且 needReboot=true；</li>
     *   <li>末尾逐件 {@code SIZE>0} 复核；任一缺失即失败。</li>
     * </ol>
     *
     * @param peerPort 车机侧接收端口，写入仪表 /data/sr/port
     * @param srmonOn  是否写 srmon.on（R3：默认 false，由前端勾选决定）
     * @param srMode   fwd / mon / stream / auto（auto = 不下发，交仪表侧判定）
     */
    public static Result deploy(Context ctx, String host, int peerPort,
                                boolean srmonOn, String srMode, Sink cb) {
        Result r = new Result();
        r.ok = true;
        r.stage = "DEPLOY";
        FtpChannel ftp = null;
        try {
            LinkCmd.setHost(host);
            String shell = shellAlive(host) ? "30510" : "";
            r.channel = shell.isEmpty() ? "FTP-only" : shell;
            String shownUser = normalizeUser(ftpUser);
            log(cb, r, "仪表 FTP：" + host + ":" + ftpPort + "（账号 " + shownUser + "）");
            log(cb, r, "执行通道：" + (shell.isEmpty()
                    ? "30510 不可用 —— 本次只投送脚本，不拉起；待 30510 可达后点「立即拉起」"
                    : "30510 直连可用"));

            /* ① FTP 连接：{PASV,PORT} × {配置账号, root/""} 组合重试（对齐 SrDeployer.open） */
            ftp = openFtp(host, ftpPort, ftpUser, ftpPass, ftpPasv, r, cb);
            r.step("FTP 连接", host + ":" + ftpPort + " 已登录（" + r.ftpAccount
                    + "，" + r.ftpMode + "）", true);

            /* ② P7Show 扩展：投送仪表统一控制脚本 p7setup.sh。
             * 不再是 SR 部署成功硬前置：缺失、写入或回读失败只告警，继续 SR 12 件投送。 */
            try {
                byte[] p7raw = readAssetPath(ctx, P7SETUP_ASSET);
                if (p7raw == null || p7raw.length == 0) {
                    r.warn("投送 p7setup.sh", "包内资产 " + P7SETUP_ASSET + " 缺失，跳过（不阻断 SR 部署）");
                    log(cb, r, "跳过 p7setup.sh：资产缺失（不阻断 SR 部署）");
                } else {
                    byte[] p7payload = toLf(p7raw);
                    try {
                        ftp.mkd("p7assist");
                    } catch (IOException ignore) {
                        /* 目录已存在时服务端回非 257，忽略 */
                    }
                    ftp.stor(P7SETUP_FTP, p7payload);
                    byte[] p7back = ftp.retr(P7SETUP_FTP);
                    if (p7back != null && Arrays.equals(p7back, p7payload)) {
                        log(cb, r, "投送 p7setup.sh：/data/" + P7SETUP_FTP + " "
                                + p7payload.length + "B 回读一致");
                    } else {
                        String why = "回读不一致（写 " + p7payload.length + " / 读 "
                                + (p7back == null ? -1 : p7back.length) + "）";
                        r.warn("投送 p7setup.sh", why + "，不阻断 SR 部署");
                        log(cb, r, "投送 p7setup.sh 失败：" + why + "（不阻断 SR 部署）");
                    }
                }
            } catch (Exception e) {
                r.warn("投送 p7setup.sh", "失败：" + safe(e) + "（不阻断 SR 部署）");
                log(cb, r, "投送 p7setup.sh 失败：" + safe(e) + "（不阻断 SR 部署）");
            }

            /* ③ 停旧进程（对齐 SRViewer：mkdir -p /data/sr → put srkill.sh → sh srkill.sh） */
            if (!shell.isEmpty()) {
                try {
                    LinkCmd.R mkr = LinkCmd.execBackground("mkdir -p " + SHELL_DIR);
                    if (mkr == null || !mkr.ok) {
                        log(cb, r, "预建 " + SHELL_DIR + " 未确认（"
                                + (mkr == null ? "null" : launchFailReason(mkr)) + "），继续投送");
                    }
                    byte[] kill = readAsset(ctx, "srkill.sh");
                    if (kill != null && kill.length > 0) {
                        ftp.stor(FTP_DIR + "/srkill.sh", toLf(kill));
                    }
                    String out = shell(host, "sh " + SHELL_DIR + "/srkill.sh", LinkCmd.SO_TIMEOUT_MS);
                    if (out == null || out.trim().isEmpty()) {
                        r.warn("停旧进程", "srkill.sh 无回包（30510 可能抖动），继续投送覆盖");
                        log(cb, r, "停旧进程：srkill.sh 无回包，继续投送覆盖");
                    } else {
                        r.step("停旧进程", "srkill.sh 已执行 " + oneLine(out), true);
                    }
                } catch (Exception e) {
                    r.warn("停旧进程", "srkill 阶段失败（继续逐件 delete+put 覆盖）：" + safe(e));
                    log(cb, r, "停旧进程失败（继续逐件 delete+put 覆盖）：" + safe(e));
                }
            }

            /* ④ 逐件投送：delete → put → chmod 493(755) → get 回读比对，统计不一致数不中途 abort */
            int ok = 0;
            int bad = 0;
            for (String name : SCRIPTS) {
                byte[] data = readAsset(ctx, name);
                if (data == null || data.length == 0) {
                    bad++;
                    r.errors.add(name + ": 资产缺失或为空");
                    log(cb, r, "投送 " + name + "（0 字节）回读不一致");
                    continue;
                }
                byte[] payload = BIN_SRFWD.equals(name) ? data : toLf(data);
                String remote = FTP_DIR + "/" + name;
                try {
                    try {
                        ftp.del(remote);
                    } catch (IOException ignore) {
                        /* 文件本不存在/服务端不支持删除：不阻断 put 覆盖写 */
                    }
                    ftp.stor(remote, payload);
                    ftp.chmod(493, remote);
                    byte[] back = null;
                    try {
                        back = ftp.retr(remote);
                    } catch (IOException e) {
                        log(cb, r, "回读 " + name + " 失败：" + safe(e));
                        back = null;
                    }
                    boolean same = back != null && Arrays.equals(back, payload);
                    if (!same) {
                        bad++;
                        if (back == null) {
                            r.errors.add(name + ": 回读失败或为空（写 " + payload.length + "）");
                        } else if (back.length != payload.length) {
                            r.errors.add(name + ": 回读长度不一致（写 " + payload.length
                                    + " / 读 " + back.length + "）");
                        } else {
                            r.errors.add(name + ": 回读内容不一致（长度 " + payload.length + " 相同但字节不同）");
                        }
                    } else {
                        ok++;
                    }
                    log(cb, r, "投送 " + name + "（" + payload.length + " 字节）"
                            + (same ? " 回读一致" : " 回读不一致"));
                } catch (Exception e) {
                    bad++;
                    r.errors.add(name + ": 投送失败 " + safe(e));
                    log(cb, r, "投送 " + name + " 失败：" + safe(e));
                }
            }
            r.fileOk = ok;
            r.verifyBad = bad;

            /* ⑤ 写接收端口（纯数字、无换行）+ 回读校验
             * v2.3.0beta33：peerPort 是配置期望端口，车机接收端可能因 7000 被占而回退到 7001/7002。
             * 旧实现直接写期望端口，会把 SrReceiverService.syncPortToMeter() 刚回写的真实监听端口覆盖掉，
             * 紧接着拉起的 srboot.sh 读 /data/sr/port 后把错端口传给 srfwd/srwatch → srfwd 连错端口。
             * 现在写之前先取车机真实 bind 端口：未 bind 则确保服务已启动并短暂等待；拿不到才回退期望端口。 */
            int effPort = peerPort;
            int bound = SrReceiverService.boundPort();
            if (bound <= 0 && ctx != null) {
                try {
                    SrRuntime.ensureService(ctx);
                } catch (Throwable t) {
                    log(cb, r, "确保车机接收服务启动失败：" + safe(t));
                }
                long deadline = System.currentTimeMillis() + 3000L;
                while (bound <= 0 && System.currentTimeMillis() < deadline) {
                    sleepQuiet(150L);
                    bound = SrReceiverService.boundPort();
                }
            }
            if (bound > 0) {
                effPort = bound;
                if (bound != peerPort) {
                    log(cb, r, "车机接收端实际监听 " + bound + "（配置期望 " + peerPort
                            + "，按实际端口写入 " + PORT_FILE + "）");
                }
            } else if (peerPort > 0) {
                log(cb, r, "车机接收端未确认 bind 端口，按配置期望端口 " + peerPort + " 写入 " + PORT_FILE);
            }
            /* beta42：SR 回传方向——App 访问仪表实际走 ADB 隧道时，仪表 srfwd 直连车机 App 的 7000
             * 也会被 UID 网络策略挡住（SYN-ACK 出站被拦 → srfwd 侧 i/o timeout）。改由本机 ADB shell
             * (UID 2000) 在车机侧监听 7003 并把单向帧流转给 127.0.0.1:<App 接收端口>，/data/sr/port
             * 写 7003 让 srfwd 拨 shell 监听端口。普通直连车（lastTransport=direct）不启用。 */
            int advertisedPort = effPort;
            try {
                int relayTarget = bound > 0 ? bound : (effPort > 0 ? effPort : SrReceiverService.PORT);
                boolean wantRelay = SrShellRelay.shouldUse(ctx) && relayTarget > 0;
                if (wantRelay) {
                    SrShellRelay.setEnabled(ctx, true);
                    advertisedPort = SrShellRelay.RELAY_PORT;
                    boolean relayOk = SrShellRelay.ensureStarted(ctx, relayTarget);
                    if (relayOk) {
                        log(cb, r, "SR 回传改走本机 ADB shell 中继：仪表 → 车机:" + advertisedPort
                                + "（shell 监听）→ 127.0.0.1:" + relayTarget + "（App 接收端）；"
                                + "依据：App 访问仪表走 ADB 隧道（mode=" + AdbTunnel.mode()
                                + " transport=" + AdbTunnel.lastTransport() + "）");
                    } else {
                        /* beta42 r2：中继未就绪也不回退 7000（UID 拦截下直连必然无帧，回写 7000 只会固化故障）；
                         * 后台 relayLoop 持续重试 + 看门狗补拉，就绪后 srfwd 下一轮重连即走 7003。 */
                        String rerr = SrShellRelay.lastError();
                        r.warn("SR shell 中继", "暂未就绪（后台持续重试）：" + rerr
                                + "；仍按中继端口 " + advertisedPort + " 写入，不回退直连 7000");
                        log(cb, r, "SR shell 中继暂未就绪（后台持续重试）：" + rerr
                                + "，仍写中继端口 " + advertisedPort + "（不回退直连 7000）");
                    }
                } else if (SrShellRelay.isEnabled(ctx)) {
                    SrShellRelay.setEnabled(ctx, false);
                    log(cb, r, "SR 直连可用（mode=" + AdbTunnel.mode() + " transport="
                            + AdbTunnel.lastTransport() + "），关闭 shell 中继，按直连端口写 " + effPort);
                }
            } catch (Throwable t) {
                log(cb, r, "SR shell 中继判断异常：" + safe(t) + "，按直连端口写 " + effPort);
            }
            effPort = advertisedPort;
            if (effPort > 0) {
                byte[] pbytes = String.valueOf(effPort).getBytes(UTF8);
                try {
                    ftp.stor(FTP_DIR + "/" + PORT_FILE, pbytes);
                    byte[] pback = ftp.retr(FTP_DIR + "/" + PORT_FILE);
                    boolean same = pback != null && Arrays.equals(pbytes, pback);
                    log(cb, r, "下发仪表回连端口 " + effPort + (same ? "（回读一致）" : "（回读不一致）"));
                    if (!same) {
                        bad++;
                        r.errors.add(PORT_FILE + ": 回读不一致（写 " + effPort + " / 读 "
                                + (pback == null ? -1 : new String(pback, UTF8).trim()) + "）");
                    }
                } catch (IOException e) {
                    bad++;
                    r.errors.add(PORT_FILE + ": 写入失败 " + safe(e));
                    log(cb, r, "下发仪表回连端口 " + effPort + " 失败：" + safe(e));
                }
                r.verifyBad = bad;
            }

            /* ⑥ srmon.on 保持可选（R3：默认不写并删除历史文件）；mode=mon 时等价 WantMon */
            String mode = normalizeMode(srMode);
            boolean wantMon = srmonOn || "mon".equals(mode);
            String monTxt;
            if (wantMon) {
                try {
                    ftp.stor(FTP_DIR + "/" + MON_FLAG, "1".getBytes(UTF8));
                    monTxt = MON_FLAG + "=1（事件驱动取数）";
                } catch (IOException e) {
                    monTxt = MON_FLAG + " 写入失败：" + safe(e);
                    r.warn("srmon.on", monTxt);
                }
            } else {
                boolean removed = false;
                try {
                    removed = ftp.del(FTP_DIR + "/" + MON_FLAG);
                } catch (IOException e) {
                    log(cb, r, "删除历史 " + MON_FLAG + " 异常：" + safe(e));
                }
                long still = remoteSize(ftp, FTP_DIR + "/" + MON_FLAG);
                if (still > 0) {
                    monTxt = MON_FLAG + " 删除失败（远端仍存在 " + still + "B）";
                    r.warn("srmon.on", monTxt);
                } else {
                    monTxt = removed ? (MON_FLAG + " 已删除历史文件") : (MON_FLAG + " 不写");
                }
            }
            r.step("写运行参数", PORT_FILE + "=" + effPort + "，" + monTxt
                    + "，模式=" + (MODE_AUTO.equals(mode) ? "auto（仪表侧自动判定）" : mode), true);

            /* ⑦ 投送结论（对齐 SRViewer：有不一致才失败，中止后续拉起） */
            log(cb, r, "脚本投送完成：" + r.fileOk + "/" + SCRIPTS.length
                    + " → " + SHELL_DIR);
            if (bad > 0) {
                r.ok = false;
                r.stage = "VERIFY";
                r.conclusion = "部署失败：有 " + bad + " 项校验不一致（详见日志），部署中止";
                log(cb, r, r.conclusion);
                return r;
            }

            /* ⑧ 拉起 + 帧新鲜度判定（仅 30510 可用时） */
            boolean launched = false;
            String launchWhy = "";
            if (!shell.isEmpty()) {
                String bcmd = bootCmd(mode);
                LinkCmd.R lr = LinkCmd.execBackground(bcmd);
                boolean delivered = launchDelivered(lr);
                if (!delivered) {
                    launchWhy = launchFailReason(lr);
                    log(cb, r, "拉起命令首次下发未确认：" + launchWhy + "；3s 后重试一次");
                    sleepQuiet(3000L);
                    lr = LinkCmd.execBackground(bcmd);
                    delivered = launchDelivered(lr);
                }
                if (delivered) {
                    launched = true;
                    r.launched = true;
                    r.step("拉起 srboot.sh", "已下发：" + bcmd
                            + "（fwd 20fps → mon 8~10fps → stream 2.5fps 三级降级；" + lr.brief() + "）", true);
                } else {
                    launchWhy = launchFailReason(lr);
                    r.launched = false;
                    r.step("拉起 srboot.sh", "未成功下发：" + launchWhy, false);
                }
                if (launched) {
                    r.frameFresh = SrReceiverService.waitForFrames(WAIT_FRAME_MS);
                    r.frameAgeMs = SrReceiverService.frameAgeMs();
                    if (r.frameFresh) {
                        log(cb, r, "已收到仪表数据，链路正常（最近一帧 " + r.frameAgeMs + " ms 前）");
                    } else {
                        log(cb, r, "已下发拉起命令，但 " + (WAIT_FRAME_MS / 1000)
                                + " 秒内未收到新帧（srfwd 启动自检约 20 秒）；可稍等或点「立即拉起」重试");
                    }
                }
            }
            if (!launched) {
                r.frameAgeMs = SrReceiverService.frameAgeMs();
                r.frameFresh = r.frameAgeMs < FRAME_FRESH_MS;
            }
            r.pulled = r.frameFresh;

            /* ⑨ 末尾逐件 SIZE>0 在位复核（对齐 SRViewer：任何一个缺失/为 0 即失败） */
            StringBuilder zero = new StringBuilder();
            for (String name : SCRIPTS) {
                long sz = remoteSize(ftp, FTP_DIR + "/" + name);
                if (sz <= 0) {
                    zero.append(name).append(' ');
                }
            }
            if (zero.length() > 0) {
                r.ok = false;
                r.stage = "VERIFY";
                r.conclusion = "校验未通过：" + zero.toString().trim()
                        + "（SIZE 不大于 0 / 缺失）";
                log(cb, r, r.conclusion);
                return r;
            }
            log(cb, r, "校验通过：" + SCRIPTS.length + " 个脚本在位"
                    + (shell.isEmpty() ? "，30510 未执行" : (launched ? "，30510 已执行" : "，30510 拉起失败")));

            /* ⑩ 结论：ok 只由投送/回读/在位校验 + 拉起命令下发决定；帧状态作为独立字段与提示 */
            r.needReboot = !r.frameFresh;
            if (shell.isEmpty()) {
                r.ok = true;
                r.stage = "DONE";
                r.conclusion = "部署完成：12 件已就位；30510 不可用，未拉起取数进程 —— 待 30510 可达后点「立即拉起」"
                        + (r.frameFresh ? "（当前已在收到仪表数据）" : "");
            } else if (!launched) {
                r.ok = false;
                r.stage = "LAUNCH";
                r.conclusion = "部署失败：12 件已就位，但拉起命令未能成功下发（" + launchWhy
                        + "）；请确认 30510 通道后点「立即拉起」重试";
            } else {
                r.ok = true;
                r.stage = "DONE";
                if (r.frameFresh) {
                    r.conclusion = "部署完成：12 件已就位，拉起命令已下发，已收到仪表数据（最近一帧 "
                            + r.frameAgeMs + " ms 前）";
                } else {
                    r.conclusion = "部署完成：12 件已就位，拉起命令已下发，但 " + (WAIT_FRAME_MS / 1000)
                            + "s 内未收到新帧（srfwd 启动自检约 20 秒，或车机侧 peer/端口未对上）；"
                            + "可稍等或点「立即拉起」，再点「链路自检」复查";
                }
            }
            log(cb, r, r.conclusion);
            return r;
        } catch (Exception e) {
            r.ok = false;
            r.stage = "FAIL";
            r.conclusion = "部署失败：" + safe(e);
            r.errors.add(safe(e));
            log(cb, r, r.conclusion);
            return r;
        } finally {
            closeQuietly(ftp);
        }
    }

    /* ================= 2. 还原 ================= */

    /**
     * 还原：srbootuninstall.sh（卸自启）→ srstop.sh（杀进程 + 逐文件删）→ 读结果文件复查。
     */
    public static Result restore(Context ctx, String host, Sink cb) {
        Result r = new Result();
        r.ok = true;
        r.stage = "RESTORE";
        /* beta42：还原/移除 SR 时关闭 shell 中继并清掉车机侧监听脚本（不碰仪表任何文件） */
        try {
            SrShellRelay.setEnabled(ctx, false);
        } catch (Throwable ignore) {
        }
        FtpChannel ftp = null;
        try {
            if (!shellAlive(host)) {
                r.ok = false;
                r.stage = "FAIL";
                r.conclusion = "还原前校验 30510：不通，还原必须靠 shell 卸自启与杀进程，已中止";
                log(cb, r, r.conclusion);
                return r;
            }
            r.channel = "30510";
            LinkCmd.setHost(host);
            /* v2.3.0beta10：还原同样按前端连接配置建 FTP（端口/账号/密码/PASV），
             * v1.10.115 对齐：复用部署器同一套 {PASV,PORT} × {配置账号, root/""} 组合重试。 */
            ftp = openFtp(host, ftpPort, ftpUser, ftpPass, ftpPasv, r, cb);

            /* ① 卸载开机自启 */
            ensureRemote(ctx, ftp, "srbootuninstall.sh");
            String out1 = shell(host, "sh " + SHELL_DIR + "/srbootuninstall.sh", LinkCmd.SO_TIMEOUT_MS);
            boolean uninst = out1 != null && out1.contains("SRUNINST_OK");
            if (!uninst) {
                sedDelete(host, "/etc/rc.d/rc.local");
                /* 直写 /data/p7assist/p7boot.sh 是 41B 超 30510 短命令上限（会被 sedDelete 守卫跳过），
                 * 改用 /data/<目录>/p7boot.sh 通配（34B），实际仍命中 p7assist/p7boot.sh。 */
                sedDelete(host, "/data/*/p7boot.sh");
            }
            r.step("卸载自启", uninst ? "SRUNINST_OK" : "脚本未回 SRUNINST_OK，已用 sed 兜底删行", true);

            /* ② 停进程 + 清文件 */
            ensureRemote(ctx, ftp, "srstop.sh");
            String out2 = shell(host, "sh " + SHELL_DIR + "/srstop.sh", LinkCmd.SO_TIMEOUT_MS);
            r.step("停进程 + 清文件", oneLine(out2), true);

            /* ③ 复查：结果文件里的 SRSTOP_DONE 是唯一可信证据。
             * v2.3.0beta10：旧实现每 200ms 发一次 cat 轮询 40s（约 200 条 RPC，且绕过串行闸门），
             * 会把 30510 压满；改为经闸门（≥3s 间隔）每 3s 复查一次，最多约 13 次。 */
            boolean done = out2 != null && out2.contains("SRSTOP_DONE");
            long deadline = System.currentTimeMillis() + RESTORE_TIMEOUT_MS;
            while (!done && System.currentTimeMillis() < deadline) {
                String res = shell(host, "cat " + RESTORE_RESULT + " 2>/dev/null", LinkCmd.SO_TIMEOUT_MS);
                if (res != null && res.contains("SRSTOP_DONE")) {
                    done = true;
                    break;
                }
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            r.stage = "DONE";
            r.conclusion = done
                    ? "还原完成：自启已卸、进程已停、文件已清（SRSTOP_DONE）"
                    : "还原未确认：脚本已下发，但未读到 SRSTOP_DONE，请点「链路自检」复查残留";
            r.ok = done;
            log(cb, r, r.conclusion);
            return r;
        } catch (Exception e) {
            r.ok = false;
            r.stage = "FAIL";
            r.conclusion = "还原失败：" + safe(e);
            r.errors.add(safe(e));
            log(cb, r, r.conclusion);
            return r;
        } finally {
            closeQuietly(ftp);
        }
    }

    /* ================= 3. 收帧端写回实际端口（供 SrReceiverService 调用） ================= */

    /**
     * 把车机实际监听端口写回仪表 {@code /data/sr/port}（纯数字、无换行，回读校验）。
     *
     * <p>收帧端 bind 成功（含配置端口被占用时回退 7000/7001/7002）后调用；
     * FTP 参数取前端配置，走与部署相同的组合重试。失败返回 false（调用方只记日志，不阻断收帧）。</p>
     */
    public static boolean pushRecvPort(Context ctx, String host, int peerPort) {
        if (ctx == null || host == null || host.trim().isEmpty() || peerPort <= 0 || peerPort > 65535) {
            return false;
        }
        FtpChannel ftp = null;
        try {
            String h = host.trim();
            Result r = new Result();
            ftp = openFtp(h, SrChejiDeployer.cfgFtpPort(ctx), SrChejiDeployer.cfgFtpUser(ctx),
                    SrChejiDeployer.cfgFtpPass(ctx), SrChejiDeployer.cfgPasv(ctx), r, null);
            byte[] bytes = String.valueOf(peerPort).getBytes(UTF8);
            ftp.stor(FTP_DIR + "/" + PORT_FILE, bytes);
            byte[] back = ftp.retr(FTP_DIR + "/" + PORT_FILE);
            boolean same = back != null && Arrays.equals(back, bytes);
            Log.i(TAG, "pushRecvPort " + h + " " + PORT_FILE + "=" + peerPort
                    + (same ? " 回读一致" : " 回读不一致"));
            return same;
        } catch (Throwable t) {
            Log.w(TAG, "pushRecvPort failed: " + safe(t));
            return false;
        } finally {
            closeQuietly(ftp);
        }
    }

    /* ================= 内部工具 ================= */

    private static void log(Sink cb, Result r, String msg) {
        Log.i(TAG, msg);
        if (cb != null) {
            cb.log(msg);
        }
        if (r != null) {
            r.steps.add("[LOG] " + msg);
        }
    }

    /**
     * 对齐 SRViewer {@code SrDeployer.open}：
     * {@code {PASV,PORT} × {配置账号, root/""}} 逐组合新建 {@link FtpChannel} 重试；
     * 每组要求登录成功、{@code mkdir sr}、{@code mkdir sr/log}、{@code sr/.wtest} 写读删一致。
     * 仅当配置账号为 {@code p7assist@xpeng}（或空，按默认账号处理）时追加 {@code root/""} 组合。
     * 全部失败抛出最后一次异常。
     */
    private static FtpChannel openFtp(String host, int port, String user, String pass,
                                      boolean pasv, Result r, Sink cb) throws IOException {
        String u = normalizeUser(user);
        String p = pass == null ? "" : pass;
        /* beta38：统一凭据/模式回退矩阵（配置账号+配置密码 → 默认账号+p7@local → root/空密码） */
        String[][] creds = LinkFtp.creds(u, p);
        int[] modes = LinkFtp.modes(pasv);
        IOException last = null;
        for (int mode : modes) {
            String modeName = LinkFtp.modeName(mode);
            for (String[] cred : creds) {
                FtpChannel f = new FtpChannel(host, port);
                LinkFtp.attachTunnel(f);
                f.setCredentials(cred[0], cred[1]);
                f.setMode(mode);
                f.setDataTimeout(FTP_DATA_TIMEOUT_MS);
                String label = modeName + " / " + cred[0];
                try {
                    log(cb, r, "连接 FTP ...（" + label + "）");
                    f.open(FTP_OPEN_TIMEOUT_MS);
                    try {
                        f.mkd(FTP_DIR);
                    } catch (IOException ignore) {
                        /* 目录已存在回非 257：忽略（对齐 SRViewer 不看 mkdir 返回值） */
                    }
                    try {
                        f.mkd(FTP_DIR + "/log");
                    } catch (IOException ignore) {
                        /* 同上 */
                    }
                    if (!writeTest(f)) {
                        throw new IOException("目录不可写（.wtest 回读不一致）");
                    }
                    log(cb, r, "通道确认：" + f.activeModeName() + "，账号 " + cred[0]);
                    if (r != null) {
                        r.ftpMode = modeName;
                        r.ftpAccount = cred[0];
                    }
                    return f;
                } catch (IOException e) {
                    last = e;
                    log(cb, r, "不可用（" + label + "）：" + safe(e));
                    closeQuietly(f);
                } catch (RuntimeException e) {
                    last = new IOException("运行时异常：" + safe(e));
                    log(cb, r, "不可用（" + label + "）：" + safe(e));
                    closeQuietly(f);
                }
            }
        }
        if (last == null) {
            throw new IOException("所有通道组合均失败");
        }
        throw last;
    }

    /** {@code sr/.wtest} 写读删校验：内容 {@code "sr-probe " + currentTimeMillis}，回读字节相等。 */
    private static boolean writeTest(FtpChannel ftp) {
        byte[] expect = ("sr-probe " + System.currentTimeMillis()).getBytes(UTF8);
        String remote = FTP_DIR + "/.wtest";
        try {
            ftp.stor(remote, expect);
            byte[] back = ftp.retr(remote);
            boolean same = back != null && Arrays.equals(back, expect);
            try {
                ftp.del(remote);
            } catch (IOException ignore) {
            }
            return same;
        } catch (IOException e) {
            try {
                ftp.del(remote);
            } catch (IOException ignore) {
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 拉起命令是否成功下发：无通道错误、未熔断、拿到完整回帧（空 stdout 属正常）。 */
    private static boolean launchDelivered(LinkCmd.R r) {
        if (r == null) {
            return false;
        }
        if (r.err != null && !r.err.isEmpty()) {
            return false;
        }
        if (MeterRpc.broken()) {
            return false;
        }
        return r.ok;
    }

    private static String launchFailReason(LinkCmd.R r) {
        if (r == null) {
            return "命令为空";
        }
        if (r.err != null && !r.err.isEmpty()) {
            return r.err;
        }
        if (MeterRpc.broken()) {
            return "通道熔断（empty=" + MeterRpc.emptyStreak() + " conn=" + MeterRpc.connStreak() + "）";
        }
        if (r.partial) {
            return "回包不完整（partial）";
        }
        if (r.rawLen < MeterRpc.HDR_LEN + 1) {
            return "未收到 30510 完整回帧（raw=" + r.rawLen + "）";
        }
        return "r.ok=false（" + r.brief() + "）";
    }

    private static String normalizeUser(String user) {
        return (user == null || user.trim().isEmpty()) ? FtpChannel.DEFAULT_USER : user.trim();
    }

    private static String normalizeMode(String srMode) {
        String m = srMode == null ? "" : srMode.trim().toLowerCase();
        if ("fwd".equals(m) || "mon".equals(m) || "stream".equals(m)) {
            return m;
        }
        return MODE_AUTO;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(FtpChannel f) {
        if (f != null) {
            try {
                f.close();
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * shell 通道可用性：走 {@link LinkCmd#probe(String)}（5s 短超时 + 共用串行闸门），
     * 再补一条最小命令 {@code echo} 复核 —— 这样仪表侧 p7setup.sh 缺失或为旧版时，
     * 仍能正确判定「能下发 shell 命令」，不会把可用的 30510 误判成不可用。
     *
     * <p>v2.3.0beta10：旧实现直接调 {@link MeterRpc#probe} 走默认 30s 读超时且绕过串行闸门，
     * 通道异常时会把部署线程干等 30s；这里改用短超时探活。</p>
     */
    private static boolean shellAlive(String host) {
        try {
            /* beta38：只经统一闸门做一次探活，去掉紧随其后的第二次直连探测
             * （旧实现在主机不可达时一次调用扣 2 次 connStreak 且绕过 3s 间隔） */
            return LinkCmd.probe(host);
        } catch (Exception ignore) {
            return false;
        }
    }

    /**
     * 经 30510 串行闸门执行一条短命令（≤40 字节、无串联/循环/后台符）。
     * 目标 host 与 {@link LinkCmd#host()} 不一致时（用户自定义仪表地址）退回直连并显式限时。
     */
    private static String shell(String host, String cmd, int timeoutMs) {
        if (host != null && host.equals(LinkCmd.host())) {
            try {
                LinkCmd.R r = LinkCmd.execShort(cmd);
                return r == null ? "" : r.out;
            } catch (Throwable ignore) {
                // 校验未过或闸门异常：退回直连（不重试）
            }
        }
        /* beta38：host 与 LinkCmd.host() 不一致时也走统一闸门（≤40B / 3s 间隔 / 熔断），不再直连 MeterRpc */
        LinkCmd.R rr = LinkCmd.execRaw(host, cmd, timeoutMs, MeterRpc.CONNECT_TIMEOUT_MS);
        return rr == null ? "" : rr.out;
    }

    private static void ensureRemote(Context ctx, FtpChannel ftp, String name) throws IOException {
        if (remoteSize(ftp, FTP_DIR + "/" + name) > 0) {
            return;
        }
        byte[] data = readAsset(ctx, name);
        if (data != null) {
            ftp.stor(FTP_DIR + "/" + name, toLf(data));
        }
    }

    private static long remoteSize(FtpChannel ftp, String remote) {
        try {
            return ftp.size(remote);
        } catch (Exception e) {
            return -1L;
        }
    }

    /** 删掉 rc.local / p7boot.sh 里含 srboot 的行（脚本不可用时的兜底；命令必须 ≤40 字节，超长直接跳过） */
    private static void sedDelete(String host, String file) {
        try {
            String cmd = "sed -i /srboot/d " + file;
            if (cmd.getBytes(UTF8).length > LinkCmd.MAX_SHORT_BYTES) {
                Log.w(TAG, "sedDelete skipped (>40B): " + cmd);
                return;
            }
            /* beta38：删除命令也走统一闸门/间隔/熔断，不再直连 MeterRpc */
            LinkCmd.execRaw(host, cmd, 8000, MeterRpc.CONNECT_TIMEOUT_MS);
        } catch (Exception ignore) {
        }
    }

    /** 脚本统一 LF：仪表 busybox 的 sh/awk 遇 CRLF 会报 not found */
    private static byte[] toLf(byte[] raw) {
        boolean hasCr = false;
        for (byte b : raw) {
            if (b == '\r') {
                hasCr = true;
                break;
            }
        }
        if (!hasCr) {
            return raw;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '\r') {
                if (i + 1 < raw.length && raw[i + 1] == '\n') {
                    continue;
                }
                bos.write('\n');
            } else {
                bos.write(raw[i]);
            }
        }
        return bos.toByteArray();
    }

    private static byte[] readAsset(Context ctx, String name) {
        return readAssetPath(ctx, ASSET_DIR + "/" + name);
    }

    private static byte[] readAssetPath(Context ctx, String path) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(path);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            Log.w(TAG, "资产读取失败 " + path + ":" + e.getMessage());
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignore) {
                }
            }
        }
    }

    private static String oneLine(String s) {
        if (s == null) {
            return "无回包";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        if (t.length() > 120) {
            t = t.substring(0, 120) + "…";
        }
        return t;
    }

    private static String safe(Throwable e) {
        if (e == null) {
            return "null";
        }
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null ? "" : ("(" + m + ")"));
    }
}
