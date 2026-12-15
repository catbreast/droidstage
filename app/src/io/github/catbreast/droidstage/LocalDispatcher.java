package io.github.catbreast.droidstage;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process tool dispatch for the slim shell (0.11.0): only the 10 tools
 * that must live in the app remain here. Everything else moved to commd
 * (Rust) or was cut outright:
 *
 *   kept: notify, a11y.status, curtain.show/hide/status,
 *         vscreen.create/status/elements/wait/close
 *   moved to commd: ping, status, files.* (5), vscreen.tap/swipe/key/
 *         launch/see (5), lock.unlock
 *   cut: a11y.tree/nodes/tap/type/scroll/back/home/see (8), jobs.* (3),
 *         locktask.* (3), vscreen.meanwhile/preview (2), browser.* (7),
 *         android.* (8), approvals.* (2)
 *
 * The 0.8.0 approval gate is gone with ApprovalStore: files.* approval
 * is now a chat-side confirmation in commd; nothing is parked here.
 * dispatchTrusted / GATE_BYPASS are gone with Jobs + ApprovalStore.
 */
public class LocalDispatcher {

    private static final String CHANNEL_ID = "droidstage";
    private static final AtomicInteger notifySeq = new AtomicInteger(1000);

    public static JSONObject dispatch(Context ctx, JSONObject cmd) {
        String id = cmd.optString("id", "");
        String tool = cmd.optString("tool", "");
        JSONObject args = cmd.optJSONObject("args");
        if (args == null) args = new JSONObject();
        long deadline = cmd.optLong("deadline_ms", 0);
        long t0 = System.currentTimeMillis();
        android.os.PowerManager.WakeLock wl = null;
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "droidstage:dispatch");
                wl.acquire(130000L);
            }
        } catch (Throwable ignored) {
            wl = null;
        }
        try {
            if (deadline > 0 && System.currentTimeMillis() > deadline) {
                JSONObject r = new JSONObject();
                r.put("id", id);
                r.put("status", "expired");
                r.put("via", "app");
                r.put("exec_ms", 0);
                return r;
            }
            JSONObject result;
            switch (tool) {
                case "notify":
                    result = notify(ctx, args);
                    break;
                case "a11y.status":
                    result = A11y.status(args);
                    break;
                case "curtain.show":
                    result = Curtain.show(ctx, args.optLong("ttlMinutes", 0),
                            args.optString("text", ""));
                    break;
                case "curtain.hide":
                    result = Curtain.hide(ctx);
                    break;
                case "curtain.status":
                    result = Curtain.status(ctx);
                    break;
                case "vscreen.create":
                    result = VScreen.create(ctx, args);
                    break;
                case "vscreen.status":
                    result = VScreen.status(ctx);
                    break;
                case "vscreen.elements":
                    result = VScreen.elements(ctx, args);
                    break;
                case "vscreen.wait":
                    result = VScreen.waitCond(ctx, args);
                    break;
                case "vscreen.close":
                    result = VScreen.close(ctx);
                    break;
                default: {
                    JSONObject r = new JSONObject();
                    r.put("id", id);
                    r.put("status", "error");
                    r.put("error", "unknown_tool");
                    r.put("via", "app");
                    r.put("exec_ms", System.currentTimeMillis() - t0);
                    return r;
                }
            }
            JSONObject r = new JSONObject();
            r.put("id", id);
            r.put("status", "ok");
            r.put("result", result);
            r.put("via", "app");
            r.put("exec_ms", System.currentTimeMillis() - t0);
            return r;
        } catch (Exception e) {
            try {
                JSONObject r = new JSONObject();
                r.put("id", id);
                r.put("status", "error");
                r.put("error", String.valueOf(e.getMessage()));
                r.put("via", "app");
                r.put("exec_ms", System.currentTimeMillis() - t0);
                return r;
            } catch (Exception ignored) {
                return null;
            }
        } finally {
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private static JSONObject notify(Context ctx, JSONObject args) throws Exception {
        String title = args.optString("title", "DroidStage");
        String text = args.optString("text", "");
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "DroidStage", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .build();
            nm.notify(notifySeq.incrementAndGet(), n);
        }
        JSONObject r = new JSONObject();
        r.put("posted", true);
        return r;
    }
}
