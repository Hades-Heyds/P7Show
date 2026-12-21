package com.show.p7;

import android.app.Activity;
import android.util.Base64;
import android.util.Log;
import android.webkit.WebView;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * P7 SHOW 内置 ADB 客户端（v1.41）。
 *
 * TCP 直连 host:port 的 adbd，自实现 ADB 协议。v1.41 按打灯项目 CameraAssist v1.44
 * 实车跑通的认证方案重写握手部分（修复 v1.40 read timed out）：
 *   1) AUTH 类型常量修正为 TOKEN=1 / SIGNATURE=2 / PUBKEY=3（v1.40 的 TOKEN=2/SIGNATURE=3 是握手卡死根因）；
 *   2) CNXN version 改标准 0x01000001，banner 用 "host::features=shell_v2,cmd,stat_v2\0"，maxdata 256KB；
 *   3) 签名改「伪 SHA1 裸 RSA」：DigestInfo(SHA1) 头 + token 原文拼接，PKCS#1 v1.5 填充后 modPow(d,n)，
 *      大端左对齐 256 字节；不再用 SHA1 摘要 + Cipher PKCS1Padding；
 *   4) 公钥改 ADB blob（TYPE=3 PUBKEY 载荷）：words|n0inv|N|RR=R² mod N|e 全小端，由 RSA2048 私钥动态推导；
 *   5) 签名被拒后发 TYPE=3 公钥并启动独立配对线程：180s 超时、30s 无响应重发公钥、期间保持 socket 不关
 *      （否则车机授权弹窗消失），用户点「允许」后同连接回 CNXN 即配对成功。
 *
 * 保留 v1.40 的 connect/disconnect/getSnapshot/isConnected 接口、OPEN/WRTE/OKAY/CLSE 轮询
 * （dumpsys car_service 解析）与 pushStatus/pushJs 回传逻辑，只改认证握手。
 * 密钥仍用 filesDir 持久化的 RSA2048（PKCS8 DER 私钥），公钥 blob 由私钥动态推导。
 *
 * v1.44 对照打灯版 CameraAssist 已验证 exec 实现修复轮询收发（v1.43 poll recv 恒 0 根因）：
 *   a) OPEN 直接携带 "shell:<DUMP_CMD>\0"（命令随 OPEN 发送、\0 结尾，adbd exec 执行），
 *      不再 OPEN "shell:" 后用 WRTE 写 stdin（交互式 shell 路径实测收不到任何输出）；
 *   b) 收到 WRTE 回 OKAY 修正为 arg0=localId, arg1=remoteId（v1.43 反序错误）；
 *   c) 接收改为阻塞 readFrame 读完整帧，socket soTimeout 兜底（v1.43 依赖 in.available()>0 轮询漏读）；
 *   d) 每轮独立 OPEN/CLSE 流，底层已认证 socket 保持复用；2s 轮询周期、DUMP_CMD、解析回传不变。
 *
 * 轮询命令（每 2s 一次）：
 *   dumpsys car_service | grep -E 'lastEvent: Property=VCU_CURRENT_GEARLEV|...|BCM_BONNET'
 * 解析 lastEvent 行内的 int32Values / floatValues 段，构建车辆属性快照并经
 * evaluateJavascript 写入 window.__adbStatus / window.__adbSnapshot 回传前端。
 */
public class AdbClient {

    private static final String TAG = "P7ShowAdb";

    // ADB 命令字（4 字节 ASCII 按小端解释）
    private static final int A_CNXN = 0x4e584e43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_OPEN = 0x4e45504f; // "OPEN"
    private static final int A_OKAY = 0x59414b4f; // "OKAY"
    private static final int A_CLSE = 0x45534c43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"

    // v1.41：AUTH 类型常量按标准 ADB 协议修正（v1.40 的 TOKEN=2/SIGNATURE=3 定义错误，是握手卡死根因）
    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_PUBKEY = 3;

    /** CNXN 声明版本：标准 ADB 握手版本 0x01000001（v1.40 的 0x01000000 部分车机 adbd 不认） */
    private static final int A_VERSION = 0x01000001;
    /** CNXN 声明的接收缓冲区上限 */
    private static final int MAX_PAYLOAD = 256 * 1024;

    // v1.42：车辆信息固定每 2 秒轮询一次（用户反馈 v1.41 数据读不上/只读一次，改为明确 2000ms 周期持续循环）
    // v2.2.6-beta20：320L → 1200L（掉帧优化项 ⑦）。实测 258 秒内 256 次 dumpsys car_service 轮询，
    //   单轮约 142ms/244KB、累计回传 45.9MB，AdbWorker 线程占整机 CPU 3.7%，与渲染线程抢核造成周期性帧拉长。
    //   车门/档位/SOC 均属慢变量，亚秒级刷新在车载显示场景无实际意义；仅放宽周期，不改任何解析与推送逻辑。
    /** v2.2.8-beta56：adb dumpsys 轮询总开关。常驻通道接管后彻底关闭，仅保留原实现备查。 */
    // v2.3.0beta12：恢复常驻取数通道；轮询不再硬关，改为「常驻流有效帧新鲜则跳过、流断自动回落轮询」。
    private static final long STREAM_FRESH_MS = 3000L;
    private static final long POLL_INTERVAL_MS = 1200L;
    /** 单周期内读取 dumpsys 输出的收包超时：放宽到 3s，确保 dumpsys 输出完整收完再解析推送 */
    private static final long POLL_READ_TIMEOUT_MS = 600L; // v1.46：随 0.4s 轮询收窄，确保单周期收完整
    /** v2.x：execShell 单命令整体执行超时（含收输出） */
    private static final long EXEC_TIMEOUT_MS = 2000L;
    /** AUTH 阶段读超时：放宽到 60s，给用户留足时间在车机弹窗上点授权 */
    private static final int AUTH_READ_TIMEOUT_MS = 60000;
    /** 配对（首次授权）等待上限：等用户在车机弹窗点允许 */
    private static final long PAIR_TIMEOUT = 180_000L;
    /** 配对等待期间无响应时，周期重发 TYPE=3 公钥，避免授权弹窗被系统收走 */
    private static final long PAIR_REPUB_GAP = 30_000L;

    /** DigestInfo(SHA1) = 30 21 30 09 06 05 2B 0E 03 02 1A 05 00 04 14 */
    private static final byte[] DI_SHA1 = new byte[]{
            (byte) 0x30, (byte) 0x21, (byte) 0x30, (byte) 0x09, (byte) 0x06, (byte) 0x05,
            (byte) 0x2B, (byte) 0x0E, (byte) 0x03, (byte) 0x02, (byte) 0x1A, (byte) 0x05,
            (byte) 0x00, (byte) 0x04, (byte) 0x14
    };

    /** 轮询命令：一条 grep -E 抓全全部目标属性（只读 lastEvent 段） */
    // v1.45：新增电耗（VCU_VEHELC_CONSP_100M / CONSP_AVG）、充电电压/电流（VCU_OBC_DCVOLT / OBC_DCCUR）、
    // 灯光状态（左/右转向灯、雾灯、近光灯、前灯组模式）共 9 个属性，加入同一 grep 表达式，保持 2s 轮询。
    // v1.54：新增快充电流/累计（VCU_DCCCS_CURR / DCCCS_SUMU，实车走 floatValues），解析层 float 优先。
    // v2.12：BCM_DOOR 为四门 int32Values 数组（非位掩码），完整数组透传前端合成四门状态。
    // v56：CDU_IBCM_*POS 实为车窗位置属性（与 BCM_WIN_POS 四元素同步，关≈100/降下=0），已从门判据彻底移除；
    //      grep 改抓 BCM_WIN_POS 仅供诊断页展示车窗位置。
    // v2.13：BCM_DOOR 单独 grep -A2 输出——确保 int32Values 行（属性行的后续行）随行输出，不再因按行 grep 丢弃跨行数组
    // v2.14：新增四轮胎压 TPMS_PRFL/PRFR/PRRL/PRRR（floatValues，kPa）+ 四轮胎温 TPMS_TEMP_ALL（int32Values，℃），
    //      合并同一 grep（TPMS_PR 前缀一次抓全），解析层换算 bar 后经 window.__tpmsData 推送前端。
    // v2.17(beta12)：按《车机接口读取方法总结-完善版.md》扩展全量接口——新增充电扩展（BCM_CHARG_GUNL_ST/BMS_BAT_CHRG_ST/
    //      BMS_CHARGE_MODE/VCU_CHARGE_BATTCAP_FLOAT/VCU_CHARGE_COMPLETE_TIME）、低压蓄电池（VCU_EBS_BATT_SOC）、小电瓶
    //      （MCU_BATTERY_DATA bytes 长度/VCU_DEADBATTERY_FLAG/VCU_BAT_VOLT_LOW）、胎压报警扩展（TPMS_PRWARN_ALL/
    //      TPMS_SYSFAULTWARN/TPMS_ABNORMALPRWARN/TPMS_SENSOR_RESET）、温度（ENV_OUTSIDE_TEMPERATURE/HVAC_INNER_TEMPERATURE）、
    //      速度（VCU_RAW_CAR_SPEED/IMU_SCULOCAT_CARSPEED 首字段）、车身（BCM_CENTRAL_LOCK_SW/BCM_DOOR_UNLOCK_REQRES/
    //      BCM_POWERMODE/VCU_CAR_STATIONARY_ST/VCU_BRAKE_SIG/VCU_PGEAR_VD）、续航（VCU_DSTBAT_DISP_CLTC_FLOAT/NEW）。
    //      全部沿用同一条 grep -E 合并抓取，不破坏既有 TPMS/车门/车窗/续航/充电通道。
    /** v2.2.2-beta2：属性过滤表达式集中一份，dumpsys 单轮查询与常驻流共用，避免双维护 */
    private static final String GREP_PAT = "lastEvent: Property=BCM_DOOR|VCU_CURRENT_GEARLEV|VCU_BMS_SOCDISP|VCU_EBS_BATT_SOC|VCU_DSTBAT_DISP|VCU_DSTBAT_DISP_CLTC|VCU_DSTBAT_DISP_CLTC_FLOAT|VCU_DSTBAT_DISP_WLTP_FLOAT|VCU_DSTBAT_DISP_NEDC_FLOAT|VCU_DSTBAT_DISP_NEW|VCU_CHARGE_STATUS|VCU_CHARGE_GUN_STATUS|BCM_CHARG_GUNL_ST|BMS_BAT_CHRG_ST|BMS_CHARGE_MODE|VCU_CHARGE_BATTCAP_FLOAT|VCU_CHARGE_COMPLETE_TIME|VCU_ACCPEDAL_SIG|VCU_BRKPEDAL_ST|VCU_BRAKE_SIG|VCU_PGEAR_VD|BCM_POWERMODE|VCU_CAR_STATIONARY_ST|BCM_TRUNKAJAR|BCM_BONNET|BCM_CENTRAL_LOCK_SW|BCM_DOOR_UNLOCK_REQRES|VCU_VEHELC_CONSP_100M|VCU_VEHELC_CONSP_AVG|VCU_OBC_DCVOLT|VCU_OBC_DCCUR|VCU_DCCCS_CURR|VCU_DCCCS_SUMU|BCM_LTURNLAMP_ST|BCM_RTURNLAMP_ST|FOG_LIGHTS_SWITCH_XP|BCM_LOW_BEAM|BCM_FRONT_LIGHT_GROUP_MODE|BCM_WIN_POS|TPMS_PRFL|TPMS_PRFR|TPMS_PRRL|TPMS_PRRR|TPMS_TEMP_ALL|TPMS_PRWARN_ALL|TPMS_SYSFAULTWARN|TPMS_ABNORMALPRWARN|TPMS_SENSOR_RESET|ENV_OUTSIDE_TEMPERATURE|HVAC_INNER_TEMPERATURE|VCU_RAW_CAR_SPEED|IMU_SCULOCAT_CARSPEED|MCU_BATTERY_DATA|VCU_DEADBATTERY_FLAG|VCU_BAT_VOLT_LOW";
    private static final String DUMP_CMD =
            // v2.1.1 基线回滚（2026-11-17）：移除 v2.3 的 grep -m 80 截断。
            //   -m 80 在属性数超 80 的车机上会截掉靠后属性（车灯组 BCM_LTURNLAMP_ST / BCM_RTURNLAMP_ST /
            //   FOG_LIGHTS_SWITCH_XP / BCM_LOW_BEAM / BCM_FRONT_LIGHT_GROUP_MODE 等），导致车灯状态错乱。
            "dumpsys car_service | grep -A2 -E '" + GREP_PAT + "'\n";
    /** v2.2.2-beta2（方案一）：常驻流分帧标记 */
    private static final String STREAM_SEP = "@@P7FRAME@@";
    /** v2.2.2-beta2（方案一）：常驻流命令——单次 OPEN 后车机侧 while 循环持续输出，客户端持续读同一 stream */
    private static final String STREAM_CMD =
            "while true; do dumpsys car_service | grep -A2 -E '" + GREP_PAT + "'; echo " + STREAM_SEP + "; sleep 0.02; done";
    /** 流空闲超时：运行中超过此时长无任何输出即判定流卡死，交由外层重连 */
    private static final long STREAM_IDLE_TIMEOUT_MS = 8000L;
    /** 流首帧超时：启动后多久拿不到第一帧即判定车机不支持常驻流，快速回落轮询 */
    private static final long STREAM_STARTUP_TIMEOUT_MS = 3000L;

    private final Activity activity;
    private final WebView webView;

