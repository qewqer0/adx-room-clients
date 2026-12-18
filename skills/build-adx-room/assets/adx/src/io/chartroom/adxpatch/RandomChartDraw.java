package io.chartroom.adxpatch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.ImageView;
import android.os.SystemClock;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

final class RandomChartDraw extends LinearLayout {
    private static final long DURATION = 3500;

    private final JSONObject draw;
    private final RoomUi ui;
    private final long revealAt;
    private final ImageView picture;
    private static final android.util.LruCache<String, Bitmap> images = new android.util.LruCache<>(12);
    static Bitmap artwork(JSONObject candidate) {
        String encoded = candidate.optString("thumbnail");
        if (encoded.isEmpty() || encoded.length() > 4800) return null;
        Bitmap cached = images.get(encoded);
        if (cached != null) return cached;
        try {
            byte[] bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth < 1 || bounds.outHeight < 1 || bounds.outWidth > 96 || bounds.outHeight > 96) return null;
            Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (image != null) images.put(encoded, image);
            return image;
        } catch (IllegalArgumentException invalid) { return null; }
    }

    private final TextView status;
    private final TextView title;
    private final TextView difficulty;
    private final ProgressBar progress;
    private final Runnable frame = this::update;
    private int shown = -1;

    RandomChartDraw(Context context, JSONObject draw, long serverNow, RoomUi ui) {
        super(context);
        this.draw = draw;
        this.ui = ui;
        revealAt = SystemClock.elapsedRealtime() + Math.min(DURATION, Math.max(0, draw.optLong("revealAt") - serverNow));
        setOrientation(VERTICAL);
        int pad = RoomStyle.dp(context, 12);
        setPadding(pad, pad, pad, pad);
        setBackground(RoomStyle.card(context, ui.card, ui.accent, 14));
        status = RoomStyle.text(context, ui.drawingLabel, 12, ui.accent, true);
        title = RoomStyle.text(context, "", 19, RoomStyle.TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        difficulty = RoomStyle.text(context, "", 12, RoomStyle.MUTED, false);
        picture = new ImageView(context);
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        addView(picture, new LayoutParams(-1, RoomStyle.dp(context, 82)));
        addView(status);
        RoomStyle.add(this, title, 5);
        RoomStyle.add(this, difficulty, 4);
        if (ui.drawProgress) {
            progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax((int) DURATION);
            progress.setProgressTintList(ColorStateList.valueOf(ui.accent));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(ui.border));
            RoomStyle.add(this, progress, 5);
        } else progress = null;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        update();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(frame);
        title.animate().cancel();
        super.onDetachedFromWindow();
    }

    private void update() {
        JSONArray choices = draw.optJSONArray("candidates");
        if (choices == null || choices.length() == 0) return;
        long remaining = revealAt - SystemClock.elapsedRealtime();
        if (progress != null) progress.setProgress((int) Math.min(DURATION, DURATION - remaining));
        if (remaining <= 0) {
            status.setText(ui.lockedLabel);
            resetTitle();
            show(winner(draw));
            return;
        }
        double fraction = (double) remaining / DURATION;
        double journey = "linear".equals(ui.easing) ? 1 - fraction : "strongBrake".equals(ui.easing)
                ? 1 - fraction * fraction * fraction : 1 - fraction * fraction;
        int turn = (int) (ui.steps * journey);
        int index = turn % choices.length();
        if (shown != index) {
            shown = index;
            resetTitle();
            show(choices.optJSONObject(index));
            animateTitle(turn);
        }
        postDelayed(frame, 50);
    }

    private void resetTitle() {
        title.animate().cancel();
        title.setAlpha(1f);
        title.setTranslationX(0);
        title.setScaleX(1f);
        title.setScaleY(1f);
    }

    private void animateTitle(int turn) {
        title.setAlpha(.45f);
        android.view.ViewPropertyAnimator animation = title.animate().alpha(1f).setDuration(ui.transitionMs);
        if ("slide".equals(ui.motion)) {
            title.setTranslationX(RoomStyle.dp(getContext(), ui.travel) * (turn % 2 == 0 ? 1 : -1));
            animation.translationX(0);
        } else if ("scale".equals(ui.motion)) {
            title.setScaleX(.8f);
            title.setScaleY(.8f);
            animation.scaleX(1f).scaleY(1f);
        }
        animation.start();
    }

    private void show(JSONObject candidate) {
        if (candidate == null) return;
        picture.setImageBitmap(artwork(candidate));
        title.setText(candidate.optString("title"));
        difficulty.setText("难度档位 " + candidate.optString("difficulty"));
    }

    static JSONObject winner(JSONObject draw) {
        String winner = draw.optString("winnerId");
        JSONArray choices = draw.optJSONArray("candidates");
        for (int i = 0; choices != null && i < choices.length(); i++) {
            JSONObject entry = choices.optJSONObject(i);
            if (entry != null && winner.equals(entry.optString("playerId"))) return entry;
        }
        return null;
    }
}
