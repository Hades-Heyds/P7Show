package com.show.p7;

import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * android.car ICarProperty 反射直读（文档 §2.2 通道二），**仅作为 dumpsys 主链路的缺失补取**。
 *
 * 为什么需要它：dumpsys car_service 文本里拿不到 12V 蓄电池电压/电流与盲区 BSD（这两类在车机上是
 * 高频原始信号，不产生 lastEvent 或不在 getProperty 打印列表内），只能直读 Property HAL。
 *
 * 为什么不走 CarPropertyManager：那套 API 需要 android.car.permission.* 且要系统签名；本类直接拿
 * icar binder → getCarService("property") → 动态描述符 ICarProperty → getProperty(id, 0)，
 * 只要应用被允许访问 car_service 即可，无需系统签名。
 *
 * 纪律：
 *  1) 任何失败只记 lastErr 并返回 null，绝不抛异常、绝不阻塞调用方主流程；
 *  2) 每个属性 3 秒缓存（文档原话"电压 3 秒缓存"），避免高频反射打爆 binder；
 *  3) 合法域过滤：电压 6~20V、电流 ±1000A、盲区 0~1000，超出域按无效（null）处理，不把脏值喂给 UI；
 *  4) 初始化失败 30 秒后才重试，避免每帧都去做一次注定失败的反射。
 */
public final class CarBridge {

    private static final String TAG = "P7Show";

    /** 12V 蓄电池电压（V），合法域 6~20 */
    public static final int PROP_12V_VOLT = 559944213;   // 0x21612015
    /** 12V 蓄电池电流（A） */
    public static final int PROP_12V_CURRENT = 559944214; // 0x21612016
    /** 盲区监测左（整数，0=无目标，>=1=有目标） */
    public static final int PROP_BSD_LEFT = 557852196;   // 0x21412024
    /** 盲区监测右 */
    public static final int PROP_BSD_RIGHT = 557852195;  // 0x21412023

    /** 单属性缓存时长 */
    private static final long CACHE_MS = 3000L;
    /** 初始化失败后的重试间隔 */
    private static final long RETRY_MS = 30000L;

    // ---------- 反射句柄（懒加载一次，失败按 RETRY_MS 重试） ----------
    private static volatile Object sApi = null;
    private static volatile Method sGetProperty = null;
    private static volatile long sInitAt = 0L;
    private static volatile String sLastErr = null;
    private static volatile boolean sInited = false;
    /** 最近一次成功读到任一属性的 elapsedRealtime */
    private static volatile long sOkAt = 0L;

    // ---------- 值缓存 ----------
    private static volatile float sVolt = Float.NaN;
    private static volatile long sVoltAt = 0L;
    private static volatile float sAmp = Float.NaN;
    private static volatile long sAmpAt = 0L;
    private static volatile int sBsdL = -1;
    private static volatile long sBsdLAt = 0L;
    private static volatile int sBsdR = -1;
    private static volatile long sBsdRAt = 0L;

    private CarBridge() {}

    /** 最近一次失败原因（成功时为 null），供快照/诊断展示，只记不抛 */
    public static String lastErr() {
        return sLastErr;
    }

    /** 最近一次成功读取距现在多少毫秒；从未成功返回 -1 */
    public static long ageMs() {
        long at = sOkAt;
        return at <= 0 ? -1L : SystemClock.elapsedRealtime() - at;
    }

    /** 12V 电压（V），无效返回 null */
    public static Float volt() {
        long now = SystemClock.elapsedRealtime();
        if (sVoltAt > 0 && now - sVoltAt < CACHE_MS) return Float.isNaN(sVolt) ? null : Float.valueOf(sVolt);
        Float v = readFloat(PROP_12V_VOLT, 6f, 20f);
        sVolt = (v == null) ? Float.NaN : v.floatValue();
        sVoltAt = now;
        return v;
    }

    /** 12V 电流（A），无效返回 null */
    public static Float amp() {
        long now = SystemClock.elapsedRealtime();
        if (sAmpAt > 0 && now - sAmpAt < CACHE_MS) return Float.isNaN(sAmp) ? null : Float.valueOf(sAmp);
        Float v = readFloat(PROP_12V_CURRENT, -1000f, 1000f);
        sAmp = (v == null) ? Float.NaN : v.floatValue();
        sAmpAt = now;
        return v;
    }

    /** 盲区左（0=无目标，>=1=有目标），无效返回 -1 */
    public static int bsdLeft() {
        long now = SystemClock.elapsedRealtime();
        if (sBsdLAt > 0 && now - sBsdLAt < CACHE_MS) return sBsdL;
        sBsdL = readInt(PROP_BSD_LEFT, 0, 1000);
        sBsdLAt = now;
        return sBsdL;
    }