    private Socket sock;
    private DataInputStream in;
    private DataOutputStream out;
    private Thread worker;
    /** v2.2.8-beta56：常驻车辆数据流到达时间与帧计数（诊断用）。 */
    private volatile long lastDumpAt = 0L;
    /** v2.3.0beta12：最近一次常驻流帧解析出有效属性（lastHits>0）的时间，用于判定常驻通道是否真在供数 */
    private volatile long lastGoodDumpAt = 0L;
    private volatile long dumpFrames = 0L;
    private volatile boolean connected = false;
    private volatile boolean stopped = false;
    private volatile String lastError = null;
    private volatile String lastSnapshot = "{}";
    private volatile long lastSnapshotTs = 0L;

    // ===== v2.1.2：数据源自适应（修复「部分 P7 车机读不到车辆数据」）=====
    /**
     * 数据源模式。根因：原实现把 `dumpsys car_service | grep ...` 整条命令交给 adbd，
     * 依赖车机 adbd 走 shell 解释（管道/引号/分号）。部分 P7 ROM 的 adbd 直接 exec argv，
     * 管道不被解释 —— dumpsys 收到的是「car_service | grep -E '...'」这些参数并被忽略，
     * 于是返回整份未过滤原文，正则匹配不到任何 lastEvent 段，前端全空。
     * 因此改为：探测 shell 是否解释管道 → 能解释走轻量 grep，不能解释走整份 dumpsys 本地过滤；
     * 两者都拿不到的属性，再用 CarService 属性接口按 ID 单独取值（结构化，不依赖排版）。
     */
    private static final int SRC_GREP = 0;   // 管道 grep（车身支持 shell 解释时，最轻）
    private static final int SRC_DUMP = 1;   // 整份 dumpsys car_service，本地正则过滤（无管道/无引号，任何 adbd 都能跑）
    private static final int SRC_CMD = 2;    // cmd car_service get-property-value <hexId> <areaId>（按属性 ID 取值）
    private volatile int srcMode = SRC_DUMP;
    /** 车机 adbd 是否解释 shell 元字符（管道）——连接后探测一次 */
    private volatile boolean shellPipeOk = false;
    private volatile String lastCmd = "";
    /** v2.2.2-beta2：常驻流累计帧数 / 上一帧时间戳（诊断帧周期用） */
    private volatile long streamFrames = 0;
    private long prevFrameTs = 0L;
    private volatile int lastHits = 0;
    private volatile int lastBytes = 0;
    private volatile String lastHead = "";
    private volatile String devProps = "";
    private volatile String diagJson = "{}";
    private int zeroRounds = 0;
    private int roundIdx = 0;

    // v2.3.0beta13：常驻流字段补齐——常驻流健康但灯光/车窗/车门/胎压等关键字段有缺时，
    // 用一轮 dumpsys 轮询补齐（parseAndPush 与常驻流共用同一套粘性缓存，补齐后后续常驻流快照自动带上）。
    /** 最近一帧快照关键字段的非空个数（见 keyFieldCount） */
    private volatile int lastKeyFields = 0;
    private static final int KEY_FIELDS_TOTAL = 16;
    private volatile long lastBackfillAt = 0L;
    private int backfillGapMs = 10000;
    private static final int BACKFILL_MIN_GAP_MS = 10000;
    private static final int BACKFILL_MAX_GAP_MS = 60000;

    // v2.2.6-beta13：日志降噪（技术文档 §4.4）。实测单次运行 poll recv 逐包日志达 33 万条，
    // 冲爆 logcat 缓冲导致 SR 异常日志被挤掉，并因持续 IO 拉低渲染帧率；改为每 100 包汇总一条。
    // v2.2.6-beta20：100 → 500（掉帧优化项 ⑧）。原汇总粒度下每 0.2~0.5 秒仍打一条 I 级日志，
    //   8 秒即 1800 包对应 18 条；提高采样间隔进一步减少 logcat IO 与字符串拼接开销，不影响可观测性。
    private static final long RECV_LOG_EVERY = 500L;
    private long recvPkts = 0L;
    private long recvBytes = 0L;
    /** 属性名 -> 属性 ID（dumpsys 标题行里的 hex ID，用于按 ID 取值的兜底通道） */
    private final Map<String, String> propHexId = new HashMap<String, String>();

    // ===== v2.1.3：通用取数通道（按属性 ID 直读 CarService，不依赖 dumpsys 文本）=====
    /**
     * 属性 ID（小写） -> 属性名。dumpsys 文本里没有该属性的 lastEvent 时（部分 P7 车型
     * 从没被订阅过就不会出现在 dump 里），只能靠 ID 反查名字回填。
     */
    private final Map<String, String> hexName = new HashMap<String, String>();
    /** 属性名 -> 该属性第一个受支持的 areaId（get-property-value 需要，缺省 "0"）。 */
    private final Map<String, String> propAreaId = new HashMap<String, String>();
    /** 有序属性轮转表：关键属性在前，其余随后（保证档位/电量优先刷新）。 */
    private final List<String> idQueue = new ArrayList<String>();
    /** v2.1.3 通道是否可用（cmd car_service 存在且能列出属性 ID）。 */
    private volatile boolean idChannelOk = false;
    /** list_properties 原始输出首段（诊断用：某些车型可能只列 ID 不列名字，需要实机取证） */
    private volatile String listPropsHead = "";
    /** 一条 get-property-value 原始返回样本（诊断用：判断是否被权限拒绝/area 不支持） */
    private volatile String idSample = "";
    private int idCursor = 0;
    private int idHits = 0;
    /** 单轮批量取值的属性个数上限（每个属性一次 cmd 调用，过多会拖慢轮询）。 */
    private static final int ID_BATCH = 8;
    /**
     * 粘性缓存：dumpsys 每轮可能只返回部分属性（订阅态变化/整份 dump 截断），
     * 缓存上一轮值保证快照字段不回退成 null，避免前端闪烁与断帧。
     */
    private final Map<String, Integer> intVals = new HashMap<String, Integer>();
    private final Map<String, Float> floatVals = new HashMap<String, Float>();
    private final Map<String, Integer> bytesVals = new HashMap<String, Integer>();
    private int[] cDoorsArr, cWinPos, cTpmsTemp, cTpmsWarn;
    // v2.2.8-beta3：灯光三项粘性缓存——单轮 grep 偶发缺项时沿用上一轮真值，
    // 避免「残缺轮整帧丢弃」连带把档位/胎压/SOC/车速一起停更。
    private Float cLowBeam, cFog, cFrontLightGroup;
    private Float[] cTpmsKpa;
    /** 本轮若为「按属性 ID 单点取值」，记录该属性名用于回填（该接口输出仅含 ID 不含名） */
    private volatile String pendingIdName = null;
    /** 按 ID 补取的关键属性轮转游标 */
    private int critIdx = 0;
    /** 关键属性（缺失时优先用 CarService 属性接口按 ID 单点补取） */
    private static final String[] CRITICAL_PROPS = new String[]{
            "VCU_CURRENT_GEARLEV", "VCU_BMS_SOCDISP", "VCU_RAW_CAR_SPEED", "VCU_CHARGE_STATUS",
            "VCU_CHARGE_GUN_STATUS", "BCM_DOOR", "VCU_DSTBAT_DISP", "VCU_ACCPEDAL_SIG",
            "VCU_BRKPEDAL_ST", "BCM_TRUNKAJAR", "BCM_BONNET", "BCM_LTURNLAMP_ST", "BCM_RTURNLAMP_ST"
    };

    /** v1.44：每轮轮询独立 OPEN 新流，localId 递增（对照打灯版 exec 模式） */
    private int nextLocalId = 0x4e000001;

    /** v2.x：IO 锁——保护 socket 帧读写，串行化轮询线程与 execShell 命令流，避免帧交错 */
    private final Object ioLock = new Object();

    private PrivateKey privKey;
    /** 配对授权等待中（独立线程负责，期间保持 socket 不关，否则车机授权弹窗消失） */
    private volatile boolean pairing = false;

