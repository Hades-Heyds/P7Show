package com.show.p7;

import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * v2.2.6-beta17（A 方案 P0 / P1 / P5）：帧组装 + 按 KEY=VALUE 解析。
 *
 * 与 beta16 的根本差异：
 *   1. 不再依赖任何固定行数（beta16 的 FRAME_LINES = 26 已删除）。唯一的切帧依据是
 *      「以 T= 开头的行是新帧起点，遇到下一个 T= 即上一帧结束」；v3=24 行、v4=34 行、
 *      未来更多行都能直接吃，不需要改 App。
 *   2. 每行按第一个 '=' 切成 KEY / VALUE，KEY 必须满足 ^[A-Z][A-Z0-9]{0,5}$（挡脏行），
 *      VALUE 原样保留（多值由 SrFrame 按 ',' 拆）。
 *   3. 缺段：不丢整帧，由 SrFrame 按哨兵 / 默认值补齐，只做统计。
 *   4. 未知段：忽略，且每个 KEY 只告警一次（P5 降噪）。
 *   5. 别名：LL/LR（可绘范围）、ST/ES（可绘起点）双向兼容，新旧探头都能吃。
 *
 * 行数上限 MAX_FRAME_LINES 只是异常保护（协议没有上限，v4 为 34 行），超过即视为流错乱，
 * 丢弃当前缓冲并计数，避免脏流把内存吃满。
 */
public class SrFrameParser {

    private static final String TAG = "SrFrameParser";

    /** 帧起始标志 */
    public static final String FRAME_START = "T=";

    /** 帧长上限（异常保护，不是协议值） */
    public static final int MAX_FRAME_LINES = 64;

    /** 脏行 KEY 校验：大写字母开头，最多 6 字符 */
    private static final Pattern KEY_RE = Pattern.compile("^[A-Z][A-Z0-9]{0,5}$");

    /** 已知 KEY（含兼容别名），用于未知段告警 */
    private static final String[] KNOWN_KEYS = {
            "T", "G", "S", "SP",
            "V7", "V8", "V9", "V10", "V11",
            "LS", "LL", "LP", "LO", "LR",
            "C1", "C2", "C3", "C4", "C5",
            "S1", "S2", "S3", "S4", "S5", "S6",
            "RD", "RL", "RS", "RK", "MR", "PF", "WD",
            "ST", "ES", "CV", "AG"
    };

    /** 渲染必需段：仅用于缺失统计，缺了也不丢帧 */
    private static final String[] REQUIRED_KEYS = {"T", "G", "S", "LS", "LL", "ST"};

    /* 计数（对外只读访问器 + 兼容字段名） */
    public long framesIn;
    public long linesIn;
    public long droppedFrames;
    public long parseErrors;
    public long discardedLines;
    public long badLines;
    public long noStartFrames;

    private final ArrayList<String> body = new ArrayList<String>(48);
    private final LinkedHashSet<String> unknownKeys = new LinkedHashSet<String>();
    private final LinkedHashMap<String, Integer> missing = new LinkedHashMap<String, Integer>();

    public SrFrameParser() {
    }

    /* ------------------------------------------------------------------ */
    /* 对外访问器（保持 beta16 的调用方式）                                 */
    /* ------------------------------------------------------------------ */

    public long parseErrors() {
        return parseErrors;
    }

    public long discardedLines() {
        return discardedLines;
    }

    public long framesIn() {
        return framesIn;
    }

    public long droppedFrames() {
        return droppedFrames;
    }

    public long linesIn() {
        return linesIn;
    }

    public long badLines() {
        return badLines;
    }

    /** 未知 KEY 快照（每个 KEY 只出现一次），供桥接层 / 调试面板展示 */
    public List<String> unknownKeyList() {
        return new ArrayList<String>(unknownKeys);
    }

    /** 缺段统计快照 */
    public Map<String, Integer> missingStats() {
        return new LinkedHashMap<String, Integer>(missing);
    }

    /** P5：一行汇总，供 60s 心跳日志使用 */
    public String statsLine() {
        StringBuilder sb = new StringBuilder(128);
        sb.append("frames=").append(framesIn)
                .append(" lines=").append(linesIn)
                .append(" dropped=").append(droppedFrames)
                .append(" badLines=").append(badLines)
                .append(" discarded=").append(discardedLines)
                .append(" parseErr=").append(parseErrors)
                .append(" noStart=").append(noStartFrames)
                .append(" missing=").append(missing)
                .append(" unknown=").append(unknownKeys);
        return sb.toString();
    }

    /** 兼容 beta16 的状态快照 */
    public String snapshot() {
        return statsLine();
    }

    /* ------------------------------------------------------------------ */
    /* 帧组装：T= 起帧 + 下一 T= 收帧                                        */
    /* ------------------------------------------------------------------ */

