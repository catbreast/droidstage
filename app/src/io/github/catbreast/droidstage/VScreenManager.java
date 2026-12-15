package io.github.catbreast.droidstage;

import android.content.Context;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;

/**
 * Virtual screen backed by the privileged core process (VScreenCore): the core
 * runs as root via app_process and owns the VirtualDisplay, so apps can really
 * live on it and no MediaProjection consent is ever needed.
 *
 * Slimmed (0.11.0): only create/status/elements/wait/close remain.
 * tap/swipe/key/launch/see moved to commd (direct core HTTP, 0.3.2);
 * meanwhile and the preview toggle were cut. The frame cache went with
 * see() — commd fetches and slices its own frames now, so status() no
 * longer reports hasFrame/frameAgeMs. The "副屏操作中" pill badge still
 * auto-starts on create and auto-stops on close (2026-11-09 user order);
 * only the manual preview toggle is gone.
 *
 * 移植自旧壳 VScreenManager，逐字搬运，仅两处差异：
 * - 包名 io.github.catbreast.droidstage → io.github.catbreast.droidstage；
 * - 旧壳的 Ledger.log(vscreen_create / vscreen_close) 未搬：新壳无 Ledger
 *   （与 jobs 批口径一致，结果以工具返回为准）。除此之外行为不变。
 */
public class VScreenManager {
    private static VScreenManager inst;

    public static synchronized VScreenManager get(Context ctx) {
        if (inst == null) inst = new VScreenManager(ctx.getApplicationContext());
        return inst;
    }

    private final Context ctx;
    private final VScreenCore core;
    private int displayId = -1;
    private int width, height, dpi = 320;
    private volatile boolean pumpOn;
    private Thread pumpThread;
    private android.os.PowerManager.WakeLock screenWakeLock;

    private synchronized void acquireWakeLock() {
        try {
            if (screenWakeLock == null) {
                android.os.PowerManager pm =
                        (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    screenWakeLock = pm.newWakeLock(
                            android.os.PowerManager.PARTIAL_WAKE_LOCK, "droidstage:vscreen");
                    screenWakeLock.setReferenceCounted(false);
                }
            }
            if (screenWakeLock != null) screenWakeLock.acquire(45 * 60 * 1000L);
        } catch (Throwable ignored) {
        }
    }

    private synchronized void releaseWakeLock() {
        try {
            if (screenWakeLock != null && screenWakeLock.isHeld()) screenWakeLock.release();
        } catch (Throwable ignored) {
        }
    }

    private VScreenManager(Context ctx) {
        this.ctx = ctx;
        this.core = new VScreenCore(ctx);
    }

    public synchronized JSONObject create(JSONObject a) throws Exception {
        if (displayId >= 0) {
            if (core.probe() != null) {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("already", true);
                out.put("displayId", displayId);
                out.put("engine", "core");
                return out;
            }
            // core 已死（如 App 被冻结期间 core 心跳超时自退）：状态作废，走完整重建
            displayId = -1;
        }
        core.ensure();
        JSONObject req = new JSONObject();
        req.put("orientation", a.optString("orientation", "portrait"));
        if (a.has("width")) req.put("width", a.getInt("width"));
        if (a.has("height")) req.put("height", a.getInt("height"));
        req.put("dpi", a.optInt("dpi", 320));
        JSONObject r = core.call("/create", req);
        displayId = r.optInt("displayId", -1);
        width = r.optInt("width", 0);
        height = r.optInt("height", 0);
        dpi = r.optInt("dpi", 320);
        startPump();
        acquireWakeLock();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("engine", "core");
        out.put("displayId", displayId);
        out.put("width", width);
        out.put("height", height);
        out.put("dpi", dpi);
        out.put("firstFrame", r.optBoolean("firstFrame", false));
        startPreview();
        return out;
    }

