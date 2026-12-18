package io.chartroom.adxpatch;

import java.io.ByteArrayOutputStream;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONObject;

final class RoomClient {
    static final int MAX_PACKAGE = 24 * 1024 * 1024;
    private static final int UPLOAD_RESPONSE_TIMEOUT = 45_000;
    enum PublishStage { PACKING, CHECKING, UPLOADING, CONFIRMING, REUSED }

    interface PublishProgress {
        void report(PublishStage stage, int sent, int total);
    }

    private final String origin;
    private final SSLContext tls;
    private final int connectTimeout;
    private final int readTimeout;
    private volatile boolean cloud;
    private CloudRoomSocket socket;
    private volatile boolean closed;

    RoomClient(String address, String fingerprint) throws Exception {
        this(address, fingerprint, 5000, 12000);
    }

    RoomClient(String address, String fingerprint, int connectTimeout, int readTimeout) throws Exception {
        origin = normalizeOrigin(address);
        tls = SSLContext.getInstance("TLS");
        tls.init(null, fingerprint.trim().isEmpty() ? null
                : new TrustManager[]{new PinnedCertificate(fingerprint)}, null);
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
    }

    static String normalizeOrigin(String address) throws Exception {
        URI uri = new URI(address.trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IOException("请填写 HTTPS 服务地址，例如 https://192.168.0.10:8766");
        }
        return "https://" + uri.getRawAuthority().toLowerCase(Locale.ROOT);
    }

