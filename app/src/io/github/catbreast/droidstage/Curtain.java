package io.github.catbreast.droidstage;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 纯黑遮罩（Blackout Curtain）：全屏悬浮层，纯黑 #000000，低亮度，
 * 无人值守解锁或显式调用 curtain.show 时拉起。吞掉物理屏全部触摸，
 * 退出方式：自定义四角点按序列、主人熄屏后指纹/面容解锁（ACTION_USER_PRESENT）、
 * 远程 curtain.hide、或 TTL 到期自动撤除。
 */
public class Curtain {

    public static final String KEY_SEQUENCE = "curtain_sequence";
    public static final int[] DEFAULT_SEQUENCE = {0, 1, 2, 3};
    public static final int MIN_SEQ_LEN = 3;
    public static final int MAX_SEQ_LEN = 8;

    private static final int CORNER_DP = 140;
    private static final long TAP_WINDOW_MS = 5000L;
    private static final long DEFAULT_TTL_MIN = 20L;
    private static final int MAX_FAIL_ROUNDS = 8;
    private static final long COOLDOWN_MS = 10_000L;

    private static View overlay;
    private static WindowManager wm;
    private static Handler mainHandler;
    private static Context registeredCtx;
    private static BroadcastReceiver userPresentReceiver;
    private static int[] activeSequence = DEFAULT_SEQUENCE.clone();
    private static long shownSince;
    private static long expiresAt;
    private static int seqIndex;
    private static long lastTapAt;
    private static int failRounds;
    private static long cooldownUntil;
    private static volatile boolean dismissedByUser;

    private static final Runnable expireRunnable = new Runnable() {
        @Override public void run() {
            hideNow(false);
        }
    };