    public synchronized JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("engine", "core");
        o.put("coreRunning", core.probe() != null);
        o.put("active", displayId >= 0);
        o.put("displayId", displayId);
        if (displayId >= 0) {
            o.put("width", width);
            o.put("height", height);
            o.put("dpi", dpi);
        }
        return o;
    }

    public synchronized JSONObject closeDisplay() throws Exception {
        if (displayId >= 0) {
            try { core.call("/close", new JSONObject()); } catch (Exception ignored) {}
        }
        stopPump();
        releaseWakeLock();
        stopPreview();
        displayId = -1;
        JSONObject o = new JSONObject();
        o.put("closed", true);
        return o;
    }

    private void needDisplay() throws Exception {
        if (displayId < 0) throw new Exception("vscreen_not_created");
    }

    /**
     * 中继通道对大响应随机掐流（实测 >约35KB 经常 IncompleteRead）：
     * see 支持 maxBytes 预算（默认 16000 原始字节），按阶梯缩放 JPEG 到预算内，
     * 并回 imgWidth/imgHeight/scale 供调用方把图上坐标映射回屏幕坐标。
     */
    /** P1-4：虚拟屏元素表（a11y 合并 + 稳定编号）。 */
    public JSONObject elements(JSONObject a) throws Exception {
        needDisplay();
        return VScreenElements.collect(displayId, width, height, a.optInt("maxElements", 160));
    }

    /** P1-6：从元素表抽失败现场（前台包名 + 可见标签前 10）。 */
    /** 像素级条件等待（core 的 /wait）：kind = change | still | stable。 */
    public JSONObject waitCond(JSONObject a) throws Exception {
        needDisplay();
        JSONObject req = new JSONObject();
        req.put("kind", a.getString("kind"));
        if (a.has("area")) req.put("area", a.getJSONArray("area"));
        if (a.has("timeoutMs")) req.put("timeoutMs", a.getInt("timeoutMs"));
        return core.call("/wait", req);
    }

    /** 【这段时间】画面差分（core 的 /meanwhile）：自 sinceMs 起的变化分段。 */
    // ---------- frame pump (core -> local cache for see/preview) ----------

    private synchronized void startPump() {
        if (pumpOn) return;
        pumpOn = true;
        pumpThread = new Thread(new Runnable() {
            @Override public void run() {
                while (pumpOn) {
                    try {
                        core.probe(); // 仅每 15s 维持 CoreMain 心跳，不再 350ms 盲拉全图
                    } catch (Exception ignored) {
                    }
                    try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
                }
            }
        });
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    private synchronized void stopPump() {
        pumpOn = false;
        if (pumpThread != null) { pumpThread.interrupt(); pumpThread = null; }
    }

    // ---------- floating badge ----------
    // 副屏会话期间在主屏右上角显示一枚小药丸徽标「副屏操作中」，仅作提醒
    // （2026-11-09 用户令：不需要实时预览画面，只要知道 agent 在操作手机）。

    private android.view.WindowManager previewWm;
    private android.widget.TextView previewView;
    private volatile boolean previewOn;

    synchronized void startPreview() {
        if (previewOn || displayId < 0) return;
        if (android.os.Build.VERSION.SDK_INT >= 23
                && !android.provider.Settings.canDrawOverlays(ctx)) return;
        // addView 必须在带 Looper 的线程（主线程）执行：工具分发线程 droidstage-bridge
        // 没有 Looper，ViewRootImpl 建 Handler 会直接抛 RuntimeException（实测）。
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] added = {false};
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        main.post(new Runnable() {
            @Override public void run() {
                try {
                    previewWm = (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    previewView = new android.widget.TextView(ctx);
                    previewView.setText("DroidStage");
                    previewView.setTextColor(0xFFFFFFFF);
                    previewView.setTextSize(12);
                    previewView.setPadding(24, 9, 24, 9);
                    android.graphics.drawable.GradientDrawable bg =
                            new android.graphics.drawable.GradientDrawable();
                    bg.setColor(0xCC1F1F1F);
                    bg.setCornerRadius(48);
                    previewView.setBackground(bg);
                    android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                            android.os.Build.VERSION.SDK_INT >= 26
                                    ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                    : android.view.WindowManager.LayoutParams.TYPE_PHONE,
                            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                            android.graphics.PixelFormat.TRANSLUCENT);
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
                    lp.x = 24;
                    lp.y = 120;
                    previewWm.addView(previewView, lp);
                    added[0] = true;
                } catch (Exception e) {
                    android.util.Log.e("droidstage-preview", "startPreview addView failed", e);
                }
                latch.countDown();
            }
        });
        try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { return; }
        if (!added[0]) { previewOn = false; return; }
        previewOn = true;
    }

    synchronized void stopPreview() {
        previewOn = false;
        if (previewWm != null && previewView != null) {
            final android.view.WindowManager wm = previewWm;
            final android.view.View view = previewView;
            previewView = null;
            // removeView 同样要回主线程（理由同 startPreview）
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try { wm.removeView(view); } catch (Exception ignored) {}
                }
            });
        }
    }

}