    JSONObject roomUiEnvelope() throws Exception {
        HttpsURLConnection connection = connect("/api/ui/room-bundle", null);
        try {
            checkResponse(connection);
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(new String(read(input, 16 * 1024), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    JSONObject json(String path, String token, JSONObject body) throws Exception {
        return jsonRequest(path, token, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                "application/json");
    }

    JSONObject account(String path, String session, JSONObject body) throws Exception {
        byte[] payload = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        if ("/api/accounts/logout".equals(path)) payload = new byte[0];
        return jsonRequest(path, null, payload, "application/json", null, null, null, null, session);
    }

    JSONObject uploadLibrary(String path, String session, byte[] payload) throws Exception {
        return jsonRequest(path, null, payload, "application/zip", null, null, null, null, session);
    }

    byte[] libraryThumbnail(String path, String session) throws Exception {
        HttpsURLConnection connection = connect(path, null);
        try {
            connection.setRequestProperty("Authorization", "Bearer " + session);
            checkResponse(connection);
            try (InputStream input = connection.getInputStream()) { return read(input, 2 * 1024 * 1024); }
        } finally {
            connection.disconnect();
        }
    }

    JSONObject rooms() throws Exception {
        JSONObject result = json("/api/rooms", null, null);
        cloud = "websocket".equals(result.optString("transport"));
        if (cloud && result.optInt("version") != 1) throw new IOException("房间服务协议版本不兼容");
        return result;
    }

    boolean isCloud() { return cloud; }

    JSONObject action(String code, String verb, String token, JSONObject body,
            java.util.function.Consumer<JSONObject> pushed) throws Exception {
        String path = "/api/room/" + code;
        if (!cloud || "leave".equals(verb)) {
            return json(verb.isEmpty() ? path : path + "/" + verb, token, body);
        }
        CloudRoomSocket target;
        synchronized (this) {
            if (closed) throw new IOException("房间已关闭");
            if (socket == null) socket = new CloudRoomSocket(origin, tls, code, token, pushed);
            target = socket;
        }
        return target.request(verb.isEmpty() ? "ping" : verb, body);
    }

    void close() {
        CloudRoomSocket target;
        synchronized (this) {
            closed = true;
            target = socket;
            socket = null;
        }
        if (target != null) target.close();
    }

    JSONObject publish(String path, String token, byte[] payload, int difficulty, String cover,
            PublishProgress progress) throws Exception {
        return jsonRequest(path, token, payload, "application/zip", Integer.toString(difficulty), cover, null, progress);
    }

    JSONObject publishCloud(String code, String token, CloudChartPackage chart, int difficulty,
            PublishProgress progress) throws Exception {
        if (difficulty < 1 || difficulty > 7) throw new IOException("云房间仅支持 Simai 的 1 至 7 号难度");
        String path = "/api/room/" + code;
        progress.report(PublishStage.CHECKING, 0, chart.payload.length);
        JSONObject existing = json(path + "/check", token,
                new JSONObject().put("chartHash", chart.chartHash).put("difficulty", difficulty));
        if (existing.has("chartId")) {
            progress.report(PublishStage.REUSED, 0, chart.payload.length);
            return existing;
        }
        return jsonRequest(path + "/upload", token, chart.payload, "application/zip",
                Integer.toString(difficulty), null, chart, progress);
    }

    JSONObject publishDraw(String code, String token, int round, String hash, int difficulty,
            File folder, String cover, PublishProgress progress) throws Exception {
        String path = "/api/room/" + code;
        progress.report(PublishStage.CHECKING, 0, 0);
        JSONObject existing = json(path + "/check", token,
                new JSONObject().put("chartHash", hash).put("difficulty", difficulty).put("round", round));
        if (existing.optJSONObject("song") != null && !existing.optString("chartId").isEmpty()) {
            progress.report(PublishStage.REUSED, 0, 0);
            return existing;
        }
        progress.report(PublishStage.PACKING, 0, 0);
        CloudChartPackage chart = CloudChartPackage.fromFolder(folder, cover);
        if (!hash.equals(chart.chartHash)) throw new IOException("本地谱面内容已变动，无法提交已锁定的谱包");
        return jsonRequest(path + "/upload", token, chart.payload, "application/zip",
                Integer.toString(difficulty), null, chart, progress, null, round);
    }

    byte[] cover(String path, String token, String hash) throws Exception {
        HttpsURLConnection connection = connect(path, token);
        try {
            connection.setRequestProperty("X-Chart-Package", hash);
            checkResponse(connection);
            try (InputStream input = connection.getInputStream()) {
                return read(input, MAX_PACKAGE);
            }
        } finally {
            connection.disconnect();
        }
    }

    private JSONObject jsonRequest(String path, String token, byte[] payload, String contentType) throws Exception {
        return jsonRequest(path, token, payload, contentType, null, null, null, null);
    }

    private JSONObject jsonRequest(String path, String token, byte[] payload, String contentType,
            String difficulty, String cover, CloudChartPackage chart, PublishProgress progress) throws Exception {
        return jsonRequest(path, token, payload, contentType, difficulty, cover, chart, progress, null);
    }

    private JSONObject jsonRequest(String path, String token, byte[] payload, String contentType,
            String difficulty, String cover, CloudChartPackage chart, PublishProgress progress, String session) throws Exception {
        return jsonRequest(path, token, payload, contentType, difficulty, cover, chart, progress, session, 0);
    }

    private JSONObject jsonRequest(String path, String token, byte[] payload, String contentType,
            String difficulty, String cover, CloudChartPackage chart, PublishProgress progress, String session,
            int drawRound) throws Exception {
        long sent = SystemClock.elapsedRealtime();
        HttpsURLConnection connection = connect(path, token);
        try {
            if (progress != null) connection.setReadTimeout(UPLOAD_RESPONSE_TIMEOUT);
            if (session != null) {
                connection.setRequestProperty("Authorization", "Bearer " + session);
                if ("application/zip".equals(contentType)) connection.setReadTimeout(UPLOAD_RESPONSE_TIMEOUT);
            }
            if (payload != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                if (difficulty != null) connection.setRequestProperty("X-Chart-Difficulty", difficulty);
                if (drawRound > 0) connection.setRequestProperty("X-Draw-Round", Integer.toString(drawRound));
                if (chart != null) {
                    connection.setRequestProperty("X-Chart-Package", chart.packageHash);
                    connection.setRequestProperty("X-Chart-Content", chart.chartHash);
                }
                if (cover != null && !cover.isEmpty()) connection.setRequestProperty("X-Chart-Cover",
                        android.util.Base64.encodeToString(new File(cover).getName().getBytes(StandardCharsets.UTF_8),
                                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP));
                connection.setFixedLengthStreamingMode(payload.length);
                if (progress != null) progress.report(PublishStage.UPLOADING, 0, payload.length);
                try (OutputStream output = connection.getOutputStream()) {
                    for (int at = 0; at < payload.length; at += 16384) {
                        checkCancelled();
                        int count = Math.min(16384, payload.length - at);
                        output.write(payload, at, count);
                        if (progress != null) progress.report(PublishStage.UPLOADING, at + count, payload.length);
                    }
                }
                if (progress != null) progress.report(PublishStage.CONFIRMING, payload.length, payload.length);
            }
            checkResponse(connection);
            try (InputStream input = connection.getInputStream()) {
                int limit = path.startsWith("/api/library/charts?") ? 1024 * 1024 : 256 * 1024;
                JSONObject result = new JSONObject(new String(read(input, limit), StandardCharsets.UTF_8));
                JSONObject room = result.optJSONObject("room");
                measureClock(room == null ? result : room, sent);
                return result;
            }
        } finally {
            connection.disconnect();
        }
    }

    static void measureClock(JSONObject room, long sent) throws org.json.JSONException {
        if (!room.has("serverNow")) return;
        long received = SystemClock.elapsedRealtime();
        long elapsed = received - sent;
        room.put("_rtt", elapsed);
        room.put("_offset", room.getLong("serverNow") - (sent + elapsed / 2));
        room.put("_measured", received);
    }

    File download(String path, String token, String hash, File cache, DownloadProgress progress) throws Exception {
        if (!hash.matches("[a-f0-9]{64}")) throw new IOException("谱包指纹无效");
        return download(path, token, hash, cache, null, progress);
    }

    File downloadLibrary(String path, String session, File cache, DownloadProgress progress) throws Exception {
        return download(path, null, null, cache, session, progress);
    }

    private File download(String path, String token, String hash, File cache, String session, DownloadProgress progress) throws Exception {
        File directory = new File(cache, "adx-room");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建谱包缓存目录");
        File downloaded = File.createTempFile(hash == null ? "library-" : "room-" + hash.substring(0, 10) + "-",
                ".adx", directory);
        HttpsURLConnection connection = connect(path, token);
        boolean verified = false;
        try {
            if (hash != null) connection.setRequestProperty("X-Chart-Package", hash);
            if (session != null) {
                connection.setRequestProperty("Authorization", "Bearer " + session);
                connection.setReadTimeout(UPLOAD_RESPONSE_TIMEOUT);
            }
            checkResponse(connection);
            long length = connection.getContentLengthLong();
            if (length > MAX_PACKAGE) throw new IOException("谱包超过 24 MiB");
            progress.bytes(0, length);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            int size = 0;
            try (InputStream input = connection.getInputStream();
                    OutputStream output = new FileOutputStream(downloaded)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkCancelled();
                    size += count;
                    if (size > MAX_PACKAGE) throw new IOException("谱包超过 24 MiB");
                    output.write(buffer, 0, count);
                    if (hash != null) digest.update(buffer, 0, count);
                    progress.bytes(size, length);
                }
            }
            if (size == 0 || length >= 0 && size != length) throw new IOException("谱包下载不完整");
            progress.received(size, length);
            if (hash != null && !hash.equals(hex(digest.digest()))) throw new IOException("谱包内容与房间指纹不一致");
            verified = true;
            return downloaded;
        } finally {
            connection.disconnect();
            if (!verified) downloaded.delete();
        }
    }

    static byte[] read(InputStream input, int limit) throws IOException {
        if (input == null) throw new IOException("没有可读取的文件");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int size;
        while ((size = input.read(buffer)) != -1) {
            checkCancelled();
            if (output.size() + size > limit) throw new IOException("内容超过大小限制");
            output.write(buffer, 0, size);
        }
        return output.toByteArray();
    }

    static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消传输");
    }

    private HttpsURLConnection connect(String path, String token) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(origin + path).openConnection();
        connection.setSSLSocketFactory(tls.getSocketFactory());
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(connectTimeout);
        connection.setReadTimeout(readTimeout);
        if (token != null) connection.setRequestProperty("X-Player", token);
        return connection;
    }

    private static void checkResponse(HttpsURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status == 200 || status == 201) return;
        String message = "房间服务返回 " + status;
        try (InputStream error = connection.getErrorStream()) {
            message = new JSONObject(new String(read(error, 8192), StandardCharsets.UTF_8))
                    .optString("error", message);
        } catch (Exception ignored) {
            // Some intermediaries return a non-JSON error page.
        }
        throw new HttpError(status, message);
    }

    static final class HttpError extends IOException {
        final int status;
        HttpError(int status, String message) { super(message); this.status = status; }
    }

    static String hex(byte[] value) {
        StringBuilder text = new StringBuilder(value.length * 2);
        for (byte item : value) {
            int unsigned = item & 255;
            text.append(Character.forDigit(unsigned >>> 4, 16));
            text.append(Character.forDigit(unsigned & 15, 16));
        }
        return text.toString();
    }

    private static final class PinnedCertificate implements X509TrustManager {
        private final String fingerprint;
        PinnedCertificate(String value) throws IOException {
            fingerprint = value.replace(":", "").replaceAll("\\s", "").toLowerCase(Locale.ROOT);
            if (!fingerprint.matches("[a-f0-9]{64}")) throw new IOException("请填写服务器显示的 64 位证书指纹");
        }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException("Client certificates are not used");
        }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("服务器未提供证书");
            chain[0].checkValidity();
            try {
                String actual = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
                if (!fingerprint.equals(actual)) throw new CertificateException("服务器证书指纹不匹配");
            } catch (java.security.GeneralSecurityException error) {
                throw new CertificateException(error.getMessage(), error);
            }
        }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
