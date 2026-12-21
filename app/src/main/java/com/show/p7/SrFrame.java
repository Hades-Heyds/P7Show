package com.show.p7;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 仪表 SR 精简帧数据模型（对应技术文档 §4 / §7.5），并负责转换成
 * index.html 渲染层既有的 SRFrame/v1 JSON 结构（供 window.__SR.ingest 使用）。
 *
 * 设计要点：
 * 1) 所有坐标 / 单位换算集中在下面的“配置区”，实车标定只改这一处；
 * 2) 文档 §4.4 的哨兵值（V*.x=-60、V*.y=-8.0、type=0、车道线各元素=0）在此统一过滤；
 * 3) JSON 只输出渲染层实际消费的字段，文档未提供的 uss / blind / parking / adas 等
 *    一律不输出（渲染层缺失字段即视为空）。
 */
public class SrFrame {

    // ===================================================================================
    // 坐标 / 单位换算配置区（唯一标定入口，改这里即可适配实车坐标系）
    // ===================================================================================

    /** JSON schema，必须与 index.html 中 SR_SCHEMA 保持一致 */
    public static final String SR_SCHEMA = "SRFrame/v1";

    /** SR 原始 x（纵向，单位 m）→ 渲染层毫米的系数 */
    public static final float SR_X_SCALE_MM = 1000f;
    /** SR 原始 y（横向，单位 m）→ 渲染层毫米的系数 */
    public static final float SR_Y_SCALE_MM = 1000f;
    /** true：SR 的 y 向右为正，需要取反（渲染层约定 y 向左为正） */
    public static final boolean SR_Y_FLIP = false;
    /** 纵向原点补偿（mm），正数表示把目标推远 */
    public static final float SR_X_OFFSET_MM = 0f;
    /** 横向原点补偿（mm），正数表示把目标向左移 */
    public static final float SR_Y_OFFSET_MM = 0f;

    /** angle 原始值 → 弧度 的比例系数（=1 表示原始值已是弧度） */
    public static final float SR_ANGLE_SCALE = 1f;
    /** true：angle 原始值是角度，按度→弧度转换（此时 SR_ANGLE_SCALE 应保持 1） */
    public static final boolean SR_ANGLE_IS_DEG = false;

    /** 车道线多项式 c0（横向偏移）m → mm 系数 */
    public static final float SR_LANE_C0_SCALE = 1000f;
    /** 车道线多项式 c1（斜率）系数 */
    public static final float SR_LANE_C1_SCALE = 1f;
    /** 车道线多项式 c2（曲率）系数 */
    public static final float SR_LANE_C2_SCALE = 1f;
    /** 车道线多项式 c3 固定值（SR 未提供） */
    public static final float SR_LANE_C3 = 0f;

    /** 哨兵值：V*.x = -60 表示空槽 */
    public static final float SR_SENTINEL_X = -60f;
    /** 哨兵值：V*.y = -8.0 表示空槽 */
    public static final float SR_SENTINEL_Y = -8f;
    /** 目标有效性判定阈值（文档 §7.5） */
    public static final float SR_VALID_X_MIN = -59.5f;
    public static final float SR_VALID_Y_MIN = -7.95f;

    /** 目标槽位范围 */
    public static final int SR_SLOT_FIRST = 7;
    public static final int SR_SLOT_LAST = 11;
    /** 锥桶槽位数 */
    public static final int SR_CONE_SLOTS = 5;
    /** 车道线 id 顺序，与 LS / LL / LP 的 l,r,ll,rr 一一对应 */
    public static final String[] SR_LANE_IDS = {"l", "r", "ll", "rr"};

    /** true：锥桶原始串按“数字序列”解析出 x/y（mm）；false：只保留 raw，不猜坐标 */
    public static final boolean SR_CONE_PARSE_XY = true;
    /** 锥桶原始串中第几个数字作为 x（0-based）。文档 §4.2 只说明 C*_info 是原始字符串、
     *  未给出字段格式，这里暂按“标志位, x_mm, y_mm”假设取第 2 个数字；实车标定只改本索引 */
    public static final int SR_CONE_X_INDEX = 1;
    /** 锥桶原始串中第几个数字作为 y（0-based），假设同上，取第 3 个数字 */
    public static final int SR_CONE_Y_INDEX = 2;
    /** 锥桶原始数值换算到 mm 的系数。默认 1f：把 C*_info 里的数值直接当作 mm，
     *  与前端 cones.x/y 契约（mm，渲染时 /1000 得米）一致；若实车该字段是米，改 1000f */
    public static final float SR_CONE_SCALE_MM = 1f;

