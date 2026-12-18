package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

final class RoomStyle {
    static final int PANEL = 0xFF111B2B;
    static final int CARD = 0xFF19273A;
    static final int BORDER = 0xFF2D425B;
    static final int TEXT = 0xFFF3F7FC;
    static final int MUTED = 0xFFB2C2D7;
    static final int ACCENT = 0xFF85E8D7;
    static final int INK = 0xFF0D282B;
    static final int WAITING = 0xFFFFD397;
    private static final int[] PLAYER_COLORS = {
            0xFF85E8D7, 0xFFFFD080, 0xFF9ABEFF, 0xFFECACFC,
            0xFFFFA099, 0xFFB9E98A, 0xFF80D7FF, 0xFFF4A8C8
    };
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static int dp(Context context, int size) {
        return Math.round(context.getResources().getDisplayMetrics().density * size);
    }

    static int playerColor(int rosterIndex) {
        return PLAYER_COLORS[rosterIndex % PLAYER_COLORS.length];
    }

    static GradientDrawable card(Context context, int color, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        if (stroke != 0) shape.setStroke(dp(context, 1), stroke);
        return shape;
    }

    static TextView text(Context context, CharSequence value, int size, int color, boolean emphasis) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (emphasis) text.setTypeface(MEDIUM);
        return text;
    }

    static TextView badge(Context context, String value, int color) {
        TextView badge = text(context, value, 12, color, true);
        badge.setBackground(card(context, PANEL, 0, 9));
        badge.setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4));
        return badge;
    }

    static void button(Button button, boolean primary) {
        button(button, primary, RoomUi.BUILTIN);
    }

    static void button(Button button, boolean primary, RoomUi ui) {
        Context context = button.getContext();
        button.setAllCaps(false);
        button.setTypeface(MEDIUM);
        button.setTextSize(14);
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{0xFF8896A9, primary ? ui.ink : TEXT}));
        button.setMinHeight(dp(context, 43));
        button.setMinimumHeight(dp(context, 43));
        button.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, card(context, ui.panel, ui.border, 10));
        background.addState(new int[]{}, card(context, primary ? ui.accent : ui.card, primary ? 0 : ui.border, 10));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x2685E8D7), background, null));
    }

    static void window(AlertDialog dialog, int widthDp) {
        window(dialog, widthDp, RoomUi.BUILTIN);
    }

    static void window(AlertDialog dialog, int widthDp, RoomUi ui) {
        Window window = dialog.getWindow();
        if (window == null) return;
        Context context = dialog.getContext();
        int width = context.getResources().getDisplayMetrics().widthPixels - dp(context, 36);
        window.setBackgroundDrawable(card(context, ui.panel, ui.border, ui.radius));
        window.setLayout(Math.min(width, dp(context, widthDp)), ViewGroup.LayoutParams.WRAP_CONTENT);
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button button = dialog.getButton(which);
            if (button != null) button.setTextColor(ui.accent);
        }
    }

    static void add(LinearLayout body, android.view.View view, int space) {
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-1, -2);
        placement.topMargin = dp(body.getContext(), space);
        body.addView(view, placement);
    }
}
