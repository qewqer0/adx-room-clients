package io.chartroom.adxpatch;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

final class ChartRefresh {
    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshRetry = this::tryRefreshCharts;
    private boolean refreshPending;
    private boolean refreshPosted;
    private int refreshGeneration;
    private long refreshUntil;
    private boolean closed;

    ChartRefresh(Activity activity) { this.activity = activity; }

    static int configuredFrameRate(File root) {
        if (root == null) return 0;
        File settings = new File(root, "settings.json");
        if (!settings.isFile()) return 0;
        try (DataInputStream input = new DataInputStream(new FileInputStream(settings))) {
            long size = settings.length();
            if (size <= 0 || size > 65536) return 0;
            byte[] data = new byte[(int) size];
            input.readFully(data);
            JSONObject graphics = new JSONObject(new String(data, StandardCharsets.UTF_8)).optJSONObject("Graphics");
            return graphics == null ? 0 : graphics.optInt("frame_rate_v2");
        } catch (Exception ignored) { return 0; }
    }

    void close() {
        closed = true;
        main.removeCallbacks(refreshRetry);
    }

    void refreshCharts() {
        refreshPending = true;
        refreshGeneration++;
        onGameFocused();
    }

    void onGameFocused() {
        if (closed || !refreshPending || !activity.hasWindowFocus()) return;
        refreshUntil = SystemClock.elapsedRealtime() + 30_000;
        main.removeCallbacks(refreshRetry);
        main.post(refreshRetry);
    }

    private void tryRefreshCharts() {
        if (closed || !refreshPending || refreshPosted || !activity.hasWindowFocus()
                || SystemClock.elapsedRealtime() >= refreshUntil) return;
        int generation = refreshGeneration;
        refreshPosted = OriginalSelection.refreshLibrary(refreshed -> {
            refreshPosted = false;
            if (closed) return;
            if (refreshed && generation == refreshGeneration) refreshPending = false;
            if (refreshPending) main.postDelayed(refreshRetry, 900);
        });
        if (!refreshPosted) main.postDelayed(refreshRetry, 900);
    }

}
