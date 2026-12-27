package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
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
    private OfficialDataSync officialData;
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

    private long firstFocusAt;
    private boolean hasGameFrame;
    private boolean checkingFrame;

    private static android.view.SurfaceView surfaceOf(View view) {
        if (view instanceof android.view.SurfaceView && view.isShown()) return (android.view.SurfaceView) view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view;
            for (int i = 0; i < parent.getChildCount(); ++i) {
                android.view.SurfaceView child = surfaceOf(parent.getChildAt(i));
                if (child != null) return child;
            }
        }
        return null;
    }

    private void showWhenActive(boolean diagnostics) {
        if (!importResumed || isFinishing() || isDestroyed() || !hasWindowFocus()) return;
        hasGameFrame = true;
        if (diagnostics) showDiagnostics(); else roomDialog.show();
    }

    private void loadingGame() {
        Toast.makeText(this, "游戏正在启动，进入曲库后再点联机", Toast.LENGTH_SHORT).show();
    }

    // An Android overlay can steal focus during Unity startup, before its scripting runtime is ready.
    // Check the game's own surface only on the first tap. No pixels are read by the app or saved.
    private void openWhenReady(boolean diagnostics) {
        if (checkingFrame || isDestroyed()) return;
        if (hasGameFrame) { showWhenActive(diagnostics); return; }
        long elapsed = android.os.SystemClock.uptimeMillis() - firstFocusAt;
        if (firstFocusAt == 0 || elapsed < 4000) { loadingGame(); return; }
        android.view.SurfaceView surface = surfaceOf(getWindow().getDecorView());
        if (android.os.Build.VERSION.SDK_INT < 26 || surface == null) {
            if (elapsed >= 9000) showWhenActive(diagnostics); else loadingGame();
            return;
        }
        if (!surface.getHolder().getSurface().isValid()) { loadingGame(); return; }
        checkingFrame = true;
        android.graphics.Bitmap probe = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.view.PixelCopy.request(surface, new android.graphics.Rect(0, 0, 1, 1), probe, status -> {
                probe.recycle();
                checkingFrame = false;
                if (isFinishing() || isDestroyed() || !importResumed) return;
                if (status == android.view.PixelCopy.SUCCESS ||
                        (status != android.view.PixelCopy.ERROR_SOURCE_NO_DATA && elapsed >= 12000)) {
                    showWhenActive(diagnostics);
                } else loadingGame();
            }, importMain);
        } catch (RuntimeException unavailable) {
            checkingFrame = false;
            probe.recycle();
            if (elapsed >= 12000) showWhenActive(diagnostics); else loadingGame();
        }
    }

    @Override protected void onCreate(Bundle state) {
        OfficialDataSync.beforeGameStarts(this);
        super.onCreate(state);
        roomDialog = new RoomDialog(this);
        officialData = new OfficialDataSync(this);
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
        entry.setOnClickListener(view -> openWhenReady(false));
        entry.setOnLongClickListener(view -> { openWhenReady(true); return true; });

        roomOverlay = new LinearLayout(this);
        roomOverlay.setOrientation(LinearLayout.VERTICAL);
        roomOverlay.setGravity(Gravity.END);
        roomOverlay.setElevation(dp(4));
        // The scoreboard stays anchored even when the entry moves.
        FrameLayout layer = new FrameLayout(this);
        layer.addView(entry, new FrameLayout.LayoutParams(dp(64), dp(44), Gravity.TOP | Gravity.LEFT));
        addContentView(layer, new FrameLayout.LayoutParams(-1, -1));
        EntryDrag drag = new EntryDrag(layer);
        entry.setOnTouchListener(drag);
        layer.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> drag.place());
        layer.setOnApplyWindowInsetsListener((v, insets) -> {
            drag.updateBounds(insets);
            return insets;
        });
        layer.requestApplyInsets();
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

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (officialData == null || !officialData.onRequestPermissionsResult(requestCode)) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (roomDialog == null || !roomDialog.onActivityResult(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    void refreshImportedCharts() {
        if (officialData != null) officialData.refreshCharts();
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

    void showOfficialData() {
        if (officialData != null) officialData.show();
    }

    void importOfficialCharts() {
        if (officialData != null) officialData.pickCharts();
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
        placement.topMargin = dp(52);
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
        if (focused && firstFocusAt == 0) firstFocusAt = android.os.SystemClock.uptimeMillis();
        if (focused && displayRate != null) displayRate.apply();
        if (focused && officialData != null) officialData.onGameFocused();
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
        if (officialData != null) officialData.close();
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

    private final class EntryDrag implements View.OnTouchListener {
        private final FrameLayout layer;
        private final int slop = ViewConfiguration.get(PatchActivity.this).getScaledTouchSlop();
        private final android.content.SharedPreferences prefs = getSharedPreferences("room.entry", MODE_PRIVATE);
        private float x = prefs.getFloat("x", 1f);
        private float y = prefs.getFloat("y", 0f);
        private int left, top, right, bottom;
        private float startX, startY, downX, downY;
        private boolean dragging;

        EntryDrag(FrameLayout layer) {
            this.layer = layer;
            left = top = right = bottom = dp(10);
        }

        void updateBounds(WindowInsets insets) {
            left = insets.getSystemWindowInsetLeft();
            top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight();
            bottom = insets.getSystemWindowInsetBottom();
            if (android.os.Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                bottom = Math.max(bottom, insets.getDisplayCutout().getSafeInsetBottom());
            }
            left += dp(10);
            top += dp(10);
            right += dp(10);
            bottom += dp(10);
            place();
        }

        private int rangeX() { return Math.max(0, layer.getWidth() - left - right - roomEntry.getWidth()); }
        private int rangeY() { return Math.max(0, layer.getHeight() - top - bottom - roomEntry.getHeight()); }

        void place() {
            roomEntry.setX(left + x * rangeX());
            roomEntry.setY(top + y * rangeY());
        }

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragging = false;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    startX = view.getX();
                    startY = view.getY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (!dragging) {
                        if (dx * dx + dy * dy <= slop * slop) return false;
                        dragging = true;
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        view.onTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (rangeX() > 0) x = Math.max(0f, Math.min(1f, (startX + dx - left) / rangeX()));
                    if (rangeY() > 0) y = Math.max(0f, Math.min(1f, (startY + dy - top) / rangeY()));
                    place();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        prefs.edit().putFloat("x", x).putFloat("y", y).apply();
                        return true;
                    }
                    break;
            }
            return dragging;
        }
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
        String text = "AstroDX 联机版 2.2.0.0023-r27\n\n"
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
