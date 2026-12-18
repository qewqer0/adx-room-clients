package io.chartroom.adxpatch;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomLiveRankings extends FrameLayout {
    private static final int WIDTH = 170;
    private static final int ROW_HEIGHT = 40;
    private static final int ROW_GAP = 4;
    private final Map<String, Row> rows = new HashMap<>();
    private final DecelerateInterpolator motion = new DecelerateInterpolator();

    RoomLiveRankings(Context context) {
        super(context);
        setMinimumWidth(dp(WIDTH));
    }

    void update(JSONObject room) {
        JSONArray roster = room.optJSONArray("players");
        if (roster == null) {
            clear();
            return;
        }
        List<JSONObject> players = new ArrayList<>();
        Map<String, Integer> colors = new HashMap<>();
        for (int i = 0; i < roster.length(); i++) {
            JSONObject player = roster.optJSONObject(i);
            if (player == null || player.optBoolean("departed") || !player.optBoolean("inRound", true)) continue;
            String id = player.optString("id");
            if (id.isEmpty()) continue;
            colors.put(id, RoomStyle.playerColor(i));
            players.add(player);
        }
        players.sort((first, second) -> {
            int abandoned = Boolean.compare(first.optBoolean("abandoned"), second.optBoolean("abandoned"));
            return abandoned != 0 ? abandoned : RoomScoreboard.compareScores(first, second);
        });
        for (Iterator<Map.Entry<String, Row>> entries = rows.entrySet().iterator(); entries.hasNext();) {
            Map.Entry<String, Row> entry = entries.next();
            if (colors.containsKey(entry.getKey())) continue;
            entry.getValue().view.animate().cancel();
            removeView(entry.getValue().view);
            entries.remove();
        }
        setMinimumHeight(players.isEmpty() ? 0 : dp((ROW_HEIGHT + ROW_GAP) * players.size() - ROW_GAP));
        for (int slot = 0; slot < players.size(); slot++) {
            JSONObject player = players.get(slot);
            String id = player.optString("id");
            Row row = rows.get(id);
            if (row == null) {
                row = new Row(getContext());
                rows.put(id, row);
                addView(row.view, new LayoutParams(dp(WIDTH), dp(ROW_HEIGHT), Gravity.TOP));
            }
            row.update(player, slot + 1, colors.get(id));
            if (row.slot == slot) continue;
            int y = dp((ROW_HEIGHT + ROW_GAP) * slot);
            if (row.slot < 0) row.view.setTranslationY(y);
            else row.view.animate().cancel();
            if (row.slot >= 0) {
                row.view.animate().translationY(y).setDuration(250).setInterpolator(motion).start();
            }
            row.slot = slot;
        }
        setVisibility(players.isEmpty() ? GONE : VISIBLE);
    }

    void clear() {
        for (Row row : rows.values()) row.view.animate().cancel();
        rows.clear();
        removeAllViews();
        setMinimumHeight(0);
        setVisibility(GONE);
    }

    private int dp(int size) { return RoomStyle.dp(getContext(), size); }

    private static final class Row {
        final LinearLayout view;
        private final TextView rank;
        private final TextView name;
        private final TextView score;
        private int color;
        int slot = -1;

        Row(Context context) {
            view = new LinearLayout(context);
            view.setGravity(Gravity.CENTER_VERTICAL);
            int padding = RoomStyle.dp(context, 7);
            view.setPadding(padding, 0, padding, 0);
            rank = RoomStyle.text(context, "", 13, RoomStyle.INK, true);
            rank.setGravity(Gravity.CENTER);
            int badge = RoomStyle.dp(context, 23);
            LinearLayout.LayoutParams rankBox = new LinearLayout.LayoutParams(badge, badge);
            rankBox.rightMargin = padding;
            view.addView(rank, rankBox);

            LinearLayout labels = new LinearLayout(context);
            labels.setOrientation(LinearLayout.VERTICAL);
            name = RoomStyle.text(context, "", 12, RoomStyle.TEXT, true);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setIncludeFontPadding(false);
            score = RoomStyle.text(context, "", 11, RoomStyle.MUTED, false);
            score.setSingleLine();
            score.setIncludeFontPadding(false);
            labels.addView(name);
            labels.addView(score);
            view.addView(labels, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        }

        void update(JSONObject player, int position, int playerColor) {
            if (color != playerColor) {
                color = playerColor;
                Context context = view.getContext();
                view.setBackground(RoomStyle.card(context, 0xEE111B2B, color, 9));
                rank.setBackground(RoomStyle.card(context, color, 0, 6));
                score.setTextColor(color);
            }
            rank.setText(String.valueOf(position));
            name.setText(player.optString("name"));
            String detail = RoomScoreboard.summary(player);
            JSONObject stats = player.optJSONObject("gameScore");
            if (!player.optBoolean("abandoned") && stats != null && stats.has("dxScore")) {
                detail += " · DX " + stats.optInt("dxScore");
            }
            score.setText(detail);
        }
    }
}
