package com.show.p7;

import android.util.Log;

import org.json.JSONObject;

/**
 * v2.2.25-beta40：导航数据源（左侧导航信息卡片用）。
 *
 * 取数链路（与《SR_车速与导航读取_实现说明》§2 一致）：
 *   com.xiaopeng.montecarlo（导航进程）→ logcat → 关键字过滤 → 逐行解析 → 静态字段 → getNav() 出 JSON。
 *
 * 关键约束（照抄文档，勿简化）：
 *  1) handleLine 四条入口顺序不能乱：结束关键字 → 实时行 → 播报 → 广播 JSON；
 *  2) 广播 JSON 必须"有才写"，不能整体覆盖（字段稀疏，缺键会把好值抹成 -1，卡片闪一下没）；
 *  3) segmentRemainDist / routeRemainDist 必须带 now-lastLiveAt>10s 保护（防 60s 旧广播盖掉 3s 实时值）；
 *  4) nextManeuverID 必须带 now-lastTtsAt>300s 保护（箭头以播报为准）；
 *  5) leadingInt 限制的是位数（i<9），不是数值大小（曾因 n<9 让 16968 米变成 1 米）；
 *  6) json() 里 guide==false 时把 maneuver/segment/nextManeuverDist/road 改写为 -1/-1/-1/""，
 *     route==false 时把 dist/time/arrive 改写为 -1/-1/""，前端即可信任"真就一定有值"；
 *  7) getNav() 在 WebView 的 JS 线程被同步调用，只读静态字段，禁止任何 IO；
 *  8) 退出导航靠 clear() 关键字（导航进程常驻，pidof 一直有值，不能等 90s 过期）。
 *
 * 与 P7Show 现有 ADB 链路的关系：复用 MainActivity 里已认证的 AdbClient（127.0.0.1:5050），
 * 不新建连接、不改端口，execShell 内部靠 ioLock 与车辆数据轮询串行化。
 */
public final class NavSource {

    private static final String TAG = "P7Show-Nav";

    /** 导航进程包名 */
    private static final String NAV_PKG = "com.xiaopeng.montecarlo";

    /** 过期兜底：150 s（导航广播/实时行停放时约 60s 一条；90s 窗口在停放时太窄，容易把卡片误隐藏） */
    private static final long HOLD_MS = 150000L;

    /** 轮询周期：源码 200 ms，P7Show 侧 ADB 通道与车辆数据轮询共用，放慢到 1500 ms */
    private static final int POLL_MS = 1500;

    /** pid 缓存有效期 */
    private static final long PID_TTL_MS = 60000L;

    // beta52：新增 onShowNaviManeuver（高德标准图标编号，转向箭头的权威来源）
    private static final String GREP_KEYS =
            "updateNaviInfo data=|updateNaviStop|link left distance|playTTS:|onStopNavi|exitNavi|onShowNaviManeuver";

    // ---------- 解析后的静态字段（只由 sr-nav 线程写，JS 线程只读） ----------
    private static int maneuverId = -1;
    private static int segmentM = -1;
    private static int nextManeuverM = -1;
    private static int routeM = -1;
    private static int routeSec = -1;
    private static String road = "";
    private static String arrive = "";
    private static String lastTts = "";

    // ---------- beta52 新增：实时转向种类（箭头不再用静态字形表猜） ----------
    /** 高德标准图标编号 AMapNaviIconType（onShowNaviManeuver 进段即打，权威源） */
    private static int amapId = -1;
    private static long amapAt = 0L;
    /** 播报解析出的转向种类，以及它所属的导航层编号（编号一变播报立即作废，不挂旧动作） */
    private static String ttsKind = "";
    private static int ttsKindFor = -1;
    private static long ttsKindAt = 0L;
    /** 复合播报里的第二个路口（"左转，随后80米右转"）：动作种类 + 距第二个路口的距离 */
    private static String ttsNextKind = "";
    private static int ttsNextM = -1;

    private static long guideAt = 0L;
    private static long at = 0L;
    private static long lastLiveAt = 0L;
    private static long lastTtsAt = 0L;

    // ---------- 运行态 ----------
    private static volatile boolean started = false;
    private static volatile AdbClient adb;
    private static int navPid = -1;
    private static long navPidAt = 0L;
    private static boolean usePid = true;
    private static int emptyRounds = 0;

    private NavSource() {
    }

