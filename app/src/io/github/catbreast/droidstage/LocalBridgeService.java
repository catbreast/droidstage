package io.github.catbreast.droidstage;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** Foreground service hosting the LocalBridge loopback connection. */
public class LocalBridgeService extends Service {

    private static final String FG_CHANNEL_ID = "droidstage_fg";
    private static final int FG_ID = 1;

    private LocalBridge bridge;

    @Override
    public void onCreate() {
        super.onCreate();
        // 0.10.4：Android 15 起 BOOT_COMPLETED 里不许起 dataSync 前台服务
        // （抛 ForegroundServiceStartNotAllowedException），且 dataSync
        // 每 24 小时最多跑 6 小时；specialUse 不受这两条限制，桥是
        // 本地回环 IPC，用 specialUse 是正当类型。API 34 以下无此
        // 常量，沿用旧 dataSync 路径。
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(FG_ID, fgNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(FG_ID, fgNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(FG_ID, fgNotification());
        }
        bridge = new LocalBridge(this);
        bridge.start();
        // 0.11.0：FreezeWatch / Jobs / ApprovalStore 已随瘦身删除。
        // 解冻自愈不再靠 FreezeWatch 的 thaw 监听，改由三处兜底：
        // ① NotifListener 自身的重绑护栏 + 30 秒补录；
        // ② LocalBridge 的自动重连（1 秒起指数退避，上限 30 秒）；
        // ③ commd 按需唤醒（am start-foreground-service 走 onStartCommand
        //    的 forceRebind）。Jobs 的闹钟与审批卡也已随功能删除。
    }

    private Notification fgNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        FG_CHANNEL_ID, "DroidStage bridge", NotificationManager.IMPORTANCE_LOW));
            }
        }
        return new Notification.Builder(this, FG_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("DroidStage")
                .setContentText("Local bridge to commd")
                .setOngoing(true)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (bridge == null) {
            bridge = new LocalBridge(this);
            bridge.start();
        }
        try {
            NotifListener.forceRebind(this, new ComponentName(this, NotifListener.class));
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (bridge != null) bridge.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
