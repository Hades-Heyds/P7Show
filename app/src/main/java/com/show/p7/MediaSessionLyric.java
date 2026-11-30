package com.show.p7;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MediaSession 单一数据源歌词采集（《P7SHOW-车辆数据接入技术文档》§9 落地）。
 *
 * 设计要点（逐条对应文档）：
 *  1) 时钟一律用 SystemClock.elapsedRealtime()（单调时钟），禁止 System.currentTimeMillis()（§9.2 纪律 1）；
 *  2) 位置外推 j = getPosition() + (elapsedRealtime() - getLastPositionUpdateTime()) * getPlaybackSpeed()（§9.2）；
 *     playing 与 getLastPositionUpdateTime() > 0 两个条件缺一不可；duration <= 0 时不动 progress；
 *  3) 选行前视 800ms，取满足 ms <= j + 800 的最后一条；并记住上次 idx 单调推进，j 回退（seek）自动重置（§9.3、§9.8-4）；
 *  4) LRC 正则 \[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?\]，毫秒段 3 位 ×1 / 2 位 ×10 / 1 位 ×100 / 无 = 0，
 *     一行多标签用 matcher.find() 循环展开；原文未变直接复用缓存 List（§9.4）；
 *  5) 会话挑选：优先 state==3 且 position 在推进，退化为首个 state==3，再退化为首个有状态会话（§9.9）；
 *  6) 有效期：fresh() = 最近一次 poll 成功在 15 秒内且 cur 非空（§9.6）。
 *
 * 本类只做采集，不碰 UI、不抛异常：任何失败只记 lastErr 并返回 false，由调用方决定是否退化到 XuiService 兜底通道。
 */
public final class MediaSessionLyric {

    private static final String TAG = "P7Show";

    /** 前视量（文档 §9.3 实证值）：所有满足 ms <= j + LEAD_MS 的行里取最后一条为当前行 */
    public static final long LEAD_MS = 800L;
    /** 有效性窗口（文档 §9.6 实证值） */
    public static final long FRESH_MS = 15000L;
    /** LRC 时间标签正则（文档 §9.4 实证值） */
    private static final Pattern TAG_RE = Pattern.compile("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");

    // ---------- 输出字段（每次 poll 覆盖写） ----------
    public volatile String cur = "";
    public volatile String next = "";
    public volatile String title = "";
    public volatile String artist = "";
    public volatile String album = "";
    public volatile String albumUri = "";
    public volatile String rawLyric = "";
    public volatile long posMs = -1L;
    public volatile long durMs = -1L;
    public volatile double progress = -1.0d;
    public volatile boolean playing = false;
    public volatile Bitmap albumArt = null;
    /** 最近一次 poll() 成功走到末尾的 elapsedRealtime 时刻 */
    public volatile long freshAt = 0L;
    /** 最近一次失败原因（只记不抛，供诊断区/日志查看） */
    public volatile String lastErr = null;

    // ---------- 内部状态 ----------
    private static final class Line {
        final long ms;
        final String text;
        Line(long ms, String text) { this.ms = ms; this.text = text; }
    }

    private List<Line> cacheLines = null;
    private String cacheRaw = null;
    private int lastIdx = -1;
    /** 会话 token -> 上次外推位置，用于判定 position 是否在推进（规避微信语音/导航播报抢焦点） */
    private final Map<String, long[]> posTracker = new HashMap<String, long[]>();

    /** 15 秒有效性：最近一次成功 poll 在 15 秒内，且当前行非空（纯音乐/无歌词一律视为无效） */
    public boolean fresh() {
        long at = freshAt;
        return at > 0 && SystemClock.elapsedRealtime() - at < FRESH_MS && cur != null && cur.length() > 0;
    }

    /** 通道失效时清空，避免把上一次的定格歌词继续往外推（宁可空白，不要卡死错觉） */
    public void invalidate() {
        freshAt = 0L;
        cur = "";
        next = "";
        posMs = -1L;
    }

