package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;

/**
 * 小地图链路自愈状态机（v2 §必改 1 / §必改 2 / §13 / §14）。
 *
 * <p>解决的核心问题：旧实现把「脚本执行返回了」当成「链路活了」，把 {@code grab=none}
 * 误判为「部署失败」并每 15 秒整包重装，而重装不修复开机入口，形成无收敛死循环。
 *
 * <p>本类只做<b>判定与分档</b>，真正的动作（redeploy / restartDaemon / onceProbe）由
 * {@link MinimapBridge} 在后台线程按返回的 {@link Tick#action} 执行，避免状态机自身阻塞。
 *
 * <p>分档（v2 §必改 2）：
 * <ul>
 *   <li>档1：{@code grab=none} → 重启守护（{@code mminstall.sh --host --port}），不整包重装；</li>
 *   <li>档2：档1 连续失败 2 次 → 先 {@code --once} 验证取帧，可用则重建基准后重启守护；</li>
 *   <li>档3：{@code --once} 也失败 → 先按 §13 排除视图问题；导航视图下连续 3 次才上报「取帧不可用」；</li>
 *   <li>档4：{@code raw=0} / empty reply 连续 3 次 → 停止全部重试，提示「需重启仪表」（唯一恢复手段）。</li>
 * </ul>
 *
 * <p>退避：15s → 30s → 60s → 120s → 240s → 上限 300s（v2 §必改 2）。
 */
public final class MinimapHeal {

    private static final String TAG = "MinimapHeal";

    private static final String SP = "minimap_heal";
    private static final String K_TIER2_FAILS = "tier2_fails";
    private static final String K_NOFRAME = "noframe_streak";
    private static final String K_ATTEMPT = "attempt";
    private static final String K_STOPPED = "stopped";
    private static final String K_STOP_REASON = "stop_reason";

    /** 退避起点（v2 §必改 2：15s → 30s → 60s → 上限 300s）。 */
    public static final long BACKOFF_MIN_MS = 15000L;
    /** 退避上限。 */
    public static final long BACKOFF_MAX_MS = 300000L;
    /** 档1 连续失败达到该次数后升档 2。 */
    public static final int TIER2_AFTER = 2;
    /** 导航视图下连续 NOFRAME 达到该次数才上报「取帧不可用」。 */
    public static final int NOFRAME_LIMIT = 3;
    /** raw=0 连续次数上限（与 MeterRpc.emptyStreak 对齐）。 */
    public static final int RAW_ZERO_LIMIT = 3;

    private static final Object LOCK = new Object();
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 状态机期望执行的动作。 */
    public enum Action {
        /** 未到退避时间点，本轮不动。 */
        IDLE,
        /** 档1：重启守护（mminstall.sh --host --port）。 */
        RESTART_DAEMON,
        /** 档2：先 --once 验证，再重建基准并重启守护。 */
        REBUILD_BASE,
        /** 安装器缺失/损坏，需要整包重投（真正的 deploy，而非每 15s 的盲目重装）。 */
        REDEPLOY,
        /** §13：非导航/行驶视图，记「待视图」，不计失败次数。 */
        WAIT_VIEW,
        /** 档3：导航视图下连续 NOFRAME，上报「取帧不可用」。 */
        STOP_FRAME_UNAVAILABLE,
        /** 档4：30510 通道异常，停止全部重试，提示重启仪表。 */
        STOP_NEED_METER_REBOOT,
        /** 链路健康（ok=1 且 grab!=none 且 boot!=none）。 */
        HEALTHY
    }

    /** 一次判定的结果快照。 */
    public static final class Tick {
        public Action action = Action.IDLE;
        public MmRpcDeployer.Status status;
        public String note = "";
        public long backoffMs;
        public int attempt;
        public int tier2Fails;
        public int noFrameStreak;
        public String stopReason = "";
    }

    private static volatile long sNextAtMs;
    private static volatile boolean sBusy;

