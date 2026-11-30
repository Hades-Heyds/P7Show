package com.show.p7;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * v2.0.7-beta35：后台悬浮窗。
 *
 * 场景：P7 SHOW 不在前台（Activity onStop）时，在屏幕上方居中显示一个浮窗，
 * 内容 = 自定义车辆名称（左对齐、加粗）+ 当前行/下一行歌词（居中、不加粗）；
 * 宽度固定为真实屏幕宽度的 1/3（与三分屏等宽），高度随内容自适应。
 * 底色沿用音控卡片的磨砂玻璃口径（rgba(52,56,64,0.24) 半透明底 + 1px 白描边 + 大圆角），
 * 点击浮窗即把 P7 SHOW 拉回前台。
 *
 * 依赖 SYSTEM_ALERT_WINDOW（悬浮窗）权限；缺权限时由 MainActivity 走 ADB（shell UID）
 * appops 命令授权，本类只负责「有权限就画」。
 */
public class P7FloatWindow {

    private static final String TAG = "P7Show";
    /** 与前端 localStorage 的 p7showRangeName 同 key 语义：原生侧持久化一份，后台浮窗无需等 WebView 推送 */
    private static final String PREFS = "p7show_float";
    private static final String KEY_NAME = "p7showRangeName";
    /** beta42：浮窗位置（相对 TOP|CENTER_HORIZONTAL 的偏移量），拖动松手后落盘，重启/重进 App 沿用 */
    private static final String KEY_POS_X = "p7showFloatX";
    private static final String KEY_POS_Y = "p7showFloatY";
    private static final String DEFAULT_NAME = "我的P7";
    /** beta53：无歌可显示时的占位文案 */
    private static final String DEFAULT_LYRIC = "暂无歌词";
    /** beta57：浮窗首行由「自定义名称」改为「歌名」；无歌曲信息时的占位文案 */
    private static final String DEFAULT_SONG = "P7 SHOW";
    /** v2.0.9：应用退出前台后是否显示歌词浮窗（设置页开关控制；前端 localStorage 与本类 SharedPreferences 双写） */
    private static final String KEY_FLOAT_ENABLED = "p7showFloatEnabled";

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private LinearLayout root;
    private TextView nameView;
    private TextView lyricCurView;
    private TextView lyricNextView;
    private boolean added = false;

    private String carName = DEFAULT_NAME;
    /** beta57：浮窗首行显示的歌名（由歌词轮询线程推送 MediaInfo.mTitle），空则显示 DEFAULT_SONG */
    private String songTitle = DEFAULT_SONG;
    /** beta53：浮窗歌词——当前行 / 下一行（由 MainActivity 歌词轮询线程推送；已去掉电量条） */
    private String lyricCur = "";
    private String lyricNext = "";
    /** v2.0.9：是否允许「应用退出前台后显示歌词浮窗」（设置页开关，默认开） */
    private boolean floatEnabled = true;

    /** beta42：浮窗当前坐标（lp.x / lp.y，gravity 为 TOP|CENTER_HORIZONTAL，x 为相对水平居中的偏移） */
    private int floatX = 0;
    private int floatY = 0;
    /** beta42：拖动过程中的按下点与拖动起点 */
    private int touchDownRawX = 0, touchDownRawY = 0, dragStartX = 0, dragStartY = 0;
    private boolean dragging = false;
    /** 轻点与拖动的判定阈值（dp），位移超过即视为拖动 */
    private int touchSlop = 8;

    public P7FloatWindow(Context context) {
        this.context = context;
        this.touchSlop = dp(8);
        loadName();
        loadPos(); // beta42：恢复上次拖动后的位置（无记录则仍为屏幕上方居中 y=88dp）
        loadEnabled(); // v2.0.9：恢复「退出前台是否显示浮窗」开关
    }

    /** 悬浮窗权限是否已授予（Android 6.0 以下恒为 true） */
    public static boolean canDraw(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isShown() {
        return added;
    }

    /** v2.0.9：设置页「退出前台浮窗」开关状态（false = 退到后台不显示歌词浮窗） */
    public boolean isEnabled() {
        return floatEnabled;
    }

    /** v2.0.9：设置「退出前台是否显示浮窗」——落盘；关闭时立即收起已显示的浮窗 */
    public void setEnabled(boolean enabled) {
        if (enabled == floatEnabled) {
            if (!enabled && added) hide();
            return;
        }
        floatEnabled = enabled;
        saveEnabled(enabled);
        if (!enabled && added) hide();
        Log.i(TAG, "Float: enabled=" + enabled);
    }

    private void loadEnabled() {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            floatEnabled = sp.getBoolean(KEY_FLOAT_ENABLED, true);
        } catch (Throwable t) {
            floatEnabled = true;
        }
    }