    /** 幂等启动：MainActivity 里 adbClient 创建后调用一次即可。 */
    public static void start(final AdbClient client) {
        adb = client;
        if (started) {
            return;
        }
        started = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                // beta69：常驻通道是唯一数据源，移除「静默 5s 就切回 adb 轮询」的兜底。
                // 依据：旧版本靠 adb 轮询能实时取到数，说明数据源与解析规则本身没问题；
                // 改常驻后读不到，故障只可能在常驻链路（logcat 全量回放顶死管道、
                // 脚本实例泄漏、accept 串行占用导致新连接进不来），修链路即可。
                // 应用层再加延时判定/多层兜底只会掩盖故障，故不再触发任何 adb 轮询。
                // 链路进程与连接的健康由 NavStreamDeployer 巡检负责恢复，本线程只记录状态。
                long lastWarnAt = 0L;
                while (true) {
                    try {
                        long now = System.currentTimeMillis();
                        long idle = streamAt > 0 ? (now - streamAt) : -1L;
                        if (idle < 0 || idle > 30000L) {
                            if (now - lastWarnAt > 60000L) {
                                lastWarnAt = now;
                                Log.w(TAG, "stream silent idle=" + idle + " total=" + streamTotal
                                        + " dropped=" + streamDropped);
                            }
                        }
                    } catch (Throwable th) {
                        // 任何异常都不能杀死线程
                    }
                    try {
                        Thread.sleep(10000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "p7-nav");
        t.setDaemon(true);
        t.start();
        // beta36 r3：常驻流兜底轮询 + 启动/重启预热。
        // 常驻流只推「连接之后」的新行；App 重启后 updateNaviInfo（约 1 分钟一条）要等到下一分钟才有，
        // 期间卡片缺转向图标与剩余时间。这里先做最多 8 次（约 12s）的预热轮询，从 logcat 历史里把
        // 最近的 updateNaviInfo / link left distance 读回来；之后仅当常驻流静默超过 9s 才轮询兜底。
        Thread fb = new Thread(new Runnable() {
            @Override
            public void run() {
                int primeLeft = 8;
                long lastTryAt = 0L;
                while (true) {
                    try {
                        AdbClient c = adb;
                        if (c != null && c.isConnected()) {
                            long now = System.currentTimeMillis();
                            boolean needPrime = primeLeft > 0 && (routeSec < 0 || maneuverId < 0);
                            boolean silent = !streamFreshWithin(9000L);
                            if (needPrime || silent) {
                                long gap = needPrime ? 1500L : 2000L;
                                if (now - lastTryAt >= gap) {
                                    lastTryAt = now;
                                    fallbackPolls++;
                                    if (needPrime) primeLeft--;
                                    poll();
                                }
                            }
                        }
                    } catch (Throwable th) {
                        // 兜底轮询异常不能杀死线程
                    }
                    try {
                        Thread.sleep(700L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "p7-nav-fallback");
        fb.setDaemon(true);
        fb.start();
        Log.i(TAG, "NavSource started, pkg=" + NAV_PKG + " poll=" + POLL_MS + "ms");
    }

    /** JS 桥入口：只读静态字段拼 JSON，禁止 IO。 */
    public static String json() {
        boolean g = guideFresh();
        boolean r = routeFresh();
        // beta52：转向种类在这里裁决（高德 > 播报 > 旧猜表），前端只认 turn 字符串、不再自己查字形表
        String tk = g ? iconKind() : "";
        String nk = g ? nextIconKind() : "";
        StringBuilder b = new StringBuilder(256);
        b.append("{\"ok\":").append(g || r)
                .append(",\"turnIcon\":\"").append(esc(lastTts)).append('"')
                .append(",\"guide\":").append(g)
                .append(",\"route\":").append(r)
                .append(",\"turn\":\"").append(tk).append('"')
                .append(",\"turnName\":\"").append(esc(nameOfKind(tk))).append('"')
                .append(",\"nextTurn\":\"").append(nk).append('"')
                .append(",\"nextTurnName\":\"").append(esc(nameOfKind(nk))).append('"')
                .append(",\"nextDist\":").append(g ? nextDistM() : -1)
                .append(",\"maneuver\":").append(g ? maneuverId : -1)
                .append(",\"segment\":").append(g ? segmentM : -1)
                .append(",\"nextManeuverDist\":").append(g ? nextManeuverM : -1)
                .append(",\"road\":\"").append(esc(g ? road : "")).append('"')
                .append(",\"dist\":").append(r ? routeM : -1)
                .append(",\"time\":").append(r ? routeSec : -1)
                .append(",\"arrive\":\"").append(esc(r ? arrive : "")).append('"')
                .append('}');
        return b.toString();
    }

    /** 诊断用：给参数页/控制台看当前状态。 */
    public static String debug() {
        return json() + " pid=" + navPid + " usePid=" + usePid + " streamFresh=" + streamFresh() + " streamTotal=" + streamTotal + " streamDrop=" + streamDropped
                + " streamAge=" + (streamAt > 0 ? (System.currentTimeMillis() - streamAt) : -1)
                + " fallbackPolls=" + fallbackPolls
                + " guideAge=" + (guideAt > 0 ? (System.currentTimeMillis() - guideAt) : -1)
                + " seg=" + segmentM + " man=" + maneuverId;
    }

    // ================= 内部实现 =================

    // ================= v2.2.8-beta56：常驻推流入口 =================

    /** adb 轮询总开关：常驻推流上线后彻底关闭（保留原实现便于回归对比与排障）。 */
    private static final boolean USE_ADB_POLL = false;
    /** 运行期开关：默认取 USE_ADB_POLL（false）。用非 final 变量是为了让原轮询循环保留可达性，便于回归时打开。 */
    private static volatile boolean pollEnabled = USE_ADB_POLL;
    /** 常驻流最后一行到达时间 / 累计行数 / 因历史回放丢弃行数（诊断用）。 */
    private static volatile long streamAt = 0L;
    private static volatile long streamTotal = 0L;
    private static volatile long streamDropped = 0L;
    /** beta65：常驻通道空闲超过该时长即自动切回 adb 轮询兜底（导航不能因为一条通道挂了就整片空白）。 */
    private static final long FALLBACK_IDLE_MS = 5000L;
    /** beta65：兜底轮询周期。比常驻期更慢，避免与车况轮询抢 adb 通道。 */
    private static final int FALLBACK_POLL_MS = 3000;
    /** beta65：兜底轮询累计执行次数（诊断用）。 */
    private static volatile long fallbackPolls = 0L;
    /** 历史行容忍窗：logcat -v epoch 首次会回放整个缓冲，早于该窗的行一律丢弃。 */
    private static final long STREAM_REPLAY_TOLERANCE_MS = 5000L;

    /**
     * 常驻流入口：由 NavStreamServer 的接收线程逐行调用，不做任何 IO，也不拼命令。
     * 与 poll() 的分工：poll() 是「拼一条 logcat -d 命令走 adb 通道执行后整段送进来」，
     * 这里则是 shell 常驻脚本持续推来的实时行，逐行进入同一套 handleLine 解析。
     */
    public static void feedLine(String line) {
        if (line == null) return;
        String s = line.trim();
        if (s.length() == 0) return;
        long now = System.currentTimeMillis();
        long lineMs = epochOf(s);
        if (lineMs > 0 && now - lineMs > STREAM_REPLAY_TOLERANCE_MS) {
            streamDropped++;
            return;
        }
        streamAt = now;
        streamTotal++;
        try {
            handleLine(s, now);
        } catch (Throwable th) {
            // 单行异常不能断流
        }
    }

    /** 常驻流是否新鲜（15s 内来过行）。 */
    public static boolean streamFresh() {
        long at = streamAt;
        return at > 0 && System.currentTimeMillis() - at < 15000L;
    }

    /** beta65：常驻流在指定窗口内是否来过行（兜底判据，窗口比 streamFresh 更紧）。 */
    private static boolean streamFreshWithin(long ms) {
        long at = streamAt;
        return at > 0 && System.currentTimeMillis() - at < ms;
    }

    /**
     * beta65：导航通道自检串（参数页展示）。
     * 一眼可判：age=-1 说明常驻一行都没进来；total 涨但 guide=false 说明进了行但解析不出指引；
     * fallbackPolls 自 beta69 起恒为 0：常驻通道是唯一数据源，已移除 adb 轮询兜底。
     */
    public static String diag() {
        long at = streamAt;
        long age = at > 0 ? System.currentTimeMillis() - at : -1L;
        return "age=" + age + " total=" + streamTotal + " dropped=" + streamDropped
                + " fallback=" + fallbackPolls + " guideAt=" + (guideAt > 0 ? System.currentTimeMillis() - guideAt : -1L)
                + " seg=" + segmentM + " man=" + maneuverId + " stream=" + streamFresh();
    }

    /** 从 "1733567890.123 ..." 取行首 epoch 毫秒；取不到返回 -1。 */
    private static long epochOf(String s) {
        int n = s.length();
        int i = 0;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i < 10) return -1L;
        try {
            long ms = Long.parseLong(s.substring(0, i)) * 1000L;
            if (i + 1 < n && s.charAt(i) == '.') {
                int j = i + 1;
                int digits = 0;
                int frac = 0;
                while (j < n && digits < 3 && s.charAt(j) >= '0' && s.charAt(j) <= '9') {
                    frac = frac * 10 + (s.charAt(j) - '0');
                    j++;
                    digits++;
                }
                while (digits < 3) {
                    frac *= 10;
                    digits++;
                }
                ms += frac;
            }
            return ms;
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static void poll() {
        AdbClient c = adb;
        if (c == null || !c.isConnected()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (navPid <= 0 || now - navPidAt > PID_TTL_MS) {
            navPid = ensurePid(c);
            navPidAt = now;
            // beta65：pidof 拿不到（进程名与预期不符 / 无权限读 pidof）时不再直接 clear() 返回——
            // 那等于把「pid 查不到」当成「没开导航」，兜底轮询会永久空转。
            // 改为退化成全量 logcat + 关键字过滤，退出导航仍由 updateNaviStop/exitNavi 关键字清空。
            usePid = navPid > 0;
        }
        // beta36 r4：P7 的 adb shell 不认单引号（raw `grep -E 'a|b'` 会被当字面量导致恒空），
        // 改用无引号的 ERE：空格写成 `.`、分支写成 `\|`（实测 `... | grep -E a\|b | tail` 可正常取数）。
        String pat = grepPat();
        String cmd;
        if (usePid) {
            cmd = "logcat -v epoch -d --pid=" + navPid + " -t 400 | grep -E " + pat + " | tail -n 20";
        } else {
            cmd = "logcat -v epoch -d -t 4000 | grep -E " + pat + " | tail -n 30";
        }
        String out = exec(c, cmd);
        if (out == null) {
            return;                      // 通道异常：保持上一帧，交给 90 s 过期兜底
        }
        if (out.length() == 0) {
            emptyRounds++;
            if (emptyRounds >= 3) {
                navPid = -1;             // 触发下一轮重查 pid
                if (usePid && emptyRounds >= 6) {
                    usePid = false;      // --pid 不被支持/日志被清空：退化为全量 logcat + 关键字过滤
                    Log.w(TAG, "logcat --pid empty too long, fallback to keyword-only mode");
                }
            }
            return;
        }
        emptyRounds = 0;
        long t = System.currentTimeMillis();
        String[] lines = out.split("\n");
        for (String line : lines) {
            handleLine(line, t);
        }
    }

    private static int ensurePid(AdbClient c) {
        String out = exec(c, "pidof " + NAV_PKG);
        if (out == null || out.length() == 0) {
            return -1;
        }
        for (String part : out.trim().split("\\s+")) {
            int v = leadingInt(part);
            if (v > 0) {
                return v;
            }
        }
        return -1;
    }

    /** beta36 r4：GREP_KEYS → 无引号 ERE（空格→`.`，`|`→`\|`），供 raw adb shell 的 grep -E 使用。 */
    private static String grepPat() {
        try {
            String[] parts = GREP_KEYS.split("\\|");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append("\\|");
                sb.append(parts[i].replace(" ", "."));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "updateNaviInfo";
        }
    }

    private static String exec(AdbClient c, String cmd) {
        if (c == null) {
            return null;
        }
        String r;
        try {
            r = c.execShell(cmd);
        } catch (Throwable th) {
            return null;
        }
        if (r == null) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(r);
            if (!o.optBoolean("ok", false)) {
                return null;
            }
            return o.optString("output", "");
        } catch (Throwable th) {
            return null;
        }
    }

    /**
     * 四条入口顺序不能乱：结束关键字 → 实时行 → 播报 → 广播 JSON。
     */
    private static void handleLine(String line, long now) {
        if (line == null || line.length() == 0) {
            return;
        }
        // 1) 结束导航（导航进程还在，pidof 不会消失，必须靠关键字立刻清空）
        if (line.contains("updateNaviStop") || line.contains("onStopNavi") || line.contains("exitNavi")) {
            clear();
            return;
        }
        // 2) 实时行：约 3 s 一条，segmentRemainDist 的优先来源
        if (line.contains("link left distance")) {
            int p = line.indexOf("link left distance");
            if (p >= 0 && line.length() > p + 19) {
                int v = leadingInt(line.substring(p + 19));
                if (v >= 0 && v < 100000) {
                    segmentM = v;
                    guideAt = now;
                    lastLiveAt = now;
                }
                // beta44：续命心跳——「link left distance」约 3 s 一条，出现即代表导航仍在进行。
                // 此时若已经拿到过全程里程/时间，就顺带把 at 刷新到当前时刻，避免广播稀疏时
                // routeFresh() 在 90 s 后判定过期，导致「剩余里程 / 剩余时间 / 到达电量」整行消失。
                if (routeM >= 0 || routeSec >= 0) {
                    at = now;
                }
            }
            int a = line.indexOf("mCurRouteName:");
            if (a >= 0) {
                int b = line.indexOf(",mNaviInfo", a);
                String rn = (b > a) ? line.substring(a + 14, b) : line.substring(a + 14);
                rn = clean(rn);
                if (rn.length() > 0) {
                    road = rn;
                }
            }
            // beta36：实时行同时带 total distance（全程剩余里程），比 updateNaviInfo 的 60s 广播更新鲜
            int td = line.indexOf("total distance:");
            if (td >= 0) {
                int v = leadingInt(line.substring(td + 15).trim());
                if (v >= 0 && v < 2000000) {
                    routeM = v;
                    at = now;
                }
            }
            return;
        }
        // 2.5) beta52：高德标准图标编号 —— 进段即打、不等语音，同一含义稳定，转向箭头的权威源
        //      形如：NAV_GuideServiceWrapper: onShowNaviManeuver maneuverId=3
        if (line.contains("onShowNaviManeuver")) {
            int p = line.indexOf("maneuverId=");
            if (p >= 0) {
                int v = leadingInt(line.substring(p + 11));
                if (v >= 0) {
                    if (v != amapId) {
                        amapId = v;
                        Log.i(TAG, "[navi-icon] 高德编号" + v + " -> " + kindOfAmap(v));
                    }
                    amapAt = now;
                    guideAt = now;
                }
            }
            return;
        }
        // 3) 播报：高德编号缺席时的语义证据（注意与 nextManeuverID 是两套编号，不能混用）
        if (line.contains("playTTS:")) {
            int p = line.indexOf("playTTS:");
            String txt = (p >= 0) ? line.substring(p + 8) : "";
            txt = clean(txt);
            if (txt.length() > 80) {
                txt = txt.substring(0, 80);
            }
            if (txt.length() > 0) {
                lastTts = txt;
                lastTtsAt = now;
                int id = ttsManeuver(txt);
                if (id >= 0) {
                    maneuverId = id;
                    guideAt = now;
                }
                // beta52：播报切成"当前动作 + 随后动作"，后者给中央上方浮窗的第二条指引
                parseTts(txt, now);
            }
            return;
        }
        // 4) 广播 JSON：字段稀疏，逐字段"有才写"
        if (line.contains("updateNaviInfo data=")) {
            int p = line.indexOf("updateNaviInfo data=");
            int b = line.indexOf('{', p);
            int e = line.lastIndexOf('}');
            if (b < 0 || e <= b) {
                return;
            }
            JSONObject root;
            try {
                root = new JSONObject(line.substring(b, e + 1));
            } catch (Throwable th) {
                return;
            }
            JSONObject navi = root.optJSONObject("navi");
            if (navi == null) {
                navi = root;
            }
            int v = navi.optInt("segmentRemainDist", -1);
            if (v >= 0 && v < 100000 && now - lastLiveAt > 10000L) {
                segmentM = v;
                guideAt = now;
            }
            v = navi.optInt("nextManeuverID", -1);
            // beta36：实测 12-21 该固件 updateNaviInfo 的 nextManeuverID 与高德图标编号同表
            // （nextManeuverID=3 时原生卡片为右转箭头）。不再因为近期有播报而丢弃最新编号；
            // 箭头优先级由 iconKind() 统一裁决（onShowNaviManeuver > 当前层播报 > 本编号高德表 > 旧兜底）。
            if (v >= 0) {
                maneuverId = v;
                guideAt = now;
            }
            v = navi.optInt("nextManeuverDist", -1);
            if (v >= 0 && v < 100000) {
                nextManeuverM = v;
            }
            String rn = clean(navi.optString("curRouteName", ""));
            if (rn.length() > 0) {
                road = rn;
            }
            v = navi.optInt("routeRemainDist", -1);
            // beta44 根因修复：原判断带 `now - lastLiveAt > 10000L`，而 lastLiveAt 只由「link left distance」
            // 实时行（约 3 s 一条）写入 —— 同一个 poll 批次里实时行先跑，到这条时差值恒为 0，
            // 守卫永远不成立，routeM 永远停在 -1，routeFresh() 随之恒为 false，
            // 「剩余里程 / 剩余时间 / 到达电量」被 json() 强制改成 -1 / -1 / ""，卡片只能显示「--公里 --」。
            // 全程里程只有广播这一个来源，不存在被实时行覆盖的风险；logcat 行按时间升序解析，后解析即更新，故去掉该守卫。
            if (v >= 0 && v < 2000000) {
                routeM = v;
                at = now;
            }
            v = navi.optInt("routeRemainTime", -1);
            if (v >= 0 && v < 86400) {
                routeSec = v;
                at = now;
            }
            String hhmm = extractHhmm(navi.optString("routeRemainTimeStr", ""));
            if (hhmm.length() == 0) {
                hhmm = extractHhmm(navi.optString("routeRemainTimeHourMinuteStr", ""));
            }
            if (hhmm.length() > 0) {
                arrive = hhmm;
                at = now;
            }
        }
    }

    private static boolean guideFresh() {
        long now = System.currentTimeMillis();
        return guideAt > 0 && now >= guideAt && now - guideAt < HOLD_MS && segmentM >= 0;
    }

    private static boolean routeFresh() {
        long now = System.currentTimeMillis();
        // beta44：原条件要求 routeM>=0 且 routeSec>=0 同时成立，任一字段缺失（routeRemainTime 未下发 /
        // routeRemainTimeStr 抽不出 HH:MM）就会让整行 route 判假，里程与到达时刻被一起抹掉。
        // 改为「至少有一个有效 route 字段」即视为有效，缺的字段由前端显示 --。
        boolean hasRoute = routeM >= 0 || routeSec >= 0 || arrive.length() > 0;
        return at > 0 && now >= at && now - at < HOLD_MS && hasRoute;
    }

    private static void clear() {
        maneuverId = -1;
        segmentM = -1;
        nextManeuverM = -1;
        routeM = -1;
        routeSec = -1;
        road = "";
        arrive = "";
        // beta52：转向种类一路全清，避免退出导航后箭头还挂着上一个动作
        amapId = -1;
        amapAt = 0L;
        ttsKind = "";
        ttsKindFor = -1;
        ttsKindAt = 0L;
        ttsNextKind = "";
        ttsNextM = -1;
        guideAt = 0L;
        at = 0L;
        lastLiveAt = 0L;   // beta44：退出导航时一并清空实时行时间戳，避免下次导航开局被上轮的差值守卫影响
    }

    // ================= beta52：转向种类裁决（高德 > 播报 > 旧猜表） =================
    //
    // 背景（《M5 · 转向栏实现详解（高德编号映射复核）》）：转向箭头必须"指哪指哪"，
    // 而 nextManeuverID 的同一号码在不同路口含义会变（实车记录：3 号既学过左转也学过右转），
    // 不能作依据；真正权威的是导航自己画箭头时打的高德标准图标编号 AMapNaviIconType。
    // 因此这里的四级顺序与文档一致：高德编号 > 当前播报 > 旧猜表（最后兜底）。

    /** 当前这一步的转向种类；返回 "" 表示认不出，前端退回旧字形表兜底 */
    private static String iconKind() {
        // 1) 高德编号：权威源，认不出（kindOfAmap 为空）就自动退下一级，绝不硬套错的。
        //    这里不加时间窗：长直行段可能几分钟不重打编号，编号过期退回猜表反而会画错，
        //    退出导航时 clear() 会把它清掉，导航数据过期由外层 guideFresh() 拦住。
        if (amapId >= 0) {
            String k = kindOfAmap(amapId);
            if (k.length() > 0) {
                return k;
            }
        }
        // 2) 当前播报：只在同一导航层编号名下有效，过路口号码一变立刻作废
        if (ttsKind.length() > 0 && ttsKindFor >= 0 && ttsKindFor == maneuverId) {
            return ttsKind;
        }
        // 2.5) beta36：本固件 updateNaviInfo.nextManeuverID 与高德图标同表（实车 nextManeuverID=3 = 右转），
        //      作为没有 onShowNaviManeuver / 播报时的主依据；认不出再落旧猜表
        String mk = kindOfManeuverTable(maneuverId);
        if (mk.length() > 0) {
            return mk;
        }
        // 3) 旧猜表：只在老固件不打 onShowNaviManeuver 时才会走到这里
        return kindOfLegacy(maneuverId);
    }

    /** beta36：updateNaviInfo.nextManeuverID → 高德图标编号同表（见 handleLine 注释与实车 12-21 验证） */
    private static String kindOfManeuverTable(int id) {
        return id >= 0 ? kindOfAmap(id) : "";
    }

    /** 第二个路口的转向种类（多条指引用）；只有复合播报能给出 */
    private static String nextIconKind() {
        return ttsNextKind;
    }

    /** 第二个路口的距离：复合播报解析值优先，其次是广播里的 nextManeuverDist */
    private static int nextDistM() {
        if (ttsNextM >= 0) {
            return ttsNextM;
        }
        return nextManeuverM;
    }

    /** 高德 AMapNaviIconType → 转向种类（官方表；2/3/8/15/20 已实车逐条对照） */
    private static String kindOfAmap(int id) {
        switch (id) {
            case 2:  return "LEFT";
            case 3:  return "RIGHT";
            case 4:  return "SLIGHT_LEFT";
            case 5:  return "SLIGHT_RIGHT";
            case 6:  return "HARD_LEFT";
            case 7:  return "HARD_RIGHT";
            case 8:  return "UTURN";
            case 9:  return "STRAIGHT";
            case 10: return "VIA";
            case 11: return "ENTRY_RING";
            case 12: return "LEAVE_RING";
            case 15: return "ARRIVE";
            case 19: return "UTURN_RIGHT";
            case 20: return "STRAIGHT";
            default: return "";
        }
    }

    /** 旧下一分叉编号 → 种类：整张表只有「2 = 掉头」一条实车实证，其余不猜 */
    private static String kindOfLegacy(int id) {
        if (id == 2) {
            return "UTURN";
        }
        return "";
    }

    /** 播报文本 → 转向种类；判词顺序照文档：掉头 → 环岛 → 到达 → 斜向 → 左右转 → 直行 */
    private static String kindOfText(String s) {
        if (s == null || s.length() == 0) {
            return "";
        }
        if (s.contains("掉头")) {
            return "UTURN";
        }
        if (s.contains("驶出环岛") || s.contains("出环岛") || s.contains("离开环岛")) {
            return "LEAVE_RING";
        }
        if (s.contains("环岛")) {
            return "ENTRY_RING";
        }
        if (s.contains("到达") || s.contains("目的地") || s.contains("抵达")) {
            return "ARRIVE";
        }
        if (s.contains("右前方") || s.contains("靠右前")) {
            return "SLIGHT_RIGHT";
        }
        if (s.contains("左前方") || s.contains("靠左前")) {
            return "SLIGHT_LEFT";
        }
        if (s.contains("右后方")) {
            return "HARD_RIGHT";
        }
        if (s.contains("左后方")) {
            return "HARD_LEFT";
        }
        if (s.contains("右转") || s.contains("向右")) {
            return "RIGHT";
        }
        if (s.contains("左转") || s.contains("向左")) {
            return "LEFT";
        }
        if (s.contains("直行") || s.contains("顺行") || s.contains("继续")) {
            return "STRAIGHT";
        }
        return "";
    }

    /** 种类 → 中文名（中央上方浮窗的第二行文案用） */
    private static String nameOfKind(String k) {
        if (k == null) {
            return "";
        }
        if ("LEFT".equals(k)) return "左转";
        if ("RIGHT".equals(k)) return "右转";
        if ("SLIGHT_LEFT".equals(k)) return "左前方";
        if ("SLIGHT_RIGHT".equals(k)) return "右前方";
        if ("HARD_LEFT".equals(k)) return "左后方";
        if ("HARD_RIGHT".equals(k)) return "右后方";
        if ("UTURN".equals(k)) return "掉头";
        if ("UTURN_RIGHT".equals(k)) return "右转掉头";
        if ("STRAIGHT".equals(k)) return "直行";
        if ("VIA".equals(k)) return "途经点";
        if ("ENTRY_RING".equals(k)) return "进入环岛";
        if ("LEAVE_RING".equals(k)) return "驶出环岛";
        if ("ARRIVE".equals(k)) return "到达目的地";
        return "";
    }

    /**
     * 解析播报：高德会把连续两个路口并成一句"左转，随后80米右转"。
     * 先按双字连接词切成两段（不要用单字，会把"驶出环岛"切坏），
     * 前段给当前动作，后段给"随后"那一步与它的距离。
     */
    private static void parseTts(String txt, long now) {
        if (txt == null || txt.length() == 0) {
            return;
        }
        int cut = followCut(txt);
        String first = (cut > 0) ? txt.substring(0, cut) : txt;
        String rest = (cut > 0 && cut < txt.length()) ? txt.substring(cut) : "";
        String k1 = kindOfText(first);
        if (k1.length() > 0) {
            ttsKind = k1;
            ttsKindFor = maneuverId;
            ttsKindAt = now;
        }
        if (rest.length() > 0) {
            String k2 = kindOfText(rest);
            if (k2.length() > 0) {
                ttsNextKind = k2;
                ttsNextM = cnDistance(rest);
            } else {
                ttsNextKind = "";
                ttsNextM = -1;
            }
        } else {
            // 单一动作播报：没有第二步，清掉"随后"信息，免得浮窗挂着上一路口的下一段
            ttsNextKind = "";
            ttsNextM = -1;
        }
    }

    /** 找复合播报的连接词位置（只用双字词） */
    private static int followCut(String s) {
        String[] seps = {"随后", "然后", "之后", "接着"};
        int best = -1;
        for (int i = 0; i < seps.length; i++) {
            int p = s.indexOf(seps[i]);
            if (p > 0 && (best < 0 || p < best)) {
                best = p;
            }
        }
        return best;
    }

    /** 从文案里抽"80米 / 八十米 / 1公里"这类距离，抽不到返回 -1 */
    private static int cnDistance(String s) {
        if (s == null) {
            return -1;
        }
        int i = 0;
        while (i < s.length()) {
            if (!isDigitChar(s.charAt(i))) {
                i++;
                continue;
            }
            int j = i;
            StringBuilder sb = new StringBuilder();
            while (j < s.length() && isDigitChar(s.charAt(j)) && sb.length() < 6) {
                sb.append(s.charAt(j));
                j++;
            }
            String raw = sb.toString();
            boolean ascii = true;
            for (int k = 0; k < raw.length(); k++) {
                if (raw.charAt(k) > '9') {
                    ascii = false;
                    break;
                }
            }
            int val;
            try {
                val = ascii ? Integer.parseInt(raw) : cnNum(raw);
            } catch (Throwable th) {
                val = -1;
            }
            if (val > 0 && j < s.length()) {
                if (s.charAt(j) == '公' && j + 1 < s.length() && s.charAt(j + 1) == '里') {
                    return val * 1000;
                }
                if (s.charAt(j) == '米') {
                    return val;
                }
            }
            i = j > i ? j : i + 1;
        }
        return -1;
    }

    private static boolean isDigitChar(char c) {
        if (c >= '0' && c <= '9') {
            return true;
        }
        return digitOf(c) >= 0;
    }

    private static int digitOf(char c) {
        switch (c) {
            case '零': case '〇': return 0;
            case '一': case '壹': return 1;
            case '二': case '两': case '贰': return 2;
            case '三': case '叁': return 3;
            case '四': case '肆': return 4;
            case '五': case '伍': return 5;
            case '六': case '陆': return 6;
            case '七': case '柒': return 7;
            case '八': case '捌': return 8;
            case '九': case '玖': return 9;
            default: return -1;
        }
    }

    /** 中文数字转整数：支持「八十 / 一百二 / 两千」这类常见读数 */
    private static int cnNum(String s) {
        int total = 0, section = 0, num = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            int d = digitOf(ch);
            if (d >= 0) {
                num = d;
            } else if (ch == '十') {
                section += (num == 0 ? 1 : num) * 10;
                num = 0;
            } else if (ch == '百') {
                section += (num == 0 ? 1 : num) * 100;
                num = 0;
            } else if (ch == '千') {
                section += (num == 0 ? 1 : num) * 1000;
                num = 0;
            } else if (ch == '万') {
                total += (section + num) * 10000;
                section = 0;
                num = 0;
            }
        }
        return total + section + num;
    }

    /** 播报文本 → 转向 id（0 直行 / 1 左 / 2 右 / 3 掉头 / 5 靠左 / 6 靠右） */
    private static int ttsManeuver(String s) {
        if (s == null) {
            return -1;
        }
        if (s.contains("掉头")) {
            return 3;
        }
        if (s.contains("靠左") || s.contains("向左")) {
            return 5;
        }
        if (s.contains("靠右") || s.contains("向右")) {
            return 6;
        }
        if (s.contains("左转")) {
            return 1;
        }
        if (s.contains("右转")) {
            return 2;
        }
        if (s.contains("直行") || s.contains("继续") || s.contains("沿")) {
            return 0;
        }
        return -1;
    }

    /** "上午01:07" → "01:07"；抽不到返回 "" */
    private static String extractHhmm(String s) {
        if (s == null || s.length() == 0) {
            return "";
        }
        int colon = -1;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ':' || ch == '：') {
                colon = i;
                break;
            }
        }
        if (colon <= 0 || colon + 3 > s.length()) {
            return "";
        }
        int j = colon - 1, h = 0, hn = 0;
        while (j >= 0 && Character.isDigit(s.charAt(j)) && hn < 2) {
            h = (s.charAt(j) - '0') * (int) Math.pow(10, hn) + h;
            hn++;
            j--;
        }
        int k = colon + 1, m = 0, mn = 0;
        while (k < s.length() && Character.isDigit(s.charAt(k)) && mn < 2) {
            m = m * 10 + (s.charAt(k) - '0');
            mn++;
            k++;
        }
        if (hn == 0 || mn < 2) {
            return "";
        }
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            return "";
        }
        return (h < 10 ? "0" + h : String.valueOf(h)) + ":" + (m < 10 ? "0" + m : String.valueOf(m));
    }

    /**
     * 前导整数：位数上限 9（不是数值上限 9）。
     * 早期写成 n<9 时 "91" 只剩 9、"16968" 只剩 1，里程卡永远 0.0 公里。
     */
    private static int leadingInt(String s) {
        if (s == null) {
            return -1;
        }
        int i = 0, n = 0;
        while (i < s.length() && i < 9 && Character.isDigit(s.charAt(i))) {
            n = n * 10 + (s.charAt(i) - '0');
            i++;
        }
        return i == 0 ? -1 : n;
    }

    /** 去控制字符/引号，避免把 JSON 打坏 */
    private static String clean(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\r", " ").replace("\n", " ").replace("\"", "'").replace("\\", "/");
        int a = 0, b = t.length();
        while (a < b && (t.charAt(a) == ' ' || t.charAt(a) == '[' || t.charAt(a) == '\u0000')) {
            a++;
        }
        while (b > a && (t.charAt(b - 1) == ' ' || t.charAt(b - 1) == ']' || t.charAt(b - 1) == '\u0000')) {
            b--;
        }
        return t.substring(a, b).trim();
    }

    /** JSON 出口转义：三条替换（\ → /、" → '、\n → 空格）一个都不能少 */
    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "/").replace("\"", "'").replace("\n", " ");
    }
}