    // ===================================================================================
    // 数据模型
    // ===================================================================================

    /** 前车目标（槽位 7..11），对应文档 §7.5 SrVehicleTarget */
    public static final class SrVehicleTarget {
        public final int slot;
        public final int type;
        public final int color;
        public final float x;
        public final float y;
        public final float angle;

        public SrVehicleTarget(int slot, int type, int color, float x, float y, float angle) {
            this.slot = slot;
            this.type = type;
            this.color = color;
            this.x = x;
            this.y = y;
            this.angle = angle;
        }

        /** 文档 §7.5：type != 0 且坐标未落哨兵点才算有效目标 */
        public boolean valid() {
            if (type == 0) return false;
            if (x <= SR_VALID_X_MIN) return false;
            if (y <= SR_VALID_Y_MIN) return false;
            if (x == SR_SENTINEL_X && y == SR_SENTINEL_Y) return false;
            return true;
        }
    }

    /**
     * 一条车道线（l / r / ll / rr）。
     *
     * v2.2.6-beta16 语义修正（P0-1）：车友字段字典中
     *   host_elane_status_*  = Status / Type（该线是否识别 + 线类型）
     *   host_elane_line_*    = 该线可绘【范围】参数（实测恒 60，非米数、绝不是类型枚举）
     *   host_estart_lane_line_* = 可绘段【起点】（实测恒 -5，-5 = 无起点哨兵）
     * beta17（A 方案 P2）：LL 语义正式定名为 drawRange（可绘范围），并删除任何
     * 「把 LL 当车道线类型 / 当长度米数」的旧字段与旧逻辑；类型来源只看 status。
     */
    public static final class SrLane {
        public final String id;
        /** LS：该线是否识别（0 = 未识别）；! = 0 即可绘 */
        public final float status;
        /**
         * 车道线类型：v4 协议里没有独立的类型段，沿用 status（LS）作为唯一来源。
         * 注意 status=9 / 3 的枚举语义尚未实车确认（A 方案 Q1），因此本字段仅做原值透传，
         * 渲染层暂用固定色，不做「值 → 颜色」的臆造映射。
         */
        public final float lineType;
        /** LP：横向偏移标量（m），映射为多项式 c0 */
        public final float param;
        /** LL（host_elane_line_*）：可绘【范围】参数，非米数、非类型（实测 60 / 60 / 60 / 60） */
        public final float drawRange;
        /** ST（host_estart_lane_line_*）：可绘【起点】原值，-5 = 无起点哨兵，渲染按 0 处理 */
        public final float startX;

        public SrLane(String id, float status, float lineType, float param, float drawRange, float startX) {
            this.id = id;
            this.status = status;
            this.lineType = lineType;
            this.param = param;
            this.drawRange = drawRange;
            this.startX = startX;
        }

        /**
         * 是否可绘：只看 LS（status）是否非 0（A 方案 P3）。
         * param（c0 横向偏移）只是几何量，不参与有效性判断，否则 param=0 的线会整条消失。
         */
        public boolean valid() {
            return status != 0f;
        }

        /** 是否存在有效起点：ST = -5（任何负值）即「无起点」哨兵，见 A 方案 §2.3 */
        public boolean startValid() {
            return startX >= 0f;
        }

        /** 渲染用起点：负值哨兵降级为 0，不得直接代入多项式 */
        public float startForRender() {
            return startX >= 0f ? startX : 0f;
        }

        /** 渲染用可绘范围：<= 0 视为不可绘 */
        public float rangeForRender() {
            return drawRange > 0f ? drawRange : 0f;
        }
    }

    public final double timestamp;
    public final int gear;
    public final float speedKph;
    public final int speedLimit;
    public final List<SrVehicleTarget> targets;
    public final List<SrLane> lanes;
    public final float[] orderParams;
    public final List<String> cones;
    /** 收到该帧的车机本地时间（ms） */
    public final long recvMs;

