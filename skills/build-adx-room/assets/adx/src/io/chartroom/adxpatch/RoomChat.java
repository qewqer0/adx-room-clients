package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomChat {
    interface Sender {
        boolean send(String text, Runnable sent, Runnable failed);
    }

    private final PatchActivity activity;
    private final Sender sender;
    private AlertDialog dialog;
    private ScrollView scroll;
    private LinearLayout messages;
    private String displayed;
    private final Set<String> seen = new LinkedHashSet<>();
    private final Set<String> unreadPlayers = new HashSet<>();
    private JSONObject latestUnread;
    private int unread;
    private boolean observed;

    RoomChat(PatchActivity activity, Sender sender) {
        this.activity = activity;
        this.sender = sender;
    }

    boolean observe(JSONObject room, boolean foreground) {
        JSONArray history = room.optJSONArray("chat");
        if (history == null) return false;
        boolean reading = foreground && dialog != null && dialog.isShowing();
        boolean changed = reading && markRead();
        String local = room.optString("you");
        for (int i = 0; i < history.length(); i++) {
            JSONObject message = history.optJSONObject(i);
            if (message == null) continue;
            String id = message.optString("id");
            if (id.isEmpty() || !seen.add(id) || !observed || reading) continue;
            String author = senderId(message, room.optJSONArray("players"));
            if (!author.isEmpty() && author.equals(local)) continue;
            if (!author.isEmpty()) unreadPlayers.add(author);
            latestUnread = message;
            unread++;
            changed = true;
        }
        while (seen.size() > 128) seen.remove(seen.iterator().next());
        observed = true;
        update(history);
        return changed;
    }

    private static String senderId(JSONObject message, JSONArray players) {
        String id = message.optString("playerId");
        if (!id.isEmpty() || players == null) return id;
        String name = message.optString("name");
        for (int i = 0; i < players.length(); i++) {
            JSONObject player = players.optJSONObject(i);
            if (player == null || !name.equals(player.optString("name"))) continue;
            if (!id.isEmpty()) return "";
            id = player.optString("id");
        }
        return id;
    }

    boolean markRead() {
        if (unread == 0) return false;
        unread = 0;
        unreadPlayers.clear();
        latestUnread = null;
        return true;
    }

    boolean isShowing() { return dialog != null && dialog.isShowing(); }
    boolean hasUnread(String playerId) { return unreadPlayers.contains(playerId); }
    String unreadCount() { return unread == 0 ? "" : unread > 99 ? "99+" : String.valueOf(unread); }
    String latestSender() { return latestUnread == null ? "" : latestUnread.optString("name", "房间成员"); }
    String latestText() { return latestUnread == null ? "" : latestUnread.optString("text"); }

    void reset() {
        close();
        seen.clear();
        observed = false;
        markRead();
    }

    void show(JSONArray history) {
        if (dialog != null) return;
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(18), dp(22), dp(12));
        body.addView(RoomStyle.text(activity, "房间聊天", 23, RoomStyle.TEXT, true));
        scroll = new ScrollView(activity);
        messages = new LinearLayout(activity);
        messages.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(messages);
        LinearLayout.LayoutParams historyLayout = new LinearLayout.LayoutParams(-1, dp(190));
        historyLayout.topMargin = dp(8);
        body.addView(scroll, historyLayout);

        LinearLayout compose = new LinearLayout(activity);
        compose.setGravity(android.view.Gravity.CENTER_VERTICAL);
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        input.setHint("输入消息");
        compose.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        Button send = new Button(activity);
        RoomStyle.button(send, true);
        send.setText("发送");
        compose.addView(send);
        RoomStyle.add(body, compose, 8);
        send.setOnClickListener(view -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) return;
            send.setEnabled(false);
            boolean scheduled = sender.send(text, () -> {
                if (input.getText().toString().trim().equals(text)) input.setText("");
                send.setEnabled(true);
            }, () -> {
                send.setEnabled(true);
                input.setError("消息发送失败，请重试");
            });
            if (!scheduled) {
                send.setEnabled(true);
                input.setError("房间正在处理请求，请稍后发送");
            }
        });
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        dialog = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setView(body).setPositiveButton("关闭", null)
                .setOnDismissListener(ignored -> {
                    dialog = null;
                    messages = null;
                    scroll = null;
                    displayed = null;
                }).show();
        RoomStyle.window(dialog, 480);
        update(history);
    }

    void update(JSONArray history) {
        if (dialog == null) return;
        String version = history == null ? "" : history.toString();
        if (version.equals(displayed)) return;
        displayed = version;
        boolean atEnd = messages.getChildCount() == 0
                || messages.getHeight() - scroll.getScrollY() - scroll.getHeight() <= dp(16);
        messages.removeAllViews();
        int count = history == null ? 0 : history.length();
        if (count == 0) messages.addView(RoomStyle.text(activity, "还没有消息", 14, RoomStyle.MUTED, false));
        for (int i = 0; i < count; i++) {
            JSONObject message = history.optJSONObject(i);
            if (message == null) continue;
            RoomStyle.add(messages, RoomStyle.text(activity, message.optString("name"), 12, RoomStyle.ACCENT, true), 7);
            TextView text = RoomStyle.text(activity, message.optString("text"), 15, RoomStyle.TEXT, false);
            messages.addView(text);
        }
        ScrollView current = scroll;
        if (atEnd) current.post(() -> {
            if (scroll == current) current.fullScroll(View.FOCUS_DOWN);
        });
    }

    void close() {
        if (dialog != null) dialog.dismiss();
    }

    private int dp(int value) { return RoomStyle.dp(activity, value); }
}
