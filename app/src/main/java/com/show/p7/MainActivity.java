package com.show.p7;

import com.xpeng.p7show.R;

import android.Manifest;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.provider.Settings;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.webkit.JavascriptInterface;
import android.webkit.ConsoleMessage;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P7 SHOW：底部频谱采集链路 —— 纯麦克风拾音。
 *
 * AudioRecord(AudioSource.MIC, 22050Hz, PCM16, MONO) 后台线程 read -> radix-2 FFT
 * -> 30Hz~10kHz 对数刻度 64 bin（per-bin 平滑峰值归一化）-> pushToJs(window.__audioFreq)。
 * 无声音/无权限时推全 0 基线，不伪造数据。
 */
public class MainActivity extends Activity {

    private static final String TAG = "P7Show";
    // v2.0.5：官方签名证书 SHA-256（hex 小写），用于防倒卖签名校验（首次构建后由 apksigner 提取回填）
    private static final String OFFICIAL_SIGN_SHA256 = "fea4f96ea7a92f7f453a189ff58f57f0971cf67a7fc6309e85e85bed860aeab0";
    private static final int REQ_AUDIO = 1001;
    private static final int BIN_COUNT = 64;
    private static final long PUSH_INTERVAL_MS = 160;

    // ---------- 车机歌词拉取（IcmLab 契约移植：XuiServiceManager -> IXUIService -> IMediaCenter） ----------
    private static final String XUI_SERVICE_NAME = "XuiServiceManager";
    private static final String DESC_XUI = "com.xiaopeng.xuimanager.IXUIService";
    private static final String DESC_MC = "com.xiaopeng.xuimanager.mediacenter.IMediaCenter";
    private static final int T_GET_XUI_SERVICE = 1;           // IXUIService.transact(1) 传 "mediacenter" 取 IMediaCenter
    private static final int T_GET_CURRENT_MEDIA_INFO = 19;   // IMediaCenter 当前媒体信息（title/artist）
    private static final int T_GET_CURRENT_LYRIC_INFO = 53;   // IMediaCenter 歌词：T_GET_CURRENT_LYRIC_INFO
    private static final int T_GET_CURRENT_POSITION = 20;     // IMediaCenter 播放进度：T_GET_CURRENT_POSITION（契约文档 3.3 节）
    private static final int T_GET_CURRENT_PLAY_STATUS = 18;   // IMediaCenter 播放状态：T_GET_CURRENT_PLAY_STATUS
    // ---------- beta17：媒体控制与封面（车机侧逆向确认） ----------
    private static final int T_PLAYBACK_CONTROL = 16;         // IMediaCenter.playbackControl(int cmd, int, int) -> int
    private static final int T_SWITCH_SOURCE = 17;            // IMediaCenter.switchSource(int)
    private static final int T_AVRCP_BASE = 37;               // avrcpPlay/Pause/Next/Previous = 37/38/39/40（无参）
    private static final int CMD_TO_PLAY = 7;                 // PLAYBACK_CMD_TO_PLAY
    private static final int CMD_TO_PAUSE = 2;                // PLAYBACK_CMD_TO_PAUSE
    private static final int CMD_NEXT = 3;                    // PLAYBACK_CMD_NEXT
    private static final int CMD_STOP = 6;                    // PLAYBACK_CMD_STOP
    private static final int CMD_START = 14;                  // PLAYBACK_CMD_START
    private static final String MEDIA_INFO_CLASS = "com.xiaopeng.xuimanager.mediacenter.MediaInfo";
    private static final int COVER_MAX_BYTES = 512 * 1024;    // 封面 Base64 原图上限，超出则缩放/跳过，避免 evaluateJavascript 字符串过大
    private static final int COVER_SCALE_MAX = 256;           // 超限时缩放后的最长边（px）
    /** v2.2.0：采集节拍改为 400ms（文档 §9.5：400ms 实测与 250/500/1000 差别不大，但 400 是收益最大点）。
     *  节拍只影响"何时读取"，不直接影响下发——下发仍按"换行才推"，见 LYRIC_HEARTBEAT_MS。 */
    private static final long LYRIC_POLL_INTERVAL_MS = 400L;
    private static final long LYRIC_RECONNECT_DELAY_MS = 3000L; // XuiService 兜底通道连接失败重试间隔
    /** 去重键未变化时的强制心跳下发周期（文档 §9.5：避免前端长时间收不到新包而误判失效）；
     *  与 15 秒有效期对齐，保证前端始终拿到在有效期内的数据。 */
    private static final long LYRIC_HEARTBEAT_MS = 15000L;
    /** 通知使用权未授予时的日志节流间隔，避免 400ms 一拍刷屏 */
    private static final long LYRIC_WARN_THROTTLE_MS = 60000L;

    /** 麦克风采集参数：MIC 22050Hz PCM16 MONO，buffer 1024 采样（约 46ms 一帧） */
    private static final int MIC_SAMPLE_RATE = 22050;
    private static final int MIC_BUFFER_SAMPLES = 1024;

    /** 频率映射范围：30Hz ~ 10kHz（音乐频谱有效区间） */
    private static final double F_MIN = 30.0;
    private static final double F_MAX = 10000.0;

    private static final String PREFS_UI = "p7show_ui_prefs";
    private static final String KEY_IMMERSIVE_STATUS_BAR = "immersive_status_bar";
    private static final int CARPLAY_STATUS_BAR_PX_1200 = 90;

    private WebView webView;
    private View rootContainer;
    private View statusBarMask;
    private boolean lastMaskShown = false;
    private int currentMaskColor = 0;
    private int currentMaskHeight = -1;
    private ValueAnimator maskColorAnimator;
    private int lastContainerWidth = -1;
    private volatile boolean immersiveStatusBar = true;

    /** 红绿灯倒计时 SDK 会话（路径A：SDK 初始化 + 定位上报 + 500ms 灯态轮询） */

    /** v1.40：内置 ADB 客户端（TCP 直连 adbd，轮询车辆属性快照） */
    private AdbClient adbClient;
    // v2.2.8-beta1：车机常驻取数代理（取代 dumpsys 轮询）
    private CarProbeClient carProbeClient;
    private CarProbeDeployer carProbeDeployer;
    // v2.2.8-beta56：本机回环常驻取数通道（导航 17667 / 车辆 17668），替代 adb 轮询
    private NavStreamServer navStreamServer;
    private NavStreamDeployer navStreamDeployer;

    // ---------- v2.2.6-beta5：仪表 SR 取数链路 JS 桥（接收 7000 端口帧 + 部署向导） ----------
    private SrBridge srBridge;
    /** v2.2.25-beta6：主页 SR / 地图按钮的仪表链路开关桥（window.AndroidLinkToggle）。 */
    private LinkToggleBridge linkToggleBridge;

    // ---------- v2.2.6-beta23：srbridge 二进制部署桥（前端接口名 AndroidSrBinBridge，兼容保留） ----------
    private SrBinBridge srBinBridge;

    // ---------- v2.2.6-beta26：车友方案整套部署桥（前端接口名 AndroidSrChejiBridge） ----------
    private SrChejiBridge srChejiBridge;
    /** beta71：仪表 SR 帧率零检测看门狗。 */
    private SrWatchdog srWatchdog;

    // ---------- v2.2.7 热修：仪表黑屏 FTP 急救桥（前端接口名 AndroidSrRescueBridge） ----------
    // 只走 FTP 2221，不依赖 30510 / 任何 exec 通道；写入白名单在 SrRescueBridge 内硬编码，
    // p7boot.sh / rc.local / p7setup.sh 永不写入（FTP 写回会变 644，由 boot 执行会让仪表起不来）。
    private SrRescueBridge srRescueBridge;

    // ---------- v2.2.9-beta1：仪表小地图读取桥（30510 RPC 通道） ----------
    private MinimapBridge minimapBridge;

    // ---------- v2.0.7-beta35：后台悬浮窗（P7 SHOW 不在前台时显示名称 + 当前/下一行歌词） ----------
    private P7FloatWindow floatWindow;
    /** beta53：浮窗歌词解析缓存（换歌/歌词内容变化才重新解析，避免每秒重复解析整段 LRC） */
    private String floatLrcRaw = null;
    private long[] floatLrcTimes = new long[0];
    private String[] floatLrcTexts = new String[0];
    /** 应用是否在前台（onStart~onStop），用于权限拿到后决定要不要补显示浮窗 */
    private boolean activityForeground = false;

    /** 麦克风采集资源 */
    private AudioRecord micRecord;
    private Thread captureThread;
    private volatile boolean captureRunning = false;

    /** 最近一次 64-bin 频谱（0~1），volatile 保证 JS 桥线程可安全读取 */
    private volatile float[] lastBins = new float[BIN_COUNT];
    private long lastPushTime = 0L;
    /** 每 bin 平滑峰值（对数映射 per-bin 归一化用，随时间衰减跟随近期峰值） */
    private float[] binSmoothMax = new float[BIN_COUNT];
    /** 当前帧原始 FFT 全局峰值（静音判断用） */
    private volatile float micFrameMax = 0f;

    /** 车机歌词：IMediaCenter binder（连接成功后缓存，轮询失败时置空触发重连） */
    private volatile IBinder mediaCenterBinder;
    private Thread lyricThread;
    private volatile boolean lyricRunning = false;
    /** 上次推送内容的去重键（歌名+歌词），内容不变不重复推送 */
    private volatile String lastLyricKey = "";
    /** 上次推送的播放位置（毫秒）；Long.MIN_VALUE 表示尚未推送过，首轮必推送 */
    private volatile long lastLyricPos = Long.MIN_VALUE;
    /** 上次推送时间（ms），用于暂停场景 5s 兜底对齐 */
    private volatile long lastLyricPushMs = 0L;
    /** 上次推送的播放状态（transact(18) 原始值）；-1 表示尚未读到。语义待真机日志确认，前端暂按 1=播放中、其余=非播放 */
    private volatile int lastPlayStatus = -1;

    // ---------- v2.2.0：MediaSession 单一数据源歌词通道（主） ----------
    /** MediaSession 采集器（文档 §9 落地实现，见 MediaSessionLyric.java） */
    private final MediaSessionLyric msLyric = new MediaSessionLyric();
    /** MediaSession 通道的下发去重键（cur+next+播放态+歌名+歌手+时长+封面长度），换行才下发 */
    private volatile String lastMsPushKey = "";
    /** MediaSession 通道上次下发时刻（elapsedRealtime），用于 15s 心跳 */
    private volatile long lastMsPushAt = 0L;
    /** 通知使用权缺失日志节流时刻 */
    private volatile long lastNotifWarnAt = 0L;
    /** 主通道上/下线的边界状态：仅用于"状态变化才打日志"，避免 400ms 节拍刷屏 */
    private volatile boolean lastMsOk = false;
    /** MediaSession 封面编码缓存（与 Xui 通道的缓存分开，避免互相打乱 generationId 命中） */
    private volatile int lastMsCoverGen = -1;
    private volatile String lastMsCoverUri = null;

    /** beta17：封面 Base64 data URI 缓存（key = mAlbumBmp.getGenerationId()），避免每秒重复编码推送 */
    private volatile int lastCoverGenId = -1;
    private volatile String lastCoverDataUri = null;

    /** JS 桥：JS 侧可轮询 getSpectrum() 兜底（evaluateJavascript 推送失败/未就绪时） */
    public class AndroidAudioBridge {
        @JavascriptInterface
        public String getSpectrum() {
            return binsToJson(lastBins);
        }

        /** JS 桥：读取系统状态栏高度（px）。全屏沉浸后顶部系统悬浮图标与页面内容重叠，JS 侧据此换算 vw 安全区下移。
         *  通过资源标识符 status_bar_height 读取，读取失败或异常时返回 0（由 JS 侧兜底处理）。 */
        @JavascriptInterface
        public int getStatusBarHeight() {
            try {
                int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (resId > 0) {
                    return getResources().getDimensionPixelSize(resId);
                }
            } catch (Exception e) {
                /* 读取异常返回 0 */
            }
            return 0;
        }

        /** 获取车机系统是否处于黑夜模式（uiMode == UI_MODE_NIGHT_YES）。 */
        @JavascriptInterface
        public boolean isSystemNightMode() {
            return MainActivity.this.isSystemNightMode(null);
        }

        /** 获取是否开启沉浸式状态栏（true=铺满全屏，false=1/3 与 2/3 分屏顶部覆盖 90px 黑/白遮罩对齐 CarPlay）。 */
        @JavascriptInterface
        public boolean isImmersiveStatusBar() {
            return immersiveStatusBar;
        }

