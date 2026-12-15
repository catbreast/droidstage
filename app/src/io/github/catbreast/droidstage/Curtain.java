package io.github.catbreast.droidstage;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 纯黑遮罩（0.10.7，Blackout Curtain）：全屏悬浮层，纯黑 #000000，
 * 只在无人值守操作时由流程显式拉起（curtain.show），平时不出现。
 * 不伪装成系统锁屏，不画密码盘，不收任何密码：别人拿起手机只看到
 * 黑屏，点哪里都没反应（本层吞掉全部触摸），按 Home/多任务也仍被
 * 本层罩住。退出只认三种方式：主人按约定的四角点按顺序（左上→
 * 右上→左下→右下，5 秒内点完）、远程撤掉（curtain.hide）、
 * 或 TTL 到时自动撤掉（防手势失灵把自己锁在外面）。虚拟屏的活在
 * 另一块显示器上不受影响；浏览器在物理屏本层之后，JS 驱动照常跑。
 * 状态栏仍在悬浮层之上，通知栏能拉下来（已知限度；点通知打开的
 * 应用仍在本层之下）。进程死掉或重启都会清掉本层。本层自带
 * FLAG_KEEP_SCREEN_ON：只要罩子在，屏幕不灭、不重新上锁（否则
 * 锁屏一上，本层就被藏到锁屏之后，触摸也够不着它）。FLAG_LAYOUT_NO_LIMITS
 * 让本层盖满整块屏（含状态栏那 160px）：状态栏本身是透明的，底下
 * 是 MainActivity 的白底时会显白，底下是本层黑底时才显黑。
 *
 * 实现要点：WindowManager 操作必须在主线程做，工具调用线程用
 * CountDownLatch 等主线程执行完再回结果。悬浮层用 FLAG_NOT_FOCUSABLE，
 * 不抢自动化所需的窗口焦点。
 */
public class Curtain {

    private static final int CORNER_DP = 140;
    private static final long TAP_WINDOW_MS = 5000L;
    private static final long DEFAULT_TTL_MIN = 360L;
    // 四角点按顺序：0=左上 1=右上 2=左下 3=右下
    private static final int[] SEQUENCE = {0, 1, 2, 3};

    private static View overlay;
    private static WindowManager wm;
    private static Handler mainHandler;
    private static long shownSince;
    private static long expiresAt;
    private static int seqIndex;
    private static long lastTapAt;

    private static final Runnable expireRunnable = new Runnable() {
        @Override public void run() {
            hideNow();
        }
    };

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

    private static void onTap(Context ctx, float x, float y) {
        int corner = cornerOf(ctx, x, y);
        if (corner < 0) {
            seqIndex = 0;
            return;
        }
        long now = System.currentTimeMillis();
        if (seqIndex > 0 && now - lastTapAt > TAP_WINDOW_MS) seqIndex = 0;
        lastTapAt = now;
        if (corner == SEQUENCE[seqIndex]) {
            seqIndex++;
            if (seqIndex >= SEQUENCE.length) hideNow();
        } else if (corner == SEQUENCE[0]) {
            seqIndex = 1;
        } else {
            seqIndex = 0;
        }
    }

    private static void buildOverlay(final Context ctx, long ttlMin, String text) {
        final Context appCtx = ctx.getApplicationContext();
        wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());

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

        // 默认不放任何字：整块屏纯黑才像熄屏/锁屏。需要提示时调用方
        // 传 text 参数才会显示一行暗灰色小字。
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
        wm.addView(overlay, params);

        shownSince = System.currentTimeMillis();
        expiresAt = shownSince + ttlMin * 60 * 1000;
        seqIndex = 0;
        lastTapAt = 0;
        mainHandler.removeCallbacks(expireRunnable);
        mainHandler.postDelayed(expireRunnable, ttlMin * 60 * 1000);
    }

    private static void hideNow() {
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
        seqIndex = 0;
        CurtainActivity.finishInstance();
    }

    /** 在主线程执行一段 UI 操作，工具线程等它做完（最多 5 秒）再回结果。 */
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
                    if (overlay == null) buildOverlay(ctx, ttl, text);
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
                hideNow();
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
        o.put("overlayPermitted", Settings.canDrawOverlays(ctx));
        return o;
    }
}