    private MinimapHeal() {
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    /** 供前端通过 JSBridge 上报：当前是否导航/行驶视图（默认按导航视图保守处理）。 */
    public static void setNavView(boolean nav) {
        sNavView = nav;
    }

    private static volatile boolean sNavView = true;

    /**
     * 判定一轮自愈动作。
     *
     * @param ctx    上下文（仅用于持久化失败计数与错误日志落盘）
     * @param status 已解析的 {@code --status}；传 null 表示通道未回包
     * @param errOut {@code --once} 的原始输出（可为空），失败时全文落盘供排障
     */
    public static Tick tick(Context ctx, MmRpcDeployer.Status status, String errOut) {
        Tick t = new Tick();
        t.status = status;
        SharedPreferences p = sp(ctx);
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            t.attempt = p.getInt(K_ATTEMPT, 0);
            t.tier2Fails = p.getInt(K_TIER2_FAILS, 0);
            t.noFrameStreak = p.getInt(K_NOFRAME, 0);

            // ---- 档4：通道级故障优先，任何分档都不许越过它继续灌请求 ----
            // beta31（测试端 v2 §5.1）：熔断只认「连接类失败」，且必须最终可自恢复。
            // 旧逻辑把任一次 raw=0（读超时/空响应）计入 emptyStreak，3 次即永久停手并弹
            // 「需重启仪表」，实测同一时刻 cat /data/local/tmp/mmhttp10/pid raw=34 out=6 完全正常，
            // 属于误判——仪表侧不需要重启，停手的是我们自己的取图。
            int conn = MeterRpc.connStreak();
            boolean stopped = p.getBoolean(K_STOPPED, false);
            boolean probeOk = status != null && status.mmLiveKnown();
            if (stopped) {
                if (probeOk || conn == 0) {
                    // 自恢复：探针成功（或连接类失败已清零）就解除停手，不再要求用户重启仪表
                    clearFails(p);
                    p.edit().putBoolean(K_STOPPED, false).remove(K_STOP_REASON).apply();
                    MeterRpc.resetConnStreak();
                    MeterRpc.resetEmptyStreak();
                    sNextAtMs = now + BACKOFF_MIN_MS;
                    t.backoffMs = BACKOFF_MIN_MS;
                    t.action = Action.IDLE;
                    t.stopReason = "";
                    t.note = "熔断自恢复：通道探针成功，恢复正常取帧";
                    Log.i(TAG, "heal| probe_ok=1 resume=1 conn_streak=0");
                    return t;
                }
                t.action = Action.STOP_NEED_METER_REBOOT;
                t.stopReason = p.getString(K_STOP_REASON, "30510 通道异常");
                t.note = "通道仍不通，仅暂停仪表侧写操作（取图不受影响）";
                return t;
            }
            if (conn >= RAW_ZERO_LIMIT) {
                stop(p, "30510 通道连接失败 " + conn + " 次（连接被拒/不可达/异常断开；"
                        + "已暂停自愈，仪表恢复后点「部署/还原/自检」或探活成功会自动恢复）");
                t.action = Action.STOP_NEED_METER_REBOOT;
                t.stopReason = p.getString(K_STOP_REASON, "");
                t.note = t.stopReason;
                Log.w(TAG, "stop: " + t.stopReason);
                return t;
            }

            // ---- 档3 优先：上一层 --once 的结果必须先分类 ----
            // v2 §13：充电界面不渲染小地图，NOFRAME 是必然结果，不得直接判「取帧不可用」。
            if (errOut != null && errOut.length() > 0) {
                MmRpcDeployer.Status once = MmRpcDeployer.parseStatus(errOut);
                String oe = once.err == null ? "" : once.err.trim();
                if ("NOFRAME".equalsIgnoreCase(oe)) {
                    if (!sNavView) {
                        t.action = Action.WAIT_VIEW;
                        t.note = "ERR=NOFRAME 且当前非导航视图，记为待视图（不计失败）";
                        sNextAtMs = now + BACKOFF_MIN_MS;
                        t.backoffMs = BACKOFF_MIN_MS;
                        return t;
                    }
                    // NOFRAME 仅指仪表侧取不到画面缓冲；mmhttp10 静止时走 SAME hold（不重写 cur.jpg）
                    // 属于正常出帧，不会进入本分支，也不会因此判「取帧不可用」。
                    int streak = p.getInt(K_NOFRAME, 0) + 1;
                    p.edit().putInt(K_NOFRAME, streak).apply();
                    t.noFrameStreak = streak;
                    if (streak >= NOFRAME_LIMIT) {
                        t.action = Action.STOP_FRAME_UNAVAILABLE;
                        t.note = "导航视图下连续 " + streak + " 次 ERR=NOFRAME，判定取帧不可用";
                        t.stopReason = t.note;
                        return t;
                    }
                    t.action = Action.WAIT_VIEW;
                    t.note = "ERR=NOFRAME（导航视图）第 " + streak + "/" + NOFRAME_LIMIT + " 次，继续探测";
                    sNextAtMs = now + BACKOFF_MIN_MS;
                    t.backoffMs = BACKOFF_MIN_MS;
                    return t;
                }
                if ("NOPROC".equalsIgnoreCase(oe)) {
                    // ECluster 未起：不是脚本问题，等仪表侧进程起来再探，不升级重投
                    t.action = Action.WAIT_VIEW;
                    t.note = "ERR=NOPROC：ECluster 未起，等待仪表侧进程后再探";
                    bumpBackoff(ctx, t);
                    return t;
                }
            }

            // ---- 正常判活 ----
            // v2.3.0beta34：现役 mgrab 链路没有守护进程、没有共享内存 base（Mm7.statusText 中
            // boot=none / base=mgrab），旧的 bootAlive()+baseOk() 条件永远不成立，会把健康链路
            // 误判为不健康并反复重启。新口径：脚本在位、mgrab 进程在跑且 HTTP 能取到合法帧
            // （l1()，即 ok=1 + grab=ok）且 mm_live 未判 0，即健康。
            if (status != null && status.l1() && (!status.mmLiveKnown() || status.mmLiveOk())) {
                clearFails(p);
                t.action = Action.HEALTHY;
                t.note = status.mmLiveKnown()
                        ? ("地图可显示 " + status.brief() + " push=" + status.mmPush + " Δ" + status.mmDelta)
                        : ("进程/基址正常，但仪表脚本未提供运行态 " + status.brief());
                sNextAtMs = 0L;
                return t;
            }

            if (now < sNextAtMs) {
                t.action = Action.IDLE;
                t.backoffMs = sNextAtMs - now;
                t.note = "退避中，剩余 " + (t.backoffMs / 1000) + "s";
                return t;
            }

            if (status == null || !status.parsed) {
                t.action = Action.IDLE;
                t.note = "status 无有效回显（raw=" + MeterRpc.lastRawLen + "），下一轮再探";
                bumpBackoff(ctx, t);
                return t;
            }

            int mmPid = 0;
            try {
                mmPid = Integer.parseInt(status.mmpid == null ? "" : status.mmpid.trim());
            } catch (Throwable ignore) {
            }
            if (!status.okOk()) {
                // v2.3.0beta34：现役 mgrab 状态里 ok=0 只表示「此刻没有可取帧」（脚本缺失 / 进程没跑 /
                // HTTP 503 no frame 三态合一），不等于旧 mmhttp 时代的「安装器缺失」。
                // 旧代码见 ok=0 就 REDEPLOY（push mmlink + w 清场 + 重投 + 拉起），每 ~25s 一轮，
                // 正在扫描定位的 mgrab 被反复杀掉，永远出不了首帧（实车 12-21 已复现）。
                // 只有脚本确实不在位（mm=0 / no_file / clean）才允许整包重投；其余按三态处理：
                //   脚本在 + 进程没跑 → 档1 拉起（不 wipe）
                //   脚本在 + 进程在跑但没帧（pending / push_stalled）→ 只告警等待，不 wipe 不重启
                boolean scriptMissing = "0".equals(status.mm) || "no_file".equals(status.mmWhy)
                        || ("clean".equals(status.mmState) && !"1".equals(status.mm));
                if (scriptMissing) {
                    t.action = Action.REDEPLOY;
                    t.note = "仪表侧没有 mgrab 脚本（mm=" + status.mm + "，" + status.mmWhy + "），需重投脚本";
                    bumpBackoff(ctx, t);
                    return t;
                }
                if (mmPid <= 0) {
                    if (t.tier2Fails >= TIER2_AFTER) {
                        t.action = Action.REBUILD_BASE;
                        t.note = "档2：mgrab 拉起已连续失败 " + t.tier2Fails + " 次，改走一次验证 + 重启";
                    } else {
                        t.action = Action.RESTART_DAEMON;
                        t.note = "档1：mgrab 取帧进程未运行（mmpid=" + status.mmpid + "，" + status.mmWhy + "），就地拉起";
                    }
                    bumpBackoff(ctx, t);
                    return t;
                }
                if (status.mmLivePending()) {
                    t.action = Action.IDLE;
                    t.note = "待定：" + status.mmWhyText();
                    bumpBackoff(ctx, t);
                    return t;
                }
                // 进程在跑但取不到帧（典型：mgrab locate 预算用尽/堆内暂无 JPEG）：
                // 仅告警 + 退避，不 wipe、不重启，避免把正在定位的进程反复杀掉。
                t.action = Action.IDLE;
                t.note = "mgrab 进程在跑（mmpid=" + mmPid + "）但取不到帧：" + status.mmWhyText()
                        + "；仅告警，不重启/不重投";
                bumpBackoff(ctx, t);
                return t;
            }

            // ok=1 但未达健康（如 mm_live=0）：新链路同样只按进程态分档，不再用 boot/base 旧字段。
            if (status.mmProc >= 0 && status.mmProc == 0) {
                if (t.tier2Fails >= TIER2_AFTER) {
                    t.action = Action.REBUILD_BASE;
                    t.note = "档2：重启已连续失败 " + t.tier2Fails + " 次，改走一次验证 + 重启";
                } else {
                    t.action = Action.RESTART_DAEMON;
                    t.note = "档1：mm_proc=0，就地重启 mgrab";
                }
                bumpBackoff(ctx, t);
                return t;
            }

            // 刚拉起/刚开机：cur.jpg 还没落盘、供帧基线未建立，等一次采样再判，不要急着重启取帧
            if (status.mmLivePending()) {
                t.action = Action.IDLE;
                t.note = "待定：" + status.mmWhyText();
                bumpBackoff(ctx, t);
                return t;
            }

            // grab/boot 都在但供帧不动：画面实际不更新，按档1 重启取帧让 push 重新起量
            if (status.mmLiveKnown() && !status.mmLiveOk()) {
                if (t.tier2Fails >= TIER2_AFTER) {
                    t.action = Action.REBUILD_BASE;
                    t.note = "档2：供帧持续停滞（" + status.mmWhyText() + "），改走基准重建";
                } else {
                    t.action = Action.RESTART_DAEMON;
                    t.note = "档1：地图无法显示（" + status.mmWhyText() + "），重启取帧";
                }
                bumpBackoff(ctx, t);
                return t;
            }

            clearFails(p);
            t.action = Action.HEALTHY;
            t.note = status.mmLiveKnown()
                    ? ("grab/boot 正常且供帧在增 " + status.brief())
                    : ("grab/boot/base 均正常，但运行态未知 " + status.brief());
            sNextAtMs = 0L;
            return t;
        }
    }

