package com.show.p7;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 车机常驻取数代理客户端（v2.2.8-beta1）。
 *
 * <p>连接车机本地 127.0.0.1:17666 上的 p7carprobe（shell 身份常驻的 app_process 进程），
 * 以 {@code stream} 命令持续接收 1Hz 的 JSON 帧，把代理值转成 {@link AdbClient.Snapshot}
 * 后推送给前端，取代原先每轮 fork app_process 执行 {@code dumpsys car_service} 的取数方式。
 *
 * <p>帧结构：{@code {"t":..,"seq":..,"props":{"gear":{"v":1,"ts":..,"read_age_ms":..,"st":0}}}}
 * 新鲜度只认 {@code read_age_ms} 与帧到达时间，{@code ts} 来自 VHAL 时钟域，仅作诊断。
 */
public final class CarProbeClient {

    public static final int DEFAULT_PORT = 17666;

    /** 超过该时长没有新帧即视为代理断流，回落到 dumpsys 通道。 */
    private static final long STALE_MS = 3000L;
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final long RETRY_MS = 1000L;

    private final AdbClient adb;

    private volatile int port;
    private volatile boolean running;
    private volatile boolean fresh;
    private volatile long lastFrameAt;
    private volatile long seq = -1L;
    private volatile long frames;
    private volatile int reconnects;
    private volatile long lastAgeMs = -1L;
    private volatile long lastPeriodMs = -1L;
    private volatile String lastError = "idle";
    // v2.2.8-beta2：代理口径对照值（不参与快照，仅供参数页诊断比对车速/档位/转向语义）
    private volatile Integer probeGear;
    private volatile Float probeSpeed, probeTurnL, probeTurnR;
    // v2.2.8-beta3：车身/胎压对照留档——代理值 vs dumpsys 真值，用于实车逐个标定语义后再决定是否接管
    private volatile Integer probeTrunk, probeBonnet, probeAccPedal, probeBrkPedal;
    private volatile String probeDoors, probeTpms;
    private volatile Socket socket;
    private Thread worker;

    public CarProbeClient(AdbClient adb, int port) {
        this.adb = adb;
        this.port = port > 0 ? port : DEFAULT_PORT;
    }