    /**
     * 喂入一行；若本行触发了上一帧的结算，返回解析出的帧，否则返回 null。
     * 注意：返回 null 不等于出错（绝大多数行都返回 null）。
     */
    public SrFrame feed(String line) {
        if (line == null) return null;
        String l = trimCr(line);
        if (l.length() == 0) return null;

        if (l.startsWith(FRAME_START)) {
            SrFrame done = settle();
            body.clear();
            body.add(l);
            linesIn++;
            return done;
        }

        // 帧外噪声：还没见到第一个 T= 之前的行，直接丢
        if (body.isEmpty()) {
            discardedLines++;
            return null;
        }

        body.add(l);
        linesIn++;
        if (body.size() > MAX_FRAME_LINES) {
            // 帧长异常（脏流 / 未以 T= 收尾）：丢当前缓冲，不猜测
            droppedFrames++;
            Log.w(TAG, "frame overflow > " + MAX_FRAME_LINES + " lines, drop (lines=" + linesIn
                    + " dropped=" + droppedFrames + ")");
            body.clear();
        }
        return null;
    }

    /** 收缩尾帧：EOF / 连接断开时调用 */
    public SrFrame flush() {
        SrFrame done = settle();
        body.clear();
        return done;
    }

    /** 清空缓冲（重连时调用），保留累计计数 */
    public void reset() {
        body.clear();
    }

    private SrFrame settle() {
        if (body.isEmpty()) return null;
        ArrayList<String> lines = new ArrayList<String>(body);
        body.clear();
        return parseFrame(lines);
    }

    /* ------------------------------------------------------------------ */
    /* 解析                                                                */
    /* ------------------------------------------------------------------ */

    private SrFrame parseFrame(List<String> lines) {
        try {
            LinkedHashMap<String, String> kv = new LinkedHashMap<String, String>(lines.size() * 2);
            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i);
                int eq = l.indexOf('=');
                if (eq <= 0) {
                    badLines++;
                    continue;
                }
                String k = l.substring(0, eq).trim();
                if (!KEY_RE.matcher(k).matches()) {
                    badLines++;
                    continue;
                }
                kv.put(k, l.substring(eq + 1));
            }

            if (!kv.containsKey("T")) {
                // 没有 T 就不是一帧（从帧中间切入的残帧）
                discardedLines += lines.size();
                return null;
            }

            // 别名归一：LL 优先、LR 兜底；ST 优先、ES 兜底
            if (!kv.containsKey("LL") && kv.containsKey("LR")) {
                kv.put("LL", kv.get("LR"));
            }
            if (!kv.containsKey("ST") && kv.containsKey("ES")) {
                kv.put("ST", kv.get("ES"));
            }

            // 缺段统计（只统计渲染必需段，不丢帧）
            for (int i = 0; i < REQUIRED_KEYS.length; i++) {
                String k = REQUIRED_KEYS[i];
                if (!kv.containsKey(k)) {
                    Integer c = missing.get(k);
                    missing.put(k, c == null ? 1 : c + 1);
                }
            }

            // 未知段：每个 KEY 只告警一次
            for (String k : kv.keySet()) {
                if (!isKnown(k) && unknownKeys.add(k)) {
                    Log.w(TAG, "unknown key=" + k + " (ignored, warn once)");
                }
            }

            // 起点全为负 → 无起点哨兵（-5），降级为 0 并计数，避免每帧刷日志
            String st = kv.get("ST");
            if (st == null || allNegative(st)) {
                noStartFrames++;
                if (noStartFrames == 1) {
                    Log.i(TAG, "lane start sentinel detected (ST=" + st + ") -> render from 0");
                }
            }

            SrFrame f = SrFrame.parse(kv);
            if (f == null) {
                parseErrors++;
                return null;
            }
            framesIn++;
            if (framesIn % 500 == 0) {
                Log.i(TAG, statsLine());
            }
            return f;
        } catch (Throwable t) {
            parseErrors++;
            Log.w(TAG, "parseFrame error: " + t);
            return null;
        }
    }

    private static boolean isKnown(String k) {
        for (int i = 0; i < KNOWN_KEYS.length; i++) {
            if (KNOWN_KEYS[i].equals(k)) return true;
        }
        return false;
    }

    private static boolean allNegative(String csv) {
        String[] p = csv.split(",");
        if (p.length == 0) return true;
        for (int i = 0; i < p.length; i++) {
            float v;
            try {
                v = Float.parseFloat(p[i].trim());
            } catch (Exception e) {
                return false;
            }
            if (v >= 0f) return false;
        }
        return true;
    }

    private static String trimCr(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\r' || s.charAt(end - 1) == '\n')) {
            end--;
        }
        return end == s.length() ? s : s.substring(0, end);
    }
}