    // ---- v2.2.6-beta17（A 方案 P2）：v4 新增段 ----

    /** 原始 KEY=VALUE 全量保留，便于新车排查「协议里到底有什么」；不含别名归一后的副本 */
    public final Map<String, String> raw;
    /** CV：曲率近似（1/m），= 2*c2；v3 帧无 CV 时由 LO[1] 反推 */
    public final float curvature;
    /** RD：前后雷达提示距离（单位未标定，本平台冻结） */
    public final int[] radarDist;
    /** RL：超声波 12 路等级（0 = 无障碍，255 = 无数据） */
    public final int[] radarLevel;
    /** RS：超声波 12 路格距原始值（255 = 无数据） */
    public final int[] radarSpacing;
    /** RK：雷达显示总状态 */
    public final int radarDisplay;
    /** MR：毫米波状态 总,fc,fl,fr,rcl,rcr */
    public final int[] mwStatus;
    /** PF：泊车位 area,l1,l2,l3,r1,r2,r3 */
    public final int[] parkingSlot;
    /** WD：预警指示 trs_warn,fcw_aeb,fcw_close,mrr_fcw,avp */
    public final int[] warns;
    /** AG：各信号组最新时间戳年龄（ms），-1 = 无数据；R/P/L/V/E 五组 */
    public final Map<String, Long> signalAgeMs;

    /** AG 门控阈值（ms）：超过即视为该组信号冻结，渲染层必须隐藏对应图层 */
    public static final long SR_FRESH_LIMIT_MS = 300L;

    /** 超声波通道数 */
    public static final int SR_RADAR_CHANNELS = 12;

    /** 兼容 beta16 的构造器：v4 段全部给空值 */
    public SrFrame(double timestamp, int gear, float speedKph, int speedLimit,
                   List<SrVehicleTarget> targets, List<SrLane> lanes,
                   float[] orderParams, List<String> cones, long recvMs) {
        this(timestamp, gear, speedKph, speedLimit, targets, lanes, orderParams, cones, recvMs,
                null, 0f,
                new int[2], new int[SR_RADAR_CHANNELS], new int[SR_RADAR_CHANNELS], 0,
                new int[6], new int[7], new int[5],
                null);
    }

    public SrFrame(double timestamp, int gear, float speedKph, int speedLimit,
                   List<SrVehicleTarget> targets, List<SrLane> lanes,
                   float[] orderParams, List<String> cones, long recvMs,
                   Map<String, String> raw, float curvature,
                   int[] radarDist, int[] radarLevel, int[] radarSpacing, int radarDisplay,
                   int[] mwStatus, int[] parkingSlot, int[] warns,
                   Map<String, Long> signalAgeMs) {
        this.timestamp = timestamp;
        this.gear = gear;
        this.speedKph = speedKph;
        this.speedLimit = speedLimit;
        this.targets = targets == null ? new ArrayList<SrVehicleTarget>() : targets;
        this.lanes = lanes == null ? new ArrayList<SrLane>() : lanes;
        this.orderParams = orderParams == null ? new float[]{0f, 0f, 0f} : orderParams;
        this.cones = cones == null ? new ArrayList<String>() : cones;
        this.recvMs = recvMs;
        this.raw = raw == null ? new java.util.LinkedHashMap<String, String>() : raw;
        this.curvature = curvature;
        this.radarDist = radarDist == null ? new int[2] : radarDist;
        this.radarLevel = radarLevel == null ? new int[SR_RADAR_CHANNELS] : radarLevel;
        this.radarSpacing = radarSpacing == null ? new int[SR_RADAR_CHANNELS] : radarSpacing;
        this.radarDisplay = radarDisplay;
        this.mwStatus = mwStatus == null ? new int[6] : mwStatus;
        this.parkingSlot = parkingSlot == null ? new int[7] : parkingSlot;
        this.warns = warns == null ? new int[5] : warns;
        this.signalAgeMs = signalAgeMs == null ? new java.util.LinkedHashMap<String, Long>() : signalAgeMs;
    }

    // ---- AG 门控（A 方案 §5.5）：不新鲜就隐藏图层，绝不把「全 0」当真值画出来 ----

