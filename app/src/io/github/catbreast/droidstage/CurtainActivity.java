package io.github.catbreast.droidstage;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

/**
 * 遮罩的黑底 Activity（0.10.10）：全屏纯黑 + 沉浸模式（藏状态栏和
 * 导航栏），只给 Curtain 的悬浮层当底板用。它自己不处理任何输入、
 * 不调 startLockTask、不做任何锁定——真正的拦截和解除都在悬浮层。
 *
 * 为什么需要它：系统不让悬浮窗盖住状态栏（本层帧高永远是 3008，
 * 顶上 160px 是状态栏的地盘，底下 MainActivity 的白底会透出来显白）。
 * 只有 Activity 的沉浸模式能把状态栏藏掉。本层（悬浮窗）在它之上，
 * 负责吞触摸、四角点按解除、自动过期；浏览器打开时浏览器 Activity
 * 会盖掉本 Activity，但悬浮窗仍在最上，屏幕还是黑的（只是那会儿
 * 状态栏会短暂回来，是已知的小缺口）。
 */
public class CurtainActivity extends Activity {

    public static CurtainActivity instance;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        View v = new View(this);
        v.setBackgroundColor(Color.BLACK);
        setContentView(v);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 沉浸模式在焦点回来时可能被系统清掉，重新下发一次。
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // 返回键不做任何事（退出只认四角点按 / 远程撤 / 自动过期）。
    }

    public static void finishInstance() {
        if (instance != null) {
            try {
                instance.finish();
            } catch (Exception ignored) {
            }
        }
    }
}
