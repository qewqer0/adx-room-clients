package io.chartroom.adxpatch;

import android.graphics.Color;
import java.io.IOException;
import org.json.JSONObject;

final class RoomUi {
    static final RoomUi BUILTIN = new RoomUi(0, new JSONObject(), new JSONObject());

    final int version;
    final boolean columns, playersFirst, actionsFirst;
    final int width, padding, gap, radius;
    final int panel, card, border, accent, ink;
    final String chartLabel, membersLabel;
    final String motion, easing, drawingLabel, lockedLabel;
    final int steps, transitionMs, travel;
    final boolean drawProgress;

    private RoomUi(int version, JSONObject room, JSONObject draw) {
        this.version = version;
        columns = "columns".equals(option(room, "layout", "columns", "stack"));
        playersFirst = "players".equals(option(room, "first", "chart", "players"));
        actionsFirst = "top".equals(option(room, "actions", "bottom", "top"));
        width = integer(room, "widthDp", 720, 440, 850);
        padding = integer(room, "paddingDp", 22, 12, 32);
        gap = integer(room, "gapDp", 14, 6, 24);
        radius = integer(room, "radiusDp", 19, 6, 30);
        panel = color(room, "panel", RoomStyle.PANEL);
        card = color(room, "card", RoomStyle.CARD);
        border = color(room, "border", RoomStyle.BORDER);
        accent = color(room, "accent", RoomStyle.ACCENT);
        ink = Color.luminance(accent) < .18 ? Color.WHITE : RoomStyle.INK;
        chartLabel = title(room, "chartLabel", "本轮谱面");
        membersLabel = title(room, "membersLabel", "房间成员");
        motion = option(draw, "motion", "fade", "slide", "scale");
        easing = option(draw, "easing", "brake", "linear", "strongBrake");
        drawingLabel = title(draw, "drawingLabel", "正在随机选谱");
        lockedLabel = title(draw, "lockedLabel", "本轮谱面已锁定");
        steps = integer(draw, "steps", 26, 8, 64);
        transitionMs = integer(draw, "transitionMs", 100, 60, 400);
        travel = integer(draw, "travelDp", 22, 4, 48);
        Object progress = draw.opt("progress");
        if (progress != null && !(progress instanceof Boolean)) throw new IllegalArgumentException("progress");
        drawProgress = Boolean.TRUE.equals(progress);
    }

    static RoomUi decode(JSONObject payload) throws Exception {
        if (integer(payload, "schema", 0, 1, 1) != 1) throw new IOException("界面包格式不受支持");
        int version = integer(payload, "version", 0, 1, Integer.MAX_VALUE);
        if (version == 0) throw new IOException("界面包缺少版本");
        return new RoomUi(version, payload.getJSONObject("room"), payload.getJSONObject("draw"));
    }

    private static int integer(JSONObject object, String key, int fallback, int min, int max) {
        if (!object.has(key)) return fallback;
        Object raw = object.opt(key);
        if (!(raw instanceof Number)) throw new IllegalArgumentException(key);
        double n = ((Number) raw).doubleValue();
        if (!(n >= min && n <= max && n == Math.floor(n))) throw new IllegalArgumentException(key);
        return (int) n;
    }

    private static String option(JSONObject object, String key, String fallback, String... other) {
        if (!object.has(key)) return fallback;
        Object raw = object.opt(key);
        if (fallback.equals(raw)) return fallback;
        for (String value : other) if (value.equals(raw)) return value;
        throw new IllegalArgumentException(key);
    }

    private static String title(JSONObject object, String key, String fallback) {
        if (!object.has(key)) return fallback;
        Object raw = object.opt(key);
        if (!(raw instanceof String)) throw new IllegalArgumentException(key);
        String value = ((String) raw).trim();
        if (value.isEmpty() || value.length() > 24 || value.matches("(?s).*[\\p{Cc}].*")) {
            throw new IllegalArgumentException(key);
        }
        return value;
    }

    private static int color(JSONObject object, String key, int fallback) {
        if (!object.has(key)) return fallback;
        Object raw = object.opt(key);
        if (!(raw instanceof String) || !((String) raw).matches("#[0-9a-fA-F]{6}")) {
            throw new IllegalArgumentException(key);
        }
        return Color.parseColor((String) raw);
    }

}
