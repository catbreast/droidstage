package io.github.catbreast.droidstage;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Real-time notification self-recorder (added v0.9.0, 2026-11-07).
 *
 * The system's own notification history flushes to disk on a 20-minute
 * buffer (AOSP NotificationHistoryDatabase.WRITE_BUFFER_INTERVAL_MS) and
 * its read API is signature|privileged, so the only AOSP-supported way
 * for a third party to keep a complete, zero-lag record is to listen and
 * write its own log. This service appends one JSON line per posted
 * notification to files/notif-log.jsonl in the app's private dir:
 *   {"t":<postTimeMs>,"pkg":"...","key":"...","title":"...","text":"..."}
 * Root (commd shell) reads the file directly; the app does not need to be
 * awake for the record to exist. Removals are not recorded. The file is
 * trimmed to its last ~512KB whenever it grows past 1MB.
 *
 * 0.10.12 (C-1):断连重绑 + 通知栏补录。冻结期间漏掉的通知只要还在
 * 通知栏，解冻后 30s 内会被补进 jsonl；listener 被解绑 1s 后自动
 * requestRebind；key+postTime 去重，实时回调与补录不重复落行。
 */
public class NotifListener extends NotificationListenerService {

    public static final String FILE_NAME = "notif-log.jsonl";
    private static final long MAX_BYTES = 1024 * 1024;
    private static final long KEEP_BYTES = 512 * 1024;
    private static final Object LOCK = new Object();

    private static volatile NotifListener instance;
    private static final Set<String> SEEN = new HashSet<String>();
    private ScheduledExecutorService backfill;

    // ---------- P0-3：自愈护栏（A11yHeal 三护栏，落到监听重绑上） ----------
    // ① 频率上限：重绑最多 1 次/分钟；② 连续 3 次重绑无一次连上 → 判系统/用户
    // 拒绑，持久化停手（status 里可见，待用户去设置里重开通知权限后，
    // onListenerConnected 连上即自动清掉）；③ 停手状态进 status，供人工指引。
    private static final long REBIND_MIN_GAP_MS = 10_000L;
    private static final int REBIND_MAX_STREAK = 6;
    private static final String PREFS = "droidstage";
    private static final String KEY_REBIND_DISABLED = "listener_rebind_disabled";
    private static volatile long sLastRebindAt = 0;
    private static volatile long sLastConnectAt = 0;
    private static volatile int sRebindStreak = 0;

    private static boolean rebindDisabled(android.content.Context ctx) {
        try {
            return ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                    .getBoolean(KEY_REBIND_DISABLED, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setRebindDisabled(android.content.Context ctx, boolean v) {
        try {
            ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_REBIND_DISABLED, v).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 带护栏的重绑：返回 ok / throttled / disabled（后两者不发请求）。 */
    public static synchronized String requestRebindGuarded(android.content.Context ctx,
                                                           ComponentName cn) {
        // 已连接时绝不调 requestRebind，更不能累加连续失败次数，避免平时解冻误锁死
        if (instance != null) {
            sRebindStreak = 0;
            if (rebindDisabled(ctx)) setRebindDisabled(ctx, false);
            return "already_connected";
        }
        if (rebindDisabled(ctx)) return "disabled";
        long now = System.currentTimeMillis();
        if (now - sLastRebindAt < REBIND_MIN_GAP_MS) return "throttled";
        if (sRebindStreak >= REBIND_MAX_STREAK) {
            setRebindDisabled(ctx, true);
            return "disabled";
        }
        try {
            requestRebind(cn);
        } catch (Throwable t) {
            return "error:" + t;
        }
        sLastRebindAt = now;
        sRebindStreak++;
        return "ok";
    }

    /** 显式复活入口（LocalBridgeService 启动/onStartCommand）：清零护栏并强制尝试一次重绑。 */
    public static synchronized String forceRebind(android.content.Context ctx, ComponentName cn) {
        sRebindStreak = 0;
        sLastRebindAt = 0;
        setRebindDisabled(ctx, false);
        if (instance != null) return "already_connected";
        try {
            requestRebind(cn);
            sLastRebindAt = System.currentTimeMillis();
            sRebindStreak = 1;
            return "ok";
        } catch (Throwable t) {
            return "error:" + t;
        }
    }

    /** 护栏状态（进 status 呈现）。 */
    public static JSONObject rebindState(android.content.Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("connected", instance != null);
            o.put("rebindDisabled", rebindDisabled(ctx));
            o.put("rebindStreak", sRebindStreak);
            o.put("lastRebindAt", sLastRebindAt);
            o.put("lastConnectAt", sLastConnectAt);
        } catch (Throwable ignored) {
        }
        return o;
    }

    // 0.10.5：双保险——监听连上时顺手把桥服务拉起来。系统绑定服务
    // 回调期间起 specialUse 前台服务应有后台启动豁免；万一被厂商
    // 拦截抛异常也要吞掉，绝不能让监听服务本身崩溃解绑。
    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        try {
            Intent svc = new Intent(this, LocalBridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {
        }
        instance = this;
        // 连上 = 护栏清零：连续失败计数归零；之前若因拒绑停手过，此刻自动解除
        sLastConnectAt = System.currentTimeMillis();
        sRebindStreak = 0;
        setRebindDisabled(this, false);
        backfillNow();
        if (backfill == null) {
            backfill = Executors.newSingleThreadScheduledExecutor();
            backfill.scheduleWithFixedDelay(new Runnable() {
                @Override public void run() { backfillNow(); }
            }, 30, 30, TimeUnit.SECONDS);
        }
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        super.onListenerDisconnected();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    NotifListener.requestRebindGuarded(NotifListener.this, new ComponentName(
                            NotifListener.this, NotifListener.class));
                } catch (Throwable ignored) {
                }
            }
        }, 1000);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        if (backfill != null) backfill.shutdownNow();
        super.onDestroy();
    }