    // ===== v2.1.2：解析层改为「格式容错」=====
    // 原实现死磕 `Property=NAME` + `int32Values: [...]` 的 getDump 固定排版，车机 ROM 换了排版/键名即整段失效。
    // 现统一放宽：Property 后允许 `=` 或 `:`、允许多余空格、允许带 `(十进制ID, 0x十六进制ID)`；
    // 值段允许 int32Values / int32_values / int32Value、floatValues / float_values、byte(s)/bytes；
    // 再兜底一层 `value=123` / `mValue: 1.23` 的通用键值。
    private static final Pattern PROP_NAME = Pattern.compile(
            "Property\\s*[=:]\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\(\\s*(\\d+)\\s*,\\s*(0x[0-9a-fA-F]+)\\s*\\))?");
    private static final Pattern INT32_SEG = Pattern.compile(
            "int32(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    private static final Pattern INT32_SEG2 = Pattern.compile(
            "int32(?:_?[Vv]alues?)?\\s*[:=]\\s*([-0-9][-0-9.,\\s]*)", Pattern.DOTALL);
    private static final Pattern FLOAT_SEG = Pattern.compile(
            "float(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    private static final Pattern FLOAT_SEG2 = Pattern.compile(
            "float(?:_?[Vv]alues?)?\\s*[:=]\\s*([-0-9][-0-9.,\\s]*)", Pattern.DOTALL);
    /** 就近取数用：第一个数字（含小数/负号） */
    private static final Pattern LOOSE_NUM = Pattern.compile("([-+]?\\d+(?:\\.\\d+)?)");
    /** 按属性 ID 取值输出用：Value{Int32: 3} / value: 12.5 / Int32: 3 */
    private static final Pattern CMD_VAL = Pattern.compile(
            "(?i)(?:value|int32|float|vehiclevalue)\\D{0,24}(-?\\d+(?:\\.\\d+)?)");
    /** 通用兜底值：value=123 / mValue: 1.23（部分 ROM 直接打 value 不分类） */
    private static final Pattern VALUE_SEG = Pattern.compile(
            "m?[Vv]alue\\s*[:=]\\s*\\[?([-0-9.]+)", Pattern.DOTALL);
    /** v2.1.3：属性 ID 表的行内 hex（0x11400400 / 0x00000000） */
    private static final Pattern ID_HEX = Pattern.compile("(0x[0-9a-fA-F]{4,10})");
    /** v2.1.3：属性 ID 表的行内属性名（全大写，含下划线） */
    private static final Pattern ID_NAME = Pattern.compile("\\b([A-Z][A-Z0-9_]{3,})\\b");
    // v2.17(beta12)：bytes 段（MCU_BATTERY_DATA 等 bytes 类型属性，dumpsys 输出形如 bytes: [4]，仅长度）
    private static final Pattern BYTES_SEG = Pattern.compile("by(?:tes?|te)(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    // v2.13：BCM_DOOR 四门数组全量正则——直接在轮询文本上提取（DOTALL 非贪婪），不依赖 doorSeg 分段；
    //        grep -A2 输出后，Property=BCM_DOOR 行与其后 int32Values 行同处一段文本，此处一次命中。
    private static final Pattern DOOR_ARR = Pattern.compile("Property\\s*[=:]\\s*BCM_DOOR\\b[\\s\\S]*?int32(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    // v2.17(beta12)：四轮胎温/四轮低压报警数组全量正则（int32Values 多元素数组，parseSeg 仅取首 token，此处全量提取）
    private static final Pattern TPMS_TEMP_ARR = Pattern.compile("Property\\s*[=:]\\s*TPMS_TEMP_ALL\\b[\\s\\S]*?int32(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);
    private static final Pattern TPMS_WARN_ARR = Pattern.compile("Property\\s*[=:]\\s*TPMS_PRWARN_ALL\\b[\\s\\S]*?int32(?:_?[Vv]alues?)?\\s*[:=]\\s*\\[([^\\]]*)\\]", Pattern.DOTALL);

    /** 车辆属性快照（线程安全：整体替换引用） */
    // v2.2.8-beta1：车机常驻取数代理客户端（127.0.0.1:17666）。健康时取代 dumpsys 轮询供数。
    private volatile CarProbeClient carProbe;

    /** 绑定常驻代理；绑定后代理数据优先，代理断流（age>3s）自动回落 dumpsys 通道。 */
    public void attachCarProbe(CarProbeClient client) { this.carProbe = client; }

    public CarProbeClient carProbe() { return carProbe; }

    public static class Snapshot {
        long ts;
        Integer gear, soc, rangeCur;
        Float rangeCltc, rangeWltp, rangeNedc;
        Integer chargeStatus, chargeGun, accPedal, brkPedal, doors, trunk, bonnet;
        int[] doorsArr; // v2.12：BCM_DOOR 四门 int32Values 数组（实车 [前左,前右,后左,后右]，1=开 0=关，门状态唯一判据）
        int[] winPosArr; // v56：BCM_WIN_POS 车窗位置四元素数组（关≈100、降下=0，仅供诊断展示，不做门判据）
        Map<String, Integer> doorProps; // v2.11：全部 BCM_DOOR* 属性透传（真车仅 BCM_DOOR 时为空）
        // v1.45：电耗 / 充电电压电流 / 灯光状态（int32/float 两种上报形态统一按 Float 存）
        Float consp100m, conspAvg, obcVolt, obcCur, lturn, rturn, fog, lowBeam, frontLightGroup;
        // v1.54：快充电流 / 累计（VCU_DCCCS_CURR / DCCCS_SUMU，实车走 floatValues）
        Float dccsCurr, dccsSumu;
        // v2.14：四轮胎压（floatValues，kPa，序：左前/右前/左后/右后）+ 四轮胎温（int32Values，℃）
        Float[] tpmsKpa;
        int[] tpmsTemp;
        // v2.17(beta12)：车机接口扩展（《车机接口读取方法总结-完善版.md》全量接入）
        // 充电扩展
        Integer chargeGunLid;   // BCM_CHARG_GUNL_ST 充电口盖状态
        Integer bmsChrgSt;      // BMS_BAT_CHRG_ST BMS 充电状态
        Integer bmsChargeMode;  // BMS_CHARGE_MODE 充电模式
        Float chgBattCap;       // VCU_CHARGE_BATTCAP_FLOAT 充电电池容量
        Integer chgCompleteTime;// VCU_CHARGE_COMPLETE_TIME 预计充满剩余时间（分钟）
        Integer ebsSoc;         // VCU_EBS_BATT_SOC 低压蓄电池 SOC
        // 小电瓶
        Integer mcuBatteryLen;  // MCU_BATTERY_DATA bytes 长度（dumpsys 仅输出 [N]）
        Integer deadBatteryFlag;// VCU_DEADBATTERY_FLAG 小电瓶亏电标志
        Integer batVoltLow;     // VCU_BAT_VOLT_LOW 电压低标志
        // 胎压扩展
        int[] tpmsWarnAll;      // TPMS_PRWARN_ALL 四轮低压报警数组
        Integer tpmsSysFault;   // TPMS_SYSFAULTWARN 系统故障标志
        Integer tpmsAbnormal;   // TPMS_ABNORMALPRWARN 异常压力报警
        Integer tpmsSensorReset;// TPMS_SENSOR_RESET 传感器状态
        // 温度
        Float outTemp;          // ENV_OUTSIDE_TEMPERATURE 车外温度 ℃
        Float innerTemp;        // HVAC_INNER_TEMPERATURE 车内温度 ℃
        // 续航
        Float rangeCltcF;       // VCU_DSTBAT_DISP_CLTC_FLOAT（CLTC float 原始值）
        Integer rangeNew;       // VCU_DSTBAT_DISP_NEW 续航 NEW
        // 速度
        Float rawCarSpeed;      // VCU_RAW_CAR_SPEED 车速（km/h）
        Float imuCarSpeed;      // IMU_SCULOCAT_CARSPEED 首字段（37 字段位序未标定，透传首个 float 仅供诊断）
        // 车身 / 踏板 / 电源
        Integer centralLock;    // BCM_CENTRAL_LOCK_SW 中控锁状态
        Integer doorUnlockReq;  // BCM_DOOR_UNLOCK_REQRES 解锁请求响应
        Integer powerMode;      // BCM_POWERMODE 整车电源模式
        Integer carStationary;  // VCU_CAR_STATIONARY_ST 车辆静止标志
        Integer brakeSig;       // VCU_BRAKE_SIG 刹车信号
        Integer pgearVd;        // VCU_PGEAR_VD 挡位车速冗余
    }

    private static class Frame {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] payload;
        Frame(int cmd, int arg0, int arg1, byte[] payload) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload;
        }
    }

    public AdbClient(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    /** JS 桥入口：开始异步连接；返回 "pending"（真实状态经 window.__adbStatus 回传） */
    public synchronized String connect(final String host, final int port) {
        if (connected) {
            pushStatus(true, host, port);
            return "{\"ok\":true,\"message\":\"already connected\"}";
        }
        disconnect();
        stopped = false;
        final String h = (host == null || host.trim().isEmpty()) ? "127.0.0.1" : host.trim();
        final int p = port;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    connectLoop(h, p);
                } catch (Throwable t) {
                    if (!stopped) {
                        lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        pushStatus(false, null, 0);
                    }
                }
            }
        }, "P7Show-AdbWorker");
        worker.setDaemon(true);
        worker.start();
        return "pending";
    }

    public synchronized void disconnect() {
        stopped = true;
        connected = false;
        if (worker != null) {
            Thread w = worker;
            worker = null;
            try { w.interrupt(); } catch (Exception ignore) { /* 忽略 */ }
        }
        closeQuietly();
    }

    public boolean isConnected() {
        return connected;
    }

    /** JS 桥入口：返回最近一次车辆属性快照 JSON */
    public String getSnapshot() {
        return lastSnapshot;
    }

    /**
     * v2.2.8-beta2：在快照 JSON 头部注入 {@code src} 标记。
     * 字符串级插入，避免每帧反序列化整份快照。
     */
    static String withSrc(String json, String src) {
        if (json == null || json.length() < 2) return json;
        return "{\"src\":\"" + src + "\"," + json.substring(1);
    }

    /**
     * JS 桥入口：复用底层已认证 ADB 连接执行任意 shell 命令（v2.x D档地图）。
     *
     * 与轮询相同协议：OPEN "shell:<cmd>\0" -> OKAY -> WRTE（收输出回 OKAY）-> CLSE；
     * 通过 ioLock 与轮询线程串行化帧读写，不关底层 socket。
     * 在独立线程执行避免阻塞 JS 桥调用线程；返回 JSON {ok, output|message}。
     */
    public String execShell(final String cmd) {
        return execShell(cmd, EXEC_TIMEOUT_MS);
    }

    /**
     * 带超时的执行入口：等价车友 AdbShell.exec(ctx, cmd, timeoutMs)。
     * 车友智驾轮询用 6000 ms（dumpsys car_service + 双重 grep），授权/pm grant 用 5000 ms。
     */
    public String execShell(final String cmd, final long timeoutMs) {
        if (!connected || sock == null || in == null || out == null) {
            return "{\"ok\":false,\"message\":\"not connected\"}";
        }
        if (cmd == null || cmd.trim().isEmpty()) {
            return "{\"ok\":false,\"message\":\"empty cmd\"}";
        }
        final StringBuilder result = new StringBuilder();
        final boolean[] ok = {false};
        final String[] errMsg = {null};
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (ioLock) {
                    int lid = nextLocalId++;
                    int rid = 0;
                    boolean streamOpen = true;
                    long deadline = System.currentTimeMillis() + timeoutMs;
                    try {
                        // 临时放宽读超时到命令整体超时，避免轮询的 600ms soTimeout 截断命令输出；结束后恢复
                        int oldTimeout = 0;
                        try {
                            if (sock != null) oldTimeout = sock.getSoTimeout();
                        } catch (IOException ignore) { /* 忽略 */ }
                        try {
                            if (sock != null) sock.setSoTimeout((int) timeoutMs);
                        } catch (IOException ignore) { /* 忽略 */ }
                        byte[] openPayload = ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8);
                        sendFrame(A_OPEN, lid, 0, openPayload);
                        while (streamOpen && !stopped && System.currentTimeMillis() < deadline) {
                            Frame f;
                            try {
                                f = readFrame();
                            } catch (java.net.SocketTimeoutException ste) {
                                break;
                            }
                            if (f == null) break;
                            if (f.cmd == A_OKAY && f.arg1 == lid) {
                                rid = f.arg0;
                            } else if (f.cmd == A_WRTE && f.arg1 == lid) {
                                result.append(new String(f.payload, StandardCharsets.UTF_8));
                                sendFrame(A_OKAY, lid, f.arg0, new byte[0]);
                            } else if (f.cmd == A_CLSE && f.arg1 == lid) {
                                streamOpen = false;
                            }
                        }
                        try {
                            sendFrame(A_CLSE, lid, rid, new byte[0]);
                        } catch (IOException ignored) { /* 流已结束可忽略 */ }
                        try {
                            if (sock != null) sock.setSoTimeout(oldTimeout);
                        } catch (IOException ignore) { /* 忽略 */ }
                        ok[0] = true;
                    } catch (Throwable th) {
                        errMsg[0] = th.getMessage() == null ? th.getClass().getSimpleName() : th.getMessage();
                    }
                }
            }
        }, "P7Show-AdbExec");
        t.start();
        try {
            t.join(timeoutMs + 1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!ok[0]) {
            return "{\"ok\":false,\"message\":" + jsStr(errMsg[0] != null ? errMsg[0] : "timeout") + "}";
        }
        return "{\"ok\":true,\"output\":" + jsStr(result.toString().trim()) + "}";
    }

    private void connectLoop(String host, int port) throws Exception {
        Socket s = new Socket();
        boolean keepSocket = false; // OPEN 成功后由轮询循环接管 socket
        int localId = 1;
        int remoteId = 0;
        try {
            s.connect(new InetSocketAddress(host, port), 3000);
            Log.i(TAG, "socket connected to " + host + ":" + port);
            // AUTH 阶段使用独立长超时（60s）：给用户充足时间在车机弹窗上点授权
            s.setSoTimeout(AUTH_READ_TIMEOUT_MS);
            in = new DataInputStream(s.getInputStream());
            out = new DataOutputStream(s.getOutputStream());
            sock = s;

            ensureKey();

            // 1) CNXN（version=0x01000001 标准握手版本, maxdata, banner）
            byte[] banner = "host::features=shell_v2,cmd,stat_v2\0".getBytes(StandardCharsets.UTF_8);
            sendFrame(A_CNXN, A_VERSION, MAX_PAYLOAD, banner);

            // 2) AUTH 循环：TOKEN -> 回伪 SHA1 裸 RSA 签名；
            //    签名被拒（再次收到 TOKEN）-> 发 TYPE=3 PUBKEY（ADB blob）并转独立配对线程等待用户授权
            boolean authed = false;
            boolean signed = false;
            for (int i = 0; i < 12 && !stopped; i++) {
                Frame f = readFrame();
                if (f == null) break;
                if (f.cmd == A_AUTH && f.arg0 == AUTH_TOKEN) {
                    if (!signed) {
                        byte[] sig = signToken(f.payload);
                        sendFrame(A_AUTH, AUTH_SIGNATURE, 0, sig);
                        signed = true;
                        continue;
                    }
                    // 签名被拒 = 车机未授权本应用公钥 -> 发 TYPE=3 PUBKEY 并进入配对等待
                    byte[] pub = pubkeyPayload();
                    sendFrame(A_AUTH, AUTH_PUBKEY, 0, pub);
                    lastError = "ADB 配对等待中，请在车机弹窗点击允许";
                    pushStatus(false, host, port);
                    if (!waitForPairing()) {
                        throw new IOException("ADB 配对等待超时（请在车机弹窗点击允许）");
                    }
                    authed = true;
                    break;
                } else if (f.cmd == A_CNXN) {
                    authed = true;
                    break;
                }
            }
            if (authed) {
                Log.i(TAG, "CNXN received, auth ok");
            }
            if (!authed && !stopped) {
                throw new IOException("ADB auth failed");
            }

            // 3) 轮询 dumpsys（v1.44：对照打灯版 exec 模式，每轮独立 OPEN shell:<DUMP_CMD>\0 -> OKAY -> WRTE -> CLSE）
            connected = true;
            lastError = null;
            pushStatus(true, host, port);
            keepSocket = true;
            // v2.1.2：握手完成后先探测车机 adbd 能力（是否解释管道）并确定数据源模式
            probeEnvironment();
            s.setSoTimeout(readTimeoutForMode());

            // v2.1.1 基线回滚（2026-11-17）：停用 v2.2.2-beta2 的常驻流快通道，恢复 2.1.1 的
            // 「每轮独立 OPEN shell:dumpsys car_service | grep ... 」轮询路径（数据读取方式回到 2.1.1）。
            // 常驻流每帧都复用同一条 pipe 输出，容易与截断/缓存的输出错位，车灯状态因此漂移。
            boolean usePoll = true;

            while (usePoll && !stopped) {
                boolean backfillRound = false;
                int fieldsBeforeBackfill = 0;
                if (carStreamFresh()) {
                    /* v2.3.0beta12：常驻车辆推流健康（p7car.sh 经 17668 送来且解析出有效属性），
                     * 跳过本轮 adb 轮询，省掉每轮 OPEN/WRTE/CLSE 往返；常驻流一旦断流/空帧
                     * 超过 STREAM_FRESH_MS 自动回落到下面的 dumpsys 轮询，保证数据不断档。 */
                    /* v2.3.0beta13：常驻流健康但关键字段（灯光/车窗/车门/胎压/档位/车速等）有缺时，
                     * 不跳过本轮——用一轮 dumpsys 轮询把缺的字段补齐（parseAndPush 与常驻流共用
                     * 同一套粘性缓存，补齐后后续常驻流快照会自动带上这些字段）。按退避节奏补齐：
                     * 10s 起，补不到就翻倍至 60s 封顶，避免车上本来就没有的属性导致每轮都 dump。 */
                    if (streamFieldsComplete()) {
                        backfillGapMs = BACKFILL_MIN_GAP_MS;
                        try { Thread.sleep(1000L); } catch (InterruptedException ie) { /* 忽略 */ }
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastBackfillAt < backfillGapMs) {
                        try { Thread.sleep(1000L); } catch (InterruptedException ie) { /* 忽略 */ }
                        continue;
                    }
                    lastBackfillAt = now;
                    backfillRound = true;
                    fieldsBeforeBackfill = lastKeyFields;
                }
                long t0 = System.currentTimeMillis();
                // v2.2.8-beta2：常驻代理只接管「语义已标定」的少数字段（车门/后备箱/踏板/胎压），
                // 灯光组（BCM_LOW_BEAM / FOG_LIGHTS_SWITCH_XP / BCM_FRONT_LIGHT_GROUP_MODE）、
                // 静止标志（VCU_CAR_STATIONARY_ST）、车速、档位等仍以 dumpsys 真值为准。
                // 因此代理健康时不再跳过取数，只把补齐频率降到 1s 级，避免全量 dump 占满车机 CPU。
                if (carProbe != null && carProbe.isFresh()) {
                    try { Thread.sleep(Math.max(800L, pollIntervalMs())); } catch (InterruptedException ie) { /* 忽略 */ }
                }
                roundIdx++;
                // v2.1.2：本轮流命令与超时按数据源模式动态决定（GREP 轻量 / 整份 dump / 按 ID 取值）
                final String cmd = nextCommand();
                lastCmd = cmd.trim();
                try {
                    s.setSoTimeout(readTimeoutForMode());
                } catch (IOException ignore) { /* 忽略 */ }
                int lid = nextLocalId++;
                int rid = 0;
                try {
                    // 3a) OPEN shell:<DUMP_CMD>\0：命令随 OPEN 发送（\0 结尾），adbd 直接 exec，
                    //     不再 OPEN "shell:" 后依赖 WRTE 写 stdin（v1.43 交互 shell 路径收不到任何输出）
                    byte[] openPayload = ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8);
                    synchronized (ioLock) {
                        sendFrame(A_OPEN, lid, 0, openPayload);
                    }
                    Log.i(TAG, "poll open localId=0x" + Integer.toHexString(lid)
                            + " mode=" + srcMode + " cmd=" + (cmd.length() > 160 ? cmd.substring(0, 160) + "..." : cmd.trim()));

                    // 3b) 收 OKAY/WRTE/CLSE：阻塞 readFrame 读完整帧（v1.43 用 in.available()>0 轮询会漏读）
                    StringBuilder sb = new StringBuilder();
                    boolean streamOpen = true;
                    while (streamOpen && !stopped) {
                        Frame f;
                        try {
                            synchronized (ioLock) {
                                f = readFrame();
                            }
                        } catch (java.net.SocketTimeoutException ste) {
                            // 本轮收包超时：只结束本轮，连接保持复用，下一轮继续
                            Log.w(TAG, "poll recv timeout after " + readTimeoutForMode() + "ms, partial=" + sb.length());
                            break;
                        }
                        if (f == null) break;
                        if (f.cmd == A_OKAY && f.arg1 == lid) {
                            rid = f.arg0;
                            Log.i(TAG, "poll okay remoteId=0x" + Integer.toHexString(rid));
                        } else if (f.cmd == A_WRTE && f.arg1 == lid) {
                            sb.append(new String(f.payload, StandardCharsets.UTF_8));
                            // 打灯版：回 OKAY arg0=localId, arg1=remoteId（v1.43 写成 arg0=rid,arg1=lid 反了）
                            synchronized (ioLock) {
                                sendFrame(A_OKAY, lid, f.arg0, new byte[0]);
                            }
                            // 日志降噪：不再逐包打印，累计到 100 包汇总一条
                            recvPkts++;
                            recvBytes += f.payload.length;
                            if (recvPkts % RECV_LOG_EVERY == 0L) {
                                // v2.2.6-beta20：移除 head 子串输出（掉帧优化项 ⑧）。原先每次汇总都要
                                //   从 StringBuilder 头部截 80 字节拼接进日志，属于高频字符串拷贝+IO；
                                //   包数/字节数/末包长度/本轮长度已足够判断收包健康度。
                                Log.i(TAG, "poll recv x" + recvPkts + " bytes=" + recvBytes
                                        + " lastLen=" + f.payload.length
                                        + " round=" + sb.length());
                            }
                        } else if (f.cmd == A_CLSE && f.arg1 == lid) {
                            streamOpen = false;
                            Log.i(TAG, "poll clse");
                        }
                    }
                    // 3c) CLSE 关闭本轮流（仅结束当前 stream，不关底层 socket，供下轮复用）
                    try {
                        synchronized (ioLock) {
                            sendFrame(A_CLSE, lid, rid, new byte[0]);
                        }
                    } catch (IOException ignored) { }
                    parseAndPush(sb.toString());
                    if (backfillRound) {
                        if (lastKeyFields > fieldsBeforeBackfill) {
                            backfillGapMs = BACKFILL_MIN_GAP_MS;
                            Log.i(TAG, "stream backfill filled " + fieldsBeforeBackfill + " -> " + lastKeyFields);
                        } else {
                            backfillGapMs = Math.min(BACKFILL_MAX_GAP_MS, backfillGapMs * 2);
                            Log.i(TAG, "stream backfill no gain (" + lastKeyFields + "), gap -> " + backfillGapMs + "ms");
                        }
                    }
                } catch (IOException e) {
                    if (!stopped) {
                        connected = false;
                        lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        pushStatus(false, null, 0);
                    }
                    break;
                }
                long el = System.currentTimeMillis() - t0;
                long wait = pollIntervalMs() - el;
                if (wait > 0 && !stopped) Thread.sleep(wait);
            }
        } finally {
            // 握手/配对/OPEN 失败路径：确保 socket 释放（配对线程失败时已自行 closeQuietly，此处幂等）
            if (!keepSocket) closeQuietly();
        }

        Log.i(TAG, "worker stopped");

        // 5) 退出清理
        try { sendFrame(A_CLSE, localId, remoteId, new byte[0]); } catch (Exception ignore) { /* 忽略 */ }
        connected = false;
        closeQuietly();
    }

    /**
     * 独立配对线程：签名被拒后发 TYPE=3 公钥，等待用户在车机屏幕点「允许」授权（首次 / 换密钥后）。
     *
     * 保持 socket 不关：授权弹窗绑定在这条 TCP 连接上，客户端一断 adbd 立即关掉弹窗。
     * 180s 总超时内每 30s 无响应重发 TYPE=3 公钥，防止弹窗被系统收走；
     * 收到 CNXN 即配对成功。配对线程 2s 轮询读（soTimeout=2000），期间不占用轮询主流程。
     */
    private boolean waitForPairing() throws IOException {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = {false};
        pairing = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean success = false;
                try {
                    if (sock != null) sock.setSoTimeout(2000);
                    long deadline = System.currentTimeMillis() + PAIR_TIMEOUT;
                    long lastPub = System.currentTimeMillis();
                    while (System.currentTimeMillis() < deadline && !stopped) {
                        Frame p;
                        try {
                            p = readFrame();
                        } catch (java.net.SocketTimeoutException ste) {
                            // 用户还没动作 -> 超过 30s 重发公钥，避免授权弹窗被系统收走
                            if (System.currentTimeMillis() - lastPub > PAIR_REPUB_GAP) {
                                sendFrame(A_AUTH, AUTH_PUBKEY, 0, pubkeyPayload());
                                lastPub = System.currentTimeMillis();
                            }
                            continue;
                        }
                        if (p == null) break;
                        if (p.cmd == A_CNXN) {
                            Log.i(TAG, "收到 CNXN，配对成功");
                            success = true;
                            break;
                        } else if (p.cmd == A_AUTH && p.arg0 == AUTH_TOKEN) {
                            sendFrame(A_AUTH, AUTH_PUBKEY, 0, pubkeyPayload());
                            lastPub = System.currentTimeMillis();
                        }
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "ADB 配对线程异常: " + e.getMessage(), e);
                } finally {
                    ok[0] = success;
                    latch.countDown();
                    if (!success) {
                        // 配对失败：关闭连接，等待下次重试（成功时 socket 交由轮询主流程继续复用）
                        closeQuietly();
                    }
                }
            }
        }, "P7Show-AdbPair");
        t.start();
        try {
            if (!latch.await(PAIR_TIMEOUT + 5000, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pairing = false;
        }
        return ok[0];
    }

    // ---------- ADB 帧 ----------

    private void sendFrame(int cmd, int arg0, int arg1, byte[] payload) throws IOException {
        DataOutputStream o = out;
        if (o == null) throw new IOException("not connected");
        byte[] p = payload == null ? new byte[0] : payload;
        int crc = 0;
        if (p.length > 0) {
            CRC32 c = new CRC32();
            c.update(p);
            crc = (int) c.getValue();
        }
        writeIntLE(o, cmd);
        writeIntLE(o, arg0);
        writeIntLE(o, arg1);
        writeIntLE(o, p.length);
        writeIntLE(o, crc);
        writeIntLE(o, ~cmd); // v1.41：magic 用 ~command（标准协议），与实车跑通方案一致
        if (p.length > 0) o.write(p);
        o.flush();
    }

    private Frame readFrame() throws IOException {
        DataInputStream i = in;
        if (i == null) throw new IOException("not connected");
        byte[] h = new byte[24];
        int off = 0;
        while (off < 24) {
            int n = i.read(h, off, 24 - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
        int cmd = readIntLE(h, 0);
        int arg0 = readIntLE(h, 4);
        int arg1 = readIntLE(h, 8);
        int len = readIntLE(h, 12);
        // v1.41：与实车跑通方案一致，接收端不校验 crc/magic（部分车机 adbd 与标准实现不一致）
        if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("bad length " + len);
        byte[] payload = new byte[len];
        off = 0;
        while (off < len) {
            int n = i.read(payload, off, len - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
        return new Frame(cmd, arg0, arg1, payload);
    }

    private static void writeIntLE(DataOutputStream o, int v) throws IOException {
        o.writeByte(v & 0xff);
        o.writeByte((v >>> 8) & 0xff);
        o.writeByte((v >>> 16) & 0xff);
        o.writeByte((v >>> 24) & 0xff);
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }

    // ---------- RSA2048 密钥与 ADB 认证 ----------

    private void ensureKey() throws Exception {
        File dir = activity.getFilesDir();
        File privF = new File(dir, "adb_key_priv");
        if (privF.exists() && privF.length() > 0) {
            byte[] privEnc = readAll(privF);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            privKey = kf.generatePrivate(new PKCS8EncodedKeySpec(privEnc));
            return;
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        privKey = kp.getPrivate();
        try {
            writeAll(privF, privKey.getEncoded());
        } catch (Exception e) {
            Log.w(TAG, "persist adb key failed", e);
        }
    }

    /**
     * 伪 SHA1 裸 RSA 签名（实车跑通方案）：
     * EM = 00 01 FF..FF 00 DigestInfo(SHA1) + token，s = EM^d mod n，大端左对齐输出 256 字节。
     * 不再用 SHA1 摘要 + Cipher PKCS1Padding。
     */
    private byte[] signToken(byte[] token) throws Exception {
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) privKey;
        BigInteger n = rsa.getModulus();
        BigInteger d = rsa.getPrivateExponent();
        int k = (n.bitLength() + 7) / 8; // 模长字节数（2048 位 => 256）

        byte[] tok = token == null ? new byte[0] : token;
        byte[] body = new byte[DI_SHA1.length + tok.length];
        System.arraycopy(DI_SHA1, 0, body, 0, DI_SHA1.length);
        System.arraycopy(tok, 0, body, DI_SHA1.length, tok.length);

        int padLen = k - 3 - body.length;
        if (padLen < 8) throw new IllegalStateException("RSA 密钥过小，无法构造 PKCS#1 v1.5 填充");

        byte[] em = new byte[k];
        em[0] = 0x00;
        em[1] = 0x01;
        for (int i = 2; i < 2 + padLen; i++) em[i] = (byte) 0xFF;
        em[2 + padLen] = 0x00;
        System.arraycopy(body, 0, em, 3 + padLen, body.length);

        BigInteger sig = new BigInteger(1, em).modPow(d, n);
        byte[] sb = sig.toByteArray();
        byte[] out = new byte[k];
        if (sb.length > k) {
            System.arraycopy(sb, sb.length - k, out, 0, k); // 截断高位 0 前缀
        } else {
            System.arraycopy(sb, 0, out, k - sb.length, sb.length); // 大端左对齐，不翻转
        }
        return out;
    }

    /**
     * ADB AUTH TYPE=3 PUBKEY 载荷：base64(ADB 公钥 blob) + " 注释" + '\0'。
     * blob 结构（全部小端）：字数(4B) | n0inv(4B) | 模数 N(字数字节) | RR = R² mod N(同长) | e(4B)。
     * 与打灯项目实车跑通方案一致：从内置私钥动态推导公钥参数（RSAPrivateCrtKey 取 modulus/publicExponent），
     * 不再用 X.509 DER SPKI。
     */
    private byte[] pubkeyPayload() throws Exception {
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) privKey;
        BigInteger n = rsa.getModulus();
        BigInteger e = rsa.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;

        byte[] nb = leFixed(n, words * 4);
        BigInteger r = BigInteger.ONE.shiftLeft(words * 32);
        byte[] rrb = leFixed(r.multiply(r).mod(n), words * 4); // RR = R² mod N

        long n0 = 0;
        for (int i = 3; i >= 0; i--) n0 = (n0 << 8) | (nb[i] & 0xffL);
        BigInteger inv = BigInteger.valueOf(n0).modInverse(BigInteger.ONE.shiftLeft(32));
        long n0inv = (-inv.longValue()) & 0xFFFFFFFFL;

        ByteBuffer bb = ByteBuffer.allocate(8 + nb.length + rrb.length + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(words);
        bb.putInt((int) n0inv);
        bb.put(nb);
        bb.put(rrb);
        bb.putInt(e.intValue());

        String b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP);
        return (b64 + " p7show@xpeng\0").getBytes(StandardCharsets.UTF_8);
    }

    /** 大端整数 -> 定长小端字节。 */
    private static byte[] leFixed(BigInteger v, int bytes) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[bytes];
        for (int i = 0; i < Math.min(be.length, bytes); i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    private static byte[] readAll(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = fis.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return b;
        } finally {
            fis.close();
        }
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
            fos.flush();
        } finally {
            fos.close();
        }
    }

    // ---------- dumpsys 解析 ----------

    /**
     * v2.2.8-beta56：常驻车辆数据流入口。
     * 由 NavStreamServer 的接收线程在收到 @@P7FRAME@@ 分帧后调用，文本内容与原来
     * 「dumpsys car_service | grep -A2 -E GREP_PAT」的输出完全一致，直接复用原解析。
     */
    public void feedCarDump(String text) {
        if (text == null || text.length() == 0) return;
        lastDumpAt = System.currentTimeMillis();
        dumpFrames++;
        try {
            parseAndPush(text);
            /* v2.3.0beta12：只有解析出有效属性（lastHits>0）才算常驻流真在供数；
             * 脚本在跑但 dumpsys/awk 无输出（空帧）时不能据此停掉 adb 轮询兜底。 */
            if (lastHits > 0) {
                lastGoodDumpAt = System.currentTimeMillis();
            }
        } catch (Throwable t) {
            Log.w(TAG, "feedCarDump: " + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    /** 常驻车辆数据流最后到达时间（0 表示从未到达）。 */
    public long lastDumpAt() {
        return lastDumpAt;
    }

    /**
     * 常驻车辆推流是否正在供数（v2.3.0beta12）：最近 STREAM_FRESH_MS 内收到过且解析出有效属性的帧。
     * 为 true 时 AdbClient 轮询循环跳过本轮 dumpsys；为 false 时自动回落轮询。
     */
    public boolean carStreamFresh() {
        long at = lastGoodDumpAt;
        return at > 0L && (System.currentTimeMillis() - at) < STREAM_FRESH_MS;
    }

    /** 最近一次常驻流有效帧时间戳（0=从未）。 */
    public long lastGoodDumpAt() {
        return lastGoodDumpAt;
    }

    /**
     * v2.3.0beta13：属性过滤表达式对外只读出口。
     * NavStreamDeployer 投送 p7car.sh 时用它改写脚本里的 PAT，保证常驻流与轮询字段集永远一致。
     */
    public static String grepPat() {
        return GREP_PAT;
    }

    /** v2.3.0beta13：关键字段非空计数（灯光/车窗/车门/胎压/档位/车速等），0 表示全缺。 */
    private static int keyFieldCount(Snapshot s) {
        int n = 0;
        if (s.gear != null) n++;
        if (s.soc != null) n++;
        if (s.chargeStatus != null) n++;
        if (s.rawCarSpeed != null) n++;
        if (s.doorsArr != null && s.doorsArr.length >= 4) n++;
        if (s.winPosArr != null && s.winPosArr.length >= 1) n++;
        if (s.lturn != null) n++;
        if (s.rturn != null) n++;
        if (s.lowBeam != null) n++;
        if (s.fog != null) n++;
        if (s.frontLightGroup != null) n++;
        if (s.tpmsKpa != null) n++;
        if (s.accPedal != null) n++;
        if (s.brkPedal != null) n++;
        if (s.trunk != null) n++;
        if (s.bonnet != null) n++;
        return n;
    }

    /** v2.3.0beta13：常驻流关键字段是否齐全（缺任一即触发一轮轮询补齐）。 */
    private boolean streamFieldsComplete() {
        return lastKeyFields >= KEY_FIELDS_TOTAL;
    }

    /** v2.3.0beta12：常驻推流解析线程与轮询线程可能短暂并发（回落/恢复切换窗口），加锁串行化共享解析缓存 */
    private synchronized void parseAndPush(String text) {
        if (text == null || text.isEmpty()) return;
        // v2.1.3：批量按 ID 取值的输出（@@hex 分段），先按 ID 反查名字回填
        idHits = 0;
        if (text.indexOf("@@") >= 0) {
            idHits = parseIdBatch(text);
            if (idHits > 0) lastHits = Math.max(lastHits, 1);
        }
        // v2.1.2：改用成员级粘性缓存（本轮缺项沿用上轮值），不再每轮清空
        // 若本轮是「按属性 ID 单点取值」，输出里通常只有 ID 没有属性名，用挂起名回填
        if (pendingIdName != null) {
            String nm = pendingIdName;
            pendingIdName = null;
            String num = cmdValueLoose(text);
            if (num != null) {
                if (num.indexOf('.') >= 0) {
                    try { floatVals.put(nm, Float.parseFloat(num)); } catch (NumberFormatException ignore) { }
                } else {
                    try { intVals.put(nm, Integer.parseInt(num)); } catch (NumberFormatException ignore) { }
                }
            }
        }
        Matcher pm = PROP_NAME.matcher(text);
        int lastIdx = 0;
        String lastName = null;
        String winSeg = null;  // v56：BCM_WIN_POS 完整属性段（车窗位置四元素数组）
        while (pm.find()) {
            // v2.1.2：顺带记录「属性名 -> hex 属性 ID」，供 cmd car_service get-property-value 按 ID 补取
            String g3 = pm.group(3);
            if (g3 != null) {
                String nm = pm.group(1);
                if (nm != null && !propHexId.containsKey(nm)) propHexId.put(nm, g3);
            }
            if (lastName != null) {
                String seg = text.substring(lastIdx, pm.start());
                parseSeg(lastName, seg, intVals, floatVals, bytesVals);
                if ("BCM_WIN_POS".equals(lastName)) winSeg = seg;
            }
            lastName = pm.group(1);
            lastIdx = pm.start();
        }
        if (lastName != null) {
            String seg = text.substring(lastIdx);
            parseSeg(lastName, seg, intVals, floatVals, bytesVals);
            if ("BCM_WIN_POS".equals(lastName)) winSeg = seg;
        }

        // v2.1.2：本轮原始输出特征（诊断用，见 logcat 的 diag 行）
        lastBytes = text.length();
        lastHead = text.length() > 200 ? text.substring(0, 200).replace('\n', ' ') : text.replace('\n', ' ');
        int hits = 0;
        if (text.contains("VCU_CURRENT_GEARLEV")) hits++;
        if (text.contains("VCU_BMS_SOCDISP")) hits++;
        if (text.contains("BCM_DOOR")) hits++;
        if (text.contains("VCU_CHARGE_STATUS")) hits++;
        lastHits = hits;

        Snapshot s = new Snapshot();
        s.ts = System.currentTimeMillis();
        s.gear = intVals.get("VCU_CURRENT_GEARLEV");
        s.soc = intVals.get("VCU_BMS_SOCDISP");
        s.rangeCur = intVals.get("VCU_DSTBAT_DISP");
        s.chargeStatus = intVals.get("VCU_CHARGE_STATUS");
        s.chargeGun = intVals.get("VCU_CHARGE_GUN_STATUS");
        s.accPedal = intVals.get("VCU_ACCPEDAL_SIG");
        s.brkPedal = intVals.get("VCU_BRKPEDAL_ST");
        s.doors = intVals.get("BCM_DOOR");
        s.trunk = intVals.get("BCM_TRUNKAJAR");
        s.bonnet = intVals.get("BCM_BONNET");
        // v2.13：BCM_DOOR 四门数组——不依赖 doorSeg 分段，直接在轮询文本上全量正则提取（DOTALL 非贪婪），
        //        命中即 parseIntArray 填 s.doorsArr；grep -A2 保证 int32Values 行随行输出不再丢失。
        Matcher dm = DOOR_ARR.matcher(text);
        if (dm.find()) s.doorsArr = parseIntArray(dm.group(1));
        // 续航标准值：优先 _FLOAT 的 floatValues；VCU_DSTBAT_DISP_CLTC 也可能走 int32
        Float cltcF = floatVals.get("VCU_DSTBAT_DISP_CLTC_FLOAT");
        Integer cltcI = intVals.get("VCU_DSTBAT_DISP_CLTC");
        s.rangeCltc = cltcF != null ? cltcF : (cltcI != null ? cltcI.floatValue() : null);
        s.rangeWltp = floatVals.get("VCU_DSTBAT_DISP_WLTP_FLOAT");
        s.rangeNedc = floatVals.get("VCU_DSTBAT_DISP_NEDC_FLOAT");
        // v1.45：电耗 / 充电电压电流 / 灯光状态（pickFloat：优先 floatValues，其次 int32Values）
        s.consp100m = pickFloat(floatVals, intVals, "VCU_VEHELC_CONSP_100M");
        s.conspAvg = pickFloat(floatVals, intVals, "VCU_VEHELC_CONSP_AVG");
        s.obcVolt = pickFloat(floatVals, intVals, "VCU_OBC_DCVOLT");
        s.obcCur = pickFloat(floatVals, intVals, "VCU_OBC_DCCUR");
        s.dccsCurr = pickFloat(floatVals, intVals, "VCU_DCCCS_CURR");
        s.dccsSumu = pickFloat(floatVals, intVals, "VCU_DCCCS_SUMU");
        s.lturn = pickFloat(floatVals, intVals, "BCM_LTURNLAMP_ST");
        s.rturn = pickFloat(floatVals, intVals, "BCM_RTURNLAMP_ST");
        s.fog = pickFloat(floatVals, intVals, "FOG_LIGHTS_SWITCH_XP");
        s.lowBeam = pickFloat(floatVals, intVals, "BCM_LOW_BEAM");
        s.frontLightGroup = pickFloat(floatVals, intVals, "BCM_FRONT_LIGHT_GROUP_MODE");
        // v2.11：门属性透传——真车 BCM_DOOR 实测仅主驾门状态（bit0），副驾/后排有独立 BCM_DOOR_* 属性时
        // 原样透传给前端自适应合成四门状态；命名未知不在原生层硬编码。
        Map<String, Integer> doorProps = new HashMap<String, Integer>();
        for (Map.Entry<String, Integer> e : intVals.entrySet()) {
            if (e.getKey().startsWith("BCM_DOOR")) doorProps.put(e.getKey(), e.getValue());
        }
        s.doorProps = doorProps.isEmpty() ? null : doorProps;
        // v56：CDU_IBCM_*POS 实为车窗位置（与 BCM_WIN_POS 四元素同步），已彻底从门状态判据移除；
        // BCM_WIN_POS 四元素数组仅透传供诊断页展示车窗位置，不参与开门判定。
        // v58：实车 BCM_WIN_POS 走 floatValues（位置类属性），v57 仅按 int32Values 单通道解析致
        // winPosArr=null、前端车窗联动失效；改为 FLOAT_SEG 优先（float→Math.round 转 int 数组）、INT32_SEG 兜底。
        if (winSeg != null) {
            Matcher wf = FLOAT_SEG.matcher(winSeg);
            if (wf.find()) {
                String[] parts = wf.group(1).split("[,\\s]+");
                int[] tmp = new int[parts.length];
                int n = 0;
                for (String p : parts) {
                    String t = p.trim();
                    if (t.isEmpty()) continue;
                    try { tmp[n++] = Math.round(Float.parseFloat(t)); }
                    catch (NumberFormatException ignore) { /* 忽略单个脏 token */ }
                }
                if (n > 0) { s.winPosArr = new int[n]; System.arraycopy(tmp, 0, s.winPosArr, 0, n); }
            } else {
                Matcher wm = INT32_SEG.matcher(winSeg);
                if (wm.find()) s.winPosArr = parseIntArray(wm.group(1));
            }
        }

        // v2.14：四轮胎压（floatValues，kPa，序：左前/右前/左后/右后）+ 四轮胎温（TPMS_TEMP_ALL int32Values）
        Float kfl = floatVals.get("TPMS_PRFL");
        Float kfr = floatVals.get("TPMS_PRFR");
        Float krl = floatVals.get("TPMS_PRRL");
        Float krr = floatVals.get("TPMS_PRRR");
        if (kfl != null || kfr != null || krl != null || krr != null) {
            s.tpmsKpa = new Float[]{kfl, kfr, krl, krr};
        }
        Integer tempAll = intVals.get("TPMS_TEMP_ALL");
        if (tempAll != null) s.tpmsTemp = new int[]{tempAll};
        // v2.17(beta12)：四轮胎温/低压报警改全量数组解析（TPMS_TEMP_ALL 实车 [32,32,30,31]，parseSeg 仅首 token 会丢后三值）
        Matcher tt = TPMS_TEMP_ARR.matcher(text);
        if (tt.find()) s.tpmsTemp = parseIntArray(tt.group(1));
        Matcher tw = TPMS_WARN_ARR.matcher(text);
        if (tw.find()) s.tpmsWarnAll = parseIntArray(tw.group(1));

        // v2.17(beta12)：车机接口扩展属性（《车机接口读取方法总结-完善版.md》）
        // 充电扩展
        s.chargeGunLid = intVals.get("BCM_CHARG_GUNL_ST");
        s.bmsChrgSt = intVals.get("BMS_BAT_CHRG_ST");
        s.bmsChargeMode = intVals.get("BMS_CHARGE_MODE");
        s.chgBattCap = floatVals.get("VCU_CHARGE_BATTCAP_FLOAT");
        s.chgCompleteTime = intVals.get("VCU_CHARGE_COMPLETE_TIME");
        s.ebsSoc = intVals.get("VCU_EBS_BATT_SOC");
        // 小电瓶
        s.mcuBatteryLen = bytesVals.get("MCU_BATTERY_DATA");
        s.deadBatteryFlag = intVals.get("VCU_DEADBATTERY_FLAG");
        s.batVoltLow = intVals.get("VCU_BAT_VOLT_LOW");
        // 胎压扩展
        s.tpmsSysFault = intVals.get("TPMS_SYSFAULTWARN");
        s.tpmsAbnormal = intVals.get("TPMS_ABNORMALPRWARN");
        s.tpmsSensorReset = intVals.get("TPMS_SENSOR_RESET");
        // 温度
        s.outTemp = floatVals.get("ENV_OUTSIDE_TEMPERATURE");
        s.innerTemp = floatVals.get("HVAC_INNER_TEMPERATURE");
        // 续航
        s.rangeCltcF = floatVals.get("VCU_DSTBAT_DISP_CLTC_FLOAT");
        s.rangeNew = intVals.get("VCU_DSTBAT_DISP_NEW");
        // 速度（IMU_SCULOCAT_CARSPEED 37 字段位序未标定，parseSeg 取首 float 仅供诊断）
        // v2.2.4-beta6：VCU_RAW_CAR_SPEED 部分平台以 int32 上报，故 float/int 双通道取值
        s.rawCarSpeed = pickFloat(floatVals, intVals, "VCU_RAW_CAR_SPEED");
        s.imuCarSpeed = floatVals.get("IMU_SCULOCAT_CARSPEED");
        // 车身 / 踏板 / 电源
        s.centralLock = intVals.get("BCM_CENTRAL_LOCK_SW");
        s.doorUnlockReq = intVals.get("BCM_DOOR_UNLOCK_REQRES");
        s.powerMode = intVals.get("BCM_POWERMODE");
        s.carStationary = intVals.get("VCU_CAR_STATIONARY_ST");
        s.brakeSig = intVals.get("VCU_BRAKE_SIG");
        s.pgearVd = intVals.get("VCU_PGEAR_VD");

        // v2.1.2：数组类属性粘性缓存（本轮未取到即沿用上一轮，避免前端闪烁/断帧）
        if (s.doorsArr != null) cDoorsArr = s.doorsArr; else s.doorsArr = cDoorsArr;
        if (s.winPosArr != null) cWinPos = s.winPosArr; else s.winPosArr = cWinPos;
        if (s.tpmsKpa != null) cTpmsKpa = s.tpmsKpa; else s.tpmsKpa = cTpmsKpa;
        if (s.tpmsTemp != null) cTpmsTemp = s.tpmsTemp; else s.tpmsTemp = cTpmsTemp;
        if (s.tpmsWarnAll != null) cTpmsWarn = s.tpmsWarnAll; else s.tpmsWarnAll = cTpmsWarn;
        // v2.2.8-beta3：灯光三项粘性——单轮缺项不再导致整帧丢弃
        if (s.lowBeam != null) cLowBeam = s.lowBeam; else s.lowBeam = cLowBeam;
        if (s.fog != null) cFog = s.fog; else s.fog = cFog;
        if (s.frontLightGroup != null) cFrontLightGroup = s.frontLightGroup; else s.frontLightGroup = cFrontLightGroup;

        // v2.1.2：逐字段兜底——核心字段仍为空时，在「属性名」后就近取数（不要求段内出现 int32Values 之类键名，
        //        排版改成什么样都能拿到值，彻底摆脱对固定文本结构的依赖）
        if (s.gear == null) s.gear = looseInt(text, "VCU_CURRENT_GEARLEV");
        if (s.soc == null) s.soc = looseInt(text, "VCU_BMS_SOCDISP");
        if (s.chargeStatus == null) s.chargeStatus = looseInt(text, "VCU_CHARGE_STATUS");
        if (s.chargeGun == null) s.chargeGun = looseInt(text, "VCU_CHARGE_GUN_STATUS");
        if (s.accPedal == null) s.accPedal = looseInt(text, "VCU_ACCPEDAL_SIG");
        if (s.brkPedal == null) s.brkPedal = looseInt(text, "VCU_BRKPEDAL_ST");
        if (s.trunk == null) s.trunk = looseInt(text, "BCM_TRUNKAJAR");
        if (s.bonnet == null) s.bonnet = looseInt(text, "BCM_BONNET");
        if (s.rawCarSpeed == null) s.rawCarSpeed = looseFloat(text, "VCU_RAW_CAR_SPEED");
        // v2.2.4-beta6：车速不再在此处置空——异常值（>260 或 <0）原样推给前端，便于参数页「车速」行直接看到真实原值定位问题；
        // 车轮滚动的值域保护在前端 readAdbSpeedKph() 中统一处理（越界一律视为 0，宁可不转也不乱转）。
        if (s.rangeCur == null) s.rangeCur = looseInt(text, "VCU_DSTBAT_DISP");
        // 若某属性本轮拿到了值，从「按 ID 补取队列」角度视为已解决
        lastKeyFields = keyFieldCount(s);
        lastSnapshot = snapshotToJson(s);
        lastSnapshotTs = s.ts;
        // v2.2.8-beta64：src 语义化——只要帧可用就带上真实来源（probe / dumpsys），
        // 不再出现「无 src 裸帧」；此前 probeOk=false 分支推裸帧，前端 snapSrc 恒为空，
        // useProbe 永远为假，参数页永久显示"轮询回退"，与实际取数方式不符。
        // 残缺轮（灯光三项全 null 且代理也不健康）仍按 v2.1.1 结论跳过推送，
        // 防止 null 被前端判成"灯关"导致灯组乱闪；代理健康时照常推送，
        // 灯字段由 CarProbeClient.fillMissing 与上层粘性缓存补齐（此前会整帧丢弃）。
        boolean lampUsable = s.lowBeam != null || s.fog != null || s.frontLightGroup != null;
        boolean probeOk = carProbe != null && carProbe.isFresh();
        if (lampUsable || probeOk) {
            pushJs("window.__adbSnapshot=" + withSrc(lastSnapshot, probeOk ? "probe" : "dumpsys") + ";");
        }
        pushTpmsData(s); // v2.14：四轮胎压 bar 字符串（window.__tpmsData = {fl,fr,rl,rr}）
        // v2.1.2：本轮解析质量评估（连续空轮自动切换数据源）+ 诊断推送
        noteRoundQuality();
    }

    // ================= v2.1.2：数据源选择 / 环境探测 / 诊断 =================

    /** 本轮要执行的命令：按模式与缺项动态决定。 */
    // ---------- v2.2.2-beta2（方案一）：常驻流快通道 ----------

    /**
     * 常驻流：只在开始时 OPEN 一次 `shell:<STREAM_CMD>`，车机侧 sh 用 while 循环把
     * 「dumpsys car_service 过滤片段」持续写到 stdout，并以 @@P7FRAME@@ 分帧；
     * 客户端对同一条 stream 持续 readFrame，收到分帧即解析一帧推送前端。
     * 相比逐轮轮询省掉每轮的 OPEN/OKAY/CLSE 往返与固定 sleep 间隔，
     * 实测帧周期 ≈ 单次 dumpsys 耗时 + 50ms。
     *
     * @return true = 已按流模式运行（含运行至 stopped、或异常交由外层重连）；false = 流不可用，调用方回落轮询
     */
    private boolean streamLoop(Socket s, String host, int port) {
        int lid = nextLocalId++;
        int rid = 0;
        try {
            byte[] openPayload = ("shell:" + STREAM_CMD + "\0").getBytes(StandardCharsets.UTF_8);
            synchronized (ioLock) {
                sendFrame(A_OPEN, lid, 0, openPayload);
            }
            Log.i(TAG, "stream open localId=0x" + Integer.toHexString(lid) + " cmdLen=" + STREAM_CMD.length());
        } catch (IOException e) {
            Log.w(TAG, "stream open failed: " + e.getMessage());
            return false;
        }
        lastCmd = "stream(dumpsys loop)";
        try {
            s.setSoTimeout((int) STREAM_STARTUP_TIMEOUT_MS);
        } catch (IOException ignore) { /* 忽略 */ }
        StringBuilder sb = new StringBuilder();
        boolean gotFrame = false;
        long t0 = System.currentTimeMillis();
        try {
            while (!stopped) {
                Frame f;
                try {
                    synchronized (ioLock) {
                        f = readFrame();
                    }
                } catch (java.net.SocketTimeoutException ste) {
                    if (!gotFrame) {
                        Log.w(TAG, "stream startup timeout " + STREAM_STARTUP_TIMEOUT_MS + "ms, no frame -> fallback");
                        return false;
                    }
                    Log.w(TAG, "stream idle " + STREAM_IDLE_TIMEOUT_MS + "ms, reconnect");
                    throw new IOException("stream idle timeout");
                }
                if (f == null) return gotFrame;
                if (f.cmd == A_OKAY && f.arg1 == lid) {
                    rid = f.arg0;
                } else if (f.cmd == A_WRTE && f.arg1 == lid) {
                    try {
                        synchronized (ioLock) {
                            sendFrame(A_OKAY, lid, f.arg0, new byte[0]);
                        }
                    } catch (IOException ignore) { /* 忽略 */ }
                    sb.append(new String(f.payload, StandardCharsets.UTF_8));
                    int n = drainStreamFrames(sb);
                    if (n > 0 && !gotFrame) {
                        gotFrame = true;
                        try {
                            s.setSoTimeout((int) STREAM_IDLE_TIMEOUT_MS);
                        } catch (IOException ignore) { /* 忽略 */ }
                        Log.i(TAG, "stream ready, first frame in " + (System.currentTimeMillis() - t0) + "ms");
                    }
                } else if (f.cmd == A_CLSE && f.arg1 == lid) {
                    Log.w(TAG, "stream clse frames=" + streamFrames + " gotFrame=" + gotFrame);
                    return gotFrame; // 车机侧循环结束：有帧说明能力可用，交由外层重连后重开流
                }
            }
            return gotFrame;
        } catch (IOException e) {
            if (!stopped) {
                connected = false;
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                pushStatus(false, null, 0);
            }
            return gotFrame;
        } finally {
            try {
                synchronized (ioLock) {
                    sendFrame(A_CLSE, lid, rid, new byte[0]);
                }
            } catch (Exception ignore) { /* 关闭流失败忽略 */ }
        }
    }

    /**
     * 按 STREAM_SEP 切分缓冲区，每切出一段即解析一帧推送前端。
     * @return 本次切出的完整帧数
     */
    private int drainStreamFrames(StringBuilder sb) {
        int n = 0;
        while (true) {
            int idx = sb.indexOf(STREAM_SEP);
            if (idx < 0) break;
            String seg = sb.substring(0, idx);
            sb.delete(0, idx + STREAM_SEP.length());
            if (seg.trim().length() > 0) {
                n++;
                roundIdx++;
                streamFrames++;
                // 诊断：每 20 帧打一次实测帧周期，用于判断瓶颈在 dumpsys 还是链路本身
                if (streamFrames % 20 == 0) {
                    long now = System.currentTimeMillis();
                    Log.i(TAG, "stream frame#" + streamFrames + " gap=" + (now - prevFrameTs) + "ms segLen=" + seg.length());
                    prevFrameTs = now;
                }
                parseAndPush(seg);
            }
        }
        if (sb.length() > 512 * 1024) sb.setLength(0); // 防御：异常流导致缓冲区膨胀
        return n;
    }

    /**
     * v2.1.1 基线回滚（2026-11-17）：恢复「每轮一律执行 dumpsys 取数」的单通道。
     *
     * 停用 v2.1.3 引入的「按属性 ID 批量取值」混轮通道，原因：
     *  - 原实现每 3 轮插入 1 轮纯 ID 批取；该轮命令不是 dumpsys，parseAndPush 拿不到 dumpsys 文本，
     *    gear / 车灯组（BCM_LTURNLAMP_ST、BCM_FRONT_LIGHT_GROUP_MODE 等）/ 车门 / 续航全部为 null；
     *  - dumpsys 曾零命中时（zeroRounds>=1）更会永久切到 ID 通道，dumpsys 文本完全不解析；
     *  - 结果是挡位在 null 轮被跳过（snap.gear===null 时前端不触发 onGearChanged → 挂挡不切镜头）、
     *    车灯字段在 null 轮被判为「关」（syncLamps key 变化 → 灯组乱闪/状态错乱）。
     * 2.1.1 只有 dumpsys 单通道，上述现象均不存在，故整体回退。
     */
    private String nextCommand() {
        if (srcMode == SRC_GREP) return DUMP_CMD;
        return "dumpsys car_service\n";
    }

    /** v2.1.3 原混轮实现（已停用，保留备查） */
    private String nextCommandLegacy() {
        // v2.1.3：优先用通用 ID 通道补「dump 里根本没有的属性」——这是跨车型差异的唯一解法
        if (srcMode == SRC_CMD) {
            String b = idBatchCommand(true);
            return b != null ? b : "dumpsys car_service\n";
        }
        String batch = idBatchCommand(false);
        if (batch != null && (zeroRounds >= 1 || roundIdx % 3 == 0)) return batch;
        if (srcMode == SRC_GREP) return DUMP_CMD;
        return "dumpsys car_service\n";
    }

    /**
     * 构造「按属性 ID 批量取值」命令。
     *
     * 为什么一定要按 ID：dumpsys 文本里只列出「被订阅过」的属性，某些车型的 CAN 网关
     * 不给这些属性推事件，dump 全文都没有该属性的 lastEvent，任何正则都抓不到；
     * 而 cmd car_service get-property-value 是直接向 VHAL 要当前值，与订阅状态无关。
     *
     * @param cyclic true=轮转全表持续刷新（dump 完全不可用时）；false=只补当前缺值的属性
     */
    private String idBatchCommand(boolean cyclic) {
        if (!idChannelOk || idQueue.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        int n = 0, scanned = 0;
        int total = idQueue.size();
        while (scanned < total && n < ID_BATCH) {
            String nm = idQueue.get((idCursor + scanned) % total);
            scanned++;
            if (!cyclic && (intVals.containsKey(nm) || floatVals.containsKey(nm))) continue;
            String hex = propHexId.get(nm);
            if (hex == null) continue;
            String area = propAreaId.containsKey(nm) ? propAreaId.get(nm) : "0";
            sb.append("echo @@").append(hex).append(";cmd car_service get-property-value ")
              .append(hex).append(' ').append(area).append(';');
            n++;
        }
        if (n == 0) return null;
        idCursor = (idCursor + scanned) % total;
        // sh -c 包裹：无论 adbd 是否解释元字符都能保证分号被当成命令分隔
        return "sh -c '" + sb.toString() + "'\n";
    }

    /**
     * 读取车机支持的属性 ID 表，建立「名字 <-> ID」双向索引。
     * cmd car_service list_properties 的输出在各代 AAOS/P7 车型上格式不同，故只按
     * 「同一行里出现 hex ID 与 大写属性名」这一最稳特征配对，不依赖列顺序与分隔符。
     */
    private void loadPropertyIds() {
        idChannelOk = false;
        idQueue.clear();
        String out;
        try {
            out = jsonOutput(execShell("cmd car_service list_properties"));
        } catch (Throwable t) {
            Log.w(TAG, "list_properties 失败: " + t.getClass().getSimpleName());
            return;
        }
        if (out == null || out.trim().isEmpty()) return;
        listPropsHead = out.replace('\n', ' ');
        if (listPropsHead.length() > 600) listPropsHead = listPropsHead.substring(0, 600);
        Matcher hexM = ID_HEX.matcher("");
        Matcher nameM = ID_NAME.matcher("");
        String[] lines = out.split("\n");
        int pairs = 0;
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            if (line == null || line.length() < 6) continue;
            List<String> hexes = new ArrayList<String>(2);
            hexM.reset(line);
            while (hexM.find() && hexes.size() < 3) hexes.add(hexM.group(1));
            if (hexes.isEmpty()) continue;
            nameM.reset(line);
            if (!nameM.find()) continue;
            String nm = nameM.group(1);
            String hex = hexes.get(0);
            if (!propHexId.containsKey(nm)) propHexId.put(nm, hex);
            hexName.put(hex.toLowerCase(), nm);
            // 第二个 hex 通常是受支持的 areaId（如 0x0 / 0x1）
            if (hexes.size() > 1 && !propAreaId.containsKey(nm)) propAreaId.put(nm, hexes.get(1));
            pairs++;
        }
        if (pairs == 0) {
            Log.w(TAG, "list_properties 有输出但未配对到属性 ID，len=" + out.length());
            return;
        }
        // 关键属性排前，其余按字典序，保证档位/电量/SOC 的刷新优先级
        for (int i = 0; i < CRITICAL_PROPS.length; i++) {
            String nm = CRITICAL_PROPS[i];
            if (propHexId.containsKey(nm)) idQueue.add(nm);
        }
        List<String> rest = new ArrayList<String>();
        for (String nm : propHexId.keySet()) {
            if (!idQueue.contains(nm)) rest.add(nm);
        }
        java.util.Collections.sort(rest);
        idQueue.addAll(rest);
        idCursor = 0;
        idChannelOk = true;
        Log.i(TAG, "属性 ID 表就绪: pairs=" + pairs + " queue=" + idQueue.size());
    }

    /** 解析批量取值结果：以 @@hex 作段落分隔，逐段按属性名回填数值。 */
    private int parseIdBatch(String text) {
        if (idSample.isEmpty()) {
            String sm = text.replace('\n', ' ');
            idSample = sm.length() > 300 ? sm.substring(0, 300) : sm;
        }
        int got = 0;
        int pos = text.indexOf("@@");
        while (pos >= 0) {
            int nl = text.indexOf('\n', pos);
            if (nl < 0) nl = text.length();
            String head = text.substring(pos + 2, nl).trim().toLowerCase();
            int nxt = text.indexOf("@@", nl);
            String body = text.substring(nl, nxt < 0 ? text.length() : nxt);
            pos = nxt;
            String nm = hexName.get(head);
            if (nm == null) continue;
            int before = intVals.size() + floatVals.size();
            parseSeg(nm, body, intVals, floatVals, bytesVals);
            boolean filled = (intVals.size() + floatVals.size()) > before
                    || intVals.containsKey(nm) || floatVals.containsKey(nm);
            if (!filled) {
                String num = cmdValueLoose(body);
                if (num == null) continue;
                try {
                    if (num.indexOf('.') >= 0) floatVals.put(nm, Float.parseFloat(num));
                    else intVals.put(nm, Integer.parseInt(num));
                    filled = true;
                } catch (NumberFormatException ignore) { /* 忽略 */ }
            }
            if (filled) got++;
        }
        return got;
    }

    /** 轮询间隔：整份 dump 比 grep 重得多，相应放宽；按 ID 单点取值为一次小查询。 */
    private long pollIntervalMs() {
        if (srcMode == SRC_GREP) return POLL_INTERVAL_MS;
        if (srcMode == SRC_CMD) return 600L;
        return 1200L;
    }

    /** 单轮收包超时：整份 dump 输出大，收包窗口放宽。 */
    private int readTimeoutForMode() {
        if (srcMode == SRC_GREP) return (int) POLL_READ_TIMEOUT_MS;
        if (srcMode == SRC_CMD) return 1500;
        return 2500;
    }

    /**
     * 连接后探测车机 adbd 能力，决定数据源模式。
     *
     * 关键判据是「adbd 是否解释 shell 元字符」：`echo P7SHELL|cat`
     *   - 有 shell 解释：输出 `P7SHELL`        -> 管道可用，走轻量 grep
     *   - 无 shell 解释：输出 `P7SHELL|cat`     -> 管道被当成普通参数，走整份 dump 本地过滤
     * 这正是「部分 P7 车机读不到数据」的根因：管道未被解释，dumpsys 忽略过滤参数直接吐原文。
     */
    private void probeEnvironment() {
        StringBuilder d = new StringBuilder();
        try {
            String out = jsonOutput(execShell("echo P7SHELL|cat"));
            shellPipeOk = out != null && out.contains("P7SHELL") && !out.contains("|");
            srcMode = shellPipeOk ? SRC_GREP : SRC_DUMP;
            d.append("pipeProbe=").append(out == null ? "null" : out.trim());
        } catch (Throwable t) {
            shellPipeOk = false;
            srcMode = SRC_DUMP;
            d.append("pipeProbeErr=").append(t.getClass().getSimpleName());
        }
        d.append(" sdk=").append(getprop("ro.build.version.sdk"));
        d.append(" build=").append(getprop("ro.build.display.id"));
        devProps = d.toString();
        Log.i(TAG, "probe " + devProps + " -> srcMode=" + srcMode);
        // 复位粘性缓存与统计
        roundIdx = 0;
        zeroRounds = 0;
        critIdx = 0;
        pendingIdName = null;
        propHexId.clear();
        hexName.clear();
        propAreaId.clear();
        idQueue.clear();
        idChannelOk = false;
        idCursor = 0;
        listPropsHead = "";
        idSample = "";
        // v2.1.3：建立属性 ID 表（跨车型通用取数通道的前提，见 loadPropertyIds）
        loadPropertyIds();
        intVals.clear();
        floatVals.clear();
        bytesVals.clear();
        cDoorsArr = null; cWinPos = null; cTpmsTemp = null; cTpmsWarn = null; cTpmsKpa = null;
        cLowBeam = null; cFog = null; cFrontLightGroup = null;
    }

    private String getprop(String key) {
        try {
            String out = jsonOutput(execShell("getprop " + key));
            return out == null ? "" : out.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 从 execShell 返回的 {"ok":true,"output":"..."} 中取 output 原文（含反转义）。 */
    private static String jsonOutput(String json) {
        if (json == null) return null;
        int k = json.indexOf("\"output\":");
        if (k < 0) return null;
        int start = k + 9;
        while (start < json.length() && json.charAt(start) == ' ') start++;
        if (start >= json.length() || json.charAt(start) != '"') return null;
        StringBuilder b = new StringBuilder();
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                if (i + 1 < json.length()) {
                    char n = json.charAt(++i);
                    switch (n) {
                        case 'n': b.append('\n'); break;
                        case 't': b.append('\t'); break;
                        case 'r': b.append('\r'); break;
                        case '"': b.append('"'); break;
                        case '\\': b.append('\\'); break;
                        default: b.append(n);
                    }
                }
            } else if (c == '"') {
                break;
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** 下一个「有 ID 但还没取到值」的关键属性名。 */
    private String nextMissingIdName() {
        for (int k = 0; k < CRITICAL_PROPS.length; k++) {
            int i = (critIdx + k) % CRITICAL_PROPS.length;
            String nm = CRITICAL_PROPS[i];
            if (!propHexId.containsKey(nm)) continue;
            if (intVals.containsKey(nm) || floatVals.containsKey(nm)) continue;
            critIdx = (i + 1) % CRITICAL_PROPS.length;
            return nm;
        }
        return null;
    }

    /** 本轮解析质量评估：连续空轮自动降级数据源（grep -> 整份 dump -> 按 ID 取值）。 */
    private void noteRoundQuality() {
        if (lastHits > 0) {
            zeroRounds = 0;
        } else {
            zeroRounds++;
            if (zeroRounds >= 3 && srcMode == SRC_GREP) {
                srcMode = SRC_DUMP;
                zeroRounds = 0;
                Log.w(TAG, "3 轮无命中，grep 通道疑似不可用，切换为整份 dumpsys 本地过滤");
            } else if (zeroRounds >= 8 && srcMode == SRC_DUMP && !propHexId.isEmpty()) {
                srcMode = SRC_CMD;
                zeroRounds = 0;
                Log.w(TAG, "整份 dumpsys 仍无命中，切换为按属性 ID 单点取值");
            }
        }
        if (roundIdx % 5 == 1) {
            buildDiag();
            Log.i(TAG, "diag " + diagJson);
            pushJs("window.__carDiag=" + diagJson + ";");
        }
    }

    private void buildDiag() {
        StringBuilder b = new StringBuilder();
        b.append('{');
        b.append("\"mode\":").append(srcMode);
        b.append(",\"pipe\":").append(shellPipeOk);
        b.append(",\"round\":").append(roundIdx);
        b.append(",\"hits\":").append(lastHits);
        b.append(",\"rawLen\":").append(lastBytes);
        b.append(",\"ids\":").append(propHexId.size());
        b.append(",\"idCh\":").append(idChannelOk);
        b.append(",\"idQ\":").append(idQueue.size());
        b.append(",\"idHits\":").append(idHits);
        b.append(",\"areas\":").append(propAreaId.size());
        b.append(",\"lp\":").append(jsStr(listPropsHead));
        b.append(",\"gv\":").append(jsStr(idSample));
        b.append(",\"fields\":").append(intVals.size() + floatVals.size());
        b.append(",\"cmd\":").append(jsStr(lastCmd));
        b.append(",\"dev\":").append(jsStr(devProps));
        b.append(",\"head\":").append(jsStr(lastHead));
        b.append('}');
        diagJson = b.toString();
    }

    /** 兜底取整：属性名之后 200 字符内的第一个整数（不要求段内出现 int32Values 等键名）。 */
    private static Integer looseInt(String text, String name) {
        String num = looseNumber(text, name);
        if (num == null) return null;
        try {
            return Integer.valueOf(num.indexOf('.') >= 0 ? String.valueOf((int) Double.parseDouble(num)) : num);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Float looseFloat(String text, String name) {
        String num = looseNumber(text, name);
        if (num == null) return null;
        try { return Float.valueOf(num); } catch (NumberFormatException e) { return null; }
    }

    private static String looseNumber(String text, String name) {
        if (text == null || name == null) return null;
        int k = text.indexOf(name);
        if (k < 0) return null;
        int end = Math.min(text.length(), k + name.length() + 200);
        Matcher m = LOOSE_NUM.matcher(text.substring(k + name.length(), end));
        return m.find() ? m.group(1) : null;
    }

    /** 按 ID 单点取值输出里取数值（形如 Value{Int32: 3} / value: 12.5）。 */
    private static String cmdValueLoose(String text) {
        if (text == null) return null;
        Matcher m = CMD_VAL.matcher(text);
        if (m.find()) return m.group(1);
        String stripped = text.replaceAll("0x[0-9a-fA-F]+", " ");
        Matcher m2 = LOOSE_NUM.matcher(stripped);
        return m2.find() ? m2.group(1) : null;
    }

    private static void parseSeg(String name, String seg, Map<String, Integer> intVals, Map<String, Float> floatVals, Map<String, Integer> bytesVals) {
        if (seg == null || seg.isEmpty()) return;
        Matcher im = INT32_SEG.matcher(seg);
        boolean gotInt = false;
        if (im.find()) {
            String first = firstToken(im.group(1));
            if (first != null) {
                try {
                    intVals.put(name, Integer.parseInt(first));
                    gotInt = true;
                } catch (NumberFormatException ignore) { /* 忽略 */ }
            }
        }
        Matcher fm = FLOAT_SEG.matcher(seg);
        boolean gotFloat = false;
        if (fm.find()) {
            String first = firstToken(fm.group(1));
            if (first != null) {
                try {
                    floatVals.put(name, Float.parseFloat(first));
                    gotFloat = true;
                } catch (NumberFormatException ignore) { /* 忽略 */ }
            }
        }
        // v2.1.2 兜底链：无中括号写法（int32Values: 3）-> 通用 value= 键
        if (!gotInt) {
            Matcher i2 = INT32_SEG2.matcher(seg);
            if (i2.find()) {
                String first = firstToken(i2.group(1));
                if (first != null) {
                    try { intVals.put(name, Integer.parseInt(first)); gotInt = true; }
                    catch (NumberFormatException ignore) { /* 忽略 */ }
                }
            }
        }
        if (!gotFloat) {
            Matcher f2 = FLOAT_SEG2.matcher(seg);
            if (f2.find()) {
                String first = firstToken(f2.group(1));
                if (first != null) {
                    try { floatVals.put(name, Float.parseFloat(first)); gotFloat = true; }
                    catch (NumberFormatException ignore) { /* 忽略 */ }
                }
            }
        }
        if (!gotInt && !gotFloat) {
            Matcher vm = VALUE_SEG.matcher(seg);
            if (vm.find()) {
                String first = vm.group(1);
                if (first != null) {
                    try {
                        if (first.indexOf('.') >= 0) floatVals.put(name, Float.parseFloat(first));
                        else intVals.put(name, Integer.parseInt(first));
                    } catch (NumberFormatException ignore) { /* 忽略 */ }
                }
            }
        }
        // v2.17(beta12)：bytes 类型属性（dumpsys 输出 bytes: [N]，N 即长度；MCU_BATTERY_DATA 等）
        Matcher bm = BYTES_SEG.matcher(seg);
        if (bm.find()) {
            String first = firstToken(bm.group(1));
            if (first != null) {
                try {
                    bytesVals.put(name, Integer.parseInt(first));
                } catch (NumberFormatException ignore) { /* 忽略 */ }
            }
        }
    }

    /** v1.45：优先 float 值、其次 int 值的取值助手（int32/float 两种上报形态均可解析） */
    private static Float pickFloat(Map<String, Float> floatVals, Map<String, Integer> intVals, String name) {
        Float f = floatVals.get(name);
        if (f != null) return f;
        Integer i = intVals.get(name);
        return i != null ? i.floatValue() : null;
    }

    private static String firstToken(String content) {
        if (content == null) return null;
        String c = content.trim();
        if (c.isEmpty()) return null;
        String[] parts = c.split("[,\\s]+");
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) return t;
        }
        return null;
    }

    /** v2.12：解析 int32Values 方括号内全部 token（BCM_DOOR 四门数组）；无有效数字返回 null */
    private static int[] parseIntArray(String content) {
        if (content == null) return null;
        String[] parts = content.split("[,\\s]+");
        int[] tmp = new int[parts.length];
        int n = 0;
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            try {
                tmp[n++] = Integer.parseInt(t);
            } catch (NumberFormatException ignore) { /* 忽略单个脏 token */ }
        }
        if (n == 0) return null;
        int[] arr = new int[n];
        System.arraycopy(tmp, 0, arr, 0, n);
        return arr;
    }

    public static String snapshotToJson(Snapshot s) {
        StringBuilder b = new StringBuilder(256);
        b.append('{');
        b.append("\"ts\":").append(s.ts).append(',');
        b.append("\"gear\":").append(nv(s.gear)).append(',');
        b.append("\"soc\":").append(nv(s.soc)).append(',');
        b.append("\"rangeCur\":").append(nv(s.rangeCur)).append(',');
        b.append("\"rangeCltc\":").append(nv(s.rangeCltc)).append(',');
        b.append("\"rangeWltp\":").append(nv(s.rangeWltp)).append(',');
        b.append("\"rangeNedc\":").append(nv(s.rangeNedc)).append(',');
        b.append("\"chargeStatus\":").append(nv(s.chargeStatus)).append(',');
        b.append("\"chargeGun\":").append(nv(s.chargeGun)).append(',');
        b.append("\"accPedal\":").append(nv(s.accPedal)).append(',');
        b.append("\"brkPedal\":").append(nv(s.brkPedal)).append(',');
        b.append("\"doors\":").append(nv(s.doors)).append(',');
        b.append("\"doorsArr\":");
        if (s.doorsArr != null) {
            b.append('[');
            for (int i = 0; i < s.doorsArr.length; i++) {
                if (i > 0) b.append(',');
                b.append(s.doorsArr[i]);
            }
            b.append(']');
        } else {
            b.append("null");
        }
        b.append(',');
        // v56：四门命名键（前左/前右/后左/后右），前端第一判据，1=开 0=关
        b.append("\"doorFl\":").append(arrAt(s.doorsArr, 0)).append(',');
        b.append("\"doorFr\":").append(arrAt(s.doorsArr, 1)).append(',');
        b.append("\"doorRl\":").append(arrAt(s.doorsArr, 2)).append(',');
        b.append("\"doorRr\":").append(arrAt(s.doorsArr, 3)).append(',');
        b.append("\"trunk\":").append(nv(s.trunk)).append(',');
        b.append("\"bonnet\":").append(nv(s.bonnet)).append(',');
        b.append("\"consp100m\":").append(nv(s.consp100m)).append(',');
        b.append("\"conspAvg\":").append(nv(s.conspAvg)).append(',');
        b.append("\"obcVolt\":").append(nv(s.obcVolt)).append(',');
        b.append("\"obcCur\":").append(nv(s.obcCur)).append(',');
        b.append("\"dccsCurr\":").append(nv(s.dccsCurr)).append(',');
        b.append("\"dccsSumu\":").append(nv(s.dccsSumu)).append(',');
        b.append("\"lturn\":").append(nv(s.lturn)).append(',');
        b.append("\"rturn\":").append(nv(s.rturn)).append(',');
        b.append("\"fog\":").append(nv(s.fog)).append(',');
        b.append("\"lowBeam\":").append(nv(s.lowBeam)).append(',');
        b.append("\"frontLightGroup\":").append(nv(s.frontLightGroup)).append(',');
        b.append("\"doorProps\":{");
        if (s.doorProps != null) {
            boolean first = true;
            for (Map.Entry<String, Integer> e : s.doorProps.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append('"').append(e.getKey()).append("\":").append(e.getValue());
            }
        }
        b.append('}');
        b.append(',');
        // v56：BCM_WIN_POS 车窗位置四元素数组（关≈100、降下=0），仅供诊断页展示
        b.append("\"winPosArr\":");
        if (s.winPosArr != null) {
            b.append('[');
            for (int i = 0; i < s.winPosArr.length; i++) {
                if (i > 0) b.append(',');
                b.append(s.winPosArr[i]);
            }
            b.append(']');
        } else {
            b.append("null");
        }
        b.append(',');
        // v2.14：四轮胎压 kPa 原始值（[左前,右前,左后,右后]，可空）+ 四轮胎温（单元素数组或 null，供诊断/扩展）
        b.append("\"tpmsKpa\":");
        if (s.tpmsKpa != null) {
            b.append('[');
            for (int i = 0; i < s.tpmsKpa.length; i++) {
                if (i > 0) b.append(',');
                b.append(s.tpmsKpa[i] == null ? "null" : s.tpmsKpa[i]);
            }
            b.append(']');
        } else {
            b.append("null");
        }
        b.append(',');
        b.append("\"tpmsTemp\":");
        if (s.tpmsTemp != null) {
            b.append('[');
            for (int i = 0; i < s.tpmsTemp.length; i++) {
                if (i > 0) b.append(',');
                b.append(s.tpmsTemp[i]);
            }
            b.append(']');
        } else {
            b.append("null");
        }
        // v2.17(beta12)：车机接口扩展字段（《车机接口读取方法总结-完善版.md》全量透传）
        b.append(",\"chargeGunLid\":").append(nv(s.chargeGunLid));
        b.append(",\"bmsChrgSt\":").append(nv(s.bmsChrgSt));
        b.append(",\"bmsChargeMode\":").append(nv(s.bmsChargeMode));
        b.append(",\"chgBattCap\":").append(nv(s.chgBattCap));
        b.append(",\"chgCompleteTime\":").append(nv(s.chgCompleteTime));
        b.append(",\"ebsSoc\":").append(nv(s.ebsSoc));
        b.append(",\"mcuBatteryLen\":").append(nv(s.mcuBatteryLen));
        b.append(",\"deadBatteryFlag\":").append(nv(s.deadBatteryFlag));
        b.append(",\"batVoltLow\":").append(nv(s.batVoltLow));
        b.append(",\"tpmsWarnAll\":").append(intArrJson(s.tpmsWarnAll));
        b.append(",\"tpmsSysFault\":").append(nv(s.tpmsSysFault));
        b.append(",\"tpmsAbnormal\":").append(nv(s.tpmsAbnormal));
        b.append(",\"tpmsSensorReset\":").append(nv(s.tpmsSensorReset));
        b.append(",\"outTemp\":").append(nv(s.outTemp));
        b.append(",\"innerTemp\":").append(nv(s.innerTemp));
        b.append(",\"rangeCltcF\":").append(nv(s.rangeCltcF));
        b.append(",\"rangeNew\":").append(nv(s.rangeNew));
        b.append(",\"rawCarSpeed\":").append(nv(s.rawCarSpeed));
        b.append(",\"imuCarSpeed\":").append(nv(s.imuCarSpeed));
        b.append(",\"centralLock\":").append(nv(s.centralLock));
        b.append(",\"doorUnlockReq\":").append(nv(s.doorUnlockReq));
        b.append(",\"powerMode\":").append(nv(s.powerMode));
        b.append(",\"carStationary\":").append(nv(s.carStationary));
        b.append(",\"brakeSig\":").append(nv(s.brakeSig));
        b.append(",\"pgearVd\":").append(nv(s.pgearVd));

        // ========== v2.2.0（文档 §2.2 / §5）：ICarProperty 反射直读补取 ==========
        // 定位：dumpsys 文本通道仍为唯一主链路（SRC_GREP / SRC_DUMP 与全量解析逻辑一字未改），
        // 本段只补 dumpsys 里拿不到的三类高频原始信号：12V 蓄电池电压/电流、左右盲区 BSD。
        // 纪律：CarBridge 内部 3 秒缓存 + 合法域过滤 + 失败只记 lastErr，此处不抛异常、不阻塞解析。
        // 无效表达：数值字段一律 null（前端按"无数据"处理，不得显示 0），bridgeAge=-1 表示从未成功。
        Float v12 = CarBridge.volt();
        Float i12 = CarBridge.amp();
        int bsdL = CarBridge.bsdLeft();
        int bsdR = CarBridge.bsdRight();
        b.append(",\"v12\":").append(v12 == null ? "null" : String.valueOf(Math.round(v12.floatValue() * 100) / 100.0d));
        b.append(",\"i12\":").append(i12 == null ? "null" : String.valueOf(Math.round(i12.floatValue() * 100) / 100.0d));
        b.append(",\"bsdL\":").append(bsdL < 0 ? "null" : String.valueOf(bsdL));
        b.append(",\"bsdR\":").append(bsdR < 0 ? "null" : String.valueOf(bsdR));
        // 字段新鲜度：距上次成功直读的毫秒数（-1=从未成功）；>8000 时前端应视为盲区数据过期（文档 §5）
        b.append(",\"bridgeAge\":").append(CarBridge.ageMs());
        String berr = CarBridge.lastErr();
        b.append(",\"bridgeErr\":").append(berr == null ? "null" : jsStr(berr));
        b.append('}');
        return b.toString();
    }

    /** v2.17(beta12)：int 数组转 JSON 数组字符串；null 返回 "null" */
    private static String intArrJson(int[] arr) {
        if (arr == null) return "null";
        StringBuilder b = new StringBuilder(arr.length * 3 + 2);
        b.append('[');
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) b.append(',');
            b.append(arr[i]);
        }
        b.append(']');
        return b.toString();
    }

    private static String nv(Object v) {
        return v == null ? "null" : String.valueOf(v);
    }

    /** v56：取 int 数组第 i 个元素；数组为空或越界返回 null 字符串 */
    private static String arrAt(int[] arr, int i) {
        if (arr == null || i < 0 || i >= arr.length) return "null";
        return String.valueOf(arr[i]);
    }

    // ---------- 回传前端 ----------

    private void pushStatus(boolean conn, String host, int port) {
        final String js = "window.__adbStatus={connected:" + conn
                + ",host:" + jsStr(host)
                + ",port:" + port
                + ",error:" + (lastError == null ? "null" : jsStr(lastError))
                + ",ts:" + System.currentTimeMillis() + "};";
        pushJs(js);
    }

    public void pushJs(final String js) {
        final WebView wv = webView;
        if (wv == null || activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    wv.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "pushJs failed", e);
                }
            }
        });
    }

    // ---------- v2.14：四轮胎压推送（window.__tpmsData = {fl,fr,rl,rr}，字符串 bar，前端拼接单位） ----------
    // kPa -> bar：除以 100 保留 1 位小数；未读到（null）时前端保持上次有效值或显示 "--"
    private void pushTpmsData(Snapshot s) {
        if (s == null || s.tpmsKpa == null) return;
        StringBuilder b = new StringBuilder(96);
        b.append("window.__tpmsData={");
        b.append("fl:").append(tpmsBarStr(s.tpmsKpa[0])).append(',');
        b.append("fr:").append(tpmsBarStr(s.tpmsKpa[1])).append(',');
        b.append("rl:").append(tpmsBarStr(s.tpmsKpa[2])).append(',');
        b.append("rr:").append(tpmsBarStr(s.tpmsKpa[3]));
        b.append(",ts:").append(System.currentTimeMillis()).append("};");
        pushJs(b.toString());
    }

    private static String tpmsBarStr(Float kpa) {
        if (kpa == null || !Float.isFinite(kpa) || kpa <= 0) return "null"; // 非法/缺省：前端保持上次有效值或显示 "--"
        float bar = Math.round(kpa / 100f * 100f) / 100f; // kPa/100 保留 2 位小数（如 236.156 -> 2.36）
        return "\"" + bar + "\"";
    }

    private static String jsStr(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void closeQuietly() {
        try {
            if (sock != null) sock.close();
        } catch (Exception ignore) { /* 忽略 */ }
        sock = null;
        in = null;
        out = null;
    }
}