    /**
     * 拉取一次 MediaSession 快照。
     *
     * @param ctx      上下文
     * @param listener 已授权的 NotificationListenerService 组件名（getActiveSessions 的调用凭证，无需系统签名）
     * @return true 表示拿到了可用会话（即便暂停、即便当前无歌词），false 表示本通道不可用，调用方应退化到 XuiService
     */
    public boolean poll(Context ctx, ComponentName listener) {
        if (ctx == null || listener == null) {
            lastErr = "ctx/credential=null";
            return false;
        }
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) {
                lastErr = "MediaSessionManager=null";
                return false;
            }
            List<MediaController> sessions;
            try {
                sessions = msm.getActiveSessions(listener);
            } catch (SecurityException se) {
                // 未授予通知使用权：getActiveSessions 直接抛 SecurityException
                lastErr = "noNotificationAccess";
                return false;
            } catch (Throwable t) {
                lastErr = "getActiveSessions:" + shortMsg(t);
                return false;
            }
            if (sessions == null || sessions.isEmpty()) {
                lastErr = "noActiveSession";
                cur = "";
                next = "";
                freshAt = 0L;
                return false;
            }

            MediaController use = pickSession(sessions);
            if (use == null) {
                lastErr = "noStateSession";
                return false;
            }

            PlaybackState ps = null;
            MediaMetadata md = null;
            try { ps = use.getPlaybackState(); } catch (Throwable ignore) { /* 会话可能刚好销毁 */ }
            try { md = use.getMetadata(); } catch (Throwable ignore) { /* 同上 */ }

            boolean isPlaying = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            long j = 0L;
            if (ps != null) {
                j = ps.getPosition();
                // 外推：状态变更才刷新 getPosition()，两次刷新之间必须自己按倍速补齐
                if (isPlaying && ps.getLastPositionUpdateTime() > 0) {
                    long elapsed = SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime();
                    if (elapsed > 0) j += (long) (elapsed * ps.getPlaybackSpeed());
                }
            }
            if (j < 0) j = 0;
            if (j > 86400000L) j = 86400000L;

