package io.chartroom.adxpatch;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.lang.reflect.Field;
import java.util.function.Consumer;

final class OriginalSelection {
    private static final boolean AVAILABLE;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean restartBlocked;
    private static final Runnable RESTART_GUARD = OriginalSelection::applyRestartGuard;
    static {
        boolean loaded;
        try {
            System.loadLibrary("adxselection");
            loaded = true;
        } catch (UnsatisfiedLinkError error) {
            Log.w("AdxPatch", "Original selection bridge unavailable", error);
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    final int id;
    final String relativePath;
    final String title;
    final String cover;

    private OriginalSelection(String[] fields) {
        id = Integer.parseInt(fields[0]);
        relativePath = fields[1];
        title = fields[2];
        cover = fields[3];
    }

    static OriginalSelection read() {
        if (!AVAILABLE) return null;
        String[] result = readNative();
        return result == null || result[1] == null || result[1].isEmpty() ? null : new OriginalSelection(result);
    }

    static String storagePath() { return AVAILABLE ? storagePathNative() : null; }

    String key() {
        return relativePath + "|" + id;
    }

    private static native boolean modsOffNative();
    static boolean modsOff() { return AVAILABLE && modsOffNative(); }

    boolean startGame() {
        return modsOff() && startNative(relativePath, id);
    }

    static void blockRoundRestart(boolean blocked) {
        if (!AVAILABLE || restartBlocked == blocked) return;
        restartBlocked = blocked;
        MAIN.removeCallbacks(RESTART_GUARD);
        applyRestartGuard();
    }

    private static void applyRestartGuard() {
        boolean blocked = restartBlocked;
        if (!onUnityThread(() -> blockRoundRestartNative(blocked), success -> {
            if (blocked && restartBlocked && !success) scheduleRestartGuard();
        }) && blocked) scheduleRestartGuard();
    }

    private static void scheduleRestartGuard() {
        MAIN.removeCallbacks(RESTART_GUARD);
        MAIN.postDelayed(RESTART_GUARD, 120);
    }

    static boolean returnFromResults(Consumer<Boolean> result) {
        return onUnityThread(OriginalSelection::returnFromResultsNative, result);
    }

    static boolean refreshLibrary() {
        return refreshLibrary(null);
    }

    static boolean refreshLibrary(Consumer<Boolean> result) {
        return onUnityThread(OriginalSelection::refreshNative, result);
    }

    static boolean selectChart(String relativePath, int difficulty, Consumer<Boolean> result) {
        return relativePath != null && !relativePath.isEmpty() && difficulty >= 1 && difficulty <= 8
                && onUnityThread(() -> selectNative(relativePath, difficulty), result);
    }

    private static boolean onUnityThread(UnityCommand task, Consumer<Boolean> result) {
        if (!AVAILABLE) return false;
        try {
            Class<?> type = Class.forName("com.unity3d.player.UnityPlayer");
            Activity activity = (Activity) type.getField("currentActivity").get(null);
            if (!(activity instanceof PatchActivity) || activity.isFinishing()) return false;
            Object player = activity.getClass().getMethod("getUnityPlayerConnection").invoke(activity);
            if (player == null) return false;
            // These fields belong to the Unity Android player shipped in ADX 2.2.0.0023.
            // Directly posting to its Looper also works while a dialog has window focus.
            Class<?> surfacePlayer = Class.forName("com.unity3d.player.UnityPlayerForActivityOrService");
            Field mainThread = surfacePlayer.getDeclaredField("m_MainThread");
            mainThread.setAccessible(true);
            Thread unityThread = (Thread) mainThread.get(player);
            if (unityThread == null) return false;
            Field eventHandler = unityThread.getClass().getDeclaredField("c");
            eventHandler.setAccessible(true);
            Handler handler = (Handler) eventHandler.get(unityThread);
            if (handler == null || handler.getLooper().getThread() != unityThread) return false;
            return handler.post(() -> {
                boolean success = Thread.currentThread() == unityThread
                        && !activity.isFinishing() && task.run();
                if (result != null) activity.runOnUiThread(() -> result.accept(success));
            });
        } catch (ReflectiveOperationException | LinkageError error) {
            Log.w("AdxSelection", "Unity main-thread dispatcher unavailable", error);
            return false;
        }
    }

    private static native String[] readNative();
    private static native String storagePathNative();
    private static native boolean startNative(String relativePath, int id);
    private static native boolean blockRoundRestartNative(boolean blocked);
    private static native boolean returnFromResultsNative();
    private static native boolean refreshNative();
    private static native boolean selectNative(String relativePath, int difficulty);

    private interface UnityCommand { boolean run(); }
}
