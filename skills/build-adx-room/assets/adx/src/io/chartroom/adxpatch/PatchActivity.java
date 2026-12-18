package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.unity3d.player.UnityPlayerActivity;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PatchActivity extends UnityPlayerActivity {
    @Override public File getExternalFilesDir(String type) {
        return type == null ? PatchStorage.ROOT : super.getExternalFilesDir(type);
    }

    @Override public File[] getExternalFilesDirs(String type) {
        return type == null ? new File[]{PatchStorage.ROOT} : super.getExternalFilesDirs(type);
    }

    private static final String TAG = "AdxPatch";
    private RoomDialog roomDialog;
    private ChartRefresh chartRefresh;
    private GameDisplayRate displayRate;
    private TextView countdown;
    private TextView roomEntry;
    private LinearLayout roomOverlay;
    private final ExecutorService importWorker = Executors.newSingleThreadExecutor();
    private final Handler importMain = new Handler(Looper.getMainLooper());
    private final Runnable scanAgain = () -> scanImportedCharts(false);
    private FileObserver inboxObserver;
    private boolean scanning;
    private boolean reportScan;
    private boolean importResumed;
    private boolean inboxChanged;
    private final Runnable refreshInbox = () -> {
        if (inboxChanged && importResumed && !scanning) {
            inboxChanged = false;
            refreshImportedCharts();
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        roomDialog = new RoomDialog(this);
        chartRefresh = new ChartRefresh(this);
        displayRate = new GameDisplayRate(this);
        displayRate.apply();

        TextView entry = roomEntry = new TextView(this);
        entry.setText("联机");
        entry.setTextColor(RoomStyle.ACCENT);
        entry.setTextSize(12);
        entry.setGravity(Gravity.CENTER);
        entry.setMaxLines(2);
        entry.setContentDescription("打开联机房间");
        entry.setFocusable(true);
        entry.setBackground(RoomStyle.card(this, RoomStyle.PANEL, RoomStyle.BORDER, 11));
        entry.setElevation(dp(4));
        entry.setOnClickListener(view -> roomDialog.show());
        entry.setOnLongClickListener(view -> { showDiagnostics(); return true; });

        roomOverlay = new LinearLayout(this);
        roomOverlay.setOrientation(LinearLayout.VERTICAL);
        roomOverlay.setGravity(Gravity.END);
        roomOverlay.setElevation(dp(4));
        roomOverlay.addView(entry, new LinearLayout.LayoutParams(dp(64), dp(44)));
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        placement.setMargins(dp(10), dp(10), dp(10), 0);
        addContentView(roomOverlay, placement);
        roomOverlay.setOnApplyWindowInsetsListener((view, insets) -> {
            updatePlacement(view, insets);
            return insets;
        });
        roomOverlay.requestApplyInsets();
        Log.i(TAG, "Overlay attached in " + getPackageName());
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (roomDialog == null || !roomDialog.onActivityResult(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    void refreshImportedCharts() {
        if (chartRefresh != null) chartRefresh.refreshCharts();
    }

    void scanImportedCharts(boolean report) {
        if (!importResumed || isDestroyed()) return;
        reportScan |= report;
        if (scanning) return;
        importMain.removeCallbacks(scanAgain);
        scanning = true;
        importWorker.execute(() -> {
            ImportInbox.Result scan = new ImportInbox.Result();
            String error = null;
            try {
                scan = ImportInbox.scan(this, report);
            } catch (Exception failure) {
                error = failure.getMessage();
                Log.w("AdxImport", "Could not scan import inbox", failure);
            }
            final int count = scan.imported;
            final int failedArchives = scan.failedArchives;
            final String failure = error;
            runOnUiThread(() -> {
                scanning = false;
                if (isDestroyed()) return;
                inboxChanged |= count > 0;
                if (inboxChanged && importResumed) {
                    importMain.removeCallbacks(refreshInbox);
                    importMain.postDelayed(refreshInbox, reportScan ? 0 : 1200);
                }
                if (reportScan || count > 0 && importResumed) {
                    String result = failure != null ? failure : count > 0 ? "已导入 " + count + " 首谱面"
                            : failedArchives > 0 ? "导入目录有 ZIP 谱包未能导入" : "导入目录没有新谱面";
                    if (failure == null && count > 0 && failedArchives > 0) {
                        result += "，" + failedArchives + " 个 ZIP 谱包未能导入";
                    }
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show();
                }
                reportScan = false;
                // A directory transfer can add or finish files below the watched root.
                if (importResumed) importMain.postDelayed(scanAgain, 5000);
            });
        });
    }

    void showRoomChatNotice(String sender, String unread) {
        if (roomEntry == null) return;
        boolean pending = !unread.isEmpty();
        roomEntry.setTextSize(pending ? 11 : 12);
        roomEntry.setTextColor(pending ? RoomStyle.WAITING : RoomStyle.ACCENT);
        CharSequence shortName = android.text.TextUtils.ellipsize(
                sender, roomEntry.getPaint(), dp(58), android.text.TextUtils.TruncateAt.END);
        roomEntry.setText(pending ? "联机 " + unread + "\n" + shortName : "联机");
        roomEntry.setContentDescription(pending ? sender + " 发来消息，" + unread + " 条未读，打开联机房间"
                : "打开联机房间");
    }

    void addLiveRoomScore(View view) {
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        placement.gravity = Gravity.END;
        placement.topMargin = dp(8);
        roomOverlay.addView(view, placement);
    }

    @Override protected void onResume() {
        super.onResume();
        if (roomDialog != null) roomDialog.setResumed(true);
        if (displayRate != null) displayRate.apply();
        importResumed = true;
        inboxObserver = new FileObserver(new File(PatchStorage.ROOT, "import").getPath(),
                FileObserver.CREATE | FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override public void onEvent(int event, String path) {
                importMain.post(() -> {
                    if (!importResumed) return;
                    importMain.removeCallbacks(scanAgain);
                    importMain.removeCallbacks(refreshInbox);
                    importMain.postDelayed(scanAgain, 650);
                });
            }
        };
        inboxObserver.startWatching();
        scanImportedCharts(false);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && displayRate != null) displayRate.apply();
        if (focused && chartRefresh != null) chartRefresh.onGameFocused();
    }

    @Override protected void onPause() {
        stopWatchingInbox();
        if (roomDialog != null) roomDialog.setResumed(false);
        if (displayRate != null) displayRate.pause();
        super.onPause();
    }

    void showRoomCountdown(int seconds) {
        if (seconds <= 0) {
            if (countdown != null) countdown.setVisibility(View.GONE);
            return;
        }
        if (countdown == null) {
            countdown = new TextView(this);
            countdown.setGravity(Gravity.CENTER);
            countdown.setTextColor(RoomStyle.ACCENT);
            countdown.setTextSize(22);
            countdown.setPadding(dp(22), dp(10), dp(22), dp(10));
            countdown.setBackground(RoomStyle.card(this, RoomStyle.PANEL, RoomStyle.BORDER, 12));
            countdown.setElevation(dp(4));
            FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            placement.topMargin = dp(45);
            addContentView(countdown, placement);
        }
        countdown.setText("房间开局 · " + seconds);
        countdown.setVisibility(View.VISIBLE);
    }

    @Override protected void onDestroy() {
        stopWatchingInbox();
        importWorker.shutdownNow();
        if (displayRate != null) displayRate.close();
        if (roomDialog != null) roomDialog.close();
        if (chartRefresh != null) chartRefresh.close();
        super.onDestroy();
    }

    private void stopWatchingInbox() {
        importResumed = false;
        importMain.removeCallbacks(refreshInbox);
        importMain.removeCallbacks(scanAgain);
        if (inboxObserver != null) {
            inboxObserver.stopWatching();
            inboxObserver = null;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void updatePlacement(View overlay, WindowInsets insets) {
        int top = insets.getSystemWindowInsetTop();
        int right = insets.getSystemWindowInsetRight();
        if (android.os.Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
            top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
            right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
        }
        ViewGroup.MarginLayoutParams position = (ViewGroup.MarginLayoutParams) overlay.getLayoutParams();
        int newTop = top + dp(10);
        int newRight = right + dp(10);
        if (position.topMargin != newTop || position.rightMargin != newRight) {
            position.topMargin = newTop;
            position.rightMargin = newRight;
            overlay.setLayoutParams(position);
        }
    }

    private void showDiagnostics() {
        File directory = getExternalFilesDir(null);
        File levels = directory == null ? null : new File(directory, "levels");
        File cache = directory == null ? null : new File(directory, "cache");
        OriginalSelection selection = OriginalSelection.read();
        String unityPath = OriginalSelection.storagePath();
        String text = "基于 AstroDX 2.2.0.0023 的入口试验\n\n"
                + "应用 ID　" + getPackageName() + "\n"
                + "联机版目录　" + directory + "\n"
                + "Unity 存档路径　" + (unityPath == null ? "暂未读取到" : unityPath) + "\n"
                + "显示刷新率　" + displayRate.current() + "\n"
                + "独立谱面目录　" + describe(levels, true) + "\n"
                + "独立缓存　" + describe(cache, false) + "\n"
                + "当前谱面　" + (selection == null ? "未读取到" : selection.title + " · " + selection.id);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("补丁诊断")
                .setMessage(text)
                .setPositiveButton("返回游戏", null)
                .show();
        Log.i(TAG, "Patch storage: " + directory + ", Unity persistent data: " + unityPath);
    }

    private static String describe(File file, boolean directory) {
        if (file == null) return "存储暂不可用";
        return (directory ? file.isDirectory() : file.isFile()) ? "已存在" : "尚未创建";
    }
}
