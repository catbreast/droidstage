package io.github.catbreast.droidstage;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Programmatic UI: bridge state, local_token editor, save+restart. */
public class MainActivity extends Activity {

    private TextView statusView;
    private EditText tokenEdit;
    private EditText pinEdit;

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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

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

        setContentView(root);
        updateStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(LocalBridge.PREFS, Context.MODE_PRIVATE);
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
}
