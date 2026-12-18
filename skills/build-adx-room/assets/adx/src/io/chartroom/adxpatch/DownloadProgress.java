package io.chartroom.adxpatch;

import android.content.Context;
import android.content.res.ColorStateList;
import android.os.SystemClock;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.Locale;

final class DownloadProgress {
    private volatile Snapshot snapshot = new Snapshot("", "正在连接谱包服务", 0, -1, false);

    void begin(String caption, String title) {
        snapshot = new Snapshot(caption, title, 0, -1, false);
    }

    void status(String title) {
        Snapshot current = snapshot;
        snapshot = new Snapshot(current.caption, title, current.received, current.total, false);
    }

    void bytes(int received, long total) {
        Snapshot current = snapshot;
        if (!current.receiving || received == total || SystemClock.elapsedRealtime() - current.updated >= 100) {
            snapshot = new Snapshot(current.caption, "正在下载谱包", received, total, true);
        }
    }

    void received(int received, long total) {
        snapshot = new Snapshot(snapshot.caption, "正在校验谱包", received, total, false);
    }

    static String sizeLabel(long bytes) {
        if (bytes < 1024) return bytes + " B";
        return bytes < 1024 * 1024 ? String.format(Locale.ROOT, "%.0f KiB", bytes / 1024.0)
                : String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024));
    }

    private static final class Snapshot {
        final String caption, title;
        final int received;
        final long total;
        final boolean receiving;
        final long updated = SystemClock.elapsedRealtime();

        Snapshot(String caption, String title, int received, long total, boolean receiving) {
            this.caption = caption;
            this.title = title;
            this.received = received;
            this.total = total;
            this.receiving = receiving;
        }
    }

    static final class Panel extends LinearLayout {
        private final DownloadProgress model;
        private final TextView caption, title, detail;
        private final ProgressBar bar;
        private final Runnable tick = this::update;
        private boolean stopping;

        Panel(Context context, DownloadProgress model) {
            super(context);
            this.model = model;
            setOrientation(VERTICAL);
            setPadding(RoomStyle.dp(context, 12), RoomStyle.dp(context, 10),
                    RoomStyle.dp(context, 12), RoomStyle.dp(context, 10));
            setBackground(RoomStyle.card(context, RoomStyle.CARD, RoomStyle.BORDER, 12));
            caption = RoomStyle.text(context, "", 12, RoomStyle.MUTED, false);
            caption.setMaxLines(2);
            title = RoomStyle.text(context, "", 14, RoomStyle.TEXT, true);
            detail = RoomStyle.text(context, "", 12, RoomStyle.MUTED, false);
            bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            bar.setContentDescription("谱包下载进度");
            bar.setMax(100);
            bar.setIndeterminate(true);
            bar.setProgressTintList(ColorStateList.valueOf(RoomStyle.ACCENT));
            bar.setIndeterminateTintList(ColorStateList.valueOf(RoomStyle.ACCENT));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(RoomStyle.BORDER));
            addView(caption);
            RoomStyle.add(this, title, 3);
            RoomStyle.add(this, bar, 4);
            RoomStyle.add(this, detail, 3);
        }

        void stopping() { stopping = true; }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            update();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        private void update() {
            Snapshot state = model.snapshot;
            long idle = (SystemClock.elapsedRealtime() - state.updated) / 1000;
            boolean known = state.total > 0;
            int percent = known ? (int) Math.min(100, 100L * state.received / state.total) : 0;
            String amount = known ? sizeLabel(state.received) + " / " + sizeLabel(state.total) + " · " + percent + "%"
                    : state.receiving || state.received > 0 ? "已接收 " + sizeLabel(state.received) : "";
            if (idle >= 5) {
                String wait = state.receiving ? idle + " 秒未收到新数据" : "已等待 " + idle + " 秒";
                amount = amount.isEmpty() ? wait : amount + " · " + wait;
            }
            caption.setText(state.caption);
            caption.setVisibility(state.caption.isEmpty() ? View.GONE : View.VISIBLE);
            title.setText(stopping ? "当前谱面处理后停止下载" : state.title);
            bar.setIndeterminate(!known && (state.receiving || state.received == 0));
            if (!bar.isIndeterminate()) bar.setProgress(known ? percent : 100);
            detail.setText(amount);
            detail.setVisibility(amount.isEmpty() ? View.GONE : View.VISIBLE);
            postDelayed(tick, 200);
        }
    }
}
