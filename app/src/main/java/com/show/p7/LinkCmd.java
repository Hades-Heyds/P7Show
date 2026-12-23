package com.show.p7;

import android.os.SystemClock;
import android.util.Log;

import java.nio.charset.Charset;

/**
 * 30510 下发唯一出口（方案 v1.0 §3.1 / §8.3）。
 *
 * <p>职责：把「所有对仪表的 RPC」收敛到这一处，并强制下列硬约束：
 * <ul>
 *   <li>业务命令必须是<b>单条短命令</b>（{@link #MAX_SHORT_BYTES} 字节以内），
 *       禁止 {@code ;} / {@code &&} 串联、禁止 for/while 循环、禁止内嵌 sleep；</li>
 *   <li>全局<b>串行</b>（单例闸门），两条命令之间强制间隔 {@link #MIN_GAP_MS}；</li>
 *   <li>{@code setSoTimeout} 固定 {@link #SO_TIMEOUT_MS}；</li>
 *   <li>失败<b>不重试</b>，只把结果记录给调用方（重发由状态机退避驱动）；</li>
 *   <li>txid 单调不复用由 {@link MeterRpc} 保证；这里绝不半关闭 socket。</li>
 * </ul>
 *
 * <p>v1.1 起<b>不再提供</b>分片回退通道：FTP 2221 不支持 STOR 时由 {@link LinkScript}
 * 只写日志并继续流程，绝不经 30510 长命令补投，避免串行闸门被长时间占用把通道堵死。
 */
public final class LinkCmd {

    private static final String TAG = "LinkCmd";

    /** 仪表地址（30510）。 */
    public static final String HOST = MeterRpc.DEFAULT_HOST;

    /**
     * 当前生效的仪表地址（v2.3.0beta10）：默认 {@link #HOST}，前端保存「仪表主机」配置后
     * 由 {@link #setHost(String)} 同步，避免配置了自定义地址而短命令仍打默认 172.20.1.40。
     */
    private static volatile String sHost = HOST;

    public static String host() {
        String h = sHost;
        return (h == null || h.trim().isEmpty()) ? HOST : h.trim();
    }

    public static void setHost(String host) {
        String h = host == null ? "" : host.trim();
        sHost = h.isEmpty() ? HOST : h;
    }

    /** 仪表侧统一控制脚本的绝对路径。 */
    public static final String SCRIPT = "/data/p7assist/p7setup.sh";

    /* ---------------- 业务命令（全部 ≤ 40 字节，一条命令一次 RPC） ---------------- */

    /** start：拉起 SR + 小地图（30 字节）。 */
    public static final String CMD_START = "sh " + SCRIPT + " s";
    /** stop：停掉两条链路全部进程（30 字节）。 */
    public static final String CMD_STOP = "sh " + SCRIPT + " t";
    /** status：单行 KV 状态（30 字节），仅部署自检与排障使用，不进常态流程。 */
    public static final String CMD_STATUS = "sh " + SCRIPT + " u";
    /** restore-sr：一键还原 SR（停进程 + 删文件 + 撤自启，31 字节）。 */
    public static final String CMD_RESTORE_SR = "sh " + SCRIPT + " rs";
    /** restore-mm：一键还原小地图（31 字节）。 */
    public static final String CMD_RESTORE_MM = "sh " + SCRIPT + " rm";
    /** cut-autoboot：只撤自启，不动运行进程（31 字节）。 */
    public static final String CMD_CUT_AUTOBOOT = "sh " + SCRIPT + " ca";

    /**
     * 诊断（v2.2.25-beta4）：一条短命令把「为什么没起来」的证据一次带回。
     *
     * <p>输出为单行 KV：{@code srpid/sralive/mmpid/mmalive/syn/miss/mmout/mmbootlog/lock}，
     * 长度与 {@link #CMD_STATUS} 同量级，不违反 30510 串行短命令约束。
     */
    public static final String CMD_DIAG = "sh " + SCRIPT + " d";