    /** 档1/档2 执行后的结果回报，用于升档与退化。 */
    public static void onTier1Result(Context ctx, boolean ok) {
        SharedPreferences p = sp(ctx);
        synchronized (LOCK) {
            if (ok) {
                p.edit().putInt(K_TIER2_FAILS, 0).putInt(K_NOFRAME, 0).apply();
                sNextAtMs = 0L;
            } else {
                p.edit().putInt(K_TIER2_FAILS, p.getInt(K_TIER2_FAILS, 0) + 1).apply();
            }
        }
    }

    /** 部署成功（端到端四级通过）后清空所有失败记忆。 */
    public static void onDeploySuccess(Context ctx) {
        SharedPreferences p = sp(ctx);
        synchronized (LOCK) {
            clearFails(p);
            /* beta38：部署成功后同时清空连接/空回两类计数，避免旧的后台探测失败残留 */
            MeterRpc.resetConnStreak();
            MeterRpc.resetEmptyStreak();
            sNextAtMs = 0L;
        }
    }

    /** 用户手动「部署 / 清除 / 自检」后解除停手状态，重新允许自愈。 */
    public static void reset(Context ctx) {
        SharedPreferences p = sp(ctx);
        synchronized (LOCK) {
            clearFails(p);
            p.edit().putBoolean(K_STOPPED, false).remove(K_STOP_REASON).apply();
            /* beta38：同时清 conn/empty 两类计数（旧实现只清 empty，conn 残留会立刻再次停手） */
            MeterRpc.resetConnStreak();
            MeterRpc.resetEmptyStreak();
            sNextAtMs = 0L;
        }
    }