    /** 某信号组是否新鲜（年龄 >= 0 且 <= limitMs）；-1 / 缺失一律视为不新鲜 */
    public boolean fresh(String group, long limitMs) {
        if (group == null) return false;
        Long age = signalAgeMs.get(group);
        if (age == null) return false;
        return age >= 0L && age <= limitMs;
    }

    public boolean fresh(String group) {
        return fresh(group, SR_FRESH_LIMIT_MS);
    }

    /** 雷达域（RD / RL / RS / RK / MR）解锁条件 */
    public boolean radarUsable() {
        return fresh("R");
    }

    /** 泊车域（PF）解锁条件 */
    public boolean parkingUsable() {
        return fresh("P");
    }

    /** 车道线域（LS / LL / LP / LO / ST / CV）解锁条件
     *  beta19：不再用 AG.L 时间戳判定。host_elane_* 是低频事件触发属性，直行稳定时值不变
     *  → 时间戳不刷新 → AG.L 单调增长，任何固定阈值（300ms / 5000ms）都会周期性把整层判死，
     *  表现为「车道线时有时无 / 闪烁」；而周车 sd_info 每周期都有微小变化、AG.V 恒小，故车辆一直显示。
     *  改为按值有效性：任一条线 status != 0 即可用。雷达 / 泊车 / 预警三域仍按 300ms 门控，不变。 */
    public boolean laneUsable() {
        for (int i = 0; i < lanes.size(); i++) {
            SrLane l = lanes.get(i);
            if (l != null && l.valid()) return true;
        }
        return false;
    }

    /** 周车域（V7..V11 / S1..S6）解锁条件 */
    public boolean vehicleUsable() {
        return fresh("V");
    }

    /** 预警域（WD）——本平台无独立组，跟随雷达域 */
    public boolean warnUsable() {
        return radarUsable();
    }

