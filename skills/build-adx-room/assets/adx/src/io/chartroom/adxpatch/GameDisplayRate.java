package io.chartroom.adxpatch;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

final class GameDisplayRate implements SurfaceHolder.Callback {
    private static final String TAG = "AdxDisplayRate";

    private final Activity activity;
    private SurfaceHolder holder;
    private Display.Mode preferredMode;
    private int requestedPowerKeeperRate;

    GameDisplayRate(Activity activity) { this.activity = activity; }

    void apply() {
        Display display = activity.getWindowManager().getDefaultDisplay();
        int target = OfficialDataSync.configuredFrameRate(activity.getExternalFilesDir(null));
        Display.Mode previous = preferredMode;
        preferredMode = null;
        Display.Mode current = display.getMode();
        if (target > 0) {
            for (Display.Mode mode : display.getSupportedModes()) {
                if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight()
                        && Math.abs(mode.getRefreshRate() - target) < 0.5f) {
                    preferredMode = mode;
                    break;
                }
            }
        }
        WindowManager.LayoutParams attributes = activity.getWindow().getAttributes();
        if (preferredMode != null || previous != null) {
            int id = preferredMode == null ? 0 : preferredMode.getModeId();
            if (attributes.preferredDisplayModeId != id) {
                attributes.preferredDisplayModeId = id;
                attributes.preferredRefreshRate = preferredMode == null ? 0 : preferredMode.getRefreshRate();
                activity.getWindow().setAttributes(attributes);
                Log.i(TAG, "Requested display mode " + id + " at " + attributes.preferredRefreshRate + " Hz");
            }
        }
        if (preferredMode != null) requestPowerKeeperRate(target);
        if (Build.VERSION.SDK_INT < 30) return;
        SurfaceView surface = findSurface(activity.findViewById(android.R.id.content));
        SurfaceHolder next = surface == null ? null : surface.getHolder();
        if (next != holder) {
            close();
            holder = next;
            if (holder != null) holder.addCallback(this);
        }
        if (holder != null && (preferredMode != null || previous != null)) setSurfaceRate(holder);
    }

    private void requestPowerKeeperRate(int rate) {
        if (rate <= 60 || rate == requestedPowerKeeperRate
                || !"Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)) return;
        requestedPowerKeeperRate = rate;
        Intent request = new Intent("com.xiaomi.joyose.OVERRIDE_GAME_FRESHRATE")
                .setPackage("com.miui.powerkeeper")
                .putExtra("override_pkg_name", activity.getPackageName())
                .putExtra("override_freshrate", rate);
        try {
            activity.sendBroadcast(request);
            Log.i(TAG, "Sent PowerKeeper request for " + rate + " Hz");
        } catch (SecurityException error) {
            Log.w(TAG, "PowerKeeper rejected the refresh-rate request", error);
        }
    }

    void pause() {
        requestedPowerKeeperRate = 0;
    }

    private static SurfaceView findSurface(View view) {
        if (view instanceof SurfaceView && view.getVisibility() == View.VISIBLE) return (SurfaceView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                SurfaceView surface = findSurface(group.getChildAt(i));
                if (surface != null) return surface;
            }
        }
        return null;
    }

    private void setSurfaceRate(SurfaceHolder holder) {
        if (Build.VERSION.SDK_INT < 30) return;
        Surface surface = holder.getSurface();
        if (!surface.isValid()) return;
        float hz = preferredMode == null ? 0 : preferredMode.getRefreshRate();
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ALWAYS);
            } else surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
        } catch (IllegalArgumentException | IllegalStateException error) {
            Log.w(TAG, "The game surface changed before its refresh request", error);
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (preferredMode != null) setSurfaceRate(holder);
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (preferredMode != null) setSurfaceRate(holder);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {}

    void close() {
        if (holder == null) return;
        holder.removeCallback(this);
        holder = null;
    }

    String current() {
        float hz = activity.getWindowManager().getDefaultDisplay().getRefreshRate();
        return Math.round(hz) + " Hz" + (preferredMode == null ? ""
                : " · 请求 " + Math.round(preferredMode.getRefreshRate()) + " Hz");
    }
}