    private void saveEnabled(boolean v) {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putBoolean(KEY_FLOAT_ENABLED, v).apply();
        } catch (Throwable t) {
            Log.w(TAG, "Float: saveEnabled failed: " + t);
        }
    }

    /** 更新车辆名称（前端名称编辑保存后推送；同时落盘，重启后浮窗直接可用） */
    public void setCarName(String name) {
        String t = (name == null) ? "" : name.replace("\n", " ").replace("\r", " ").trim();
        if (t.length() == 0) t = DEFAULT_NAME;
        if (t.length() > 12) t = t.substring(0, 12);
        if (t.equals(carName)) {
            return; // 名称未变：不重复写盘
        }
        carName = t;
        saveName(t);
        // beta57：浮窗首行已改为歌名，自定义名称仅保留落盘（供主界面 #rangeName 使用），不再影响浮窗显示
    }

    /** beta57：更新浮窗首行歌名（空则回落 DEFAULT_SONG）；由歌词轮询线程调用，内部切主线程刷新 */
    public void setSongTitle(final String title) {
        String t = (title == null) ? "" : title.replace("\n", " ").replace("\r", " ").trim();
        if (t.length() == 0) t = DEFAULT_SONG;
        if (t.length() > 32) t = t.substring(0, 32); // 超长交给 ellipsize 省略，先做硬上限兜底
        if (t.equals(songTitle)) return; // 未变化：不重复刷新
        songTitle = t;
        if (nameView != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (nameView != null) nameView.setText(songTitle);
                }
            });
        }
    }

    /** beta53：更新浮窗歌词（当前行 + 下一行）；由歌词轮询线程调用，内部切主线程刷新 */
    public void setLyric(final String cur, final String next) {
        final String c = (cur == null) ? "" : cur.trim();
        final String n = (next == null) ? "" : next.trim();
        if (c.equals(lyricCur) && n.equals(lyricNext)) return; // 未变化：不重复刷新
        lyricCur = c;
        lyricNext = n;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                applyLyric();
            }
        });
    }

    /** 把当前歌词文案写到视图上（主线程）
     *  v2.0.9：无歌词时不再显示「暂无歌词」占位——整行置空并 GONE（浮窗只剩余歌名），有词时自动恢复显示 */
    private void applyLyric() {
        if (lyricCurView != null) {
            if (lyricCur.length() == 0) {
                lyricCurView.setText("");
                lyricCurView.setVisibility(View.GONE);
            } else {
                lyricCurView.setText(lyricCur);
                lyricCurView.setVisibility(View.VISIBLE);
            }
        }
        if (lyricNextView != null) {
            if (lyricNext.length() == 0) {
                lyricNextView.setText("");
                lyricNextView.setVisibility(View.GONE);
            } else {
                lyricNextView.setText(lyricNext);
                lyricNextView.setVisibility(View.VISIBLE);
            }
        }
    }

    /** 显示浮窗（已显示则仅刷新内容）。无悬浮窗权限时直接返回 false，由上层去要权限 */
    public boolean show() {
        if (added) {
            refresh();
            return true;
        }
        if (!canDraw(context)) {
            Log.i(TAG, "Float: no SYSTEM_ALERT_WINDOW permission, skip show");
            return false;
        }
        try {
            wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;
            root = buildView();
            refresh();
            // beta53：宽度固定为真实屏幕宽度的 1/3（与三分屏等宽，不随应用分屏状态变化），高度随内容
            int[] scr = realScreenSize();
            int winW = Math.max(dp(320), scr[0] / 3);
            int type = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    winW,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            // beta40：水平位置改为屏幕上方居中（原右上角），垂直位置与原来保持一致（y = 88dp）
            // beta42：位置改为可由用户自由拖动——取拖动后落盘的 floatX/floatY（默认 0 / 88dp）
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.x = floatX;
            lp.y = floatY;
            wm.addView(root, lp);
            added = true;
            // beta53：布局完成后按真实屏幕边界把落盘坐标夹回可视范围（分屏/横竖切换后沿用旧坐标会越界）
            root.post(new Runnable() {
                @Override
                public void run() {
                    moveFloatTo(floatX, floatY);
                }
            });
            Log.i(TAG, "Float: shown name=" + carName + " lyric=" + lyricCur);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Float: addView failed: " + t);
            root = null;
            added = false;
            return false;
        }
    }

    /** 隐藏并释放浮窗视图（幂等） */
    public void hide() {
        if (!added) return;
        try {
            if (wm != null && root != null) wm.removeView(root);
        } catch (Throwable t) {
            Log.w(TAG, "Float: removeView failed: " + t);
        }
        root = null;
        added = false;
        Log.i(TAG, "Float: hidden");
    }

    private void refresh() {
        if (nameView != null) nameView.setText(songTitle); // beta57：首行显示歌名
        applyLyric();
    }

    /** 构建浮窗视图：名称（上，左对齐）+ 当前行歌词 + 下一行歌词（居中），整体即磨砂玻璃面板 */
    private LinearLayout buildView() {
        // beta40：整体放大到 2 倍（原 padH 16dp / padV 12dp）
        int padH = dp(32), padV = dp(24);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(padH, padV, padH, padV);

        // 磨砂玻璃口径：与 #songMeta 同源的 rgba(52,56,64,0.24) 底色（alpha 0.24 → 0x3D）+ 极淡白描边
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x3D343840);
        bg.setCornerRadius(dp(36)); // beta40：2 倍（原 18dp）
        bg.setStroke(Math.max(1, dp(2)), 0x33FFFFFF);
        box.setBackground(bg);
        box.setClickable(true);
        box.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openApp();
            }
        });
        // beta42：整窗可自由拖动——按下记起点，位移超过 touchSlop 判定为拖动并实时 updateViewLayout；
        //   松手落盘位置；位移未超阈值视为轻点，仍执行「点浮窗把 P7 SHOW 拉回前台」
        box.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        touchDownRawX = (int) e.getRawX();
                        touchDownRawY = (int) e.getRawY();
                        dragStartX = floatX;
                        dragStartY = floatY;
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) e.getRawX() - touchDownRawX;
                        int dy = (int) e.getRawY() - touchDownRawY;
                        if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                            dragging = true;
                        }
                        if (dragging) moveFloatTo(dragStartX + dx, dragStartY + dy);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging) {
                            dragging = false;
                            savePos(); // 拖动结束：位置落盘
                        } else {
                            v.performClick(); // 轻点：回前台
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        // beta57：首行改为歌名——靠左、加粗，字号 36sp，宽度撑满浮窗，过长省略
        nameView = new TextView(context);
        nameView.setTextColor(0xFFFFFFFF);
        nameView.setTextSize(36f); // beta40：2 倍（原 18sp）
        nameView.setTypeface(Typeface.DEFAULT_BOLD);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        nameView.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        nameView.setShadowLayer(Math.max(1, dp(4)), 0, dp(2), 0x99000000); // beta40：2 倍
        box.addView(nameView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // beta53：电量条改为歌词——只显示「当前行 + 下一行」，居中、不加粗，字号与名称一致（36sp）
        lyricCurView = new TextView(context);
        lyricCurView.setTextColor(0xFFFFFFFF);
        lyricCurView.setTextSize(36f);
        lyricCurView.setTypeface(Typeface.DEFAULT); // 不加粗（与名称的加粗区分）
        lyricCurView.setSingleLine(true);
        lyricCurView.setEllipsize(TextUtils.TruncateAt.END);
        lyricCurView.setGravity(Gravity.CENTER);
        lyricCurView.setShadowLayer(Math.max(1, dp(4)), 0, dp(2), 0x99000000);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(16);
        box.addView(lyricCurView, clp);

        lyricNextView = new TextView(context);
        lyricNextView.setTextColor(0x99FFFFFF); // 下一行弱化显示，与当前行区分
        lyricNextView.setTextSize(36f);
        lyricNextView.setTypeface(Typeface.DEFAULT);
        lyricNextView.setSingleLine(true);
        lyricNextView.setEllipsize(TextUtils.TruncateAt.END);
        lyricNextView.setGravity(Gravity.CENTER);
        lyricNextView.setShadowLayer(Math.max(1, dp(4)), 0, dp(2), 0x99000000);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(8);
        box.addView(lyricNextView, nlp);
        return box;
    }

    /** 点击浮窗：把 P7 SHOW 拉回前台，浮窗先于切前台隐藏，避免盖在界面上 */
    private void openApp() {
        hide();
        try {
            Intent i = new Intent(context, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(i);
            Log.i(TAG, "Float: open P7Show from float window");
        } catch (Throwable t) {
            Log.w(TAG, "Float: openApp failed: " + t);
        }
    }

    /** beta42：把浮窗移动到 (x, y)（相对 TOP|CENTER_HORIZONTAL 的偏移），并限制在屏幕可见范围内
     *  beta53：屏幕尺寸改用「真实屏幕边界」（getMaximumWindowMetrics / getRealMetrics），
     *          不再取 Activity 的 DisplayMetrics——分屏（如七分屏）下后者只返回应用窗口尺寸，
     *          会把浮窗可移动范围钳制在屏幕中间一段。 */
    private void moveFloatTo(int x, int y) {
        if (!added || wm == null || root == null) return;
        if (!(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams();
        int[] scr = realScreenSize();
        int sw = scr[0];
        int sh = scr[1];
        // 未完成布局时 getWidth() 为 0，依次退到测量宽度 / 浮窗设定宽度（屏宽 1/3）
        int w = root.getWidth();
        if (w <= 0) w = root.getMeasuredWidth();
        if (w <= 0) w = (lp.width > 0) ? lp.width : Math.max(dp(320), sw / 3);
        int h = root.getHeight();
        if (h <= 0) h = root.getMeasuredHeight();
        int maxX = Math.max(0, (sw - w) / 2); // x 以屏幕水平中心为原点，两侧可移动范围相同
        int maxY = Math.max(0, sh - h);
        if (x < -maxX) x = -maxX;
        if (x > maxX) x = maxX;
        if (y < 0) y = 0;
        if (y > maxY) y = maxY;
        floatX = x;
        floatY = y;
        lp.x = x;
        lp.y = y;
        try {
            wm.updateViewLayout(root, lp);
        } catch (Throwable t) {
            Log.w(TAG, "Float: updateViewLayout failed: " + t);
        }
    }

    /** beta53：取真实屏幕尺寸（不受当前应用窗口/分屏影响），返回 {宽, 高}（横屏时宽 > 高） */
    private int[] realScreenSize() {
        int sw = 0, sh = 0;
        try {
            WindowManager w = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (w != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // API 30+：最大窗口边界 = 整块屏幕（含分屏/自由窗口场景）
                    android.graphics.Rect b = w.getMaximumWindowMetrics().getBounds();
                    sw = b.width();
                    sh = b.height();
                } else {
                    Display d = w.getDefaultDisplay();
                    DisplayMetrics dm = new DisplayMetrics();
                    d.getRealMetrics(dm); // 含状态栏/导航栏的真实屏幕像素
                    sw = dm.widthPixels;
                    sh = dm.heightPixels;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Float: realScreenSize failed: " + t);
        }
        if (sw <= 0 || sh <= 0) {
            // 兜底：应用 DisplayMetrics 取长边为横屏宽
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            sw = Math.max(dm.widthPixels, dm.heightPixels);
            sh = Math.min(dm.widthPixels, dm.heightPixels);
        }
        return new int[]{sw, sh};
    }

    private void loadPos() {
        floatX = 0;
        floatY = dp(88); // 与 beta40 默认位置一致
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            floatX = sp.getInt(KEY_POS_X, 0);
            floatY = sp.getInt(KEY_POS_Y, dp(88));
        } catch (Throwable t) {
            Log.w(TAG, "Float: loadPos failed: " + t);
        }
    }

    private void savePos() {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putInt(KEY_POS_X, floatX).putInt(KEY_POS_Y, floatY).apply();
        } catch (Throwable t) {
            Log.w(TAG, "Float: savePos failed: " + t);
        }
    }

    private void loadName() {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String v = sp.getString(KEY_NAME, null);
            if (v != null && v.trim().length() > 0) carName = v.trim();
        } catch (Throwable t) {
            Log.w(TAG, "Float: loadName failed: " + t);
        }
    }

    private void saveName(String v) {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_NAME, v).apply();
        } catch (Throwable t) {
            Log.w(TAG, "Float: saveName failed: " + t);
        }
    }

    private int dp(float v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }
}