    /**
     * 端口健康（v2.2.25-beta12）：一条短命令把 30510 管理通道自身的连接态带回。
     *
     * <p>输出单行 KV：{@code port/listen/est/syn/tw/rxq/verdict}。{@code rxq>0} 表示有半截请求
     * 卡在接收队列里（通道即将卡死的先兆），{@code verdict=dead} 表示本机已无监听。
     */
    public static final String CMD_PORT = "sh " + SCRIPT + " p";

    // ---- v2.2.25-beta6：主页 SR / 地图按钮的单链路控制（各 32 字节，均 ≤40） ----
    /** start-sr：只拉起仪表 SR 链路，不动小地图（32 字节）。 */
    public static final String CMD_START_SR = "sh " + SCRIPT + " s1";
    /** start-mm：只拉起仪表小地图链路，不动 SR（32 字节）。 */
    public static final String CMD_START_MM = "sh " + SCRIPT + " s2";
    /** stop-sr：只停仪表 SR 链路，小地图保持原状（32 字节）。 */
    public static final String CMD_STOP_SR = "sh " + SCRIPT + " t1";
    /** stop-mm：只停仪表小地图链路，SR 保持原状（32 字节）。 */
    public static final String CMD_STOP_MM = "sh " + SCRIPT + " t2";

    /** 短命令字节上限。 */
    public static final int MAX_SHORT_BYTES = 40;
    /** 单次 RPC 读超时（方案 §8.3 R3 推荐值）。 */
    /**
     * 单条短命令的读超时（beta3：8000 → 12000）。
     *
     * <p>仪表侧 rs / rm / s1 / s2 在失败或慢机上必然超过 8s（抢锁 6s + start_one 等待
     * + stop_one 数秒），旧值会让「脚本仍在正常执行」被客户端判成「通道无响应」，
     * 后续命令又接着压进串行槽，形成假性堵塞。放大到 12s 后慢命令能拿到真实回包。
     */
    public static final int SO_TIMEOUT_MS = 12000;

    /** 30510 探活读超时（beta3）：只跑一条 echo 哨兵，不需要等满短命令窗口。 */
    public static final int PROBE_TIMEOUT_MS = 5000;
    /** 两条 RPC 之间的最小间隔。 */
    public static final long MIN_GAP_MS = 3000L;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 串行闸门：同一时刻只有一条 RPC 在飞。 */
    private static final Object GATE = new Object();
    private static long sLastAt;
    private static int sSeq;
    private static volatile R sLast;

    private LinkCmd() {
    }

    /** 一次 RPC 的结果。 */
    public static final class R {
        public int seq;
        public String cmd = "";
        public String out = "";
        public int bytes;
        public long ms;
        public boolean empty = true;
        public boolean partial;
        public String err = "";
        /** 短命令通道成功下发且拿到非空回包。 */
        public boolean ok;
        /** 最近一次 MeterRpc 原始回包长度（用于判断 30510 是否真的回了帧，空回包 &lt; 17）。 */
        public int rawLen;

        public String brief() {
            return "seq=" + seq + " bytes=" + bytes + " ms=" + ms
                    + " empty=" + empty + " partial=" + partial
                    + (err.length() > 0 ? " err=" + err : "")
                    + " out=\"" + oneLine(out) + "\"";
        }
    }

    /* ------------------------------ 对外入口 ------------------------------ */

    /** 业务短命令：先校验再下发，违反硬约束直接拒绝（不降级、不改写）。 */
    public static R execShort(String cmd) {
        ensureShort(cmd);
        return exec(cmd, SO_TIMEOUT_MS, "short");
    }

