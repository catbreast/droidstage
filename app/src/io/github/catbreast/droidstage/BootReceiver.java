package io.github.catbreast.droidstage;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 开机自启：拉起桥服务。0.11.0 瘦身后 Jobs 已删除，不再装订任务闹钟。
 *
 * 旧壳的 autoConnect/token 门控未移植：新壳桥恒自启（回环连接 commd，
 * 令牌有默认值），无「未配对」状态。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Intent svc = new Intent(context, LocalBridgeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
            else context.startService(svc);
        } catch (Exception ignored) {
        }
    }
}