    public void start() {
        if (running) return;
        running = true;
        worker = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "carprobe-client");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        closeQuietly(socket);
        socket = null;
    }

    /** 代理是否可用且数据新鲜；不新鲜时由调用方回落到 dumpsys 通道。 */
    public boolean isFresh() {
        return fresh && System.currentTimeMillis() - lastFrameAt < STALE_MS;
    }

    public int port() { return port; }
    public long seq() { return seq; }
    public long frames() { return frames; }
    public int reconnects() { return reconnects; }
    public long ageMs() { return lastAgeMs; }
    public String lastError() { return lastError == null ? "" : lastError; }

    public void setPort(int value) {
        if (value <= 0 || value == port) return;
        port = value;
        closeQuietly(socket);
    }

    // ------------------------------------------------------------------ io

    private void loop() {
        while (running) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), CONNECT_TIMEOUT_MS);
                s.setTcpNoDelay(true);
                socket = s;
                BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                Writer writer = new OutputStreamWriter(s.getOutputStream(), "UTF-8");
                writer.write("stream\n");
                writer.flush();
                lastError = null;
                String line;
                while (running && (line = reader.readLine()) != null) {
                    if (line.length() == 0) continue;
                    applyFrame(line);
                }
                if (running) lastError = "stream_closed";
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ":" + e.getMessage();
            } finally {
                closeQuietly(s);
                socket = null;
                fresh = false;
                if (running) {
                    reconnects++;
                    sleepQuietly(RETRY_MS);
                }
            }
        }
    }

    private void applyFrame(String line) {
        JSONObject root;
        try {
            root = new JSONObject(line);
        } catch (Exception e) {
            lastError = "bad_frame";
            return;
        }
        JSONObject props = root.optJSONObject("props");
        if (props == null) {
            lastError = "no_props";
            return;
        }
        long now = System.currentTimeMillis();
        seq = root.optLong("seq", -1L);
        if (lastFrameAt > 0) lastPeriodMs = now - lastFrameAt;
        lastFrameAt = now;
        frames++;
        Object sampleAge = root.opt("sample_age_ms");
        if (sampleAge instanceof Number) lastAgeMs = ((Number) sampleAge).longValue();
        fresh = true;

        AdbClient.Snapshot s = new AdbClient.Snapshot();
        s.ts = now;
        s.gear = asInt(props, "gear");
        s.soc = asInt(props, "soc");
        s.rangeCltc = asFloat(props, "range_cltc");
        s.rangeWltp = asFloat(props, "range_wltp");
        s.chargeStatus = asInt(props, "chg_st");
        s.chargeGun = asInt(props, "chg_gun");
        s.accPedal = asInt(props, "acc_pedal");
        s.brkPedal = asInt(props, "brk_pedal");
        s.trunk = asInt(props, "trunk");
        s.bonnet = asInt(props, "bonnet");
        s.doorsArr = asIntArray(props, "door");
        s.rawCarSpeed = asFloat(props, "speed");
        s.lturn = asFloat(props, "turn_left");
        s.rturn = asFloat(props, "turn_right");
        // v2.2.8-beta2：代理侧车速/档位/转向口径留档，便于与 dumpsys 真值比对后再决定是否接管
        probeGear = s.gear;
        probeSpeed = s.rawCarSpeed;
        probeTurnL = s.lturn;
        probeTurnR = s.rturn;
        probeTrunk = s.trunk;
        probeBonnet = s.bonnet;
        probeAccPedal = s.accPedal;
        probeBrkPedal = s.brkPedal;
        probeDoors = s.doorsArr == null ? null : java.util.Arrays.toString(s.doorsArr);
        s.conspAvg = asFloat(props, "energy_avg");
        s.innerTemp = asFloat(props, "cabin_temp");
        s.outTemp = asFloat(props, "outside_temp");
        s.tpmsTemp = asIntArray(props, "tpms_temp");
        s.tpmsKpa = asFloatArray(props, new String[] { "tpms_fl", "tpms_fr", "tpms_rl", "tpms_rr" });
        probeTpms = s.tpmsKpa == null ? null : java.util.Arrays.toString(s.tpmsKpa);

        pushSnapshot(s, now);
        adb.pushJs("window.__probeDiag=" + diagJson() + ";");
    }

    /** dumpsys 快照新鲜度阈值（ms）：小于该值即认为 dumpsys 正常供数，代理一律不做字段覆盖。 */
    private static final long DUMP_FRESH_MS = 3000L;

    /**
     * v2.2.8-beta3：代理帧由「白名单覆盖」改为「断流兜底」。
     *
     * <p>beta2 虽只覆盖「语义已标定」的字段，但代理侧属性 ID（0x2140/0x2141 段）与
     * dumpsys 属性名的语义并未实车标定 —— trunk/bonnet 可能是位置量而非 0/1，
     * accPedal/brkPedal 可能是行程百分比而非开关，tpms 单位亦未必同为 kPa。
     * 一旦代理值与 dumpsys 口径不一致，覆盖即等于写坏真值。
     *
     * <p>因此改为：dumpsys 快照新鲜（{@link #DUMP_FRESH_MS} 内）时，代理不覆盖任何字段，
     * 原样推送 dumpsys 数据并保留其 ts（不得把旧数据伪装成新数据）；
     * 仅在 dumpsys 断流/无快照时，按「只补缺失或 null」的方式兜底填充。
     */
    private void pushSnapshot(AdbClient.Snapshot s, long now) {
        long baseTs = 0L;
        String base = adb.getSnapshot();
        if (base != null && base.length() > 2) {
            try {
                JSONObject b = new JSONObject(base);
                baseTs = b.optLong("ts", 0L);
            } catch (Throwable ignore) {
            }
        }
        long baseAge = baseTs > 0L ? (now - baseTs) : -1L;
        boolean dumpFresh = baseAge >= 0L && baseAge < DUMP_FRESH_MS;
        /* v2.3.0beta12：dumpsys/常驻推流快照新鲜时，代理不再回写 __adbSnapshot。
         * 旧实现每秒把「旧快照 + 诊断键」重新推一遍（ts 还是旧的），会周期性盖掉更新鲜的
         * 常驻流/轮询快照；代理只在基础通道断流时做兜底，且用自身字段组一份新快照。 */
        if (dumpFresh) {
            return;
        }
        int filled = 0;
        JSONObject merged;
        try {
            merged = new JSONObject(AdbClient.snapshotToJson(s));
            filled = countNonNull(s);
            merged.put("ts", now);
            merged.put("src", "probe");
            merged.put("probeTs", now);
            merged.put("probeFill", filled);
            merged.put("probeBaseAgeMs", baseAge);
            merged.put("probeSeq", seq);
            merged.put("probePort", port);
            merged.put("ageMs", lastAgeMs);
        } catch (Throwable t) {
            lastError = "snapshot_fail:" + t.getClass().getSimpleName();
            return;
        }
        adb.pushJs("window.__adbSnapshot=" + merged.toString() + ";");
    }

    private static int countNonNull(AdbClient.Snapshot s) {
        int n = 0;
        if (s.gear != null) n++;
        if (s.soc != null) n++;
        if (s.rangeCltc != null) n++;
        if (s.rangeWltp != null) n++;
        if (s.chargeStatus != null) n++;
        if (s.chargeGun != null) n++;
        if (s.accPedal != null) n++;
        if (s.brkPedal != null) n++;
        if (s.trunk != null) n++;
        if (s.bonnet != null) n++;
        if (s.doorsArr != null) n++;
        if (s.rawCarSpeed != null) n++;
        if (s.tpmsKpa != null) n++;
        if (s.tpmsTemp != null) n++;
        return n;
    }

    /**
     * 断流兜底：只在目标键缺失或为 null 时写入代理值，绝不覆盖 dumpsys 已有真值。
     *
     * @return 实际填充的字段个数
     */
    private static int fillMissing(JSONObject o, AdbClient.Snapshot s) throws Exception {
        int n = 0;
        if (s.doorsArr != null && s.doorsArr.length >= 4) {
            if (isBlank(o, "doorsArr")) {
                JSONArray arr = new JSONArray();
                for (int i = 0; i < 4; i++) arr.put(s.doorsArr[i]);
                o.put("doorsArr", arr);
                n++;
            }
            String[] doorKeys = { "doorFl", "doorFr", "doorRl", "doorRr" };
            for (int i = 0; i < doorKeys.length; i++) {
                if (isBlank(o, doorKeys[i])) { o.put(doorKeys[i], s.doorsArr[i]); n++; }
            }
        }
        if (s.trunk != null && isBlank(o, "trunk")) { o.put("trunk", s.trunk.intValue()); n++; }
        if (s.bonnet != null && isBlank(o, "bonnet")) { o.put("bonnet", s.bonnet.intValue()); n++; }
        if (s.accPedal != null && isBlank(o, "accPedal")) { o.put("accPedal", s.accPedal.intValue()); n++; }
        if (s.brkPedal != null && isBlank(o, "brkPedal")) { o.put("brkPedal", s.brkPedal.intValue()); n++; }
        if (s.tpmsKpa != null && s.tpmsKpa.length >= 4 && isBlank(o, "tpmsKpa")) {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < s.tpmsKpa.length; i++) {
                arr.put(s.tpmsKpa[i] == null ? JSONObject.NULL : s.tpmsKpa[i]);
            }
            o.put("tpmsKpa", arr);
            n++;
        }
        if (s.tpmsTemp != null && s.tpmsTemp.length > 0 && isBlank(o, "tpmsTemp")) {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < s.tpmsTemp.length; i++) arr.put(s.tpmsTemp[i]);
            o.put("tpmsTemp", arr);
            n++;
        }
        return n;
    }

    private static boolean isBlank(JSONObject o, String key) {
        if (!o.has(key)) return true;
        Object v = o.opt(key);
        return v == null || v == JSONObject.NULL;
    }

    private String diagJson() {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"src\":\"probe\"")
                .append(",\"probeSeq\":").append(seq)
                .append(",\"probeAgeMs\":").append(lastAgeMs)
                .append(",\"probeFresh\":").append(isFresh())
                .append(",\"probeFrames\":").append(frames)
                .append(",\"probeRestarts\":").append(reconnects)
                .append(",\"probePort\":").append(port)
                .append(",\"probePeriodMs\":").append(lastPeriodMs)
                .append(",\"probeTs\":").append(System.currentTimeMillis())
                .append(",\"probeStaleMs\":").append(STALE_MS)
                .append(",\"probeGear\":").append(probeGear == null ? "null" : probeGear.toString())
                .append(",\"probeSpeed\":").append(probeSpeed == null ? "null" : probeSpeed.toString())
                .append(",\"probeTurnL\":").append(probeTurnL == null ? "null" : probeTurnL.toString())
                .append(",\"probeTurnR\":").append(probeTurnR == null ? "null" : probeTurnR.toString())
                .append(",\"probeTrunk\":").append(probeTrunk == null ? "null" : probeTrunk.toString())
                .append(",\"probeBonnet\":").append(probeBonnet == null ? "null" : probeBonnet.toString())
                .append(",\"probeAccPedal\":").append(probeAccPedal == null ? "null" : probeAccPedal.toString())
                .append(",\"probeBrkPedal\":").append(probeBrkPedal == null ? "null" : probeBrkPedal.toString())
                .append(",\"probeDoors\":\"").append(probeDoors == null ? "" : probeDoors).append('"')
                .append(",\"probeTpms\":\"").append(probeTpms == null ? "" : probeTpms).append('"')
                .append(",\"probeErr\":\"").append(escape(lastError)).append('"')
                .append('}');
        return sb.toString();
    }

    private static String escape(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ value helpers

    private static Object value(JSONObject props, String key) {
        JSONObject entry = props.optJSONObject(key);
        return entry == null ? null : entry.opt("v");
    }

    private static Integer asInt(JSONObject props, String key) {
        Object v = value(props, key);
        if (v instanceof Number) return Integer.valueOf((int) Math.round(((Number) v).doubleValue()));
        if (v instanceof String) {
            try { return Integer.valueOf((int) Math.round(Double.parseDouble(((String) v).trim()))); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static Float asFloat(JSONObject props, String key) {
        Object v = value(props, key);
        if (v instanceof Number) return Float.valueOf(((Number) v).floatValue());
        if (v instanceof String) {
            try { return Float.valueOf(Float.parseFloat(((String) v).trim())); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static int[] asIntArray(JSONObject props, String key) {
        Object v = value(props, key);
        if (!(v instanceof JSONArray)) return null;
        JSONArray arr = (JSONArray) v;
        int[] out = new int[arr.length()];
        boolean any = false;
        for (int i = 0; i < arr.length(); i++) {
            Object item = arr.opt(i);
            if (item instanceof Number) {
                out[i] = (int) Math.round(((Number) item).doubleValue());
                any = true;
            }
        }
        return any ? out : null;
    }

    private static Float[] asFloatArray(JSONObject props, String[] keys) {
        Float[] out = new Float[keys.length];
        boolean any = false;
        for (int i = 0; i < keys.length; i++) {
            Float v = asFloat(props, keys[i]);
            out[i] = v;
            if (v != null) any = true;
        }
        return any ? out : null;
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (Exception ignored) { }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