    /**
     * beta24：后台拉起类命令（以 {@code &} 结尾）的专用出口。
     *
     * <p>{@link SrDeployer115#bootCmd(String)} / SR 自启命令带后台符，会被
     * {@link #ensureShort(String)} 的「禁止后台执行」拒收，历史上这些点因此直接调
     * {@link MeterRpc#exec}，绕过了同一把闸门、3s 间隔与熔断检查——正是 30510 曾被
     * 命令风暴压满的残留口子。这里只放宽「串联/后台符」校验，仍然强制 ≤40B、
     * 同一把 GATE、3s 间隔、熔断判据，把后台拉起也纳入统一串行约束。
     */
    public static R execBackground(String cmd) {
        if (cmd == null || cmd.length() == 0) {
            return null;
        }
        int n = cmd.getBytes(UTF8).length;
        if (n > MAX_SHORT_BYTES) {
            Log.w(TAG, "execBackground reject long cmd(" + n + "B): " + cmd);
            R bad = new R();
            bad.cmd = cmd;
            bad.err = "cmd too long " + n + "B";
            return bad;
        }
        return exec(cmd, SO_TIMEOUT_MS, "background");
    }


    /**
     * beta38：指定主机的短命令出口（≤40B，仍走同一 GATE/3s 间隔/熔断判据，失败不重试）。
     * 供 {@link SrDeployer115} 在 host 与 {@link #host()} 不一致的兜底路径使用，
     * 避免绕过统一闸门直接调 {@link MeterRpc#exec} 打乱串行与间隔。
     */
    public static R execRaw(String host, String cmd, int timeoutMs, int connectTimeoutMs) {
        R r = new R();
        r.cmd = cmd == null ? "" : cmd;
        r.bytes = r.cmd.getBytes(UTF8).length;
        if (r.cmd.length() == 0) {
            r.err = "empty cmd";
            return r;
        }
        if (r.bytes > MAX_SHORT_BYTES) {
            r.err = "cmd too long " + r.bytes + "B";
            Log.w(TAG, "execRaw reject long cmd(" + r.bytes + "B): " + r.cmd);
            return r;
        }
        String h = (host == null || host.trim().isEmpty()) ? host() : host.trim();
        synchronized (GATE) {
            gap();
            if (MeterRpc.broken()) {
                r.out = "";
                r.empty = true;
                r.partial = false;
                r.ok = false;
                r.ms = 0;
                r.err = "channel-broken empty=" + MeterRpc.emptyStreak()
                        + " conn=" + MeterRpc.connStreak();
                sLast = r;
                Log.w(TAG, "rpc-blocked| kind=raw cmd=\"" + r.cmd + "\" " + r.err);
                return r;
            }
            long t0 = System.currentTimeMillis();
            String out = null;
            try {
                out = MeterRpc.exec(h, r.cmd, timeoutMs, connectTimeoutMs);
            } catch (Throwable t) {
                r.err = String.valueOf(t);
            }
            long t1 = System.currentTimeMillis();
            r.rawLen = MeterRpc.lastRawLen;
            sLastAt = monoNow();
            sSeq++;
            r.seq = sSeq;
            r.ms = t1 - t0;
            r.out = out == null ? "" : out;
            r.empty = r.out.trim().length() == 0;
            r.partial = MeterRpc.isPartial();
            r.ok = (!r.empty) && r.err.length() == 0 && !r.partial;
            fillTransportError(r);
            sLast = r;
            Log.i(TAG, "rpc| kind=raw " + r.brief() + " raw=" + MeterRpc.lastRawLen
                    + " txid=" + MeterRpc.lastTxid + " host=" + h);
            return r;
        }
    }

    /** 最近一次 RPC 结果。 */
    public static R last() {
        return sLast;
    }

    /* ------------------------------ 校验 ------------------------------ */

    /** 校验短命令：长度 + 禁止串联/循环/等待。 */
    public static void ensureShort(String cmd) {
        if (cmd == null || cmd.length() == 0) {
            throw new IllegalArgumentException("empty cmd");
        }
        ensureNoChain(cmd);
        int n = cmd.getBytes(UTF8).length;
        if (n > MAX_SHORT_BYTES) {
            throw new IllegalArgumentException(
                    "cmd too long: " + n + "B > " + MAX_SHORT_BYTES + "B -> " + cmd);
        }
    }