        /** 切换沉浸式状态栏并持久化，立即在 UI 线程平滑过渡生效。 */
        @JavascriptInterface
        public void setImmersiveStatusBar(final boolean immersive) {
            immersiveStatusBar = immersive;
            try {
                getSharedPreferences(PREFS_UI, MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_IMMERSIVE_STATUS_BAR, immersive)
                        .apply();
            } catch (Throwable ignored) {
            }
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    applyStatusBarMode(null, true);
                }
            });
        }

        /** 返回非沉浸式顶部状态栏高度（px，按 1200 屏高实测 90px 等比换算）。 */
        @JavascriptInterface
        public int getNonImmersiveBarHeightPx() {
            return resolveStatusBarHeightPx();
        }
    }

    /**
     * v2.2.25-beta40：导航信息卡片的 JS 桥。
     * 只暴露 getNav()/debug()，两者都只读 NavSource 的静态字段，禁止任何 IO（本方法在 WebView 的 JS 线程同步执行）。
     */
    public class AndroidNavBridge {
        @JavascriptInterface
        public String getNav() {
            return NavSource.json();
        }

        @JavascriptInterface
        public String debug() {
            return NavSource.debug();
        }
    }

    private static String binsToJson(float[] bins) {
        StringBuilder sb = new StringBuilder(bins.length * 6);
        sb.append('[');
        for (int i = 0; i < bins.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.3f", bins[i]));
        }
        sb.append(']');
        return sb.toString();
    }

    /** JS 桥：v1.40 ADB 车辆数据连接（连接/断开/快照/关闭应用）。
     *  connect 返回 "pending"（真实状态经 window.__adbStatus 回传）；exitApp 关闭整个应用进程。 */
    public class AndroidAdbBridge {
        @JavascriptInterface
        public String connect(String host, int port) {
            if (adbClient == null) return "{\"ok\":false,\"message\":\"adb client missing\"}";
            String r = adbClient.connect(host, port);
            // beta35：每次 ADB 连接成功后检测悬浮窗权限（缺权限则用 ADB shell 身份 appops 授权）
            if (r != null && r.indexOf("\"ok\":true") >= 0) {
                requestOverlayPermissionAsync();
            }
            return r;
        }

        @JavascriptInterface
        public void disconnect() {
            if (adbClient != null) adbClient.disconnect();
        }

        @JavascriptInterface
        public String getSnapshot() {
            return adbClient != null ? adbClient.getSnapshot() : "{}";
        }

        @JavascriptInterface
        public boolean isConnected() {
            return adbClient != null && adbClient.isConnected();
        }

        /** v2.x：复用底层 ADB 连接执行任意 shell 命令（D档地图：keyevent / am start） */
        @JavascriptInterface
        public String execShell(String cmd) {
            if (adbClient == null) return "{\"ok\":false,\"message\":\"adb client missing\"}";
            return adbClient.execShell(cmd);
        }

        @JavascriptInterface
        public void exitApp() {
            if (adbClient != null) adbClient.disconnect();
            finishAffinity();
            Process.killProcess(Process.myPid());
        }
    }

    /** beta35：JS 桥——后台悬浮窗。
     *  setInfo(name, soc)：前端保存自定义名称 / 刷新电量时推送（名称同时落到原生 SharedPreferences，
     *  保证后台浮窗不依赖 WebView 是否还活着）；getStatus()：回显权限与显示状态；
     *  requestPermission()：主动检测并用 ADB 授权悬浮窗权限；show()/hide()：手动开关（调试用）。 */
    public class AndroidFloatBridge {
        @JavascriptInterface
        public void setInfo(String name, int soc) {
            if (floatWindow == null) return;
            if (isRealName(name)) floatWindow.setCarName(name);
            // beta53：浮窗已去掉电量条，soc 参数仅为兼容旧前端保留，不再使用
        }

        @JavascriptInterface
        public void setName(String name) {
            if (floatWindow != null && isRealName(name)) floatWindow.setCarName(name);
        }

        private boolean isRealName(String name) {
            if (name == null) return false;
            String t = name.trim();
            // JS 侧未传名字时会走到 "null"/""（桥接对 undefined/null 的兜底），这类值不能覆盖已保存名称
            return t.length() > 0 && !"null".equalsIgnoreCase(t) && !"undefined".equalsIgnoreCase(t);
        }

        @JavascriptInterface
        public void show() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showFloatWindow();
                }
            });
        }

        @JavascriptInterface
        public void hide() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    hideFloatWindow();
                }
            });
        }

        /** v2.0.9：设置「应用退出前台后是否显示歌词浮窗」（设置页开关调用；入参 '1'/'true' 为开，'0'/'false'/'off' 为关） */
        @JavascriptInterface
        public void setEnabled(String on) {
            final boolean v = !("0".equals(on) || "false".equalsIgnoreCase(on) || "off".equalsIgnoreCase(on));
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (floatWindow != null) floatWindow.setEnabled(v);
                    if (!v) hideFloatWindow();
                }
            });
        }

        /** v2.0.9：回显浮窗开关状态（true/false 字符串） */
        @JavascriptInterface
        public String getEnabled() {
            return (floatWindow != null && floatWindow.isEnabled()) ? "true" : "false";
        }

        /** 返回 {"canDraw":bool,"adb":bool,"shown":bool,"enabled":bool}，供前端设置页回显 */
        @JavascriptInterface
        public String getStatus() {
            boolean can = P7FloatWindow.canDraw(MainActivity.this);
            boolean adb = (adbClient != null && adbClient.isConnected());
            boolean shown = (floatWindow != null && floatWindow.isShown());
            boolean enabled = (floatWindow == null || floatWindow.isEnabled());
            return "{\"canDraw\":" + can + ",\"adb\":" + adb + ",\"shown\":" + shown + ",\"enabled\":" + enabled + "}";
        }

        @JavascriptInterface
        public void requestPermission() {
            requestOverlayPermissionAsync();
        }
    }

    /** beta17：JS 桥——系统音乐播放控制（参数页"媒体与封面（调试）"按钮调用）。
     *  mediaControl(cmd)：IMediaCenter.transact(16)，cmd 用 7=PLAY / 2=PAUSE / 3=NEXT / 6=STOP / 14=START；
     *  mediaAvrcp(code)：备用 AVRCP 通道 37/38/39/40（play/pause/next/prev，无参）。
     *  两者均返回 JSON 字符串（含 ok/ret/msg）便于前端回显，任何失败只返回错误码、不抛异常。 */
    public class AndroidMediaBridge {
        /** beta34：车机音乐播放器包名（用户实车确认，小鹏车机自带音乐） */
        private static final String MUSIC_PKG_XPENG = "com.xiaopeng.musicradio";

        /** beta34：打开车机音乐播放器（点音乐卡片专辑封面时调用），按包名多级策略启动。
         *  顺序：① 指定包名 launch Intent → ② 该包 MAIN+LAUNCHER 查询 → ③ 该包 MAIN 查询
         *  → ④ 枚举该包 Activity 逐个尝试（优先 main/launcher/music/home 关键字）
         *  → ⑤ 通用兜底：CATEGORY_APP_MUSIC / MUSIC_PLAYER / 扫描含 music 的桌面应用。
         *  返回 JSON（ok/via/pkg/acts/diag），失败不抛异常，把候选 activity 与每级失败原因回传前端便于真机排查。 */
        @JavascriptInterface
        public String openMusicApp() {
            return openMusicApp("");
        }

        @JavascriptInterface
        public String openMusicApp(String pkgHint) {
            String target = (pkgHint == null || pkgHint.trim().length() == 0) ? MUSIC_PKG_XPENG : pkgHint.trim();
            StringBuilder diag = new StringBuilder();
            String[] acts = new String[0];
            try {
                PackageManager pm = getPackageManager();
                boolean installed = false;
                try {
                    PackageInfo pi = pm.getPackageInfo(target, PackageManager.GET_ACTIVITIES);
                    installed = (pi != null);
                    if (installed && pi.activities != null) {
                        acts = new String[pi.activities.length];
                        for (int i = 0; i < pi.activities.length; i++) acts[i] = pi.activities[i].name;
                    }
                } catch (Throwable t) {
                    diag.append("pkgInfo:").append(t.getClass().getSimpleName()).append(' ');
                }

                if (installed) {
                    // ① 标准 launch intent
                    try {
                        Intent li = pm.getLaunchIntentForPackage(target);
                        if (li != null) {
                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(li);
                            Log.i(TAG, "Music: launch via launchIntent pkg=" + target);
                            return musicOk("launchIntent", target, acts);
                        }
                        diag.append("launchIntent:null ");
                    } catch (Throwable t) {
                        diag.append("launchIntent:").append(t.getClass().getSimpleName()).append(' ');
                    }

                    // ② 该包 MAIN + LAUNCHER
                    String a2 = firstActivity(pm, target, true);
                    if (a2 != null) {
                        try {
                            Intent ex = new Intent(Intent.ACTION_MAIN);
                            ex.addCategory(Intent.CATEGORY_LAUNCHER);
                            ex.setComponent(new ComponentName(target, a2));
                            ex.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(ex);
                            Log.i(TAG, "Music: launch via launcherQuery act=" + a2);
                            return musicOk("launcherQuery:" + a2, target, acts);
                        } catch (Throwable t) {
                            diag.append("launcherQuery:").append(t.getClass().getSimpleName()).append(' ');
                        }
                    } else {
                        diag.append("launcherQuery:none ");
                    }

                    // ③ 该包 MAIN（无 category）
                    String a3 = firstActivity(pm, target, false);
                    if (a3 != null) {
                        try {
                            Intent ex = new Intent(Intent.ACTION_MAIN);
                            ex.setComponent(new ComponentName(target, a3));
                            ex.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(ex);
                            Log.i(TAG, "Music: launch via mainQuery act=" + a3);
                            return musicOk("mainQuery:" + a3, target, acts);
                        } catch (Throwable t) {
                            diag.append("mainQuery:").append(t.getClass().getSimpleName()).append(' ');
                        }
                    } else {
                        diag.append("mainQuery:none ");
                    }

                    // ④ 枚举该包全部 Activity 逐个尝试，优先 main/launcher/music/home 关键字
                    if (acts.length > 0) {
                        String[] order = new String[acts.length];
                        int n = 0;
                        for (int i = 0; i < acts.length; i++) {
                            String la = String.valueOf(acts[i]).toLowerCase(Locale.ROOT);
                            if (la.contains("main") || la.contains("launcher") || la.contains("music") || la.contains("home")) {
                                order[n++] = acts[i];
                            }
                        }
                        for (int i = 0; i < acts.length; i++) {
                            boolean dup = false;
                            for (int k = 0; k < n; k++) { if (order[k].equals(acts[i])) { dup = true; break; } }
                            if (!dup) order[n++] = acts[i];
                        }
                        for (int i = 0; i < n; i++) {
                            try {
                                Intent ex = new Intent(Intent.ACTION_MAIN);
                                ex.addCategory(Intent.CATEGORY_LAUNCHER);
                                ex.setComponent(new ComponentName(target, order[i]));
                                ex.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(ex);
                                Log.i(TAG, "Music: launch via activityEnum act=" + order[i]);
                                return musicOk("activityEnum:" + order[i], target, acts);
                            } catch (Throwable t) {
                                diag.append("act:").append(order[i]).append('/').append(t.getClass().getSimpleName()).append(' ');
                            }
                        }
                    }
                }

                // ⑤ 补充通道：经 ADB shell am start 强制拉起（车机 am 以 shell 身份执行，不受调用方权限/分屏策略限制）
                if (adbClient != null && adbClient.isConnected()) {
                    try {
                        String ar = adbClient.execShell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p " + target);
                        Log.i(TAG, "Music: am start -> " + ar);
                        if (ar != null && ar.contains("Starting")) {
                            return musicOk("adbAmStart:" + target, target, acts);
                        }
                        diag.append("adb:").append(ar == null ? "null" : ar.replace('\n', ' ')).append(' ');
                    } catch (Throwable t) {
                        diag.append("adb:").append(t.getClass().getSimpleName()).append(' ');
                    }
                }

                // ⑥ 通用兜底：CATEGORY_APP_MUSIC → MUSIC_PLAYER 旧动作 → 扫描桌面含 music 的应用
                Intent byCategory = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC);
                byCategory.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ResolveInfo ri = pm.resolveActivity(byCategory, 0);
                if (ri != null && ri.activityInfo != null) {
                    startActivity(byCategory);
                    Log.i(TAG, "Music: launch via APP_MUSIC pkg=" + ri.activityInfo.packageName);
                    return musicOk("APP_MUSIC:" + ri.activityInfo.packageName, ri.activityInfo.packageName, acts);
                }
                Intent legacy = new Intent("android.intent.action.MUSIC_PLAYER");
                legacy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ResolveInfo ri2 = pm.resolveActivity(legacy, 0);
                if (ri2 != null && ri2.activityInfo != null) {
                    startActivity(legacy);
                    Log.i(TAG, "Music: launch via MUSIC_PLAYER pkg=" + ri2.activityInfo.packageName);
                    return musicOk("MUSIC_PLAYER:" + ri2.activityInfo.packageName, ri2.activityInfo.packageName, acts);
                }
                Intent main = new Intent(Intent.ACTION_MAIN);
                main.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> all = pm.queryIntentActivities(main, 0);
                StringBuilder cands = new StringBuilder();
                if (all != null) {
                    for (ResolveInfo r : all) {
                        if (r == null || r.activityInfo == null) continue;
                        String pkg = r.activityInfo.packageName;
                        if (pkg == null) continue;
                        String lp = pkg.toLowerCase(Locale.ROOT);
                        String lc = String.valueOf(r.activityInfo.name).toLowerCase(Locale.ROOT);
                        if (lp.contains("music") || lc.contains("music") || lp.contains("mediaplayer") || lp.contains("kmusic")) {
                            Intent t = pm.getLaunchIntentForPackage(pkg);
                            if (t != null) {
                                t.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(t);
                                Log.i(TAG, "Music: launch via scan pkg=" + pkg);
                                return musicOk("scan:" + pkg, pkg, acts);
                            }
                        }
                        if (cands.length() < 400) cands.append(pkg).append(' ');
                    }
                }
                Log.w(TAG, "Music: no music app found, diag=" + diag);
                return "{\"ok\":false,\"msg\":\"no music app\",\"pkg\":" + jsString(target)
                        + ",\"acts\":" + arrJson(acts) + ",\"diag\":" + jsString(diag.toString())
                        + ",\"cands\":" + jsString(cands.toString()) + "}";
            } catch (Throwable t) {
                Log.w(TAG, "Music: openMusicApp failed: " + t.getMessage());
                return "{\"ok\":false,\"msg\":" + jsString(String.valueOf(t.getMessage()))
                        + ",\"pkg\":" + jsString(target) + ",\"acts\":" + arrJson(acts)
                        + ",\"diag\":" + jsString(diag.toString()) + "}";
            }
        }

        /** 查询指定包名可启动的 Activity 名：launcher=true 用 MAIN+LAUNCHER，false 仅 MAIN；无果返回 null。 */
        private String firstActivity(PackageManager pm, String pkg, boolean launcher) {
            try {
                Intent q = new Intent(Intent.ACTION_MAIN);
                if (launcher) q.addCategory(Intent.CATEGORY_LAUNCHER);
                q.setPackage(pkg);
                List<ResolveInfo> rs = pm.queryIntentActivities(q, 0);
                if (rs != null) {
                    for (ResolveInfo r : rs) {
                        if (r != null && r.activityInfo != null && r.activityInfo.name != null) {
                            return r.activityInfo.name;
                        }
                    }
                }
            } catch (Throwable ignore) { }
            return null;
        }

        private String musicOk(String via, String pkg, String[] acts) {
            return "{\"ok\":true,\"via\":" + jsString(via) + ",\"pkg\":" + jsString(pkg)
                    + ",\"acts\":" + arrJson(acts) + "}";
        }

        private String arrJson(String[] arr) {
            StringBuilder sb = new StringBuilder("[");
            if (arr != null) {
                for (int i = 0; i < arr.length && i < 30; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(jsString(arr[i]));
                }
            }
            sb.append(']');
            return sb.toString();
        }

        @JavascriptInterface
        public String mediaControl(int cmd) {
            try {
                if (cmd != CMD_TO_PLAY && cmd != CMD_TO_PAUSE && cmd != CMD_NEXT
                        && cmd != CMD_STOP && cmd != CMD_START) {
                    return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":\"unsupported cmd\"}";
                }
                return playbackControlInternal(cmd, 0);
            } catch (Throwable t) {
                return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** 带参数扩展：cmd 16=SWITCH_SOURCE 时 extra 为源序号；其它 cmd 与 mediaControl 等价 */
        @JavascriptInterface
        public String mediaControlEx(int cmd, int extra) {
            try {
                return playbackControlInternal(cmd, extra);
            } catch (Throwable t) {
                return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** beta18：经本机 ADB 下发媒体键（实测车机生效），作为 IMediaCenter 无效时的可靠通道。
         *  action：play/pause/next/prev/toggle；返回 {ok,key,raw} 便于前端回显。 */
        @JavascriptInterface
        public String mediaKey(String action) {
            String code = null;
            if ("play".equals(action)) code = "126";
            else if ("pause".equals(action)) code = "127";
            else if ("next".equals(action)) code = "87";
            else if ("prev".equals(action)) code = "88";
            else if ("toggle".equals(action)) code = "85";
            if (code == null) return "{\"ok\":false,\"msg\":\"unsupported action\"}";
            try {
                if (adbClient == null || !adbClient.isConnected()) {
                    return "{\"ok\":false,\"key\":" + code + ",\"msg\":\"adb not connected\"}";
                }
                String r = adbClient.execShell("input keyevent " + code);
                return "{\"ok\":true,\"key\":" + code + ",\"raw\":" + jsString(r == null ? "" : r) + "}";
            } catch (Throwable t) {
                return "{\"ok\":false,\"key\":" + code + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** beta19：AudioManager.dispatchMediaKeyEvent 本地分发媒体键 —— 不依赖 adb 与 IMediaCenter，
         *  是本机唯一不要求签名权限的控制通道（车机播放器/MediaSession 直接收到）。
         *  action：play/pause/next/prev/toggle */
        @JavascriptInterface
        public String mediaDispatchKey(String action) {
            int code = mediaKeyCode(action);
            if (code < 0) return "{\"ok\":false,\"msg\":\"unsupported action\"}";
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return "{\"ok\":false,\"key\":" + code + ",\"msg\":\"no AudioManager\"}";
                long now = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(now, now + 1, KeyEvent.ACTION_UP, code, 0));
                Log.i(TAG, "Media: dispatchMediaKeyEvent code=" + code);
                return "{\"ok\":true,\"key\":" + code + ",\"via\":\"dispatch\"}";
            } catch (Throwable t) {
                Log.w(TAG, "Media: dispatchMediaKeyEvent failed: " + t.getMessage());
                return "{\"ok\":false,\"key\":" + code + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** beta19：IMediaCenter 事务探测 —— 对候选 code 逐个 transact（只写 interface token），回显 true/false 与返回 ret，
         *  用于在真机一屏定位 playbackControl 的真实事务码（transact(16) 已实测被服务端拒绝）。 */
        @JavascriptInterface
        public String mediaProbe(String codes) {
            IBinder mc = obtainMediaCenterBinder();
            if (mc == null) return "binder missing";
            String[] parts = (codes == null || codes.trim().isEmpty())
                    ? new String[]{"16", "17", "37", "38", "39", "40", "58", "59", "52"} : codes.split(",");
            StringBuilder out = new StringBuilder();
            for (String p : parts) {
                int code;
                try { code = Integer.parseInt(p.trim()); } catch (Throwable t) { continue; }
                out.append(code).append(':').append(probeOne(mc, code)).append("  ");
            }
            return out.toString().trim();
        }

        /** 单条事务探测：只写 DESC（不写参数，避免误触发播放动作）；返回 true/false + ret 或异常摘要 */
        private String probeOne(IBinder mc, int code) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_MC);
                boolean ok = mc.transact(code, data, reply, 0);
                if (!ok) return "false";
                String ex = "";
                try { reply.readException(); } catch (Throwable t) { ex = " ex:" + t.getMessage(); }
                int ret = reply.dataAvail() >= 4 ? reply.readInt() : Integer.MIN_VALUE;
                return "true/ret=" + ret + ex;
            } catch (Throwable t) {
                return "err:" + t.getClass().getSimpleName();
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        /** action → KeyEvent.keyCode（play=126 pause=127 next=87 prev=88 toggle=85） */
        private static int mediaKeyCode(String action) {
            if ("play".equals(action)) return KeyEvent.KEYCODE_MEDIA_PLAY;
            if ("pause".equals(action)) return KeyEvent.KEYCODE_MEDIA_PAUSE;
            if ("next".equals(action)) return KeyEvent.KEYCODE_MEDIA_NEXT;
            if ("prev".equals(action)) return KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            if ("toggle".equals(action)) return KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            return -1;
        }

        @JavascriptInterface
        public String mediaAvrcp(int code) {
            try {
                if (code < T_AVRCP_BASE || code > T_AVRCP_BASE + 3) {
                    return "{\"ok\":false,\"avrcp\":" + code + ",\"msg\":\"unsupported code\"}";
                }
                return avrcpInternal(code);
            } catch (Throwable t) {
                return "{\"ok\":false,\"avrcp\":" + code + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        rootContainer = findViewById(R.id.container);
        statusBarMask = findViewById(R.id.status_bar_mask);
        immersiveStatusBar = getSharedPreferences(PREFS_UI, MODE_PRIVATE)
                .getBoolean(KEY_IMMERSIVE_STATUS_BAR, true);

        applyImmersiveMode(); // 沉浸全屏：隐藏状态栏与导航栏
        applyStatusBarMode(null, false); // 冷启动直接落位遮罩（不挤压 WebView、无闪烁）
        if (rootContainer != null) {
            rootContainer.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                           int oldLeft, int oldTop, int oldRight, int oldBottom) {
                    int w = right - left;
                    if (w > 0 && w != lastContainerWidth) {
                        lastContainerWidth = w;
                        rootContainer.post(new Runnable() {
                            @Override
                            public void run() {
                                applyStatusBarMode(null, true);
                            }
                        });
                    }
                }
            });
        }

        webView = findViewById(R.id.webview);
        webView.setFitsSystemWindows(false); // 内容延伸到系统栏后面（配合沉浸 flags）

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // v2.2.22-mmhttp：小地图取帧改本机 HTTP 直取（http://127.0.0.1:9998/latest.jpg），
        // 页面本体是 file:// 源，加载 http 子资源一律放行（配合 Manifest usesCleartextTraffic
        // 与 res/xml/network_security_config 的回环明文放行）
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        // 暴露 JS 桥：JS 侧轮询 getSpectrum() 作为数据兜底
        webView.addJavascriptInterface(new AndroidAudioBridge(), "AndroidAudioBridge");
        // v1.40：内置 ADB 车辆数据客户端与 JS 桥（连接/断开/快照/关闭应用）
        adbClient = new AdbClient(this, webView);
        // ===== v2.3.0beta12：恢复常驻取数三件（carprobe 17666 / 导航推流 17667 / 车辆推流 17668）=====
        // 常驻通道为车辆数据主数据源（NavStreamServer 收 p7car.sh 推来的 dumpsys 帧 → AdbClient.feedCarDump，
        // 同时 CarProbeClient 收 carprobe.jar 的 1Hz 属性帧做兜底）；AdbClient 内保留 dumpsys 轮询，
        // 常驻流 3s 内无有效帧时自动回落轮询，保证常驻通道异常时界面仍有数据。
        navStreamServer = new NavStreamServer(adbClient);
        navStreamServer.start();
        navStreamDeployer = new NavStreamDeployer(this, adbClient);
        navStreamDeployer.bindStream(navStreamServer);
        carProbeClient = new CarProbeClient(adbClient, CarProbeClient.DEFAULT_PORT);
        adbClient.attachCarProbe(carProbeClient);
        carProbeClient.start();
        carProbeDeployer = new CarProbeDeployer(this, adbClient);
        startNavStreamWatchdog();
        startCarProbeWatchdog();
        webView.addJavascriptInterface(new AndroidAdbBridge(), "AndroidAdbBridge");
            // 车友等价数据源：智驾状态（LccSource）与 GPS 朝向（LocSource）
            LccSource.start(adbClient);
            LocSource.init(getApplicationContext(), adbClient);
            webView.addJavascriptInterface(new AndroidLccBridge(), "AndroidLccBridge");
            webView.addJavascriptInterface(new AndroidLocBridge(), "AndroidLocBridge");
        // beta17：媒体播放控制 JS 桥（参数页"媒体与封面（调试）"播放/暂停/下一首）
        webView.addJavascriptInterface(new AndroidMediaBridge(), "AndroidMediaBridge");
        // beta35：后台浮窗（P7 SHOW 不在前台时显示「自定义车辆名称 + 电量条」，点击拉回前台）
        floatWindow = new P7FloatWindow(this);
        webView.addJavascriptInterface(new AndroidFloatBridge(), "AndroidFloatBridge");
        // v2.2.6-beta5：仪表 SR 取数桥（7000 端口收到帧后注入 window.__SR.ingest；含部署向导）
        srBridge = new SrBridge(this);
        srBridge.attach(webView);
        webView.addJavascriptInterface(srBridge, "AndroidSrBridge");

        // v2.2.6-beta23（灰度，默认关闭）：srbridge 二进制部署桥，独立于 AndroidSrBridge；
        // v2.2.6-beta23：srbridge 二进制桥（v1.2 起 srbridge 投送已下线，本类仅为兼容 window.AndroidSrBinBridge 接口名而保留）
        // 内部与 AndroidSrBridge 完全一致：统一委托 SrChejiDeployer（FTP 2221 投送）+ LinkCmd（30510 唯一短命令出口），无 nc 回连、无 base64 分片、不写开机自启。
        srBinBridge = new SrBinBridge(this);
        webView.addJavascriptInterface(srBinBridge, "AndroidSrBinBridge");

        // v2.2.6-beta26（灰度，默认关闭）：车友方案整套部署桥（assets/sr_fwd 10 脚本 + srfwd 二进制），
        // v2.2.6-beta26：车友方案整套部署桥（FTP 2221 投送 p7assist 运行脚本与 srfwd 二进制，30510 短命令 s/u/rs/rm/ca 触发；不投送任何开机自启脚本）
        // 与 AndroidSrBridge / AndroidSrBinBridge 共用同一短命令出口 LinkCmd，前端接口名 AndroidSrChejiBridge 保持不变。
        srChejiBridge = new SrChejiBridge(this);
        webView.addJavascriptInterface(srChejiBridge, "AndroidSrChejiBridge");

        // v2.2.31-sr-port：App 侧「开机拉起」（决策 R4 的落地）。
        // 仪表侧绝不布置自启（不写 rc.local / p7boot.sh / 不调用 srbootinstall.sh），
        // 只由 App 自己启动时补发一次 `sh /data/sr/srboot.sh &`；开关在链路部署页勾选，默认关闭。
        SrAutoStart.tryStart(this);

        // beta71：仪表 SR 帧率零检测看门狗（帧率连续 30s 为 0 → 30510 重下发打开指令，
        // 最多 3 次；仍无帧则查仪表侧 SR 文件与取数进程，异常推给设置页按钮与部署页日志窗）
        srWatchdog = SrWatchdog.install(this, webView);
        srWatchdog.start();

        // v2.2.9-beta1：仪表小地图读取桥（30510 RPC 通道读 ECluster heap 里的 JPEG）。
        // v2.2.9-beta1：仪表小地图读取桥（30510 短命令读 ECluster heap 里的 JPEG）。
        // 与 SR 两条链路共用 LinkCmd 唯一短命令出口；不影响 AndroidSrBridge / AndroidSrBinBridge / AndroidSrChejiBridge。
        // 回推 window.__MINIMAP.onFrame / onError / onDeploy / onSelfTest / onState。
        minimapBridge = new MinimapBridge(this, webView);
        webView.addJavascriptInterface(minimapBridge, "AndroidMinimapBridge");

        // ---------- v2.2.25-beta6：主页 SR / 地图按钮的仪表链路开关桥 ----------
        // 一次点击 = 「拉起仪表链路 → 轮询 pid 就绪 → 回调前端打开渲染」；
        // 仪表未拉起时前端按钮显示为关，不再出现「车机显示开、仪表却没起」的假开状态。
        linkToggleBridge = new LinkToggleBridge(this);
        linkToggleBridge.attach(webView);
        webView.addJavascriptInterface(linkToggleBridge, "AndroidLinkToggle");

        // v2.3.0beta35：旧 FTP 急救桥（SrRescueBridge，面向已下线的 mmhttp5/p7assist 旧链路）已移除，不再注册 JS 接口。

        // ---------- v2.2.25-beta40：左上角导航信息卡片的数据桥 ----------
        // beta71 曾停用；v2.3.0beta36 按要求重开导航卡片：NavSource.start 负责常驻流静默时的 ADB 轮询兜底。
        NavSource.start(adbClient);
        webView.addJavascriptInterface(new AndroidNavBridge(), "AndroidNavBridge");

        // v2.0.4-beta2：应用启动时若 ADB 未连接则自动尝试连接一次（默认 127.0.0.1:5050，与前端输入框一致）；
        // 仅尝试一次：失败不自动重连，后续由用户手动点击"ADB 连接"开关触发连接/断开
        if (adbClient != null && !adbClient.isConnected()) {
            adbClient.connect("127.0.0.1", 5050);
        }

        // beta35：启动后延迟检测悬浮窗权限——已授予则不动；缺权限且 ADB 已连上时用 appops 授权
        webView.postDelayed(new Runnable() {
            @Override
            public void run() {
                requestOverlayPermissionAsync();
            }
        }, 3000L);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // v2.0.5：开源地址等 http/https 链接交给系统浏览器打开（车机浏览器打开 GitHub 仓库）
                String url = (request != null && request.getUrl() != null) ? request.getUrl().toString() : null;
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        Log.w(TAG, "open browser failed: " + url, e);
                    }
                    return true;
                }
                return false;
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // 页面加载完成后尝试启动麦克风采集（需 RECORD_AUDIO 已授权）
                startMicCaptureIfPermitted();
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // 授权 WebView 内媒体权限请求
                request.grant(request.getResources());
            }
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                // 前端 console 桥接进 logcat，真机诊断歌词/JS 问题（adb logcat -s P7SHOW:V *:S）
                // v33：附带行号与源文件，精确定位 JS 异常位置（此前仅 message 无法定位每帧 undefined.x 源头）
                Log.i(TAG, "[JS] " + cm.message() + " @L" + cm.lineNumber() + " src=" + cm.sourceId());
                return true;
            }
        });
        webView.setDefaultFocusHighlightEnabled(false); // beta22：关闭 WebView 默认焦点高亮（点击后出现黄框）
        webView.setBackgroundColor(0x00000000);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        // Android 6.0+ 运行时权限：RECORD_AUDIO（麦克风拾音必需）
        // v2.3.0beta10：同时申请定位权限（ACCESS_FINE/COARSE_LOCATION）——
        //   天空随 GPS 朝向旋转依赖 LocSource；旧实现只靠 ADB appops/pm grant，
        //   ADB 未连接或授权失败时定位权限永远拿不到，车机上 GPS 航向兜底直接失效。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            java.util.ArrayList<String> need = new java.util.ArrayList<>();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.RECORD_AUDIO);
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
                need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            }
            if (!need.isEmpty()) {
                requestPermissions(need.toArray(new String[0]), REQ_AUDIO);
            }
        }

        checkSignature(); // v2.0.5：签名指纹校验（非官方签名仅警告，不阻断使用）

        // 仅 debuggable 构建开放 WebView 调试（本地开发用，release 包保持关闭）
        try {
            if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                android.webkit.WebView.setWebContentsDebuggingEnabled(true);
            }
        } catch (Throwable ignore) {
        }

        webView.loadUrl("file:///android_asset/index.html");
    }

    /**
     * v2.0.5：签名指纹校验——比对当前 APK 签名证书 SHA-256 与官方指纹；
     * 不一致说明可能被二次打包/倒卖，弹 AlertDialog 醒目提示（不阻断使用）。
     */
    private void checkSignature() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_SIGNATURES);
            Signature[] sigs = (pi != null) ? pi.signatures : null;
            if (sigs == null || sigs.length == 0) return;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            if (!OFFICIAL_SIGN_SHA256.equalsIgnoreCase(sb.toString())) {
                warnNonOfficialSignature();
            }
        } catch (Exception e) {
            Log.w(TAG, "checkSignature failed", e);
        }
    }

    private void warnNonOfficialSignature() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("安全警告")
                            .setMessage("检测到非官方签名版本，可能被二次打包倒卖，请从官方渠道 github.com/Hades-Heyds/PShow 获取")
                            .setPositiveButton("知道了", null)
                            .show();
                } catch (Exception e) {
                    Log.w(TAG, "warn dialog failed", e);
                }
            }
        });
    }

    /**
     * 沉浸全屏：隐藏系统状态栏与导航栏，进入应用自动隐藏。
     * Android 11+ 用 WindowInsetsController（BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE 允许下滑短暂显示后自动回隐）；
     * Android 10 及以下用 SYSTEM_UI_FLAG_IMMERSIVE_STICKY 兼容实现。
     */
    private void applyImmersiveMode() {
        // 车机厂商自绘顶部系统栏（车图标/里程/电量/时间）无法被标准沉浸 API 隐藏；
        // 这里退而求其次：内容延伸到系统栏后面（画满整屏）+ 状态栏透明，让应用背景铺到最顶。
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        getWindow().setStatusBarColor(0x00000000); // 状态栏透明
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        // 应用级沉浸（免 root，机制同 pygxzx）：反射小鹏私有 areaType/areaId + 布局 flag +
        // 状态栏高度安全区 padding。全部反射 try/catch 兜底，失败不影响原有功能。
        applyXpAreaImmersive();
    }

    /**
     * 小鹏车机应用级沉浸（免 root，精确对齐 pygxzx smali：
     * com/xiaopeng/pengyou/ui/MainActivity#onCreate 反编译指令流）：
     * 时序 = setContentView 之后：先取 Window 属性并显式置
     *   x=0 / y=0 / width=MATCH_PARENT(-1) / height=MATCH_PARENT(-1)，
     * 再反射 areaType="immersion"、areaId=103（均先 getField、失败再
     * getDeclaredField+setAccessible 兜底），随后 getWindow().setAttributes(lp)，
     * 最后 getDecorView().setSystemUiVisibility(0x1706)（完整隐藏组合，
     * 含 FULLSCREEN|HIDE_NAVIGATION|IMMERSIVE_STICKY，覆盖旧 1792 缺隐藏位的 bug）。
     * 注意：pygxzx 的 status_bar_height padding 是加在它自己的 mRootLayout
     * （findViewById 私有 id）上，且实测对 P7 SHOW 的 android.R.id.content
     * 加 padding 会把 WebView 下挤、露出窗口黑色背景导致黑边加重——
     * 故本实现【不再】对根布局设置任何顶部 padding，WebView 保持全屏。
     * 仅影响本应用窗口，不能隐藏全局系统栏；失败时仅打日志，不影响其它功能。
     */
    private void applyXpAreaImmersive() {
        // 1) 取 Window 属性：显式置 x/y=0、宽高=MATCH_PARENT（对齐 smali）
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.x = 0;
            lp.y = 0;
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.MATCH_PARENT;

            // 2) 反射 areaType="immersion"：getField 优先，getDeclaredField+setAccessible 兜底
            try {
                java.lang.reflect.Field fType = lp.getClass().getField("areaType");
                fType.set(lp, "immersion");
            } catch (Throwable t1) {
                try {
                    java.lang.reflect.Field fType = lp.getClass().getDeclaredField("areaType");
                    fType.setAccessible(true);
                    fType.set(lp, "immersion");
                } catch (Throwable t2) {
                    Log.w(TAG, "XPArea areaType not found: " + t2.getMessage());
                }
            }

            // 3) 反射 areaId=103：同上 fallback 链
            try {
                java.lang.reflect.Field fId = lp.getClass().getField("areaId");
                fId.setInt(lp, 103);
            } catch (Throwable t1) {
                try {
                    java.lang.reflect.Field fId = lp.getClass().getDeclaredField("areaId");
                    fId.setAccessible(true);
                    fId.setInt(lp, 103);
                } catch (Throwable t2) {
                    Log.w(TAG, "XPArea areaId not found: " + t2.getMessage());
                }
            }

            // 4) setAttributes 提交（对齐 smali：在 setContentView 之后、setSystemUiVisibility 之前）
            getWindow().setAttributes(lp);
        } catch (Throwable t) {
            Log.w(TAG, "XPArea setAttributes failed: " + t.getMessage());
        }

        // 5) setSystemUiVisibility(0x1706) = IMMERSIVE_STICKY(0x500)|FULLSCREEN(0x4)|
        //    HIDE_NAVIGATION(0x2)|LAYOUT_STABLE(0x100)|LAYOUT_FULLSCREEN(0x400)|LAYOUT_HIDE_NAVIGATION(0x200)
        //    注意：旧实现 1792(0x700) 仅含三个 LAYOUT_* 位、不含 FULLSCREEN/HIDE_NAVIGATION 真正
        //    隐藏系统栏的位，会整体覆盖 applyImmersiveMode() 已设置的隐藏 flags 导致厂商自绘状态栏
        //    重新显示；此处改为与 applyImmersiveMode() 一致的完整隐藏组合（含 IMMERSIVE_STICKY 持久隐藏）
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Throwable t) {
            Log.w(TAG, "XPArea setSystemUiVisibility failed: " + t.getMessage());
        }
    }

    private boolean isSystemNightMode(Configuration cfg) {
        try {
            Configuration c = (cfg != null) ? cfg : getResources().getConfiguration();
            return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int getMaxDisplayWidthPx() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                return getWindowManager().getMaximumWindowMetrics().getBounds().width();
            } catch (Throwable ignored) {
            }
        }
        return getResources().getDisplayMetrics().widthPixels;
    }

    private int getMaxDisplayHeightPx() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                return getWindowManager().getMaximumWindowMetrics().getBounds().height();
            } catch (Throwable ignored) {
            }
        }
        return getResources().getDisplayMetrics().heightPixels;
    }

    private int getCurrentWindowWidthPx() {
        if (rootContainer != null && rootContainer.getWidth() > 0) {
            return rootContainer.getWidth();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                return getWindowManager().getCurrentWindowMetrics().getBounds().width();
            } catch (Throwable ignored) {
            }
        }
        return getResources().getDisplayMetrics().widthPixels;
    }

    private boolean isFullScreenWindow() {
        int maxW = getMaxDisplayWidthPx();
        int curW = getCurrentWindowWidthPx();
        return maxW > 0 && curW > 0 && curW >= Math.round(maxW * 0.80f);
    }

    private int resolveStatusBarHeightPx() {
        int maxH = getMaxDisplayHeightPx();
        if (maxH > 0) {
            return Math.round(CARPLAY_STATUS_BAR_PX_1200 * (maxH / 1200f));
        }
        return CARPLAY_STATUS_BAR_PX_1200;
    }

    /**
     * 按「沉浸式状态栏」开关控制顶部 90px 独立遮罩层（不改变 rootContainer padding 或 WebView 高度）：
     * - 开，或全屏窗口：遮罩滑出隐藏、透明状态栏；
     * - 关（仅 1/3 与 2/3 分屏）：保持小鹏 areaType="immersion"（防止 WMS 自绘 #303030 灰边），
     *   顶部覆盖 90px（按 1200 屏高等比）独立遮罩（黑夜 #000000 / 白天 #FFFFFF），对齐 CarPlay 且不压扁画面。
     */
    private void applyStatusBarMode(Configuration cfg, boolean animate) {
        if (rootContainer != null && rootContainer.getPaddingTop() != 0) {
            rootContainer.setPadding(0, 0, 0, 0);
        }
        if (statusBarMask == null) return;
        boolean night = isSystemNightMode(cfg);
        boolean effectiveImmersive = immersiveStatusBar || isFullScreenWindow();
        boolean wantShow = !effectiveImmersive;
        int sbH = resolveStatusBarHeightPx();
        int barColor = night ? 0xFF000000 : 0xFFFFFFFF;

        if (sbH != currentMaskHeight) {
            ViewGroup.LayoutParams lp = statusBarMask.getLayoutParams();
            if (lp != null) {
                lp.height = sbH;
                statusBarMask.setLayoutParams(lp);
            }
            currentMaskHeight = sbH;
        }

        getWindow().setStatusBarColor(wantShow ? barColor : 0x00000000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(
                        (wantShow && !night) ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
            }
        }

        if (wantShow == lastMaskShown && (!wantShow || barColor == currentMaskColor)) {
            return;
        }

        if (wantShow) {
            if (!lastMaskShown) {
                statusBarMask.animate().cancel();
                if (maskColorAnimator != null) {
                    maskColorAnimator.cancel();
                    maskColorAnimator = null;
                }
                statusBarMask.setBackgroundColor(barColor);
                currentMaskColor = barColor;
                lastMaskShown = true;
                if (!animate) {
                    statusBarMask.setTranslationY(0f);
                    statusBarMask.setAlpha(1f);
                    statusBarMask.setVisibility(View.VISIBLE);
                } else {
                    if (statusBarMask.getVisibility() != View.VISIBLE) {
                        statusBarMask.setTranslationY(-sbH);
                        statusBarMask.setAlpha(0f);
                        statusBarMask.setVisibility(View.VISIBLE);
                    }
                    statusBarMask.animate()
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(260L)
                            .setInterpolator(new DecelerateInterpolator(1.6f))
                            .withEndAction(null)
                            .start();
                }
            } else if (barColor != currentMaskColor) {
                if (maskColorAnimator != null) {
                    maskColorAnimator.cancel();
                    maskColorAnimator = null;
                }
                if (!animate) {
                    statusBarMask.setBackgroundColor(barColor);
                    currentMaskColor = barColor;
                } else {
                    maskColorAnimator = ValueAnimator.ofArgb(currentMaskColor, barColor);
                    maskColorAnimator.setDuration(280L);
                    maskColorAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override
                        public void onAnimationUpdate(ValueAnimator animation) {
                            int c = (Integer) animation.getAnimatedValue();
                            currentMaskColor = c;
                            if (statusBarMask != null) {
                                statusBarMask.setBackgroundColor(c);
                            }
                        }
                    });
                    maskColorAnimator.start();
                }
            }
        } else {
            lastMaskShown = false;
            statusBarMask.animate().cancel();
            if (maskColorAnimator != null) {
                maskColorAnimator.cancel();
                maskColorAnimator = null;
            }
            if (!animate || statusBarMask.getVisibility() != View.VISIBLE) {
                statusBarMask.setVisibility(View.GONE);
                statusBarMask.setTranslationY(-sbH);
                statusBarMask.setAlpha(0f);
            } else {
                final int hideOffset = sbH;
                statusBarMask.animate()
                        .translationY(-hideOffset)
                        .alpha(0f)
                        .setDuration(220L)
                        .setInterpolator(new AccelerateDecelerateInterpolator())
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                if (!lastMaskShown && statusBarMask != null) {
                                    statusBarMask.setVisibility(View.GONE);
                                }
                            }
                        })
                        .start();
            }
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 焦点变化可能让系统栏重新出现，重获焦点时再次隐藏（沉浸模式标准做法）
        if (hasFocus) {
            applyImmersiveMode();
            applyStatusBarMode(null, false);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveMode();
        applyStatusBarMode(newConfig, true);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, android.content.res.Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        // 分屏进出/比例变化会让系统状态栏重新出现，重新应用沉浸式消除顶部黑边
        applyImmersiveMode();
        applyStatusBarMode(newConfig, true);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO) {
            /* 录音与定位权限同批申请（顺序不固定）：两个处理入口各自再做权限判定 */
            try {
                startMicCaptureIfPermitted();
            } catch (Throwable ignore) {
            }
            try {
                LocSource.onPermissionChanged();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 在 UI 线程创建麦克风 AudioRecord 并启动后台读取循环。
     * 权限未授予时不启动，保持基线（不伪造数据）。
     */
    private void startMicCaptureIfPermitted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "MicCapture: RECORD_AUDIO not granted, keep baseline (no fake data)");
            return;
        }
        if (micRecord != null || !captureThreadIsIdle()) {
            return; // 已在运行
        }
        try {
            int minBuf = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(MIC_BUFFER_SAMPLES * 2, minBuf);

            AudioRecord record = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MIC_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .build();

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "MicCapture: AudioRecord init failed state=" + record.getState());
                try {
                    record.release();
                } catch (Exception ignore) {
                }
                return;
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "MicCapture: startRecording failed state=" + record.getRecordingState());
                try {
                    record.release();
                } catch (Exception ignore) {
                }
                return;
            }

            micRecord = record;
            captureRunning = true;
            captureThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    micCaptureLoop();
                }
            }, "mic-capture");
            captureThread.start();
            Log.i(TAG, "MicCapture: loop started sr=" + MIC_SAMPLE_RATE
                    + " bufBytes=" + bufSize + " bins=" + BIN_COUNT);
        } catch (Exception e) {
            Log.e(TAG, "MicCapture: init failed: " + e.getMessage());
            releaseMicCapture();
        }
    }

    private boolean captureThreadIsIdle() {
        return captureThread == null || !captureThread.isAlive();
    }

    /** 后台读取循环：read PCM16 -> FFT -> 对数 64 bin -> 限频推送 window.__audioFreq */
    private void micCaptureLoop() {
        byte[] buf = new byte[MIC_BUFFER_SAMPLES * 2];
        short[] samples = new short[MIC_BUFFER_SAMPLES];
        double[] re = new double[MIC_BUFFER_SAMPLES];
        double[] im = new double[MIC_BUFFER_SAMPLES];
        while (captureRunning) {
            AudioRecord rec = micRecord;
            if (rec == null) {
                break;
            }
            int n;
            try {
                n = rec.read(buf, 0, buf.length);
            } catch (Exception e) {
                Log.e(TAG, "MicCapture: read failed: " + e.getMessage());
                break;
            }
            if (n <= 0) {
                if (!captureRunning) {
                    break;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            int cnt = Math.min(MIC_BUFFER_SAMPLES, n / 2);
            for (int i = 0; i < cnt; i++) {
                samples[i] = (short) ((buf[i * 2] & 0xFF) | (buf[i * 2 + 1] << 8)); // 小端 PCM16
            }

            float[] bins = estimateBinsLog(samples, cnt, re, im);
            // 静音判断：无有效输入推全 0 基线，不伪造数据
            boolean silence = micFrameMax < 2f;
            float[] out = new float[BIN_COUNT];
            for (int i = 0; i < BIN_COUNT; i++) {
                out[i] = silence ? 0f : bins[i];
            }
            lastBins = out;

            long now = System.currentTimeMillis();
            if (now - lastPushTime >= PUSH_INTERVAL_MS) {
                lastPushTime = now;
                pushToJs(out);
            }
        }
        Log.i(TAG, "MicCapture: capture thread exit");
    }

    /**
     * 分频段能量估算：1024 点 FFT 后按 30Hz~10kHz 对数刻度划分 64 bin，
     * 每 bin 取组内最大幅值并做 per-bin 平滑峰值归一化（binSmoothMax 随时间衰减）。
     * 复用调用方传入的 re/im 数组避免每帧分配。FFT 幅值未做 N 归一化，由归一化消化。
     */
    private float[] estimateBinsLog(short[] samples, int cnt, double[] re, double[] im) {
        int n = re.length;
        for (int i = 0; i < n; i++) {
            if (i < cnt) {
                re[i] = samples[i] / 32768.0;
                im[i] = 0.0;
            } else {
                re[i] = 0.0;
                im[i] = 0.0;
            }
        }
        fft(re, im);

        int half = n / 2; // 有效频点 0..half-1，频率分辨率 = SR / n
        double df = (double) MIC_SAMPLE_RATE / n; // Hz per FFT bin
        int lo = Math.max(1, (int) Math.floor(F_MIN / df));
        int hi = Math.min(half - 1, (int) Math.ceil(F_MAX / df));

        double logLo = Math.log(F_MIN);
        double logHi = Math.log(F_MAX);
        double step = (logHi - logLo) / BIN_COUNT;

        float[] raw = new float[BIN_COUNT];
        float frameMax = 0f;
        for (int b = 0; b < BIN_COUNT; b++) {
            double fStart = Math.exp(logLo + b * step);
            double fEnd = Math.exp(logLo + (b + 1) * step);
            int kStart = Math.max(lo, (int) Math.floor(fStart / df));
            int kEnd = Math.min(hi, (int) Math.ceil(fEnd / df));
            if (kEnd <= kStart) {
                raw[b] = 0f;
                continue;
            }
            float mag = 0f;
            for (int k = kStart; k < kEnd; k++) {
                double m = Math.sqrt(re[k] * re[k] + im[k] * im[k]);
                if (m > mag) mag = (float) m;
            }
            raw[b] = mag;
            if (mag > frameMax) frameMax = mag;
        }
        micFrameMax = frameMax; // 供静音判断

        // per-bin 平滑峰值归一化：每 bin 跟随自身近期峰值，避免低音量时柱条不可见
        float[] out = new float[BIN_COUNT];
        for (int b = 0; b < BIN_COUNT; b++) {
            float sm = binSmoothMax[b];
            binSmoothMax[b] = Math.max(raw[b], sm * 0.88f);
            float denom = binSmoothMax[b] * 1.05f + 1e-6f;
            out[b] = Math.min(1f, raw[b] / denom);
        }
        return out;
    }

    /** 迭代 radix-2 FFT（n 需为 2 的幂），原地变换 */
    private void fft(double[] re, double[] im) {
        int n = re.length;
        // bit-reversal 重排
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double tr = re[i];
                re[i] = re[j];
                re[j] = tr;
                double ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wr = Math.cos(ang);
            double wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1.0;
                double ci = 0.0;
                for (int k = 0; k < len / 2; k++) {
                    double ur = re[i + k];
                    double ui = im[i + k];
                    double vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci;
                    double vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr;
                    re[i + k] = ur + vr;
                    im[i + k] = ui + vi;
                    re[i + k + len / 2] = ur - vr;
                    im[i + k + len / 2] = ui - vi;
                    double nwr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = nwr;
                }
            }
        }
    }

    /** 在 UI 线程推送 64-bin 数组到 window.__audioFreq；无播放时推全 0 数组（保持真实链路） */
    private void pushToJs(final float[] bins) {
        final WebView wv = webView;
        if (wv == null) return;
        if (bins == null) return; // 防御：不允许推送 null，避免 JS 侧回退模拟
        final String js = "window.__audioFreq=" + binsToJson(bins) + ";";
        wv.post(new Runnable() {
            @Override
            public void run() {
                try {
                    wv.evaluateJavascript(js, null);
                } catch (Exception e) {
                    // 页面未就绪等场景忽略；JS 桥轮询可兜底
                }
            }
        });
    }

    // ====================================================================
    // 车机歌词拉取模块（IcmLab 契约移植）
    // 链路：反射 ServiceManager.getService("XuiServiceManager")
    //      -> IXUIService.transact(1) 传 "mediacenter" -> readStrongBinder 得 IMediaCenter
    //      -> IMediaCenter.transact(19) 取 title/artist；transact(53) 取 LRC 歌词
    // 后台线程每约 1 秒轮询，失败降级不崩溃（置空 binder 触发重连），
    // 通过 evaluateJavascript 推送 window.__lyricData，与频谱链路并存互不干扰。
    // ====================================================================

    /** 反射 ServiceManager.getService -> IXUIService.transact(1) -> IMediaCenter（失败返回 null） */
    private IBinder connectMediaCenter() {
        try {
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            Object xuiObj = smCls.getMethod("getService", String.class).invoke(null, XUI_SERVICE_NAME);
            if (!(xuiObj instanceof IBinder)) {
                Log.w(TAG, "Lyric: XuiServiceManager binder is not IBinder: " + xuiObj);
                return null;
            }
            IBinder xui = (IBinder) xuiObj;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_XUI);
                data.writeString("mediacenter");
                boolean ok = xui.transact(T_GET_XUI_SERVICE, data, reply, 0);
                if (!ok) {
                    Log.w(TAG, "Lyric: IXUIService.transact(1) failed");
                    return null;
                }
                reply.readException();
                return reply.readStrongBinder();
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Exception e) {
            Log.w(TAG, "Lyric: connect failed: " + e.getMessage());
            return null;
        }
    }

    /** IMediaCenter.transact(19) 读当前媒体信息，返回 [title, artist, album, albumUri, cover]；无媒体/失败返回 null。
     *  beta17：改为反射 MediaInfo.CREATOR.createFromParcel(parcel) 整体反序列化——mAlbumBmp 为可空 Bitmap，
     *  手工按字段顺序读会在该分支错位；反射失败时复位 parcel 位置回退原手工读法，不改变既有歌名/歌手行为。
     *  cover：mAlbumUri 为空时用 mAlbumBmp 转 Base64 data URI 兜底（>512KB 先缩放到 256px，仍超则 null 跳过）。 */
    private String[] fetchMediaInfo(IBinder mc) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            data.writeInt(0);
            boolean ok = mc.transact(T_GET_CURRENT_MEDIA_INFO, data, reply, 0);
            if (!ok) return null;
            reply.readException();
            if (reply.readInt() == 0) return null; // has
            final int restorePos = reply.dataPosition(); // 反射失败时复位，回退手工读
            Object info = mediaInfoFromParcel(reply);
            if (info != null) {
                String title = mediaInfoString(info, "mTitle");
                String artist = mediaInfoString(info, "mArtist");
                String album = mediaInfoString(info, "mAlbum");
                String albumUri = mediaInfoString(info, "mAlbumUri");
                if (albumUri == null || albumUri.isEmpty()) albumUri = mediaInfoStringFromExtras(info);
                // beta20：封面一律优先用 mAlbumBmp 编码成 Base64 data URI。
                //   原逻辑「有 Uri 就跳过 Bitmap」是封面空白的根因——车机给的 albumUri 多为
                //   content:// 或应用私有路径，WebView 的 <img> 无权/无法加载，表现为空框。
                //   Bitmap 为空时再尝试把 Uri 指向的图片自己解码成 Base64（用户已授权则 content:// 可读）。
                String cover = coverDataUriFrom(info);
                if (cover == null && albumUri != null && !albumUri.isEmpty()) cover = coverDataUriFromUri(albumUri);
                // beta21：反射读曲目总时长（毫秒），供前端音乐控制卡片进度条使用；未知为 -1
                long durMs = mediaDurationMs(info);
                return new String[]{title == null ? "" : title, artist == null ? "" : artist,
                        album == null ? "" : album, albumUri == null ? "" : albumUri, cover,
                        mediaInfoDebug(info), String.valueOf(durMs)};
            }
            // ---- 回退：beta16 及以前的手工按序读法（保证不崩、行为不变） ----
            try { reply.setDataPosition(restorePos); } catch (Throwable ignore) { /* 复位失败则按当前位置读 */ }
            reply.readString(); // mediaId
            String title = reply.readString();
            String album = reply.readString();
            String artist = reply.readString();
            // 后续字段（时长/位置/比特率等）不依赖，不读取
            return new String[]{title == null ? "" : title, artist == null ? "" : artist,
                    album == null ? "" : album, "", null, "refl=FAIL manual-read", "-1"};
        } catch (Exception e) {
            Log.w(TAG, "Lyric: media info failed: " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** beta17：反射 MediaInfo.CREATOR.createFromParcel(Parcel) 整体反序列化；任何异常返回 null 由调用方回退 */
    private static Object mediaInfoFromParcel(Parcel reply) {
        try {
            Class<?> cls = Class.forName(MEDIA_INFO_CLASS);
            Object creator = cls.getField("CREATOR").get(null);
            if (creator == null) return null;
            java.lang.reflect.Method m = Class.forName("android.os.Parcelable$Creator")
                    .getMethod("createFromParcel", Parcel.class);
            Object info = m.invoke(creator, reply);
            if (info == null) Log.w(TAG, "Lyric: MediaInfo.CREATOR returned null, fallback to manual read");
            return info;
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: MediaInfo reflection failed: " + t.getMessage());
            return null;
        }
    }

    /** beta17：反射读取 MediaInfo 实例字段（字段名 mXxx，可能为 private） */
    private static Object mediaInfoField(Object info, String name) {
        if (info == null) return null;
        try {
            java.lang.reflect.Field f = info.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(info);
        } catch (Throwable t) {
            return null;
        }
    }

    /** beta17：反射读取 MediaInfo 的 String 字段 */
    private static String mediaInfoString(Object info, String name) {
        Object v = mediaInfoField(info, name);
        return (v instanceof String) ? (String) v : null;
    }

    /** beta17：从 mExtras 取 picUrl（车机侧确认 extras 透传该字段），兜底扫描含 pic/cover/art/img 的 String 值 */
    private static String mediaInfoStringFromExtras(Object info) {
        Object ex = mediaInfoField(info, "mExtras");
        if (!(ex instanceof Bundle)) return null;
        Bundle b = (Bundle) ex;
        try {
            String direct = b.getString("picUrl");
            if (direct != null && !direct.isEmpty()) return direct;
            for (String key : b.keySet()) {
                if (key == null) continue;
                String lk = key.toLowerCase(Locale.US);
                if (lk.contains("pic") || lk.contains("cover") || lk.contains("art") || lk.contains("img")) {
                    Object v = b.get(key);
                    if (v instanceof String && !((String) v).isEmpty()) return (String) v;
                }
            }
        } catch (Throwable ignore) { /* extras 解析失败按无封面处理 */ }
        return null;
    }

    /** beta18：MediaInfo 全字段 dump（调试区展示，用于定位封面对应字段与类型）
     *  输出形如 refl=OK mTitle="x" mAlbumUri="" mAlbumBmp=null mExtras{keys=[a,b]}；Bitmap 显示尺寸不显示内容 */
    private static String mediaInfoDebug(Object info) {
        if (info == null) return "refl=FAIL";
        StringBuilder sb = new StringBuilder("refl=OK");
        try {
            java.lang.reflect.Field[] fs = info.getClass().getDeclaredFields();
            for (java.lang.reflect.Field f : fs) {
                f.setAccessible(true);
                String n = f.getName();
                Object v;
                try { v = f.get(info); } catch (Throwable t) { sb.append(' ').append(n).append("=<err>"); continue; }
                sb.append(' ').append(n).append('=');
                if (v == null) {
                    sb.append("null");
                } else if (v instanceof String) {
                    String s = (String) v;
                    sb.append('"').append(s.length() > 96 ? s.substring(0, 96) + "…" : s).append('"');
                } else if (v instanceof Bitmap) {
                    Bitmap b = (Bitmap) v;
                    sb.append(b.isRecycled() ? "recycled" : (b.getWidth() + "x" + b.getHeight()));
                } else if (v instanceof Bundle) {
                    Bundle bd = (Bundle) v;
                    sb.append("{");
                    try {
                        for (String k : bd.keySet()) {
                            Object ev = bd.get(k);
                            sb.append(k).append('=');
                            if (ev == null) sb.append("null");
                            else if (ev instanceof String) {
                                String s = (String) ev;
                                sb.append('"').append(s.length() > 60 ? s.substring(0, 60) + "…" : s).append('"');
                            } else sb.append(ev.getClass().getSimpleName());
                            sb.append(' ');
                        }
                    } catch (Throwable t) { sb.append("keysErr"); }
                    sb.append("}");
                } else {
                    sb.append(String.valueOf(v));
                }
            }
            // extras 单列一份，便于核对是否有 picUrl 之外的封面键
            Object ex = mediaInfoField(info, "mExtras");
            if (ex instanceof Bundle) {
                sb.append(" | extrasKeys=");
                try {
                    sb.append(((Bundle) ex).keySet());
                } catch (Throwable t) { sb.append("err"); }
            }
        } catch (Throwable t) {
            sb.append(" dumpErr:").append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }

    /** beta21：从 MediaInfo 反射取曲目总时长（毫秒）。字段名候选含 duration / totaltime / mLength，
     *  取到 Number 或纯数字字符串后按量级归一（<100000 视为秒）；读不到返回 -1。
     *  用途：前端音乐控制卡片进度条；拿不到时前端按 0% 退化，不影响其它功能。 */
    private static long mediaDurationMs(Object info) {
        if (info == null) return -1L;
        try {
            for (java.lang.reflect.Field f : info.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                String n = f.getName().toLowerCase();
                if (!(n.contains("duration") || n.contains("totaltime") || n.equals("mlength"))) continue;
                Object v;
                try { v = f.get(info); } catch (Throwable t) { continue; }
                long raw = -1L;
                if (v instanceof Number) {
                    raw = ((Number) v).longValue();
                } else if (v instanceof String) {
                    try { raw = Long.parseLong(((String) v).trim()); } catch (Throwable ignore) { continue; }
                }
                if (raw <= 0) continue;
                return raw < 100000L ? raw * 1000L : raw; // 秒 → 毫秒
            }
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: duration read failed: " + t.getMessage());
        }
        return -1L;
    }

    /** beta17：mAlbumBmp → Base64 data URI，按 generationId 缓存，避免每秒重复编码 */
    private String coverDataUriFrom(Object info) {
        Object bmpObj = mediaInfoField(info, "mAlbumBmp");
        if (!(bmpObj instanceof Bitmap)) return null;
        final Bitmap bmp = (Bitmap) bmpObj;
        try {
            if (bmp.isRecycled()) return null;
            int gen = bmp.getGenerationId();
            if (gen == lastCoverGenId && lastCoverDataUri != null) return lastCoverDataUri;
            String uri = bitmapToDataUri(bmp);
            lastCoverGenId = gen;
            lastCoverDataUri = uri;
            return uri;
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: cover encode failed: " + t.getMessage());
            return null;
        }
    }

    /** beta20：albumUri 兜底——content:// / file:// / 绝对路径 自行解码成 Base64 data URI
     *  （http(s) 直接原样交前端 <img> 加载）。同一 Uri 结果缓存，避免每秒重复解码。 */
    private String lastCoverUriStr = null;
    private String lastCoverUriData = null;
    private String coverDataUriFromUri(String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) return null;
        if (uriStr.equals(lastCoverUriStr)) return lastCoverUriData;
        String out = null;
        java.io.InputStream is = null;
        try {
            if (uriStr.startsWith("http://") || uriStr.startsWith("https://") || uriStr.startsWith("data:")) {
                out = uriStr; // 前端可自行加载，原样返回
            } else {
                if (uriStr.startsWith("content://")) {
                    is = getContentResolver().openInputStream(Uri.parse(uriStr));
                } else if (uriStr.startsWith("file://")) {
                    is = new java.io.FileInputStream(new java.io.File(Uri.parse(uriStr).getPath()));
                } else if (uriStr.startsWith("/")) {
                    is = new java.io.FileInputStream(new java.io.File(uriStr));
                }
                if (is != null) {
                    Bitmap bmp = BitmapFactory.decodeStream(is);
                    if (bmp != null) {
                        out = bitmapToDataUri(bmp);
                        bmp.recycle();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: cover from uri failed: " + t.getMessage());
            out = null;
        } finally {
            try { if (is != null) is.close(); } catch (Throwable ignore) { /* 关闭失败忽略 */ }
        }
        lastCoverUriStr = uriStr;
        lastCoverUriData = out;
        return out;
    }

    /** beta17：Bitmap → JPEG Base64 data URI；超过 512KB 先缩放到最长边 256px，仍超则返回 null（跳过不推） */
    private static String bitmapToDataUri(Bitmap bmp) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos);
            byte[] bytes = bos.toByteArray();
            if (bytes.length > COVER_MAX_BYTES) {
                int w = Math.max(1, bmp.getWidth());
                int h = Math.max(1, bmp.getHeight());
                float scale = Math.min(1f, (float) COVER_SCALE_MAX / (float) Math.max(w, h));
                int nw = Math.max(1, Math.round(w * scale));
                int nh = Math.max(1, Math.round(h * scale));
                Bitmap small = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                ByteArrayOutputStream bos2 = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 70, bos2);
                if (small != bmp) small.recycle();
                bytes = bos2.toByteArray();
                if (bytes.length > COVER_MAX_BYTES) {
                    Log.w(TAG, "Lyric: cover too large (" + bytes.length + "B), skip");
                    return null;
                }
            }
            return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: bitmapToDataUri failed: " + t.getMessage());
            return null;
        }
    }

    /** beta17：取/续连 IMediaCenter binder（供 JS 桥的控制调用，binder 失效时重连一次） */
    private synchronized IBinder obtainMediaCenterBinder() {
        try {
            IBinder mc = mediaCenterBinder;
            if (mc != null && mc.isBinderAlive()) return mc;
            mc = connectMediaCenter();
            mediaCenterBinder = mc;
            return mc;
        } catch (Throwable t) {
            Log.w(TAG, "Lyric: obtain binder failed: " + t.getMessage());
            return null;
        }
    }

    /** beta17：IMediaCenter.transact(16) playbackControl(int cmd, int, int) → int；返回 JSON 字符串，不抛异常 */
    private String playbackControlInternal(int cmd, int extra) {
        IBinder mc = obtainMediaCenterBinder();
        if (mc == null) return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":\"binder missing\"}";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            data.writeInt(cmd);
            data.writeInt(extra);
            data.writeInt(0);
            boolean ok = mc.transact(T_PLAYBACK_CONTROL, data, reply, 0);
            if (!ok) return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":\"transact false\"}";
            reply.readException();
            int ret = reply.dataAvail() >= 4 ? reply.readInt() : Integer.MIN_VALUE;
            Log.i(TAG, "Media: playbackControl cmd=" + cmd + " extra=" + extra + " ret=" + ret);
            return "{\"ok\":true,\"cmd\":" + cmd + ",\"extra\":" + extra + ",\"ret\":" + ret + "}";
        } catch (Throwable t) {
            Log.w(TAG, "Media: playbackControl failed: " + t.getMessage());
            return "{\"ok\":false,\"cmd\":" + cmd + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** beta17：AVRCP 备用通道 transact(37/38/39/40 = play/pause/next/prev，无参)；返回 JSON 字符串 */
    private String avrcpInternal(int code) {
        IBinder mc = obtainMediaCenterBinder();
        if (mc == null) return "{\"ok\":false,\"avrcp\":" + code + ",\"msg\":\"binder missing\"}";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            boolean ok = mc.transact(code, data, reply, 0);
            if (!ok) return "{\"ok\":false,\"avrcp\":" + code + ",\"msg\":\"transact false\"}";
            reply.readException();
            int ret = reply.dataAvail() >= 4 ? reply.readInt() : Integer.MIN_VALUE;
            Log.i(TAG, "Media: avrcp code=" + code + " ret=" + ret);
            return "{\"ok\":true,\"avrcp\":" + code + ",\"ret\":" + ret + "}";
        } catch (Throwable t) {
            Log.w(TAG, "Media: avrcp failed: " + t.getMessage());
            return "{\"ok\":false,\"avrcp\":" + code + ",\"msg\":" + jsString(String.valueOf(t.getMessage())) + "}";
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** IMediaCenter.transact(53) 读歌词。出参：readInt(has)+readString×6+readBundle；第2=歌名、第5=type"lrc"、第6=歌词内容 */
    private String fetchLyric(IBinder mc) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            data.writeInt(0);
            boolean ok = mc.transact(T_GET_CURRENT_LYRIC_INFO, data, reply, 0);
            if (!ok) return null;
            reply.readException();
            if (reply.readInt() == 0) return null; // has
            reply.readString(); // 占位
            reply.readString(); // 歌名（song）
            reply.readString(); // 占位
            reply.readString(); // 占位
            String type = reply.readString(); // type，期望 "lrc"
            String lyric = reply.readString(); // 歌词内容
            reply.readBundle(); // 扩展字段，不依赖
            if (lyric == null) return null;
            // 仅接受 lrc 类型；其他类型（如无歌词）按无歌词处理
            if (type != null && !type.isEmpty() && !"lrc".equalsIgnoreCase(type)) return null;
            return lyric;
        } catch (Exception e) {
            Log.w(TAG, "Lyric: fetch lyric failed: " + e.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** beta26：transact(20) 返回数组索引 1 = 当前曲目总时长（秒），
     *  作为 MediaInfo 反射取不到 duration 时的总时长兜底（进度条依赖 pos/dur） */
    private volatile long lastDurFromPositionMs = -1L;

    /** IMediaCenter.transact(20) 读当前播放位置。出参：readInt(n)+readLong×n；
     *  真机实测（2026-10-15 车机日志）：数组为 [当前曲目播放秒数, 当前曲目总时长秒数]——
     *  索引 0 播放中每秒+1、暂停冻结、拖动进度条跳变、切歌重置为 1；索引 1 仅在切歌时变化。
     *  修正：取索引 0 并乘 1000 转毫秒返回（此前盲取最大非负值拿到的是总时长、且单位秒被前端当毫秒，
     *  本地时钟被拉到 0.0x 秒位置，歌词永远卡在开头）。全部无效返回 -1；打印原始数组便于核对。 */
    private long fetchPosition(IBinder mc) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            data.writeInt(0);
            boolean ok = mc.transact(T_GET_CURRENT_POSITION, data, reply, 0);
            if (!ok) return -1;
            reply.readException();
            int n = reply.readInt();
            if (n <= 0) return -1;
            long[] vals = new long[n];
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < n; i++) {
                vals[i] = reply.readLong();
                if (i > 0) sb.append(',');
                sb.append(vals[i]);
            }
            sb.append(']');
            long posMs = -1;
            if (n >= 1 && vals[0] >= 0) posMs = vals[0] * 1000L; // 索引 0 = 当前播放秒数 → 毫秒
            // beta26：索引 1 = 当前曲目总时长（秒）→ 毫秒，供进度条分母兜底；
            // 切歌瞬间（pos 回到 0~3 秒）而索引 1 无有效值时不沿用旧曲时长
            if (n >= 2) {
                if (vals[1] > 0) lastDurFromPositionMs = vals[1] * 1000L;
                else if (vals[0] >= 0 && vals[0] <= 3) lastDurFromPositionMs = -1L;
            }
            Log.i(TAG, "Lyric: position array " + sb + " -> posMs=" + posMs + " durMs=" + lastDurFromPositionMs);
            return posMs;
        } catch (Exception e) {
            Log.w(TAG, "Lyric: fetch position failed: " + e.getMessage());
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** IMediaCenter.transact(18) 读当前播放状态。出参：readInt(status)；
     *  契约仅标注返回 int status，取值语义未定义；这里透传原始值给前端并打日志，
     *  真机 logcat 可核对（adb logcat -s P7SHOW:V *:S，关键字 Lyric: play status）。失败返回 -1。 */
    private int fetchPlayStatus(IBinder mc) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_MC);
            data.writeInt(0);
            boolean ok = mc.transact(T_GET_CURRENT_PLAY_STATUS, data, reply, 0);
            if (!ok) return -1;
            reply.readException();
            int status = reply.readInt();
            Log.i(TAG, "Lyric: play status=" + status);
            return status;
        } catch (Exception e) {
            Log.w(TAG, "Lyric: fetch play status failed: " + e.getMessage());
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** 后台轮询循环（v2.2.0 重构）：
     *  主通道 MediaSession（MediaSessionManager.getActiveSessions，需通知使用权凭证）→
     *  失败（无会话/无授权/无内容）时退化到 XuiService 私有 binder 兜底通道。 */
    private void lyricPollLoop() {
        while (lyricRunning) {
            boolean handled = false;
            try {
                handled = pollMediaSessionAndPush();
            } catch (Throwable t) {
                Log.w(TAG, "Lyric: media session channel error: " + t.getMessage());
            }
            if (!handled) {
                try {
                    pollXuiAndPush();
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    Log.w(TAG, "Lyric: xui poll loop error: " + e.getMessage());
                    mediaCenterBinder = null; // 重置连接，下轮重连
                    try {
                        Thread.sleep(LYRIC_RECONNECT_DELAY_MS);
                    } catch (InterruptedException ie2) {
                        break;
                    }
                }
            }
            try {
                Thread.sleep(LYRIC_POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                break;
            }
        }
        Log.i(TAG, "Lyric: poll thread exit");
    }

    /** 通道一（主）：MediaSession 采集 + 换行去重下发 + 15s 心跳。
     *  @return true 表示本拍由主通道处理完毕，无需再跑 Xui 兜底 */
    private boolean pollMediaSessionAndPush() {
        if (!P7NotificationListener.isEnabled(this)) {
            // 通知使用权是 getActiveSessions 的硬凭证（文档 §9.5 纪律 6），没有就只能回落 XuiService
            long now = SystemClock.elapsedRealtime();
            if (now - lastNotifWarnAt > LYRIC_WARN_THROTTLE_MS) {
                lastNotifWarnAt = now;
                Log.w(TAG, "Lyric/MS: notification access not granted, fallback to XuiService; "
                        + "please enable Settings > Notification access for P7 SHOW");
            }
            return false;
        }
        boolean ok = msLyric.poll(this, P7NotificationListener.component(this));
        // v2.2.0：通道状态变化才打日志（400ms 一拍，不能每拍都打），真机上可一眼看出主通道是否接管
        if (ok != lastMsOk) {
            lastMsOk = ok;
            if (ok) {
                Log.i(TAG, "Lyric/MS: channel active title=" + msLyric.title + " cur=" + msLyric.cur
                        + " pos=" + msLyric.posMs + " playing=" + (msLyric.playing ? 1 : 0)
                        + " hasLyric=" + (msLyric.rawLyric != null && msLyric.rawLyric.length() > 0 ? 1 : 0));
            } else {
                Log.w(TAG, "Lyric/MS: channel lost err=" + msLyric.lastErr);
            }
        }
        if (!ok) {
            // 采集失败：清掉本地有效性并让前端"无内容即不显示"，但保留兜底通道继续尝试
            if (!msLyric.fresh() && lastMsPushKey.length() > 0) {
                msLyric.invalidate();
                pushLyricEmpty("mediaSession:" + (msLyric.lastErr == null ? "invalid" : msLyric.lastErr));
            }
            return false;
        }
        String coverKey = (msLyric.albumArt == null) ? "0" : String.valueOf(msLyric.albumArt.getGenerationId());
        // beta26：总时长兜底（部分播放器不上报 METADATA_KEY_DURATION，回落到 transact(20) 索引 1 的值）
        long msDurMs = msLyric.durMs > 0 ? msLyric.durMs : lastDurFromPositionMs;
        String key = msLyric.cur + "\u0001" + msLyric.next + "\u0001" + (msLyric.playing ? "1" : "0")
                + "\u0001" + msLyric.title + "\u0001" + msLyric.artist + "\u0001" + msDurMs
                + "\u0001" + coverKey;
        long nowMs = SystemClock.elapsedRealtime();
        boolean changed = !key.equals(lastMsPushKey);
        boolean heartbeat = (nowMs - lastMsPushAt) >= LYRIC_HEARTBEAT_MS;
        if (changed || heartbeat) {
            lastMsPushKey = key;
            lastMsPushAt = nowMs;
            String cover = coverDataUriFromMsBitmap(msLyric.albumArt);
            // status 语义沿用前端既有约定：0=播放中、1=暂停/非播放
            pushLyricToJs(msLyric.title, msLyric.artist, msLyric.rawLyric, msLyric.posMs,
                    msLyric.playing ? 0 : 1, msLyric.album, msLyric.albumUri, cover, msDurMs,
                    msLyricDebug(), msLyric.cur, msLyric.next, msLyric.fresh(), "mediaSession", msLyric.progress);
        }
        // 浮窗歌词与主通道同源，避免两套解析口径不一致
        floatWindowSetLyric(msLyric.title, msLyric.cur, msLyric.next);
        return true;
    }

    /** 通道二（兜底）：原 XuiServiceManager -> IXUIService -> IMediaCenter 私有 binder 链路，逻辑保持不变 */
    private void pollXuiAndPush() throws InterruptedException {
        if (mediaCenterBinder == null) {
            mediaCenterBinder = connectMediaCenter();
            if (mediaCenterBinder == null) {
                Thread.sleep(LYRIC_RECONNECT_DELAY_MS);
                return;
            }
        }
        IBinder mc = mediaCenterBinder;
        String[] media = fetchMediaInfo(mc);
        String song = (media != null) ? media[0] : "";
        String artist = (media != null) ? media[1] : "";
        String album = (media != null && media.length > 2 && media[2] != null) ? media[2] : "";
        String albumUri = (media != null && media.length > 3 && media[3] != null) ? media[3] : "";
        String cover = (media != null && media.length > 4) ? media[4] : null;
        // beta18：MediaInfo 全字段 dump（调试区展示），无媒体时提示
        String dbg = (media != null && media.length > 5 && media[5] != null) ? media[5]
                : (media == null ? "mediaInfo=null" : "refl=n/a");
        String lyric = fetchLyric(mc);
        long pos = fetchPosition(mc); // 当前播放位置（毫秒），失败为 -1
        int status = fetchPlayStatus(mc); // 播放状态（transact(18) 原始值），失败为 -1
        // beta53：浮窗歌词（当前行 + 下一行）每轮对齐一次，不受下方 JS 推送去重条件影响
        updateFloatLyric(song, lyric, pos); // beta57：同时推送歌名到浮窗首行
        // beta21：曲目总时长（毫秒），供音乐控制卡片进度条使用；无则 -1
        long durMs = -1L;
        if (media != null && media.length > 6 && media[6] != null) {
            try { durMs = Long.parseLong(media[6].trim()); } catch (Throwable ignore) { durMs = -1L; }
        }
        // beta26：MediaInfo 反射拿不到 duration 时，用 transact(20) 数组索引 1 的总时长兜底
        if (durMs <= 0 && lastDurFromPositionMs > 0) durMs = lastDurFromPositionMs;

        // 去重：歌词内容变化、播放位置漂移 >=1s、距上次推送 >=1s（暂停时 pos 不变也 1s 兜底对齐）、或播放状态变化（暂停/恢复立即推送）时推送
        // 按车机实况每秒推送，兼顾拖进度条响应；beta17：专辑/封面变化也触发推送（封面只取长度参与比较，避免大字符串比较开销）
        String key = song + "\u0001" + artist + "\u0001" + (lyric == null ? "" : lyric)
                + "\u0001" + album + "\u0001" + albumUri + "\u0001" + (cover == null ? "" : String.valueOf(cover.length()))
                + "\u0001" + durMs // beta21：时长变化（切歌）也触发推送
                + "\u0001" + dbg; // beta18：dump 变化也触发推送
        boolean lyricChanged = !key.equals(lastLyricKey);
        long nowMs = System.currentTimeMillis();
        boolean posDrifted = (pos >= 0) && (Math.abs(pos - lastLyricPos) >= 1000L);
        boolean timeElapsed = (pos >= 0) && (nowMs - lastLyricPushMs >= 1000L);
        boolean statusChanged = (status >= 0) && (status != lastPlayStatus);
        if (lyricChanged || posDrifted || timeElapsed || statusChanged) {
            lastLyricKey = key;
            lastLyricPos = pos;
            if (status >= 0) lastPlayStatus = status;
            lastLyricPushMs = nowMs;
            String cur = null, next = null;
            if (lyric != null && pos >= 0) {
                ensureFloatLrcParsed(lyric);
                int idx = -1;
                for (int i = 0; i < floatLrcTimes.length; i++) {
                    if (floatLrcTimes[i] >= 0 && floatLrcTimes[i] <= pos + MediaSessionLyric.LEAD_MS) idx = i;
                    else if (floatLrcTimes[i] > pos + MediaSessionLyric.LEAD_MS) break;
                }
                if (idx >= 0) {
                    cur = floatLrcTexts[idx];
                    for (int j = idx + 1; j < floatLrcTexts.length; j++) {
                        if (floatLrcTexts[j].length() > 0) { next = floatLrcTexts[j]; break; }
                    }
                } else {
                    cur = "";
                    next = "";
                }
            }
            pushLyricToJs(song, artist, lyric, pos, status, album, albumUri, cover, durMs, dbg,
                    cur, next, pos >= 0, "xui", -1.0d);
        }
    }

    /** MediaSession 通道的诊断串（进前端调试区，替代 beta18 的 MediaInfo dump） */
    private String msLyricDebug() {
        StringBuilder sb = new StringBuilder("ms:beat=");
        sb.append(LYRIC_POLL_INTERVAL_MS).append("ms fresh=").append(msLyric.fresh() ? 1 : 0);
        sb.append(" playing=").append(msLyric.playing ? 1 : 0);
        sb.append(" pos=").append(msLyric.posMs);
        if (msLyric.lastErr != null) sb.append(" err=").append(msLyric.lastErr);
        return sb.toString();
    }

    /** 通道彻底失效时的空包下发（cur 为空 → 前端立即隐藏歌词，不做"卡在最后一句"的错觉） */
    private void pushLyricEmpty(String dbg) {
        if (lastMsPushKey.length() == 0) return;
        lastMsPushKey = "";
        lastMsPushAt = SystemClock.elapsedRealtime();
        pushLyricToJs("", "", null, -1L, -1, "", "", null, -1L, dbg, "", "", false, "none", -1.0d);
        floatWindowSetLyric("", "", "");
    }

    /** MediaSession 封面 Bitmap → Base64 data URI（按 generationId 缓存，避免每拍重复编码） */
    private String coverDataUriFromMsBitmap(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return null;
        try {
            int gen = bmp.getGenerationId();
            if (gen == lastMsCoverGen && lastMsCoverUri != null) return lastMsCoverUri;
            String uri = bitmapToDataUri(bmp);
            lastMsCoverGen = gen;
            lastMsCoverUri = uri;
            return uri;
        } catch (Throwable t) {
            Log.w(TAG, "Lyric/MS: cover encode failed: " + t.getMessage());
            return null;
        }
    }

    /** MediaSession 通道已经把当前行/下一行算好（含 800ms 前视），浮窗直接复用，保证两处口径一致 */
    private void floatWindowSetLyric(String song, String cur, String next) {
        if (floatWindow == null) return;
        floatWindow.setSongTitle(song == null ? "" : song);
        if (!floatWindow.isShown()) return;
        floatWindow.setLyric(cur == null ? "" : cur, next == null ? "" : next);
    }

    /** 启动歌词轮询线程（幂等） */
    private void startLyricPolling() {
        if (lyricRunning) return;
        lyricRunning = true;
        lyricThread = new Thread(new Runnable() {
            @Override
            public void run() {
                lyricPollLoop();
            }
        }, "lyric-poll");
        lyricThread.start();
    }

    /** 停止歌词轮询线程（onPause / onDestroy） */
    private void stopLyricPolling() {
        lyricRunning = false;
        if (lyricThread != null) {
            try {
                lyricThread.interrupt();
            } catch (Exception ignore) { /* ignore */ }
            lyricThread = null;
        }
        mediaCenterBinder = null;
    }

    /** UI 线程推送 window.__lyricData = {song, artist, lyric, pos, status, album, albumUri, cover, dur, ts}；
     *  beta17 新增 album/albumUri/cover（cover 为 Base64 data URI 或 null），原有字段与语义完全不变，前端旧逻辑不受影响。
     *  beta21 新增 dur（曲目总时长毫秒，未知 -1），供音乐控制卡片进度条使用。
     *  v2.2.0 新增 cur/next/fresh/src/progress（文档 §9.5）：原生侧已按 800ms 前视选好行，前端可直接用；
     *  fresh=false 时前端必须按"无歌词"处理（15 秒有效期，cur 为空即不显示）；src 标识数据来源（mediaSession/xui/none）。
     *  无歌词时 lyric 为 null（前端显示占位）；pos 为毫秒播放位置，无则 -1；status 为播放状态原始值，无则 -1 */
    private void pushLyricToJs(final String song, final String artist, final String lyric, final long pos, final int status,
                               final String album, final String albumUri, final String cover, final long durMs, final String dbg,
                               final String cur, final String next, final boolean fresh, final String src,
                               final double progress) {
        final WebView wv = webView;
        if (wv == null) return;
        final String js = "window.__lyricData={song:" + jsString(song == null ? "" : song)
                + ",artist:" + jsString(artist == null ? "" : artist)
                + ",lyric:" + (lyric == null ? "null" : jsString(lyric))
                + ",pos:" + pos
                + ",status:" + status
                + ",album:" + jsString(album == null ? "" : album)
                + ",albumUri:" + jsString(albumUri == null ? "" : albumUri)
                + ",cover:" + (cover == null ? "null" : jsString(cover))
                + ",dur:" + durMs // beta21：曲目总时长（毫秒），-1 未知
                + ",cur:" + jsString(cur == null ? "" : cur)      // v2.2.0：原生已选定的当前行（含 800ms 前视）
                + ",next:" + jsString(next == null ? "" : next)    // v2.2.0：下一行
                + ",fresh:" + (fresh ? "true" : "false")           // v2.2.0：15 秒有效期标志
                + ",src:" + jsString(src == null ? "" : src)       // v2.2.0：数据来源
                + ",progress:" + (progress < 0 ? "-1" : String.format(Locale.US, "%.3f", progress)) // v2.2.0：0~1，-1 未知
                + ",dbg:" + jsString(dbg == null ? "" : dbg)
                + ",ts:" + System.currentTimeMillis() + "};";
        wv.post(new Runnable() {
            @Override
            public void run() {
                try {
                    wv.evaluateJavascript(js, null);
                } catch (Exception e) {
                    // 页面未就绪等场景忽略
                }
            }
        });
    }

    /** JS 字符串转义：反斜杠/引号/换行/回车/Tab/控制字符 */
    private static String jsString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20) {
                sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
        // 恢复采集（onPause 已停读释放；权限已授予则重建）
        startMicCaptureIfPermitted();
        // 恢复车机歌词轮询
        startLyricPolling();
    }

    @Override
    protected void onPause() {
        stopMicCaptureReadLoop(); // 停止后台读取并释放 AudioRecord
        stopLyricPolling();       // 停止歌词轮询
        if (webView != null) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityForeground = true;
        hideFloatWindow(); // 回到前台：收起浮窗
        /* v2.3.0beta10：移除 LinkSession.onForeground()。
         * 旧逻辑每次前台都会下发 p7setup.sh s（整链路：同时拉起 SR + 小地图），既违反 R2
         * （地图/SR 开关必须独立），又会在用户没点「仪表 SR」开关时擅自拉起仪表进程；
         * 仪表侧 SR 只应由设置页开关 / 立即拉起 / App 侧「开机拉起」开关显式触发。 */
    }

    @Override
    protected void onStop() {
        activityForeground = false;
        /* v2.3.0beta10：移除 LinkSession.onBackground()。
         * 旧逻辑退后台就下发 p7setup.sh t（整链路停止），App 切到后台（含浮窗场景）SR 被直接停掉，
         * 再回来时靠前台 s 重启，表现为「SR 时有时无 / 帧率忽高忽低」，且与看门狗互相打架。
         * SR 的启停只由设置页开关（t1）与清除流程控制。 */
        // beta35：退到后台 → 屏幕右上角显示浮窗（名称 + 电量条），点击浮窗把 P7 SHOW 拉回前台
        showFloatWindow();
        super.onStop();
    }

    // ================= v2.0.7-beta35：后台悬浮窗 =================

    /** 显示浮窗：有权限直接显示（同时把歌词轮询拉起来供浮窗取词）；无权限先异步要权限，拿到后若仍在后台则补显示 */
    private void showFloatWindow() {
        if (floatWindow == null) return;
        if (!floatWindow.isEnabled()) return; // v2.0.9：设置页「退出前台浮窗」关闭时，退到后台不显示浮窗
        if (floatWindow.show()) {
            // beta53：浮窗要显示歌词，onPause 已停掉的歌词轮询在这里恢复（后台继续按 1s 轮询）
            startLyricPolling();
            return;
        }
        if (!P7FloatWindow.canDraw(this)) {
            requestOverlayPermissionAsync(true); // 后台显示失败才允许跳系统授权页兜底
        }
    }

    private void hideFloatWindow() {
        if (floatWindow != null) floatWindow.hide();
    }

    /** beta53：按当前播放位置把「当前行 + 下一行」推给浮窗（歌词轮询线程调用，内部切主线程）
     *  beta57：同时把歌名推给浮窗首行（原自定义名称改为显示歌名） */
    private void updateFloatLyric(String song, String lyric, long pos) {
        if (floatWindow == null) return;
        floatWindow.setSongTitle(song); // 先同步歌名（浮窗未 show 时仅缓存字段，show 后 refresh 生效）
        if (!floatWindow.isShown()) return;
        String cur = "", next = "";
        if (lyric != null && pos >= 0 && lyric.length() > 0) {
            ensureFloatLrcParsed(lyric);
            int idx = -1;
            long limit = pos + MediaSessionLyric.LEAD_MS; // v2.2.0：与主通道统一前视 800ms，避免浮窗与 3D 歌词差一句
            for (int i = 0; i < floatLrcTimes.length; i++) {
                if (floatLrcTimes[i] >= 0 && floatLrcTimes[i] <= limit) idx = i;
                else if (floatLrcTimes[i] > limit) break;
            }
            if (idx >= 0) {
                cur = floatLrcTexts[idx];
                for (int j = idx + 1; j < floatLrcTexts.length; j++) {
                    if (floatLrcTexts[j].length() > 0) { next = floatLrcTexts[j]; break; }
                }
            }
        }
        floatWindow.setLyric(cur, next);
    }

    /** beta53：解析并缓存 LRC（与前端 parseLrc 同口径：支持 [mm:ss]/[mm:ss.xx]/[mm:ss:xx]，多标签展开，元信息行跳过） */
    private void ensureFloatLrcParsed(String lyric) {
        if (lyric.equals(floatLrcRaw)) return;
        floatLrcRaw = lyric;
        try {
            java.util.ArrayList<long[]> times = new java.util.ArrayList<long[]>();
            java.util.ArrayList<String> texts = new java.util.ArrayList<String>();
            java.util.regex.Pattern tag = java.util.regex.Pattern.compile("\\[(\\d{1,2}):(\\d{1,3})(?:[.:](\\d{1,3}))?\\]");
            String[] lines = lyric.split("\r?\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.length() == 0) continue;
                Matcher m = tag.matcher(line);
                int tagCount = 0, lastEnd = 0;
                long firstT = -1;
                while (m.find()) {
                    int min = Integer.parseInt(m.group(1));
                    int sec = Integer.parseInt(m.group(2));
                    String frac = m.group(3);
                    long t;
                    if (frac != null) {
                        int f = Integer.parseInt(frac);
                        t = min * 60000L + sec * 1000L + (frac.length() == 2 ? f * 10L : f);
                    } else {
                        t = min * 60000L + sec * 1000L;
                    }
                    if (tagCount == 0) firstT = t;
                    tagCount++;
                    lastEnd = m.end();
                }
                String text = line.substring(lastEnd).trim();
                if (tagCount > 0) {
                    if (text.matches("^[a-zA-Z]{2}:.*")) continue; // [ti:][ar:][al:][by:] 元信息行
                    times.add(new long[]{firstT});
                    texts.add(text);
                } else {
                    times.add(new long[]{-1L}); // 无时间标签行：作为普通文本
                    texts.add(text);
                }
            }
            // 按时间排序（-1 的行排在最前，与前端一致）
            int n = times.size();
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            final long[] tArr = new long[n];
            for (int i = 0; i < n; i++) tArr[i] = times.get(i)[0];
            java.util.Arrays.sort(order, new java.util.Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    return Long.compare(tArr[a], tArr[b]);
                }
            });
            long[] ts = new long[n];
            String[] tx = new String[n];
            for (int i = 0; i < n; i++) {
                ts[i] = tArr[order[i]];
                tx[i] = texts.get(order[i]);
            }
            floatLrcTimes = ts;
            floatLrcTexts = tx;
        } catch (Throwable t) {
            Log.w(TAG, "Float: parse lrc failed: " + t);
            floatLrcTimes = new long[0];
            floatLrcTexts = new String[0];
        }
    }

    /**
     * beta35：检测悬浮窗权限。已授予直接返回；缺权限时先在子线程用 ADB（adbd = shell UID）
     * 执行 appops 把 SYSTEM_ALERT_WINDOW 置为 allow，仍失败才退到系统授权页。
     * 调用点：① 启动后 3s 自动检测 ② 每次 ADB 连接成功 ③ 退后台发现无权限时。
     */
    private void requestOverlayPermissionAsync() {
        requestOverlayPermissionAsync(false);
    }

    /**
     * @param settingsFallback ADB 授权失败时是否跳系统授权页。
     *        启动检测 / ADB 刚连上的场景传 false（不打扰用户），退后台真正要显示浮窗时传 true（有兜底可用）。
     */
    private void requestOverlayPermissionAsync(final boolean settingsFallback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (P7FloatWindow.canDraw(this)) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean ok = grantOverlayViaAdb();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        boolean can = P7FloatWindow.canDraw(MainActivity.this);
                        Log.i(TAG, "Overlay: adbGrant=" + ok + " canDraw=" + can);
                        if (can) {
                            // 权限刚到手且应用在后台 → 立刻补显示浮窗
                            if (!activityForeground) showFloatWindow();
                        } else if (settingsFallback) {
                            requestOverlayInSettings();
                        }
                    }
                });
            }
        }, "overlay-perm").start();
    }

    /** 用内置 AdbClient 走 ADB shell 身份授权；车机 adbd 已连接时可用（appops 需要 shell/adb 权限） */
    private boolean grantOverlayViaAdb() {
        if (adbClient == null || !adbClient.isConnected()) return false;
        String pkg = getPackageName();
        // 车机 Android 版本差异：老版本只认 appops，新版本 cmd appops 更稳，两条都试
        String[] cmds = new String[]{
                "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",
                "cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",
                "appops set " + pkg + " android:system_alert_window allow"
        };
        for (String cmd : cmds) {
            if (P7FloatWindow.canDraw(this)) return true;
            try {
                String r = adbClient.execShell(cmd);
                Log.i(TAG, "Overlay: adb [" + cmd + "] -> " + r);
            } catch (Throwable t) {
                Log.w(TAG, "Overlay: adb exec failed: " + t);
            }
        }
        return P7FloatWindow.canDraw(this);
    }

    /** 兜底：跳系统「显示在其他应用上层」授权页（ADB 授权失败时由用户手动点开） */
    private void requestOverlayInSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(TAG, "Overlay: open system overlay permission page");
        } catch (Throwable t) {
            Log.w(TAG, "Overlay: open settings failed: " + t);
        }
    }

    @Override
    protected void onDestroy() {
        if (maskColorAnimator != null) {
            try { maskColorAnimator.cancel(); } catch (Throwable ignore) { }
            maskColorAnimator = null;
        }
        if (statusBarMask != null) {
            try { statusBarMask.animate().cancel(); } catch (Throwable ignore) { }
        }
        releaseMicCapture();
        stopLyricPolling();
        // v1.0 §7：释放会话状态机定时器（只清本地计时，不发 RPC；仪表侧已由 onStop 的 stop 收尾）
        try {
            LinkSession.shutdown();
        } catch (Throwable t) {
            Log.w(TAG, "LinkSession.shutdown failed: " + t);
        }
        // v2.2.9-beta1：停止小地图抓帧循环，避免 Activity 销毁后线程继续阻塞在 30510 上
        if (minimapBridge != null) {
            try {
                minimapBridge.stopHealWatch(); // v2 必改 2：退出时停掉自愈巡检，避免残留 30510 轮询
                minimapBridge.stop();
            } catch (Throwable t) {
                Log.w(TAG, "minimapBridge.stop failed: " + t);
            }
            minimapBridge = null;
        }
        /* v2.3.0beta12：释放常驻取数三件，避免 Activity 销毁后服务端线程/客户端连接/车机侧脚本残留 */
        try { if (navStreamDeployer != null) navStreamDeployer.stop(); } catch (Throwable ignore) { }
        try { if (carProbeDeployer != null) carProbeDeployer.stop(); } catch (Throwable ignore) { }
        try { if (carProbeClient != null) carProbeClient.stop(); } catch (Throwable ignore) { }
        try { if (navStreamServer != null) navStreamServer.stop(); } catch (Throwable ignore) { }
        navStreamDeployer = null;
        carProbeDeployer = null;
        carProbeClient = null;
        navStreamServer = null;
        if (adbClient != null) adbClient.disconnect(); // v1.40：断开 ADB 连接
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
        }
        super.onDestroy();
    }

    /** 停止后台读取并释放 AudioRecord（onPause / onDestroy 共用） */
    private void stopMicCaptureReadLoop() {
        captureRunning = false;
        if (captureThread != null) {
            try {
                captureThread.join(300);
            } catch (InterruptedException e) { /* ignore */ }
            captureThread = null;
        }
        if (micRecord != null) {
            try {
                micRecord.stop();
            } catch (Exception e) { /* ignore */ }
            try {
                micRecord.release();
            } catch (Exception e) { /* ignore */ }
            micRecord = null;
        }
        Log.i(TAG, "MicCapture: read loop stopped");
    }

    /** 释放麦克风采集全部资源（onDestroy 调用） */
    private void releaseMicCapture() {
        stopMicCaptureReadLoop();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
    /** v2.2.8-beta1：常驻代理保活看门狗。ADB 已连且代理断流（>3s 无帧）时重新投送/拉起，指数退避。 */
    /**
     * v2.2.8-beta56：常驻推流看门狗。
     * 首次延后 2.5s 等 adb 认证完成再投送脚本，之后每 20s 巡检一次，
     * p7nav.sh / p7car.sh 任一消失即重新投送并拉起（保活依赖 setsid 脱离 adb 会话）。
     */
    private void startNavStreamWatchdog() {
        if (navStreamDeployer == null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    /* v2.3.0beta12：等 ADB 认证完成再投送（旧实现固定睡 2.5s，车机首次授权弹窗
                     * 可能远超 2.5s，导致首次投送必失败；这里改成轮询等待连接就绪）。 */
                    long waitUntil = System.currentTimeMillis() + 120000L;
                    while (!adbClient.isConnected() && System.currentTimeMillis() < waitUntil) {
                        Thread.sleep(500L);
                    }
                    if (!adbClient.isConnected()) {
                        return;
                    }
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    boolean ok = navStreamDeployer.deployIfNeeded();
                    android.util.Log.i("P7ShowStream", "nav/car stream deploy ok=" + ok + " " + navStreamDeployer.lastLog());
                } catch (Throwable ignored) {
                }
                navStreamDeployer.startGuard(20000L);
            }
        }, "p7-stream-boot");
        t.setDaemon(true);
        t.start();
    }

    private void startCarProbeWatchdog() {
        if (carProbeDeployer == null) carProbeDeployer = new CarProbeDeployer(this, adbClient);
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                int fails = 0;
                long nextTryAt = 0L;
                while (true) {
                    try {
                        if (adbClient != null && adbClient.isConnected()) {
                            boolean fresh = carProbeClient != null && carProbeClient.isFresh();
                            if (fresh) {
                                fails = 0;
                                nextTryAt = 0L;
                            } else if (System.currentTimeMillis() >= nextTryAt) {
                                boolean ok = carProbeDeployer.deployIfNeeded();
                                android.util.Log.i("P7CarProbe", "deploy ok=" + ok + " " + carProbeDeployer.lastLog());
                                if (ok) {
                                    fails = 0;
                                    nextTryAt = 0L;
                                } else {
                                    fails++;
                                    long backoff = 5000L * (1L << Math.min(fails, 4));
                                    nextTryAt = System.currentTimeMillis() + Math.min(60000L, backoff);
                                }
                            }
                        }
                        Thread.sleep(5000L);
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable ignored) { /* 看门狗永不退出 */ }
                }
            }
        }, "carprobe-watchdog");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 车友等价智驾状态桥（对应 SrNative.getAdas）：只读 LccSource 缓存，6 s 一轮由 sr-lcc 线程刷新。
     * 返回 {"xp":int|null,"acc":int|null,"err":"...","at":ms}
     */
    public class AndroidLccBridge {
        @JavascriptInterface
        public String getAdas() {
            return LccSource.getAdas();
        }
    }

    /**
     * 车友等价定位桥（对应 SrNative.getLocation）：只读 LocSource 缓存。
     * 返回 {"ok":0|1,"state":"...","heading":度,"headingAge":ms,...}
     */
    public class AndroidLocBridge {
        @JavascriptInterface
        public String getLocation() {
            return LocSource.json();
        }
    }
}
