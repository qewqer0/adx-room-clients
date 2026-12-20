package io.chartroom.adxpatch;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public final class StorageGateActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView message;
    private Button action;
    private boolean opening;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setPadding(padding, padding, padding, padding);
        layout.setBackgroundColor(0xff182333);
        message = new TextView(this);
        message.setGravity(Gravity.CENTER);
        message.setTextColor(0xffe8f2fc);
        message.setTextSize(17);
        message.setText("允许访问文件后，联机版会从 " + PatchStorage.ROOT + " 读取谱面和存档。");
        action = new Button(this);
        action.setText("授权文件访问");
        action.setOnClickListener(view -> {
            if (PatchStorage.hasAccess(this)) openGame();
            else requestAccess();
        });
        layout.addView(message);
        layout.addView(action);
        setContentView(layout);
    }

    @Override protected void onResume() {
        super.onResume();
        if (PatchStorage.hasAccess(this)) openGame();
    }

    private void requestAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException unavailable) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 1 && PatchStorage.hasAccess(this)) openGame();
    }

    private void openGame() {
        if (opening) return;
        opening = true;
        action.setEnabled(false);
        message.setText("正在准备联机版目录\n" + PatchStorage.ROOT);
        File legacy = getExternalFilesDir(null);
        worker.execute(() -> {
            try {
                PatchStorage.prepare();
                OfficialDataSync.migratePatchData(this, legacy, PatchStorage.ROOT);
                try {
                    ImportInbox.scan(this, false);
                } catch (Exception error) {
                    Log.w("AdxImport", "Import inbox not available at startup", error);
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    PatchStorage.activate();
                    Intent entry = getIntent();
                    Intent game = new Intent(entry).setClass(this, PatchActivity.class);
                    game.setFlags(entry.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
                    startActivity(game);
                    finish();
                });
            } catch (Exception error) {
                Log.e("AdxStorage", "Cannot prepare patch data root", error);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    opening = false;
                    message.setText("启动目录失败\n" + error.getMessage());
                    action.setText("重试");
                    action.setEnabled(true);
                });
            }
        });
    }

    @Override protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }
}
