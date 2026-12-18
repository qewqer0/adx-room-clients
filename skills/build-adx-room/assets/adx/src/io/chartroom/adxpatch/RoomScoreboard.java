package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomScoreboard {
    private static final int THEME = android.R.style.Theme_Material_Dialog_Alert;
    private final PatchActivity activity;
    private final BooleanSupplier canReturn;
    private final Runnable returnToRoom;
    private RoomLiveRankings live;
    private AlertDialog popup;
    private LinearLayout results;
    private String resultsVersion;
    private int shownRound;

    RoomScoreboard(PatchActivity activity, BooleanSupplier canReturn, Runnable returnToRoom) {
        this.activity = activity;
        this.canReturn = canReturn;
        this.returnToRoom = returnToRoom;
    }

    void update(JSONObject room, JSONObject archived, boolean playing) {
        if (playing) {
            if (live == null) {
                live = new RoomLiveRankings(activity);
                activity.addLiveRoomScore(live);
            }
            live.update(room);
        } else if (live != null) {
            live.clear();
        }
        JSONObject displayed = archived != null && archived.optInt("round") == shownRound ? archived
                : room.optInt("round") == shownRound && !"lobby".equals(room.optString("phase")) ? room : null;
        if (results != null && displayed != null
                && !displayed.optJSONArray("players").toString().equals(resultsVersion)) {
            fillResults(displayed, orderedPlayers(displayed));
        }
        if (popup != null) updateReturnButton();
    }

    int displayedRound() { return shownRound; }

    void dismiss() {
        if (popup != null) popup.dismiss();
    }

    boolean show(JSONObject room) {
        if (room == null || popup != null) return room != null && shownRound == room.optInt("round");
        shownRound = room.optInt("round");
        results = new LinearLayout(activity);
        results.setOrientation(LinearLayout.VERTICAL);
        results.setPadding(dp(22), dp(20), dp(22), dp(10));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(results);
        fillResults(room, orderedPlayers(room));
        popup = new AlertDialog.Builder(activity, THEME).setView(scroll)
                .setPositiveButton("返回游戏", null)
                .setNeutralButton("返回准备", (ignored, which) -> returnToRoom.run())
                .setOnDismissListener(ignored -> { popup = null; results = null; }).show();
        RoomStyle.window(popup, 480);
        updateReturnButton();
        return true;
    }

    private void updateReturnButton() {
        Button button = popup.getButton(AlertDialog.BUTTON_NEUTRAL);
        button.setTextColor(RoomStyle.ACCENT);
        button.setVisibility(canReturn.getAsBoolean() ? View.VISIBLE : View.GONE);
    }

    void reset() {
        if (live != null) live.clear();
        dismiss();
        shownRound = 0;
    }

    private void fillResults(JSONObject room, List<JSONObject> players) {
        resultsVersion = room.optJSONArray("players").toString();
        results.removeAllViews();
        results.addView(RoomStyle.text(activity, "本轮排行榜", 25, RoomStyle.TEXT, true));
        JSONObject song = room.optJSONObject("song");
        RoomStyle.add(results, RoomStyle.text(activity,
                song.optString("title") + "  ·  难度 " + song.optJSONObject("options").optString(song.optString("difficulty")),
                14, RoomStyle.ACCENT, false), 5);
        int rank = 0;
        JSONObject previous = null;
        for (int i = 0; i < players.size(); i++) {
            JSONObject player = players.get(i);
            Button row = new Button(activity);
            String position = "—";
            if (player.optBoolean("finished")) {
                if (previous == null || compareScores(previous, player) != 0) rank = i + 1;
                position = String.valueOf(rank);
                previous = player;
            }
            RoomStyle.button(row, i == 0 && player.optBoolean("finished"));
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            String pending = !player.optBoolean("finished") && !player.optBoolean("abandoned")
                    && player.optJSONObject("gameScore") != null ? " · 游玩中" : "";
            JSONObject score = player.optJSONObject("gameScore");
            if (score != null && player.optBoolean("finished") && !player.optBoolean("abandoned")) {
                if (score.optBoolean("ap")) pending = "  ·  AP";
                else if (score.optBoolean("fc")) pending = "  ·  FC";
            }
            row.setText(position + "    " + player.optString("name") + "    " + summary(player) + pending);
            row.setMaxLines(2);
            row.setEnabled(player.optJSONObject("gameScore") != null);
            row.setOnClickListener(ignored -> showDetails(player));
            RoomStyle.add(results, row, 8);
        }
    }

    private void showDetails(JSONObject player) {
        JSONObject score = player.optJSONObject("gameScore");
        if (score == null) return;
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(20), dp(22), dp(10));
        body.addView(RoomStyle.text(activity, player.optString("name"), 20, RoomStyle.TEXT, true));
        RoomStyle.add(body, RoomStyle.text(activity, summary(player), 34, RoomStyle.ACCENT, true), 4);
        String[][] metrics = {
            {"dxScore", "DX 分数"}, {"maxDxScore", "DX 满分"}, {"maxCombo", "最大连击"},
            {"critical", "CRITICAL PERFECT"}, {"perfect", "PERFECT"}, {"great", "GREAT"},
            {"good", "GOOD"}, {"miss", "MISS"}, {"fast", "快"}, {"late", "慢"},
            {"offsetAverage", "偏移平均值"}, {"offsetStdDev", "偏移标准差"}
        };
        LinearLayout pair = null;
        int count = 0;
        for (String[] metric : metrics) {
            String key = metric[0];
            if (!score.has(key)) continue;
            if (count % 2 == 0) {
                pair = new LinearLayout(activity);
                RoomStyle.add(body, pair, 7);
            }
            String value = key.startsWith("offset")
                    ? String.format(Locale.ROOT, "%.2f ms", score.optDouble(key)) : score.optString(key);
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(7), dp(10), dp(7));
            card.setBackground(RoomStyle.card(activity, RoomStyle.CARD, 0, 9));
            card.addView(RoomStyle.text(activity, metric[1], 11, RoomStyle.MUTED, false));
            card.addView(RoomStyle.text(activity, value, 17, RoomStyle.TEXT, true));
            LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(0, -2, 1);
            if (count++ % 2 == 0) placement.rightMargin = dp(7);
            pair.addView(card, placement);
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        AlertDialog details = new AlertDialog.Builder(activity, THEME).setView(scroll)
                .setPositiveButton("关闭", null).show();
        RoomStyle.window(details, 420);
    }

    static String summary(JSONObject player) {
        if (player.optBoolean("abandoned")) return "未完成";
        JSONObject score = player.optJSONObject("gameScore");
        if (score == null) return "等待成绩";
        return String.format(Locale.ROOT, "%.4f%%", score.optDouble("achievement"));
    }

    static int compareScores(JSONObject a, JSONObject b) {
        JSONObject first = a.optJSONObject("gameScore");
        JSONObject second = b.optJSONObject("gameScore");
        if (first == null || second == null) return Boolean.compare(first == null, second == null);
        int achievement = Double.compare(second.optDouble("achievement"), first.optDouble("achievement"));
        return achievement != 0 ? achievement : Integer.compare(second.optInt("dxScore"), first.optInt("dxScore"));
    }

    private static List<JSONObject> orderedPlayers(JSONObject room) {
        JSONArray members = room.optJSONArray("players");
        List<JSONObject> players = new ArrayList<>();
        for (int i = 0; i < members.length(); i++) {
            JSONObject player = members.optJSONObject(i);
            if (player.optBoolean("inRound", true)) players.add(player);
        }
        players.sort((first, second) -> {
            int abandoned = Boolean.compare(first.optBoolean("abandoned"), second.optBoolean("abandoned"));
            if (abandoned != 0) return abandoned;
            int finished = Boolean.compare(second.optBoolean("finished"), first.optBoolean("finished"));
            return finished != 0 ? finished : compareScores(first, second);
        });
        return players;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