    public static boolean stopped(Context ctx) {
        return sp(ctx).getBoolean(K_STOPPED, false);
    }

    public static String stopReason(Context ctx) {
        return sp(ctx).getString(K_STOP_REASON, "");
    }

    public static boolean busy() {
        return sBusy;
    }

    public static void setBusy(boolean b) {
        sBusy = b;
    }

    /** 状态机快照（供前端状态卡显示）。 */
    public static String stateJson(Context ctx) {
        SharedPreferences p = sp(ctx);
        return "{\"stopped\":" + p.getBoolean(K_STOPPED, false)
                + ",\"stop_reason\":\"" + esc(p.getString(K_STOP_REASON, "")) + "\""
                + ",\"tier2_fails\":" + p.getInt(K_TIER2_FAILS, 0)
                + ",\"noframe_streak\":" + p.getInt(K_NOFRAME, 0)
                + ",\"attempt\":" + p.getInt(K_ATTEMPT, 0)
                + ",\"raw_zero_streak\":" + MeterRpc.emptyStreak()
                + ",\"nav_view\":" + sNavView
                + ",\"next_at\":" + sNextAtMs
                + ",\"backoff_ms\":" + Math.max(0L, sNextAtMs - System.currentTimeMillis())
                + "}";
    }

    // ---------------- 内部 ----------------

