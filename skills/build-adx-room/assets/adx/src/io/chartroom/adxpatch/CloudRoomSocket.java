package io.chartroom.adxpatch;

import android.os.SystemClock;
import com.neovisionaries.ws.client.OpeningHandshakeException;
import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketFactory;
import com.neovisionaries.ws.client.WebSocketFrame;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.Iterator;

final class CloudRoomSocket {
    private final WebSocketFactory factory;
    private final String address;
    private final String token;
    private final Consumer<JSONObject> pushed;
    private volatile WebSocket socket;
    private volatile Reply pending;
    private volatile boolean closed;
    private int sequence;
    private static final String[] SCORE_FIELDS = { "achievement", "dxScore", "maxDxScore", "combo", "maxCombo",
            "critical", "perfect", "great", "good", "miss", "fast", "late", "progressMs", "fc", "ap" };

    // Never mutate a room already given to the UI. Only the changed player and the players array are new.
    private static JSONObject copy(JSONObject source) throws Exception {
        JSONObject result = new JSONObject();
        for (Iterator<String> it = source.keys(); it.hasNext();) {
            String name = it.next();
            if (!name.startsWith("_")) result.put(name, source.get(name));
        }
        return result;
    }

    static JSONObject liveRoom(JSONObject previous, JSONArray frame) throws Exception {
        String phase = previous == null ? "" : previous.optString("phase");
        boolean pulse = frame.length() == 3 && ("lobby".equals(phase) || "drawing".equals(phase)
                || "loading".equals(phase) || "scheduled".equals(phase) || "results".equals(phase));
        if (previous == null || (!"playing".equals(phase) && !pulse)
                || frame.length() != 3 && frame.length() != 4 + SCORE_FIELDS.length
                || previous.getInt("round") != frame.getInt(0) || frame.getLong(1) <= previous.getLong("snapshot")) {
            throw new IOException("房间状态已变化，正在重新同步");
        }
        JSONObject room = copy(previous).put("snapshot", frame.getLong(1)).put("serverNow", frame.getLong(2));
        if (frame.length() == 3) return room;
        String id = frame.getString(3);
        JSONArray old = previous.getJSONArray("players"), players = new JSONArray();
        boolean matched = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject p = old.getJSONObject(i);
            if (id.equals(p.getString("id"))) {
                JSONObject score = new JSONObject();
                for (int n = 0; n < SCORE_FIELDS.length; n++) score.put(SCORE_FIELDS[n], frame.get(n + 4));
                p = copy(p).put("gameScore", score);
                matched = true;
            }
            players.put(p);
        }
        if (!matched) throw new IOException("成员已变化，正在重新同步");
        return room.put("players", players);
    }

    CloudRoomSocket(String origin, SSLContext tls, String code, String token, Consumer<JSONObject> pushed) {
        this.address = "wss://" + origin.substring("https://".length()) + "/ws/rooms/" + code;
        this.token = token;
        this.pushed = pushed;
        factory = new WebSocketFactory().setSSLContext(tls).setVerifyHostname(true)
                .setConnectionTimeout(15000).setSocketTimeout(18000);
    }

    synchronized JSONObject request(String action, JSONObject body) throws Exception {
        WebSocket current = connect();
        Reply reply = new Reply(++sequence, current);
        JSONObject message = new JSONObject().put("id", reply.id).put("action", action).put("scoreDelta", 1)
                .put("lobbyPulse", 2).put("body", body == null ? new JSONObject() : body);
        pending = reply;
        try {
            current.sendText(message.toString());
            if (!reply.done.await(7000, TimeUnit.MILLISECONDS)) {
                current.disconnect();
                throw new IOException("云房间连接超时，正在重连");
            }
            if (reply.error != null) throw reply.error;
            return reply.room;
        } finally {
            pending = null;
        }
    }

    private WebSocket connect() throws Exception {
        if (closed) throw new IOException("房间已关闭");
        WebSocket current = socket;
        if (current != null && current.isOpen()) return current;
        WebSocket next = factory.createSocket(address).addHeader("X-Player", token).setFrameQueueSize(16)
                .addListener(new WebSocketAdapter() {
                    private JSONObject baseline;
                    @Override public void onTextMessage(WebSocket source, String text) throws Exception {
                        if (closed || source != socket) return;
                        // Draw snapshots also include candidate artwork and the last ten results.
                        if (text.length() > 256 * 1024) {
                            source.disconnect(1009);
                            return;
                        }
                        JSONObject message = new JSONObject(text);
                        JSONObject room = message.optJSONObject("room");
                        if (message.has("delta")) {
                            try {
                                room = liveRoom(baseline, message.getJSONArray("delta"));
                            } catch (Exception malformed) {
                                source.disconnect(1002);
                                return;
                            }
                        }
                        if (room != null) baseline = room;
                        if (!message.has("id")) {
                            if (room != null) pushed.accept(room);
                            return;
                        }
                        Reply reply = pending;
                        if (reply == null || reply.source != source || reply.id != message.optInt("id")) return;
                        if (room == null) {
                            reply.error = new RoomClient.HttpError(message.optInt("status"),
                                    message.optString("error", "云房间请求失败"));
                        } else {
                            RoomClient.measureClock(room, reply.sent);
                            reply.room = room;
                        }
                        reply.done.countDown();
                    }

                    @Override public void onDisconnected(WebSocket source, WebSocketFrame serverClose,
                            WebSocketFrame clientClose, boolean byServer) {
                        Reply reply = pending;
                        if (reply == null || reply.source != source || reply.done.getCount() == 0) return;
                        reply.error = serverClose != null && serverClose.getCloseCode() == 4001
                                ? new RoomClient.HttpError(401, "房间会话已过期")
                                : new IOException("云房间连接中断，正在重连");
                        reply.done.countDown();
                    }
                });
        socket = next;
        try {
            next.connect();
        } catch (OpeningHandshakeException error) {
            int status = error.getStatusLine() == null ? 0 : error.getStatusLine().getStatusCode();
            if (status == 401 || status == 404) {
                throw new RoomClient.HttpError(status, "房间会话已过期");
            }
            throw error;
        }
        if (closed) {
            next.disconnect();
            throw new IOException("房间已关闭");
        }
        return next;
    }

    void close() {
        closed = true;
        WebSocket current = socket;
        if (current != null) current.disconnect();
    }

    private static final class Reply {
        final int id;
        final WebSocket source;
        final long sent = SystemClock.elapsedRealtime();
        final CountDownLatch done = new CountDownLatch(1);
        JSONObject room;
        IOException error;

        Reply(int id, WebSocket source) {
            this.id = id;
            this.source = source;
        }
    }
}