    /** 帧级有效判定：有有效目标 / 有效车道线 / 车辆在动，三者之一即认为本帧有效 */
    public boolean valid() {
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i).valid()) return true;
        }
        for (int i = 0; i < lanes.size(); i++) {
            if (lanes.get(i).valid()) return true;
        }
        return speedKph > 0.5f;
    }

    public int validTargetCount() {
        int n = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i).valid()) n++;
        }
        return n;
    }

    // ===================================================================================
    // 解析：18 行 key=value → SrFrame
    // ===================================================================================

    /** 由行式状态机累积的键值对构造 SrFrame；acc 为空返回 null */
    public static SrFrame parse(Map<String, String> acc) {
        if (acc == null || acc.isEmpty()) return null;
        double ts = getDouble(acc, "T", 0d);
        int gear = (int) getDouble(acc, "G", 0d);
        float speed = (float) getDouble(acc, "S", 0d);
        int limit = (int) getDouble(acc, "SP", 0d);

        List<SrVehicleTarget> targets = new ArrayList<SrVehicleTarget>(SR_SLOT_LAST - SR_SLOT_FIRST + 1);
        for (int slot = SR_SLOT_FIRST; slot <= SR_SLOT_LAST; slot++) {
            String raw = acc.get("V" + slot);
            if (raw == null) continue;
            String[] p = raw.split(",");
            if (p.length < 5) continue;
            int type = (int) f(p[0], 0f);
            int color = (int) f(p[1], 0f);
            float x = f(p[2], SR_SENTINEL_X);
            float y = f(p[3], SR_SENTINEL_Y);
            float angle = f(p[4], 0f);
            SrVehicleTarget t = new SrVehicleTarget(slot, type, color, x, y, angle);
            // beta17（A 方案 §8.1 用例 3 / 5）：模型内保留全部 5 个槽位（含哨兵槽），
            // 便于断言与排查；"不画幽灵目标"的过滤下沉到 toJson 的 objects 输出，
            // 渲染层收到的仍然只有 valid() 为真的目标。
            targets.add(t);
        }

        float[] ls = tuple(acc.get("LS"), 4);
        float[] lp = tuple(acc.get("LP"), 4);
        // beta17：LL（可绘范围）优先、LR 为 beta16 别名兜底；ST（可绘起点）优先、ES 为别名兜底。
        // v3 帧无 ST/ES 时 tuple 补 0；v4 帧 ST 常为 -5（无起点哨兵），两种情况都不丢帧。
        String rawRange = acc.containsKey("LL") ? acc.get("LL") : acc.get("LR");
        String rawStart = acc.containsKey("ST") ? acc.get("ST") : acc.get("ES");
        float[] lr = tuple(rawRange, 4);
        float[] es = tuple(rawStart, 4);
        List<SrLane> lanes = new ArrayList<SrLane>(4);
        for (int i = 0; i < SR_LANE_IDS.length; i++) {
            // P0-1：lineType 取 LS（status_* = Type），LL（line_* 可绘范围）独立为 drawRange
            SrLane lane = new SrLane(SR_LANE_IDS[i], ls[i], ls[i], lp[i], lr[i], es[i]);
            // beta17（A 方案 §8.1 用例 6/7/8）：模型内固定保留 l/r/ll/rr 四条，
            // status=0 的线是否可绘由 SrLane.valid() 判定；toJson 的 lines 只输出可绘线，
            // 前端不会因为多出来的占位线而多画。
            lanes.add(lane);
        }

        float[] lo = tuple(acc.get("LO"), 3);
        List<String> cones = new ArrayList<String>(SR_CONE_SLOTS);
        for (int i = 1; i <= SR_CONE_SLOTS; i++) {
            String c = acc.get("C" + i);
            cones.add(c == null ? null : c.trim());
        }

        // ---- v4 段（A 方案 P2）：全部照解析、不做业务判断，门控一律交给渲染层按 AG 判定 ----
        int[] rd = ints(acc.get("RD"), 2);
        int[] rl = ints(acc.get("RL"), SR_RADAR_CHANNELS);
        int[] rs = ints(acc.get("RS"), SR_RADAR_CHANNELS);
        int rk = (int) getDouble(acc, "RK", 0d);
        int[] mr = ints(acc.get("MR"), 6);
        int[] pf = ints(acc.get("PF"), 7);
        int[] wd = ints(acc.get("WD"), 5);

        // 曲率：CV（1/m）= 2*c2；v3 帧无 CV 时由 LO[1] 反推，保证老帧也有曲率可用
        double cvRaw = getDouble(acc, "CV", Double.NaN);
        float cv = Double.isNaN(cvRaw) ? (lo.length > 1 ? 2f * lo[1] : 0f) : (float) cvRaw;

        Map<String, Long> ag = parseSignalAge(acc.get("AG"));

        return new SrFrame(ts, gear, speed, limit, targets, lanes, lo, cones,
                System.currentTimeMillis(), acc, cv, rd, rl, rs, rk, mr, pf, wd, ag);
    }

    /** AG=R:416747024,P:2197117251,... → {"R":416747024,...}；-1 表示无数据 */
    private static Map<String, Long> parseSignalAge(String raw) {
        Map<String, Long> out = new java.util.LinkedHashMap<String, Long>();
        if (raw == null || raw.trim().length() == 0) return out;
        String[] segs = raw.split(",");
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i].trim();
            int p = seg.indexOf(':');
            if (p <= 0) continue;
            String k = seg.substring(0, p).trim();
            String v = seg.substring(p + 1).trim();
            long age;
            try {
                age = Long.parseLong(v);
            } catch (Exception e) {
                age = -1L;
            }
            if (k.length() > 0) out.put(k, age);
        }
        return out;
    }

    /** 定长整型元组解析：RD/RL/RS/MR/PF/WD 等整数段共用 */
    private static int[] ints(String raw, int size) {
        int[] out = new int[size];
        if (raw == null) return out;
        String[] p = raw.split(",");
        for (int i = 0; i < size && i < p.length; i++) out[i] = (int) f(p[i], 0f);
        return out;
    }

    // ===================================================================================
    // 序列化：SrFrame → SRFrame/v1 JSON（渲染层 window.__SR.ingest 的输入）
    // ===================================================================================

    public String toJson() {
        return toJson(recvMs > 0 ? recvMs : System.currentTimeMillis());
    }

    public String toJson(long tsRecvMs) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append('{');
        sb.append("\"schema\":\"").append(SR_SCHEMA).append("\",");
        sb.append("\"ts_recv_ms\":").append(tsRecvMs).append(',');
        sb.append("\"valid\":").append(valid()).append(',');
        sb.append("\"src\":\"meter\",");

        // 自车
        sb.append("\"ego\":{");
        sb.append("\"speed_kmh\":").append(num(speedKph, 1));
        sb.append(",\"yaw_deg\":0},");

        // 车道线
        sb.append("\"lane\":{\"lines\":[");
        boolean first = true;
        for (int i = 0; i < lanes.size(); i++) {
            SrLane l = lanes.get(i);
            // 只有 status != 0 的线才输出（A 方案 P3：可绘依据只看 laneStatus），
            // 模型内保留的四条占位线在此过滤，前端行为与 beta16 一致。
            if (!l.valid()) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":\"").append(l.id).append("\"");
            sb.append(",\"status\":").append(num(l.status, 0));
            // beta16：line_type 语义修正为 LS（Type）；可绘范围/起点独立输出，前端只做几何裁切，不参与有效性
            sb.append(",\"line_type\":").append(num(l.lineType, 0));
            sb.append(",\"draw_range\":").append(num(l.drawRange, 1));
            // beta17：start 输出渲染用起点（-5 无起点哨兵已降级为 0），start_raw 保留原值供排查
            sb.append(",\"start\":").append(num(l.startForRender(), 2));
            sb.append(",\"start_raw\":").append(num(l.startX, 2));
            sb.append(",\"start_valid\":").append(l.startValid());
            sb.append(",\"coeff\":[");
            // LP 每个车道线只给 1 个标量（横向偏移），映射为多项式 c0；c1/c2 无数据固定 0。
            // 实车若确有完整多项式，改这里按 SR_LANE_C1_SCALE / SR_LANE_C2_SCALE 接入即可。
            sb.append(num(l.param * SR_LANE_C0_SCALE, 1)).append(',');
            sb.append(num(0f * SR_LANE_C1_SCALE, 4)).append(',');
            sb.append(num(0f * SR_LANE_C2_SCALE, 4)).append(',');
            sb.append(num(SR_LANE_C3, 1));
            sb.append("],\"points\":null}");
        }
        sb.append("],\"order\":[");
        sb.append(num(orderParams.length > 0 ? orderParams[0] : 0f, 0)).append(',');
        sb.append(num(orderParams.length > 1 ? orderParams[1] : 0f, 0)).append(',');
        sb.append(num(orderParams.length > 2 ? orderParams[2] : 0f, 0));
        sb.append("],\"ego_yaw_deg\":0");
        sb.append(",\"curvature\":").append(num(curvature, 8)).append("},");

        // 目标
        sb.append("\"objects\":[");
        first = true;
        for (int i = 0; i < targets.size(); i++) {
            SrVehicleTarget t = targets.get(i);
            // 哨兵槽（type=0 或坐标为 -60/-8）不输出，渲染层不会画出幽灵目标；
            // 同时满足测试结论第 2 项：color 字段保留输出，但不参与有效性判断。
            if (!t.valid()) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"slot\":").append(t.slot);
            // v2.2.6-beta14：小数位 0→1，避免 41.9 被序列化成 41（横向 0.3 变 0 会全部贴中线）
            sb.append(",\"x\":").append(num(t.x * SR_X_SCALE_MM + SR_X_OFFSET_MM, 1));
            sb.append(",\"y\":").append(num((SR_Y_FLIP ? -t.y : t.y) * SR_Y_SCALE_MM + SR_Y_OFFSET_MM, 1));
            sb.append(",\"angle\":").append(num(angleToRad(t.angle), 3));
            sb.append(",\"type\":").append(t.type);
            sb.append(",\"color\":").append(t.color);
            sb.append('}');
        }
        sb.append("],");

        // 锥桶（哨兵 "0" / 空串的槽位直接省略，避免前端渲染 5 个空锥桶）
        sb.append("\"cones\":[");
        boolean firstCone = true;
        for (int i = 0; i < SR_CONE_SLOTS; i++) {
            String raw = i < cones.size() ? cones.get(i) : null;
            if (raw == null) continue;
            String trim = raw.trim();
            if (trim.isEmpty() || "0".equals(trim)) continue;
            if (!firstCone) sb.append(',');
            firstCone = false;
            sb.append("{\"slot\":").append(i + 1);
            float[] xy = coneXY(raw);
            if (xy == null) {
                sb.append(",\"x\":null,\"y\":null");
            } else {
                sb.append(",\"x\":").append(num(xy[0] * SR_CONE_SCALE_MM, 0));
                sb.append(",\"y\":").append(num((SR_Y_FLIP ? -xy[1] : xy[1]) * SR_CONE_SCALE_MM, 0));
            }
            sb.append(",\"raw\":").append(quote(trim)).append('}');
        }
        sb.append("],");

        // 交通 / 限速（文档只提供 host_espeed_limit）
        sb.append("\"traffic\":{\"limit_speed\":").append(speedLimit);
        sb.append(",\"forbid\":0,\"warn\":0,\"light_state\":0},");
        sb.append("\"speed\":{\"limit\":").append(speedLimit).append("},");

        // beta17（A 方案 P3 / §5.5）：AG 门控 + AG 原值。
        // 渲染层只认 gate，不自己猜信号新鲜度；不新鲜的图层必须整体隐藏，不得画全 0。
        sb.append("\"gate\":{");
        sb.append("\"limit_ms\":").append(SR_FRESH_LIMIT_MS);
        sb.append(",\"lane\":").append(laneUsable());
        sb.append(",\"vehicle\":").append(vehicleUsable());
        sb.append(",\"radar\":").append(radarUsable());
        sb.append(",\"parking\":").append(parkingUsable());
        sb.append(",\"warn\":").append(warnUsable());
        sb.append("},");

        sb.append("\"ag\":{");
        boolean firstAg = true;
        for (Map.Entry<String, Long> e : signalAgeMs.entrySet()) {
            if (!firstAg) sb.append(',');
            firstAg = false;
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        sb.append("},");

        sb.append("\"errors\":[]");
        sb.append('}');
        return sb.toString();
    }

    /** 极简状态行（不含帧数据），供桥接层 status() 返回 */
    public String toBrief() {
        return "T=" + timestamp + " G=" + gear + " S=" + speedKph + " SP=" + speedLimit
                + " targets=" + targets.size() + " lanes=" + lanes.size();
    }

    // ===================================================================================
    // 工具
    // ===================================================================================

    /** 锥桶原始串 → {x, y}（未换算单位）；无法解析返回 null */
    private static float[] coneXY(String raw) {
        if (!SR_CONE_PARSE_XY || raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || "0".equals(s)) return null;
        List<Float> nums = new ArrayList<Float>(4);
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            boolean startable = (c >= '0' && c <= '9') || c == '-' || c == '+';
            if (!startable) { i++; continue; }
            int st = i;
            if (c == '-' || c == '+') i++;
            while (i < n && ((s.charAt(i) >= '0' && s.charAt(i) <= '9') || s.charAt(i) == '.')) i++;
            try {
                nums.add(Float.valueOf(s.substring(st, i)));
            } catch (Exception ignore) {
                // 忽略无法解析的片段
            }
        }
        int xi = SR_CONE_X_INDEX, yi = SR_CONE_Y_INDEX;
        if (nums.size() <= Math.max(xi, yi)) return null;
        return new float[]{nums.get(xi).floatValue(), nums.get(yi).floatValue()};
    }

    private static float angleToRad(float angle) {
        float a = angle * SR_ANGLE_SCALE;
        if (SR_ANGLE_IS_DEG) a = (float) Math.toRadians(angle);
        return a;
    }

    private static float[] tuple(String raw, int size) {
        float[] out = new float[size];
        if (raw == null) return out;
        String[] p = raw.split(",");
        for (int i = 0; i < size && i < p.length; i++) out[i] = f(p[i], 0f);
        return out;
    }

    private static float f(String s, float def) {
        if (s == null) return def;
        try {
            return Float.parseFloat(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static double getDouble(Map<String, String> acc, String key, double def) {
        String v = acc.get(key);
        if (v == null) return def;
        try {
            return Double.parseDouble(v.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String num(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        if (decimals <= 0) return Long.toString(Math.round(v));
        return String.format(Locale.US, "%." + decimals + "f", v);
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(' ');
            else sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }
}