    private static void bumpBackoff(Context ctx, Tick t) {
        SharedPreferences p = sp(ctx);
        int attempt = Math.min(p.getInt(K_ATTEMPT, 0), 8) + 1;
        p.edit().putInt(K_ATTEMPT, attempt).apply();
        long bo = BACKOFF_MIN_MS << Math.min(attempt - 1, 5);
        if (bo > BACKOFF_MAX_MS || bo <= 0) {
            bo = BACKOFF_MAX_MS;
        }
        sNextAtMs = System.currentTimeMillis() + bo;
        t.attempt = attempt;
        t.backoffMs = bo;
    }

    private static void clearFails(SharedPreferences p) {
        p.edit().putInt(K_TIER2_FAILS, 0).putInt(K_NOFRAME, 0).putInt(K_ATTEMPT, 0).apply();
    }

    private static void stop(SharedPreferences p, String reason) {
        p.edit().putBoolean(K_STOPPED, true).putString(K_STOP_REASON, reason).apply();
    }

    /**
     * 失败现场落盘（v2 §必改 2：当前只打了 out= 长度，排障拿不到内容）。
     *
     * <p>写到应用私有目录 {@code files/minimap_heal.log}，单文件超过 256KB 时截断重写。
     */
    public static void dumpError(Context ctx, String stage, String cmd, String out) {
        if (ctx == null) {
            return;
        }
        try {
            File f = new File(ctx.getFilesDir(), "minimap_heal.log");
            if (f.exists() && f.length() > 256 * 1024) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            StringBuilder sb = new StringBuilder(256);
            sb.append("==== ").append(System.currentTimeMillis()).append(" stage=").append(stage).append('\n');
            sb.append("cmd=").append(cmd == null ? "" : cmd).append('\n');
            sb.append("out=").append(out == null ? "<null>" : out).append('\n');
            FileOutputStream fos = new FileOutputStream(f, true);
            try {
                fos.write(sb.toString().getBytes(UTF8));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "dumpError failed: " + t);
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