            long duration = -1L;
            String t = "", a = "", al = "", au = "";
            Bitmap art = null;
            if (md != null) {
                duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                t = safeString(md, MediaMetadata.METADATA_KEY_TITLE);
                a = safeString(md, MediaMetadata.METADATA_KEY_ARTIST);
                al = safeString(md, MediaMetadata.METADATA_KEY_ALBUM);
                try { au = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI); } catch (Throwable ignore) { au = ""; }
                if (au == null) au = "";
                try { art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART); } catch (Throwable ignore) { art = null; }
                if (art == null) {
                    try { art = md.getBitmap(MediaMetadata.METADATA_KEY_ART); } catch (Throwable ignore) { art = null; }
                }
            }

            String raw = extractLyricRaw(md, ps);
            if ((raw == null || raw.isEmpty()) && t.isEmpty() && P7NotificationListener.hasFreshText()) {
                // 最后兜底：部分车机播放器只更新通知、不上报 lyricInfo（文档 §9.9 注），退化用通知文本，精度明显下降
                raw = "";
                t = P7NotificationListener.lastTitle();
                a = P7NotificationListener.lastText();
            }

            // 写入输出字段
            title = t == null ? "" : t;
            artist = a == null ? "" : a;
            album = al == null ? "" : al;
            albumUri = au;
            albumArt = art;
            playing = isPlaying;
            posMs = j;
            durMs = duration;
            // duration <= 0（部分播放器不上报总长）时不更新 progress，保留上次有效值，不用 0 覆盖
            if (duration > 0) progress = Math.min(1.0d, (double) j / (double) duration);
            rawLyric = raw == null ? "" : raw;

            ensureParsed(rawLyric);
            if (cacheLines != null && !cacheLines.isEmpty()) {
                pickLine(cacheLines, j);
            } else {
                // 无 lyricInfo：纯音乐或播放器不上报，cur 为空即不显示
                cur = "";
                next = "";
                lastIdx = -1;
            }

            if (cur.length() == 0 && title.length() == 0) {
                // 会话存在但既无歌名也无歌词：判本通道无产出，交回 XuiService 兜底
                lastErr = "emptySession";
                freshAt = 0L;
                return false;
            }

            lastErr = null;
            freshAt = SystemClock.elapsedRealtime();
            return true;
        } catch (Throwable t) {
            lastErr = shortMsg(t);
            Log.w(TAG, "Lyric/MS: poll failed: " + lastErr);
            return false;
        }
    }

    /** 会话挑选（文档 §9.9）：state==3 且位置在推进 > 首个 state==3 > 首个有状态会话 */
    private MediaController pickSession(List<MediaController> sessions) {
        MediaController advancing = null;
        MediaController playing = null;
        MediaController firstWithState = null;
        for (int i = 0; i < sessions.size(); i++) {
            MediaController c = sessions.get(i);
            if (c == null) continue;
            PlaybackState ps;
            try { ps = c.getPlaybackState(); } catch (Throwable ignore) { continue; }
            if (ps == null || ps.getState() == PlaybackState.STATE_NONE) continue;
            if (firstWithState == null) firstWithState = c;
            if (ps.getState() == PlaybackState.STATE_PLAYING) {
                if (playing == null) playing = c;
                if (advancing == null && positionAdvancing(c, ps)) advancing = c;
            }
        }
        if (advancing != null) return advancing;
        if (playing != null) return playing;
        return firstWithState;
    }

    /** 用外推位置判断该会话是否"真的在播"（停在 0 或冻结的不算推进） */
    private boolean positionAdvancing(MediaController c, PlaybackState ps) {
        String token;
        try { token = c.getSessionToken() == null ? "" : c.getSessionToken().toString(); } catch (Throwable t) { token = ""; }
        long j = ps.getPosition();
        if (ps.getLastPositionUpdateTime() > 0) {
            long elapsed = SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime();
            if (elapsed > 0) j += (long) (elapsed * ps.getPlaybackSpeed());
        }
        long[] prev = posTracker.get(token);
        posTracker.put(token, new long[]{j, SystemClock.elapsedRealtime()});
        return prev != null && j > prev[0] + 100L;
    }

    private static String safeString(MediaMetadata md, String key) {
        try {
            CharSequence cs = md.getText(key);
            return cs == null ? "" : cs.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 从 MediaMetadata / PlaybackState 的 extras 里挖原著 LRC 文本：键名带 lyric / lrc 的字符串值 */
    private static String extractLyricRaw(MediaMetadata md, PlaybackState ps) {
        if (md != null) {
            String v = lyricFromBundle(safeExtras(md));
            if (v != null && v.length() > 0) return v;
            // 部分实现把 LRC 放在标准元数据键里
            try {
                String v2 = md.getString("android.media.metadata.LYRIC");
                if (v2 != null && v2.length() > 0) return v2;
            } catch (Throwable ignore) { /* 键不存在或无值是常态 */ }
        }
        if (ps != null) {
            String v = lyricFromBundle(ps.getExtras());
            if (v != null && v.length() > 0) return v;
        }
        return null;
    }

    /** 取 MediaMetadata 的 extras。
     *  compileSdk 36 的 android.jar 已把 MediaMetadata.getExtras() 移除（早期版本存在，故用反射兼容），
     *  同时退化到 MediaDescription.getExtras() 这条老路径，两条都失败返回 null（歌词来源不止 extras 一处）。 */
    private static Bundle safeExtras(MediaMetadata md) {
        if (md == null) return null;
        try {
            Method m = md.getClass().getMethod("getExtras");
            Object o = m.invoke(md);
            if (o instanceof Bundle) return (Bundle) o;
        } catch (Throwable ignore) { /* 方法不存在或无值 */ }
        try {
            MediaDescription d = md.getDescription();
            if (d != null) {
                try {
                    Method dm = d.getClass().getMethod("getExtras");
                    Object o = dm.invoke(d);
                    if (o instanceof Bundle) return (Bundle) o;
                } catch (Throwable ignore) { /* 同上 */ }
            }
        } catch (Throwable ignore) { /* description 为空 */ }
        return null;
    }

    private static String lyricFromBundle(Bundle b) {
        if (b == null) return null;
        try {
            for (String k : b.keySet()) {
                if (k == null) continue;
                String kl = k.toLowerCase(Locale.ROOT);
                if (!(kl.contains("lyric") || kl.contains("lrc"))) continue;
                Object v;
                try { v = b.get(k); } catch (Throwable t) { continue; }
                if (v instanceof CharSequence) {
                    String s = v.toString();
                    if (s.length() > 0) return s;
                }
            }
        } catch (Throwable ignore) { /* keySet 遍历异常忽略 */ }
        return null;
    }

    // ---------- LRC 解析（文档 §9.4） ----------

    /** 原文未变直接复用上次解析结果：400ms 一拍、每次对整段歌词跑正则属纯 CPU 空转 */
    private void ensureParsed(String rawIn) {
        String raw = rawIn == null ? "" : rawIn;
        if (raw.equals(cacheRaw)) return;
        cacheRaw = raw;
        lastIdx = -1;
        ArrayList<Line> out = new ArrayList<Line>();
        String[] ls = raw.split("\r?\n");
        Matcher m = TAG_RE.matcher("");
        for (int i = 0; i < ls.length; i++) {
            String line = ls[i] == null ? "" : ls[i].trim();
            if (line.length() == 0) continue;
            m.reset(line);
            int last = 0;
            int cnt = 0;
            ArrayList<Long> times = new ArrayList<Long>(2);
            while (m.find()) {
                int min = parseIntSafe(m.group(1));
                int sec = parseIntSafe(m.group(2));
                String frac = m.group(3);
                long t = min * 60000L + sec * 1000L;
                if (frac != null && frac.length() > 0) {
                    int f = parseIntSafe(frac);
                    if (frac.length() == 3) t += f;          // [00:01.250] -> +250ms
                    else if (frac.length() == 2) t += f * 10L; // [00:01.25]  -> +250ms
                    else t += f * 100L;                        // [00:01.2]   -> +200ms
                }
                times.add(Long.valueOf(t));
                last = m.end();
                cnt++;
            }
            if (cnt == 0) continue; // 无时间标签的行不可定位，原生侧丢弃
            String text = line.substring(last).trim();
            if (text.matches("^[a-zA-Z]{2}:.*")) continue; // [ti:][ar:][al:][by:] 元信息行
            // 一行多标签必须展开：每个时间点各生成一条，否则副歌重复段整段丢字
            for (int k = 0; k < times.size(); k++) {
                out.add(new Line(times.get(k).longValue(), text));
            }
        }
        Collections.sort(out, new Comparator<Line>() {
            @Override
            public int compare(Line x, Line y) {
                if (x.ms < y.ms) return -1;
                if (x.ms > y.ms) return 1;
                return 0;
            }
        });
        cacheLines = out;
    }

    /** 前视 800ms 选行（文档 §9.3 原样实现）+ 记住上次 idx 单调推进、seek 回退自动重置 */
    private void pickLine(List<Line> list, long j) {
        int n = list.size();
        if (n <= 0) { cur = ""; next = ""; return; }
        long limit = j + LEAD_MS;
        int idx = -1;
        int start = 0;
        if (lastIdx >= 0 && lastIdx < n && list.get(lastIdx).ms <= limit) start = lastIdx;
        for (int i = start; i < n && list.get(i).ms <= limit; i++) idx = i;
        if (idx < 0) {
            // 还没到第一行：退化到第一行，避免歌词区空白
            cur = list.get(0).text;
            next = n > 1 ? list.get(1).text : "";
            lastIdx = -1;
        } else {
            cur = list.get(idx).text;
            next = (idx + 1 < n) ? list.get(idx + 1).text : "";
            lastIdx = idx;
        }
    }

    private static int parseIntSafe(String s) {
        if (s == null || s.length() == 0) return 0;
        try { return Integer.parseInt(s); } catch (Throwable t) { return 0; }
    }

    private static String shortMsg(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }
}
