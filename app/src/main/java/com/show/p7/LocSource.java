package com.show.p7;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.util.Locale;

/**
 * GPS 朝向数据源（等价 SRViewer v1.10.115 的 com.xiaopeng.chejisr.LocationSource）。
 *
 * 与车友实现逐项对齐：
 *  1) 数据源不是 dumpsys location，而是 android.location.LocationManager 订阅定位
 *     + android.hardware.SensorManager 的加速度(1)/磁力(2)传感器，
 *     经 SensorManager.getRotationMatrix / getOrientation 取 Ori[0] 转角度得 heading（小于 0 补 360）。
 *  2) 授权照抄车友：adb 通道执行 appops set / pm grant（FINE / COARSE / BACKGROUND），超时 5000 ms，
 *     避免车载系统权限弹窗阻塞。
 *  3) 定位注册：requestLocationUpdates(gps, 1000 ms, 0 m)，同时读 getLastKnownLocation。
 *  4) 过期：MAX_AGE = 60 s；keepAlive 每 15 s 补注册一次。
 *  5) 角度平滑：smoothAngle(from, to, 0.12f) 走最短弧。
 *
 * v2.3.0beta10（天空随 GPS 朝向旋转在车机不生效修复）：
 *  - 车机中控常无磁力计（TYPE_MAGNETIC_FIELD 为 null），只靠指南针时 heading 恒为 -1；
 *    新增 GPS 航向源：Location.getBearing()（GNSS 对地航向）或相邻两定位点方位角，
 *    移动时优先 GPS 航向，静止/低速保持上次航向（有定位更新即续期），指南针作为无 GPS 时的兜底。
 *  - 运行时定位权限由 MainActivity 主动 requestPermissions 申请；ADB appops/pm grant 仅作兜底，
 *    并修掉「未授权 + ADB 未连接」时 grantAsync → register → grantAsync 的无限线程空转。
 *  - json() 新增 headingSrc / sensor / gps 字段，便于前端显示朝向来源与排障。
 */
public final class LocSource {

    private static final String TAG = "P7Show-Loc";

    private static final long MAX_AGE = 60000L;
    private static final long KEEP_ALIVE_MS = 15000L;
    private static final long GRANT_TIMEOUT_MS = 5000L;
    private static final float SMOOTH_K = 0.12f;

    /** 指南针 heading 超过该时长无更新视为失效 */
    private static final long SENSOR_FRESH_MS = 10000L;
    /** GPS 航向超过该时长无定位更新视为失效 */
    private static final long GPS_FRESH_MS = 15000L;
    /** 判定「移动中」的速度阈值（m/s），移动时优先采用 GPS 航向 */
    private static final float MOVING_SPEED_MPS = 1.5f;
    /** 接受 Location.getBearing() 的最低速度（m/s），低于此值多为噪声/旧值 */
    private static final float BEARING_MIN_SPEED_MPS = 0.8f;
    /** 两点推方位的最小位移（m） */
    private static final float MIN_BEARING_DIST_M = 3f;

    private static final float[] Ori = new float[3];
    private static final float[] Ri = new float[9];
    private static final float[] Rm = new float[9];

    private static AdbClient adb;
    private static Context app;
    private static LocationManager lm;
    private static SensorManager sm;

    private static float[] gA;
    private static float[] gM;
    /** 指南针（加速度+磁力）航向 */
    private static volatile float sensorHeading = -1f;
    private static volatile long sensorAt = 0L;
    /** GPS 航向（对地航向 / 两点方位） */
    private static volatile float gpsHeading = -1f;
    private static volatile long gpsAt = 0L;
    private static volatile boolean gpsMoving = false;
    private static volatile boolean sensorOk = false;
    private static Location prevFix;
    private static long prevFixAt = 0L;
    private static volatile boolean granting = false;

    private static Location last;
    private static long lastAt = 0L;
    private static volatile boolean registered = false;
    private static volatile String state = "未初始化";
    private static long nextRetry = 0L;
    private static long permAt = 0L;
    private static boolean permVal = false;