    /** 读取已保存的解锁点击序列；缺失或非法时回退默认 {0,1,2,3}。 */
    public static int[] getSequence(Context ctx) {
        if (ctx == null) return DEFAULT_SEQUENCE.clone();
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_SEQUENCE, null);
        int[] parsed = parseSequence(raw);
        return parsed != null ? parsed : DEFAULT_SEQUENCE.clone();
    }

    /** 校验并保存自定义序列（3~8 步，每步 0~3）。 */
    public static void setSequence(Context ctx, int[] seq) {
        if (seq == null || seq.length < MIN_SEQ_LEN || seq.length > MAX_SEQ_LEN) {
            throw new IllegalArgumentException("sequence length must be 3..8");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < seq.length; i++) {
            if (seq[i] < 0 || seq[i] > 3) {
                throw new IllegalArgumentException("corner must be 0..3");
            }
            if (i > 0) sb.append(',');
            sb.append(seq[i]);
        }
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(KEY_SEQUENCE, sb.toString()).apply();
        activeSequence = seq.clone();
        seqIndex = 0;
        failRounds = 0;
        cooldownUntil = 0;
    }

    /** 恢复默认序列 {0,1,2,3}。 */
    public static void resetSequence(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE);
        sp.edit().remove(KEY_SEQUENCE).apply();
        activeSequence = DEFAULT_SEQUENCE.clone();
        seqIndex = 0;
        failRounds = 0;
        cooldownUntil = 0;
    }

    public static boolean isDefaultSequence(Context ctx) {
        return Arrays.equals(getSequence(ctx), DEFAULT_SEQUENCE);
    }

    public static String cornerName(int c) {
        switch (c) {
            case 0: return "左上";
            case 1: return "右上";
            case 2: return "左下";
            case 3: return "右下";
            default: return "?";
        }
    }

    public static String formatSequence(int[] seq) {
        if (seq == null || seq.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < seq.length; i++) {
            if (i > 0) sb.append("→");
            sb.append(cornerName(seq[i]));
        }
        return sb.toString();
    }

    private static int[] parseSequence(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String[] parts = raw.trim().split(",");
        if (parts.length < MIN_SEQ_LEN || parts.length > MAX_SEQ_LEN) return null;
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                int v = Integer.parseInt(parts[i].trim());
                if (v < 0 || v > 3) return null;
                out[i] = v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static int dp(Context ctx, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    private static int cornerOf(Context ctx, float x, float y) {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        int c = dp(ctx, CORNER_DP);
        boolean left = x < c;
        boolean right = x > w - c;
        boolean top = y < c;
        boolean bottom = y > h - c;
        if (top && left) return 0;
        if (top && right) return 1;
        if (bottom && left) return 2;
        if (bottom && right) return 3;
        return -1;
    }

    private static void recordFail(long now) {
        failRounds++;
        if (failRounds >= MAX_FAIL_ROUNDS) {
            cooldownUntil = now + COOLDOWN_MS;
            failRounds = 0;
            seqIndex = 0;
        }
    }

    private static void onTap(Context ctx, float x, float y) {
        long now = System.currentTimeMillis();
        if (now < cooldownUntil) {
            return; // 静默冷却期内忽略所有点按，零反馈
        }
        int corner = cornerOf(ctx, x, y);
        if (corner < 0) {
            if (seqIndex > 0) {
                seqIndex = 0;
                recordFail(now);
            }
            return;
        }
        if (seqIndex > 0 && now - lastTapAt > TAP_WINDOW_MS) {
            seqIndex = 0;
        }
        lastTapAt = now;
        int[] seq = activeSequence;
        if (corner == seq[seqIndex]) {
            seqIndex++;
            if (seqIndex >= seq.length) {
                failRounds = 0;
                cooldownUntil = 0;
                hideNow(true);
            }
        } else {
            recordFail(now);
            if (now >= cooldownUntil && corner == seq[0]) {
                seqIndex = 1;
            } else {
                seqIndex = 0;
            }
        }
    }

    private static void registerUserPresent(Context appCtx) {
        unregisterUserPresent();
        userPresentReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent != null && Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                    if (overlay != null) {
                        hideNow(true);
                    }
                }
            }
        };
        registeredCtx = appCtx;
        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(userPresentReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(userPresentReceiver, filter);
            }
        } catch (Exception ignored) {
            userPresentReceiver = null;
            registeredCtx = null;
        }
    }

    private static void unregisterUserPresent() {
        if (registeredCtx != null && userPresentReceiver != null) {
            try {
                registeredCtx.unregisterReceiver(userPresentReceiver);
            } catch (Exception ignored) {
            }
        }
        userPresentReceiver = null;
        registeredCtx = null;
    }

    private static void scheduleExpiry(long ttlMin) {
        long now = System.currentTimeMillis();
        expiresAt = now + ttlMin * 60_000L;
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        mainHandler.removeCallbacks(expireRunnable);
        mainHandler.postDelayed(expireRunnable, ttlMin * 60_000L);
    }

    private static void buildOverlay(final Context ctx, long ttlMin, String text) {
        final Context appCtx = ctx.getApplicationContext();
        wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());
        activeSequence = getSequence(appCtx);

        FrameLayout root = new FrameLayout(appCtx);
        root.setBackgroundColor(Color.BLACK);
        root.setClickable(true);
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    onTap(appCtx, e.getX(), e.getY());
                }
                return true;
            }
        });

        // 默认纯黑无字；调用方传 text 时才在底部显示暗灰小字。
        if (text != null && !text.isEmpty()) {
            TextView label = new TextView(appCtx);
            label.setText(text);
            label.setTextColor(Color.parseColor("#555555"));
            label.setTextSize(14);
            label.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = dp(appCtx, 48);
            root.addView(label, lp);
        }
        overlay = root;

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                android.graphics.PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.screenBrightness = 0.01f;
        wm.addView(overlay, params);

        shownSince = System.currentTimeMillis();
        dismissedByUser = false;
        seqIndex = 0;
        lastTapAt = 0;
        failRounds = 0;
        cooldownUntil = 0;
        registerUserPresent(appCtx);
        scheduleExpiry(ttlMin);
    }

    private static void hideNow(boolean byUser) {
        if (byUser) {
            dismissedByUser = true;
        }
        unregisterUserPresent();
        try {
            if (mainHandler != null) mainHandler.removeCallbacks(expireRunnable);
        } catch (Exception ignored) {
        }
        try {
            if (wm != null && overlay != null) wm.removeView(overlay);
        } catch (Exception ignored) {
        }
        overlay = null;
        wm = null;
        shownSince = 0;
        expiresAt = 0;
        seqIndex = 0;
        failRounds = 0;
        cooldownUntil = 0;
        CurtainActivity.finishInstance();
    }

    /** 在主线程执行 UI 操作，工具线程最多等 5 秒。 */
    private static boolean runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return true;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    r.run();
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }

    public static JSONObject show(final Context ctx, final long ttlMin, final String text)
            throws Exception {
        if (!Settings.canDrawOverlays(ctx)) throw new Exception("overlay_not_permitted");
        final long ttl = ttlMin > 0 ? ttlMin : DEFAULT_TTL_MIN;
        final boolean[] ok = {false};
        runOnMain(new Runnable() {
            @Override public void run() {
                try {
                    if (CurtainActivity.instance == null) {
                        Intent i = new Intent(ctx, CurtainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(i);
                    }
                    if (overlay == null) {
                        buildOverlay(ctx, ttl, text);
                    } else {
                        // 重复 show：刷新过期时间与定时器，清零用户撤罩标记
                        activeSequence = getSequence(ctx);
                        dismissedByUser = false;
                        scheduleExpiry(ttl);
                    }
                    ok[0] = true;
                } catch (Exception e) {
                    ok[0] = false;
                }
            }
        });
        JSONObject o = new JSONObject();
        o.put("shown", ok[0] && overlay != null);
        o.put("ttlMinutes", ttl);
        o.put("expiresAt", expiresAt);
        return o;
    }

    public static JSONObject hide(final Context ctx) throws Exception {
        runOnMain(new Runnable() {
            @Override public void run() {
                hideNow(false);
            }
        });
        JSONObject o = new JSONObject();
        o.put("shown", false);
        return o;
    }

    public static JSONObject status(final Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("shown", overlay != null);
        o.put("since", shownSince);
        o.put("expiresAt", expiresAt);
        o.put("seqProgress", seqIndex);
        o.put("dismissedByUser", dismissedByUser);
        o.put("overlayPermitted", Settings.canDrawOverlays(ctx));
        return o;
    }
}