    /** 盲区右（0=无目标，>=1=有目标），无效返回 -1 */
    public static int bsdRight() {
        long now = SystemClock.elapsedRealtime();
        if (sBsdRAt > 0 && now - sBsdRAt < CACHE_MS) return sBsdR;
        sBsdR = readInt(PROP_BSD_RIGHT, 0, 1000);
        sBsdRAt = now;
        return sBsdR;
    }

    /** 兜底初始化：拿 icar binder → getCarService("property") → ICarProperty.Stub.asInterface */
    private static synchronized boolean ensureApi() {
        long now = SystemClock.elapsedRealtime();
        if (sInited && sApi != null) return true;
        if (sInitAt > 0 && now - sInitAt < RETRY_MS) return false;
        sInitAt = now;
        sInited = true;
        try {
            ClassLoader cl = CarBridge.class.getClassLoader();
            Class<?> smCls;
            try {
                smCls = Class.forName("android.os.ServiceManager");
            } catch (ClassNotFoundException e) {
                // 高 targetSdk 隐藏 API：ServiceManager 可能被 SDK 隐藏，退到 android.car 自己的入口类
                smCls = Class.forName("android.os.ServiceManager", false, null);
            }
            Object binderObj = smCls.getMethod("getService", String.class).invoke(null, "car_service");
            if (!(binderObj instanceof IBinder)) {
                sLastErr = "car_service binder=null";
                sApi = null;
                return false;
            }
            IBinder carBinder = (IBinder) binderObj;
            Class<?> icarCls = Class.forName("android.car.ICar", false, cl);
            Class<?> stubCls = Class.forName("android.car.ICar$Stub", false, cl);
            Object icar = stubCls.getMethod("asInterface", IBinder.class).invoke(null, carBinder);
            Object propObj = icarCls.getMethod("getCarService", String.class).invoke(icar, "property");
            if (!(propObj instanceof IBinder)) {
                sLastErr = "property binder=null";
                sApi = null;
                return false;
            }
            IBinder propBinder = (IBinder) propObj;
            // 动态拿 AIDL 接口名（不同固件可能是 ICarProperty 或 ICarPropertyExt 等变体）
            String desc = propBinder.getInterfaceDescriptor();
            if (desc == null || desc.length() == 0) {
                sLastErr = "interface descriptor empty";
                sApi = null;
                return false;
            }
            Class<?> propStub = Class.forName(desc + "$Stub", false, cl);
            Object api = propStub.getMethod("asInterface", IBinder.class).invoke(null, propBinder);
            Method gp = Class.forName(desc, false, cl).getMethod("getProperty", int.class, int.class);
            sApi = api;
            sGetProperty = gp;
            sLastErr = null;
            Log.i(TAG, "CarBridge: ready, descriptor=" + desc);
            return true;
        } catch (Throwable t) {
            sLastErr = shortMsg(t);
            sApi = null;
            sGetProperty = null;
            Log.w(TAG, "CarBridge: init failed: " + sLastErr);
            return false;
        }
    }

    /** 读一个属性并转 float；失败/越域返回 null */
    private static Float readFloat(int propId, float min, float max) {
        Number n = readNumber(propId);
        if (n == null) return null;
        float f = n.floatValue();
        if (Float.isNaN(f) || Float.isInfinite(f) || f < min || f > max) {
            sLastErr = "prop " + propId + " out of range: " + f;
            return null;
        }
        return Float.valueOf(f);
    }

    /** 读一个属性并转 int；失败/越域返回 -1 */
    private static int readInt(int propId, int min, int max) {
        Number n = readNumber(propId);
        if (n == null) return -1;
        int v = n.intValue();
        if (v < min || v > max) {
            sLastErr = "prop " + propId + " out of range: " + v;
            return -1;
        }
        return v;
    }

    /** 反射 getProperty(propId, 0) 取 CarPropertyValue 里的 value 字段 */
    private static Number readNumber(int propId) {
        if (!ensureApi()) return null;
        try {
            Object cpv = sGetProperty.invoke(sApi, Integer.valueOf(propId), Integer.valueOf(0));
            if (cpv == null) {
                sLastErr = "prop " + propId + " value=null";
                return null;
            }
            Object v = cpv.getClass().getMethod("getValue").invoke(cpv);
            if (v instanceof Number) {
                sOkAt = SystemClock.elapsedRealtime();
                return (Number) v;
            }
            sLastErr = "prop " + propId + " value type=" + (v == null ? "null" : v.getClass().getSimpleName());
            return null;
        } catch (Throwable t) {
            // InvocationTargetException 的内层异常才是真实原因（ServiceSpecificException / SecurityException）
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            sLastErr = "prop " + propId + ":" + shortMsg(cause);
            return null;
        }
    }

    private static String shortMsg(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }
}