    private static final LocationListener LOC_LISTENER = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            if (l == null) {
                return;
            }
            long now = System.currentTimeMillis();
            updateGpsHeading(l, now);
            last = l;
            lastAt = now;
            if (!registered) {
                state = "已注册";
            }
        }

        @Override
        public void onProviderEnabled(String provider) {
            /* 忽略 */
        }

        @Override
        public void onProviderDisabled(String provider) {
            /* 忽略 */
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
            /* 忽略 */
        }
    };

    /**
     * 用一次定位更新 GPS 航向：
     *  1) 优先用 Location.getBearing()（GNSS 对地航向，速度足够才采信）；
     *  2) 没有 bearing 时用上一有效定位点与本点算方位角（位移 ≥ 3m、时间间隔 ≤ 15s）；
     *  3) 已经拿到过 GPS 航向时，每次新定位都续期（静止时保持上次车头朝向，避免前端判无更新）。
     */
    private static void updateGpsHeading(Location l, long now) {
        float spd = l.hasSpeed() ? l.getSpeed() : -1f;
        float cand = -1f;
        if (l.hasBearing() && !Float.isNaN(l.getBearing())) {
            float b = l.getBearing();
            if (b >= 0f && b < 360f) {
                cand = b;
            }
        }
        if (cand < 0f && prevFix != null) {
            float dist = l.distanceTo(prevFix);
            long dt = now - prevFixAt;
            if (dist >= MIN_BEARING_DIST_M && dt > 0 && dt <= 15000L) {
                cand = bearingBetween(prevFix.getLatitude(), prevFix.getLongitude(),
                        l.getLatitude(), l.getLongitude());
            }
        }
        boolean moving = spd >= MOVING_SPEED_MPS;
        gpsMoving = moving;
        if (cand >= 0f) {
            boolean accept = spd < 0f || spd >= BEARING_MIN_SPEED_MPS || gpsHeading < 0f;
            if (accept) {
                if (gpsHeading < 0f) {
                    gpsHeading = cand;
                } else {
                    gpsHeading = smoothAngle(gpsHeading, cand, 0.25f);
                }
                gpsAt = now;
            }
        }
        if (gpsHeading >= 0f && (now - gpsAt) <= GPS_FRESH_MS) {
            /* 静止/低速但定位仍在更新：续期，保持上次航向 */
            gpsAt = now;
        }
        prevFix = l;
        prevFixAt = now;
    }

    /** 两点经纬度求方位角（0~360，正北 0，顺时针） */
    private static float bearingBetween(double lat1, double lon1, double lat2, double lon2) {
        double dLon = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dLon) * Math.cos(Math.toRadians(lat2));
        double x = Math.cos(Math.toRadians(lat1)) * Math.sin(Math.toRadians(lat2))
                - Math.sin(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.cos(dLon);
        float b = (float) Math.toDegrees(Math.atan2(y, x));
        if (b < 0f) {
            b += 360f;
        }
        return b;
    }

    private static final SensorEventListener SENSOR_LISTENER = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            if (e == null || e.values == null) {
                return;
            }
            if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                gA = e.values.clone();
            } else if (e.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                gM = e.values.clone();
            } else {
                return;
            }
            if (gA == null || gM == null) {
                return;
            }
            try {
                if (!SensorManager.getRotationMatrix(Rm, Ri, gA, gM)) {
                    return;
                }
            } catch (Throwable th) {
                return;
            }
            SensorManager.getOrientation(Rm, Ori);
            float h = (float) Math.toDegrees(Ori[0]);
            if (h < 0f) {
                h += 360f;
            }
            long now = System.currentTimeMillis();
            float prev = sensorHeading;
            if (prev < 0f) {
                sensorHeading = h;
            } else {
                sensorHeading = smoothAngle(prev, h, SMOOTH_K);
            }
            sensorAt = now;
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            /* 忽略 */
        }
    };

    private LocSource() {
    }

    /** 最短弧平滑，等价车友 smoothAngle */
    private static float smoothAngle(float from, float to, float k) {
        float d = ((to - from + 540f) % 360f) - 180f;
        float r = (from + d * k) % 360f;
        if (r < 0f) {
            r += 360f;
        }
        return r;
    }

    private static boolean adbOk() {
        AdbClient c = adb;
        return c != null && c.isConnected();
    }

    private static boolean permOk() {
        if (app == null) {
            return false;
        }
        try {
            return app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
                    && app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable th) {
            return false;
        }
    }

    public static void bind(AdbClient client) {
        adb = client;
    }

    /** 等价车友 LocationSource.init：取 LocationManager / SensorManager 并注册 */
    public static synchronized void init(Context ctx, AdbClient client) {
        adb = client;
        if (ctx == null) {
            state = "无Context";
            return;
        }
        app = ctx.getApplicationContext();
        try {
            Object o = app.getSystemService(Context.LOCATION_SERVICE);
            if (o instanceof LocationManager) {
                lm = (LocationManager) o;
            }
        } catch (Throwable th) {
            lm = null;
        }
        try {
            Object o = app.getSystemService(Context.SENSOR_SERVICE);
            if (o instanceof SensorManager) {
                sm = (SensorManager) o;
            }
        } catch (Throwable th) {
            sm = null;
        }
        if (sm == null) {
            state = "无SensorManager";
            Log.w(TAG, "SensorManager 不可用");
        } else {
            registerCompass();
        }
        register();
    }

    /** 等价车友 registerCompass：加速度 + 磁力 */
    private static void registerCompass() {
        try {
            Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            Sensor m = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
            if (a == null || m == null) {
                sensorOk = false;
                if (state == null || "未初始化".equals(state)) {
                    state = "无方向传感器";
                }
                Log.w(TAG, "指南针不可用：accel=" + (a != null) + " mag=" + (m != null)
                        + "（将依赖 GPS 航向）");
                return;
            }
            boolean r1 = sm.registerListener(SENSOR_LISTENER, a, SensorManager.SENSOR_DELAY_UI);
            boolean r2 = sm.registerListener(SENSOR_LISTENER, m, SensorManager.SENSOR_DELAY_UI);
            sensorOk = r1 && r2;
            if (!sensorOk) {
                Log.w(TAG, "指南针传感器注册被拒：accel=" + r1 + " mag=" + r2 + "（将依赖 GPS 航向）");
            }
        } catch (Throwable th) {
            sensorOk = false;
            state = "方向传感器注册失败";
            Log.w(TAG, "registerCompass failed: " + th);
        }
    }

    /** 运行时权限申请结果回来 / 权限被授予后调用：立即补一次定位注册 */
    public static synchronized void onPermissionChanged() {
        nextRetry = 0L;
        if (permOk() && !registered) {
            register();
        }
    }

    /** 等价车友 register：权限不足先走 adb 授权，权限就绪后订阅定位 */
    private static synchronized void register() {
        if (lm == null) {
            if (state == null || "未初始化".equals(state)) {
                state = "无LocationManager";
            }
            return;
        }
        if (registered) {
            return;
        }
        boolean ok = permOk();
        permVal = ok;
        permAt = System.currentTimeMillis();
        if (!ok) {
            if (sensorOk) {
                state = "定位权限未授权";
            } else {
                state = "定位权限未授权（无方向传感器）";
            }
            /* 仅在有 ADB 通道时走 appops/pm grant 兜底；granting 防重入，避免未连接时空转 */
            if (!granting && adbOk()) {
                grantAsync(new Runnable() {
                    @Override
                    public void run() {
                        register();
                    }
                });
            }
            return;
        }
        try {
            String used = null;
            String[] providers = new String[]{
                    LocationManager.GPS_PROVIDER, "fused",
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
            for (String p : providers) {
                try {
                    if (lm.getProvider(p) == null) {
                        continue;
                    }
                    lm.requestLocationUpdates(p, 1000L, 0f, LOC_LISTENER, Looper.getMainLooper());
                    if (used == null) {
                        used = p;
                    }
                } catch (SecurityException se) {
                    throw se;
                } catch (Throwable ignore) {
                    /* 单个 provider 不可用不影响其它 */
                }
            }
            if (used == null) {
                state = "无可用定位源";
                return;
            }
            registered = true;
            state = "已注册";
            Log.i(TAG, "location registered provider=" + used + " sensor=" + sensorOk);
        } catch (SecurityException se) {
            registered = false;
            state = "定位权限未授权";
            Log.w(TAG, "requestLocationUpdates SecurityException: " + se);
            return;
        } catch (Throwable th) {
            registered = false;
            state = "定位注册失败";
            Log.w(TAG, "requestLocationUpdates failed: " + th);
            return;
        }
        try {
            Location l = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER, "fused",
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location c = lm.getLastKnownLocation(p);
                    if (c != null && (l == null || c.getTime() > l.getTime())) {
                        l = c;
                    }
                } catch (Throwable ignore) {
                    /* 忽略 */
                }
            }
            if (l != null) {
                long now = System.currentTimeMillis();
                updateGpsHeading(l, now);
                last = l;
                lastAt = now;
            }
        } catch (Throwable ignore) {
            /* 忽略 */
        }
    }

    /** 照抄车友授权：appops set / pm grant，走 adb 通道，超时 5000 ms（带重入保护） */
    private static void grantAsync(final Runnable done) {
        final Context c = app;
        if (c == null || granting) {
            return;
        }
        granting = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final String pkg = c.getPackageName();
                    final String[] cmds = new String[]{
                            "appops set " + pkg + " COARSE_LOCATION allow",
                            "appops set " + pkg + " FINE_LOCATION allow",
                            "pm grant " + pkg + " android.permission.ACCESS_FINE_LOCATION",
                            "pm grant " + pkg + " android.permission.ACCESS_COARSE_LOCATION",
                            "pm grant " + pkg + " android.permission.ACCESS_BACKGROUND_LOCATION"
                    };
                    for (String cmd : cmds) {
                        AdbClient cl = adb;
                        if (cl == null || !cl.isConnected()) {
                            break;
                        }
                        try {
                            cl.execShell(cmd, GRANT_TIMEOUT_MS);
                        } catch (Throwable th) {
                            Log.w(TAG, "grant failed: " + cmd);
                        }
                    }
                } finally {
                    granting = false;
                }
                /* 只有权限确实授予后才回调重试；否则交给 keepAlive 15s 节流或运行时授权 */
                if (permOk() && done != null) {
                    done.run();
                }
            }
        }, "sr-loc-grant");
        t.setDaemon(true);
        t.start();
    }

    /** 等价车友 keepAlive：每 15 s 补注册一次 */
    private static void keepAlive() {
        long now = System.currentTimeMillis();
        if (now - nextRetry < KEEP_ALIVE_MS) {
            return;
        }
        nextRetry = now;
        if (!registered) {
            register();
        }
    }

    /** JS 桥入口：等价车友 LocationSource.json() */
    public static String json() {
        keepAlive();
        JSONObject o = new JSONObject();
        try {
            long now = System.currentTimeMillis();
            long age = lastAt > 0 ? now - lastAt : -1L;
            boolean fresh = last != null && lastAt > 0 && age <= MAX_AGE;
            boolean sensorFresh = sensorHeading >= 0f && sensorAt > 0 && (now - sensorAt) <= SENSOR_FRESH_MS;
            boolean gpsFresh = gpsHeading >= 0f && gpsAt > 0 && (now - gpsAt) <= GPS_FRESH_MS;
            /* 双源选择：移动中优先 GPS 对地航向（车机指南针常缺失/受车体干扰）；
             * 静止时若指南针可用优先指南针，否则保持上次 GPS 航向 */
            float h = -1f;
            long hAt = 0L;
            String src = "";
            if (gpsFresh && (gpsMoving || !sensorFresh)) {
                h = gpsHeading;
                hAt = gpsAt;
                src = "gps";
            } else if (sensorFresh) {
                h = sensorHeading;
                hAt = sensorAt;
                src = "sensor";
            } else if (gpsFresh) {
                h = gpsHeading;
                hAt = gpsAt;
                src = "gps";
            }
            long hAge = hAt > 0 ? now - hAt : -1L;
            o.put("perm", permOk() ? 1 : 0);
            o.put("adb", adbOk() ? 1 : 0);
            o.put("heading", h < 0f ? -1.0 : Double.parseDouble(
                    String.format(Locale.US, "%.1f", h)));
            o.put("headingAge", hAge);
            o.put("headingSrc", src);
            o.put("sensor", sensorOk ? 1 : 0);
            o.put("gps", gpsFresh ? 1 : 0);
            if (fresh) {
                o.put("ok", 1);
                o.put("lat", String.format(Locale.US, "%.6f", last.getLatitude()));
                o.put("lon", String.format(Locale.US, "%.6f", last.getLongitude()));
                o.put("acc", String.format(Locale.US, "%.1f", last.getAccuracy()));
                o.put("provider", last.getProvider() == null ? "" : last.getProvider());
            } else if (last != null && lastAt > 0) {
                o.put("ok", 0);
                o.put("state", "定位过期");
                o.put("ageMs", age);
            } else {
                o.put("ok", 0);
                String st = state == null ? "未初始化" : state;
                if (h < 0f && !sensorOk && !permOk()) {
                    st = "定位权限未授权且无方向传感器";
                }
                o.put("state", st);
                o.put("ageMs", -1);
            }
        } catch (Throwable th) {
            return "{\"ok\":0,\"state\":\"序列化失败\",\"heading\":-1}";
        }
        return o.toString();
    }
}