    /** 补录当前通知栏里的全部通知（去重后落行）。 */
    private void backfillNow() {
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return;
            for (StatusBarNotification sbn : active) record(sbn);
        } catch (Throwable ignored) {
        }
    }

    /** 供 Service 外触发一次补录（0.11.0 前由 FreezeWatch 解冻回调调，今由唤醒路径调）。 */
    public static void backfillNowStatic() {
        NotifListener s = instance;
        if (s != null) s.backfillNow();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        record(sbn);
    }

    private void record(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            String dedupe = sbn.getKey() + "@" + sbn.getPostTime();
            synchronized (SEEN) {
                if (!SEEN.add(dedupe)) return;
                if (SEEN.size() > 4000) SEEN.clear();
            }
            Notification n = sbn.getNotification();
            Bundle e = (n != null) ? n.extras : null;
            JSONObject o = new JSONObject();
            o.put("t", sbn.getPostTime());
            o.put("pkg", sbn.getPackageName());
            o.put("key", sbn.getKey());
            String title = getString(e, Notification.EXTRA_TITLE);
            if (title == null) title = getString(e, Notification.EXTRA_CONVERSATION_TITLE);
            o.put("title", title == null ? JSONObject.NULL : title);
            String text = getString(e, Notification.EXTRA_TEXT);
            if (text == null) text = getString(e, Notification.EXTRA_BIG_TEXT);
            if (text == null && n != null && n.tickerText != null) {
                text = n.tickerText.toString();
            }
            o.put("text", text == null ? JSONObject.NULL : text);
            appendLine(o.toString());
        } catch (Throwable ignored) {
            // Recording must never break notification delivery.
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // Intentionally not recorded: the log is an arrival record.
    }

    private static String getString(Bundle e, String key) {
        if (e == null) return null;
        try {
            CharSequence cs = e.getCharSequence(key);
            return cs != null ? cs.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void appendLine(String line) {
        synchronized (LOCK) {
            try {
                File f = new File(getFilesDir(), FILE_NAME);
                FileOutputStream fos = new FileOutputStream(f, true);
                try {
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                } finally {
                    fos.close();
                }
                if (f.length() > MAX_BYTES) trim(f);
            } catch (Throwable ignored) {
            }
        }
    }

    // 0.10.5：改为包级静态，供 ShellA11yService.logToastLine 复用；
    // 本方法只用静态 KEEP_BYTES 与局部变量，无实例状态。
    static void trim(File f) {
        try {
            long len = f.length();
            long skip = len - KEEP_BYTES;
            if (skip <= 0) return;
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            raf.seek(skip);
            // Drop the partial first line.
            int b;
            while ((b = raf.read()) != -1) {
                if (b == '\n') break;
            }
            byte[] tail = new byte[(int) (len - raf.getFilePointer())];
            raf.readFully(tail);
            raf.close();
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(tail);
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
