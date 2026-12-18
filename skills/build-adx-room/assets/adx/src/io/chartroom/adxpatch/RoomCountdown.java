package io.chartroom.adxpatch;

import android.os.Handler;
import android.os.SystemClock;
import org.json.JSONObject;

final class RoomCountdown {
    interface Listener {
        void onScheduled();
        void onTick(int seconds);
        void onStart(boolean inForeground);
    }

    private final Handler main;
    private final Listener listener;
    private final Runnable tick = this::tick;
    private long offset;
    private long measured;
    private long rtt = Long.MAX_VALUE;
    private long deadline;
    private int seenRound;
    private boolean foreground;

    RoomCountdown(Handler main, Listener listener) {
        this.main = main;
        this.listener = listener;
    }

    void setForeground(boolean value) {
        foreground = value;
    }

    void observeClock(JSONObject room) {
        long reading = room.optLong("_measured");
        long delay = room.optLong("_rtt", Long.MAX_VALUE);
        if (reading > 0 && (delay < rtt || reading - measured >= 12000)) {
            offset = room.optLong("_offset");
            measured = reading;
            rtt = delay;
        }
    }

    long serverNow(JSONObject room) {
        return measured == 0 ? room.optLong("serverNow") : SystemClock.elapsedRealtime() + offset;
    }

    void update(JSONObject room, boolean ready) {
        String phase = room.optString("phase");
        int round = room.optInt("round");
        if (!ready || (!"scheduled".equals(phase) && !"playing".equals(phase))) {
            cancel();
            return;
        }
        if (round <= seenRound || measured == 0) return;
        long target = room.optLong("startAt") - offset;
        long remaining = target - SystemClock.elapsedRealtime();
        seenRound = round;
        if (remaining < -350) {
            listener.onStart(false);
            return;
        }
        deadline = target;
        listener.onScheduled();
        tick();
    }

    private void tick() {
        if (deadline == 0) return;
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining > 0) {
            if (foreground) listener.onTick((int) ((remaining + 999) / 1000));
            main.postDelayed(tick, ((remaining - 1) % 1000) + 1);
        } else {
            cancel();
            listener.onStart(foreground && remaining >= -350);
        }
    }

    private void cancel() {
        if (deadline == 0) return;
        deadline = 0;
        main.removeCallbacks(tick);
        listener.onTick(0);
    }

    void reset() {
        cancel();
        measured = 0;
        offset = 0;
        rtt = Long.MAX_VALUE;
        seenRound = 0;
    }
}