    /** 禁止串联与内嵌循环/等待（短命令与分片通道都适用）。 */
    public static void ensureNoChain(String cmd) {
        String c = cmd;
        bad(c, ";", "分号串联");
        bad(c, "&&", "&& 串联");
        bad(c, "||", "|| 串联");
        bad(c, "\n", "换行");
        bad(c, "\r", "回车");
        bad(c, "\t", "制表符");
        bad(c, "`", "反引号命令替换");
        bad(c, "$(", "$() 命令替换");
        bad(c, "for ", "内嵌 for 循环");
        bad(c, "while ", "内嵌 while 循环");
        bad(c, "until ", "内嵌 until 循环");
        bad(c, "sleep", "内嵌 sleep 等待");
        bad(c, " & ", "后台执行");
        if (c.endsWith("&")) {
            throw new IllegalArgumentException("cmd must not end with &: " + cmd);
        }
    }

    private static void bad(String cmd, String token, String why) {
        if (cmd.contains(token)) {
            throw new IllegalArgumentException("禁用的命令组成（" + why + "）：" + cmd);
        }
    }

    /* ------------------------------ 执行 ------------------------------ */

    /** beta38：用单调时钟计时，避免系统校时/用户改时间导致 3s 间隔被跳过或休眠超长。 */
    private static long monoNow() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable t) {
            return System.currentTimeMillis();
        }
    }

    /** 两条命令之间的强制间隔（含上一条为分片/探活的情况）。 */
    private static void gap() {
        long wait = MIN_GAP_MS - (monoNow() - sLastAt);
        if (sLastAt > 0 && wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** beta38：把 MeterRpc 内部记录的真实失败原因写回 R.err，避免前端只能看到笼统的「无响应」。 */
    private static void fillTransportError(R r) {
        if (r == null || r.ok) {
            return;
        }
        if (r.err == null || r.err.length() == 0) {
            String le = MeterRpc.lastError;
            if (le != null && le.length() > 0) {
                r.err = le;
            }
        }
    }

    /**
     * 30510 探活（beta3）：与正式命令共用同一把闸门、同一把 MeterRpc 锁与同一套熔断判据。
     *
     * <p>旧实现（SrChejiDeployer.probeTcp）只 connect 后立刻 close，不排队、不受间隔约束，
     * 在单连接串行服务上等于插了一次无效在途请求。探活统一发 echo 哨兵，能拿到 RPC_OK 才算可用。
     */
    public static boolean probe(String host) {
        R r = new R();
        String h = (host == null || host.length() == 0) ? host() : host;
        r.cmd = "echo RPC_OK#";
        r.bytes = r.cmd.getBytes(UTF8).length;
        synchronized (GATE) {
            gap();
            long t0 = System.currentTimeMillis();
            String out = "";
            try {
                out = MeterRpc.exec(h, r.cmd, PROBE_TIMEOUT_MS, MeterRpc.CONNECT_TIMEOUT_MS);
            } catch (Throwable t) {
                r.err = String.valueOf(t);
            }
            long t1 = System.currentTimeMillis();
            r.rawLen = MeterRpc.lastRawLen;
            sLastAt = monoNow();
            sSeq++;
            r.seq = sSeq;
            r.ms = t1 - t0;
            r.out = out == null ? "" : out;
            r.empty = r.out.trim().length() == 0;
            r.partial = MeterRpc.isPartial();
            r.ok = (!r.empty) && r.err.length() == 0 && !r.partial;
            fillTransportError(r);
            sLast = r;
            Log.i(TAG, "rpc-probe| " + r.brief() + " raw=" + MeterRpc.lastRawLen
                    + " host=" + h);
        }
        return r.ok;
    }

    private static R exec(String cmd, int timeoutMs, String kind) {
        R r = new R();
        r.cmd = cmd;
        r.bytes = cmd.getBytes(UTF8).length;

        synchronized (GATE) {
            gap();

            /* 熔断（beta3）：通道判定异常（连续 3 次空回包 / 连续 3 次连不上）时不再下发。
               异常回放态下继续发命令只会继续空转，还把串行槽占住，让恢复命令更难进来。
               解除方式：用户显式重新部署或一键还原时调用 MeterRpc.rearm()。 */
            if (MeterRpc.broken()) {
                r.out = "";
                r.empty = true;
                r.partial = false;
                r.ok = false;
                r.ms = 0;
                r.err = "channel-broken empty=" + MeterRpc.emptyStreak()
                        + " conn=" + MeterRpc.connStreak();
                sLast = r;
                Log.w(TAG, "rpc-blocked| kind=" + kind + " cmd=\"" + cmd + "\" " + r.err);
                return r;
            }

            long t0 = System.currentTimeMillis();
            String out = null;
            try {
                out = MeterRpc.exec(host(), cmd, timeoutMs, MeterRpc.CONNECT_TIMEOUT_MS);
            } catch (Throwable t) {
                r.err = String.valueOf(t);
            }
            long t1 = System.currentTimeMillis();
            r.rawLen = MeterRpc.lastRawLen;
            sLastAt = monoNow();
            sSeq++;
            r.seq = sSeq;
            r.ms = t1 - t0;
            r.out = out == null ? "" : out;
            r.empty = r.out.trim().length() == 0;
            r.partial = MeterRpc.isPartial();
            if ("background".equals(kind)) {
                /* v1.10.115 对齐：后台拉起命令（如 sh /data/sr/srboot.sh &）成功时通常没有 stdout，
                 * 「空输出」属正常；只要收到完整回帧（rawLen ≥ HDR_LEN+1）、未半截超时且无通道错误，
                 * 就视为成功下发。熔断/连接失败时 MeterRpc 会把 lastRawLen 置 0。 */
                r.ok = r.err.length() == 0 && !r.partial && r.rawLen >= MeterRpc.HDR_LEN + 1;
            } else {
                r.ok = (!r.empty) && r.err.length() == 0 && !r.partial;
            }
            fillTransportError(r);
            sLast = r;

            /* 失败不重试（R7）：这里只记录，重发由 LinkSession 退避驱动 */
            Log.i(TAG, "rpc| kind=" + kind + " " + r.brief()
                    + " raw=" + MeterRpc.lastRawLen + " txid=" + MeterRpc.lastTxid
                    + " host=" + host());
            if (r.err.length() > 0) {
                Log.w(TAG, "rpc-fail| kind=" + kind + " cmd=\"" + cmd + "\" err=" + r.err);
            }
        }
        return r;
    }

    /* ------------------------------ KV 解析 ------------------------------ */

    /** 从单行 KV 回包里取某个键的值，取不到返回 ""。 */
    public static String kv(String out, String key) {
        if (out == null || key == null) {
            return "";
        }
        String s = out.trim();
        String pre = key + "=";
        int i = 0;
        while (i < s.length()) {
            if (s.startsWith(pre, i)) {
                int from = i + pre.length();
                int to = from;
                while (to < s.length() && !isSep(s.charAt(to))) {
                    to++;
                }
                return s.substring(from, to);
            }
            int sp = s.indexOf(' ', i);
            if (sp < 0) {
                break;
            }
            i = sp + 1;
        }
        return "";
    }

    private static boolean isSep(char c) {
        return c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == ';';
    }

    /** "1" / "true" / "ok" 视为真。 */
    public static boolean truthy(String v) {
        if (v == null) {
            return false;
        }
        String s = v.trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "ok".equalsIgnoreCase(s);
    }

    public static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > 220 ? t.substring(0, 220) + "..." : t;
    }
}
