package io.github.catbreast.droidstage;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Programmatic UI: bridge state, local_token editor, curtain gesture recorder. */
public class MainActivity extends Activity {

    private TextView statusView;
    private EditText tokenEdit;
    private EditText pinEdit;
    private TextView curtainSeqView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        startBridgeService();

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        statusView = new TextView(this);
        statusView.setTextSize(16);
        root.addView(statusView);

        Button refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                updateStatus();
            }
        });
        root.addView(refresh);

        TextView label = new TextView(this);
        label.setText("local_token (commd app_hello)");
        root.addView(label);

        tokenEdit = new EditText(this);
        tokenEdit.setSingleLine(true);
        tokenEdit.setText(prefs().getString(LocalBridge.KEY_TOKEN, LocalBridge.DEFAULT_TOKEN));
        root.addView(tokenEdit);

        TextView pinLabel = new TextView(this);
        pinLabel.setText("unlock PIN (lock.unlock, stored on-device only)");
        root.addView(pinLabel);

        pinEdit = new EditText(this);
        pinEdit.setSingleLine(true);
        pinEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinEdit.setText(prefs().getString("unlock_pin", ""));
        root.addView(pinEdit);

        Button save = new Button(this);
        save.setText("Save & restart bridge");
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String tok = tokenEdit.getText().toString().trim();
                String pin = pinEdit.getText().toString().trim();
                SharedPreferences.Editor ed = prefs().edit();
                ed.putString(LocalBridge.KEY_TOKEN, tok);
                if (pin.length() > 0) ed.putString("unlock_pin", pin);
                else ed.remove("unlock_pin");
                ed.apply();
                stopService(new Intent(MainActivity.this, LocalBridgeService.class));
                startBridgeService();
                updateStatus();
            }
        });
        root.addView(save);

        // ---- 黑屏遮罩手势设置 ----
        curtainSeqView = new TextView(this);
        curtainSeqView.setPadding(0, dp(16), 0, dp(6));
        root.addView(curtainSeqView);

        LinearLayout curtainRow = new LinearLayout(this);
        curtainRow.setOrientation(LinearLayout.HORIZONTAL);

        Button recordBtn = new Button(this);
        recordBtn.setText("录制黑屏手势");
        recordBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openGestureRecorder();
            }
        });
        curtainRow.addView(recordBtn);

        Button resetBtn = new Button(this);
        resetBtn.setText("恢复默认");
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Curtain.resetSequence(MainActivity.this);
                updateCurtainSeqView();
                Toast.makeText(MainActivity.this, "已恢复默认序列", Toast.LENGTH_SHORT).show();
            }
        });
        curtainRow.addView(resetBtn);
        root.addView(curtainRow);

        setContentView(scroll);
        updateStatus();
        updateCurtainSeqView();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
        updateCurtainSeqView();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void startBridgeService() {
        Intent i = new Intent(this, LocalBridgeService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private void updateStatus() {
        if (statusView == null) return;
        String s = "Bridge: " + LocalBridge.state;
        if (!LocalBridge.lastError.isEmpty()) {
            s += "\nLast error: " + LocalBridge.lastError;
        }
        statusView.setText(s);
    }

    private void updateCurtainSeqView() {
        if (curtainSeqView == null) return;
        int[] seq = Curtain.getSequence(this);
        if (Curtain.isDefaultSequence(this)) {
            curtainSeqView.setText("黑屏解锁手势：默认（" + Curtain.formatSequence(seq)
                    + "）\n[提示] 首次使用请录制自定义点击序列");
            curtainSeqView.setTextColor(Color.parseColor("#C62828"));
        } else {
            curtainSeqView.setText("黑屏解锁手势：已自定义（" + seq.length + " 步）");
            curtainSeqView.setTextColor(Color.parseColor("#2E7D32"));
        }
    }

    /** 全屏四角手势录制对话框：首遍点 3~8 下，第二遍确认一致后保存。 */
    private void openGestureRecorder() {
        final Dialog dlg = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final FrameLayout canvas = new FrameLayout(this);
        canvas.setBackgroundColor(Color.BLACK);

        final List<Integer> first = new ArrayList<Integer>();
        final List<Integer> second = new ArrayList<Integer>();
        final boolean[] confirming = {false};

        final TextView prompt = new TextView(this);
        prompt.setTextColor(Color.WHITE);
        prompt.setTextSize(16);
        prompt.setGravity(Gravity.CENTER);
        prompt.setPadding(dp(24), 0, dp(24), 0);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER;
        canvas.addView(prompt, plp);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        blp.topMargin = dp(110);

        final Button nextBtn = new Button(this);
        nextBtn.setText("下一步");
        nextBtn.setEnabled(false);

        final Button retryBtn = new Button(this);
        retryBtn.setText("重录");

        final Button cancelBtn = new Button(this);
        cancelBtn.setText("取消");

        bar.addView(retryBtn);
        bar.addView(nextBtn);
        bar.addView(cancelBtn);
        canvas.addView(bar, blp);

        final Runnable refreshPrompt = new Runnable() {
            @Override
            public void run() {
                if (!confirming[0]) {
                    int n = first.size();
                    prompt.setText("第 1 步：依次点击 3~8 个角\n已点 " + n + " 步"
                            + (n > 0 ? "（" + formatList(first) + "）" : ""));
                    nextBtn.setVisibility(View.VISIBLE);
                    nextBtn.setEnabled(n >= Curtain.MIN_SEQ_LEN && n <= Curtain.MAX_SEQ_LEN);
                } else {
                    prompt.setText("第 2 步（确认）：请再点一遍相同序列\n进度 "
                            + second.size() + " / " + first.size());
                    nextBtn.setVisibility(View.GONE);
                }
            }
        };

        nextBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (first.size() >= Curtain.MIN_SEQ_LEN) {
                    confirming[0] = true;
                    second.clear();
                    refreshPrompt.run();
                }
            }
        });
        retryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirming[0] = false;
                first.clear();
                second.clear();
                refreshPrompt.run();
            }
        });
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });

        int boxSize = dp(120);
        int[] gravities = {
                Gravity.TOP | Gravity.LEFT,
                Gravity.TOP | Gravity.RIGHT,
                Gravity.BOTTOM | Gravity.LEFT,
                Gravity.BOTTOM | Gravity.RIGHT
        };
        for (int i = 0; i < 4; i++) {
            final int corner = i;
            final TextView box = new TextView(this);
            box.setText(Curtain.cornerName(corner));
            box.setTextColor(Color.parseColor("#B0BEC5"));
            box.setTextSize(15);
            box.setGravity(Gravity.CENTER);
            box.setBackground(makeCornerBox(false));
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(boxSize, boxSize);
            clp.gravity = gravities[corner];
            box.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    box.setBackground(makeCornerBox(true));
                    box.postDelayed(new Runnable() {
                        @Override public void run() {
                            box.setBackground(makeCornerBox(false));
                        }
                    }, 180);
                    if (!confirming[0]) {
                        if (first.size() < Curtain.MAX_SEQ_LEN) {
                            first.add(corner);
                            if (first.size() == Curtain.MAX_SEQ_LEN) {
                                confirming[0] = true;
                                second.clear();
                            }
                            refreshPrompt.run();
                        }
                    } else {
                        second.add(corner);
                        if (second.size() < first.size()) {
                            refreshPrompt.run();
                            return;
                        }
                        int[] a = toIntArray(first);
                        int[] b = toIntArray(second);
                        if (Arrays.equals(a, b)) {
                            Curtain.setSequence(MainActivity.this, a);
                            dlg.dismiss();
                            updateCurtainSeqView();
                            Toast.makeText(MainActivity.this,
                                    "已保存黑屏手势（" + a.length + " 步）",
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            second.clear();
                            prompt.setText("两次点击不一致，请重新确认\n进度 0 / " + first.size());
                        }
                    }
                }
            });
            canvas.addView(box, clp);
        }

        refreshPrompt.run();
        dlg.setContentView(canvas);
        dlg.show();
    }

    private GradientDrawable makeCornerBox(boolean pressed) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(pressed ? Color.parseColor("#37474F") : Color.parseColor("#161A1D"));
        gd.setStroke(dp(2), pressed ? Color.parseColor("#80CBC4") : Color.parseColor("#546E7A"));
        return gd;
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    private static String formatList(List<Integer> list) {
        return Curtain.formatSequence(toIntArray(list));
    }
}
