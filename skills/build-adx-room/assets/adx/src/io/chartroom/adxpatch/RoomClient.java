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
import java.util.concurrent.atomic.AtomicBoolean;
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
        this(address, fingerprint, 15000, 18000);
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

    /** Select directly from the server library. Never send a local ZIP for this action. */
    JSONObject selectLibrary(String code, String token, int round, String hash, int difficulty,
            String source) throws Exception {
        if (difficulty < 1 || difficulty > 7 || !hash.matches("[a-f0-9]{64}")
                || !("server".equals(source) || "pc".equals(source))) {
            throw new IOException("无效的服务器选曲信息");
        }
        JSONObject request = new JSONObject().put("chartHash", hash).put("difficulty", difficulty)
                .put("librarySource", source);
        if (round > 0) request.put("round", round);
        JSONObject selected = json("/api/room/" + code + "/check", token, request);
        JSONObject song = selected.optJSONObject("song");
        if (song == null || selected.optString("chartId").isEmpty()
                || !hash.equals(song.optString("chartHash")) || difficulty != song.optInt("difficulty", -1)) {
            throw new IOException("服务器暂时取不到该谱包，请检查谱库是否在线后重试。未从手机上传。");
        }
        return selected;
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
            if (path.startsWith(RECEIPTS)) {
                connection.setConnectTimeout(2500);
                connection.setReadTimeout(3000);
            }
            if (path.endsWith("/check") && payload != null &&
                    new JSONObject(new String(payload, StandardCharsets.UTF_8)).has("librarySource")) {
                connection.setReadTimeout(125000);
            }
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
        HttpsURLConnection connection = connect(path, token);
        try {
            connection.setRequestProperty("X-Chart-Package", hash);
            checkResponse(connection);
            return receive(connection, cache, progress, -1, hash, true, null);
        } finally {
            connection.disconnect();
        }
    }

    private static final String MIRROR_ORIGIN = "https://mirror.example.org";
    private static final String ARCHIVE_PATH = "/api/library/archive";
    private static final String RECEIPTS = "/api/library/charts/download-receipt/";

    static boolean signedTarget(String kind, String address) {
        try {
            URI url = new URI(address);
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                    || url.getRawUserInfo() != null || url.getRawFragment() != null
                    || url.getPort() != -1 && url.getPort() != 443) return false;
            if ("oss".equals(kind)) {
                return url.getHost().toLowerCase(Locale.ROOT).endsWith(".oss-cn-shanghai.aliyuncs.com")
                        && url.getRawQuery() != null && !url.getRawQuery().isEmpty();
            }
            return ("mirror".equals(kind) && (MIRROR_ORIGIN + ARCHIVE_PATH).equals(address))
                    || ("cloudflare".equals(kind) && (RoomServerProfiles.MAJDATA + ARCHIVE_PATH).equals(address));
        } catch (Exception invalid) {
            return false;
        }
    }

    private JSONObject plan(String path, String session) throws Exception {
        checkCancelled();
        try {
            return account(path, session, null);
        } catch (HttpError error) {
            if (error.status == 401 || error.status == 403 || error.status == 429) throw error;
        } catch (Exception unavailable) {
            checkCancelled();
        }
        return null;
    }

    private void confirm(String receipt, String kind, String session) {
        if (!receipt.matches("[a-f0-9-]{36}")) return;
        String suffix = "oss".equals(kind) ? "" : "?route=" + kind;
        try {
            account(RECEIPTS + receipt + suffix, session, new JSONObject());
        } catch (Exception ignored) {
            // A lost receipt must never cause another download.
        }
    }

    static void checkStopped(AtomicBoolean stop) throws InterruptedIOException {
        checkCancelled();
        if (stop != null && stop.get()) throw new InterruptedIOException("已停止下载");
    }

    static java.util.List<String> downloadOrder(JSONObject plan) throws IOException {
        if (plan == null || !"ordered".equals(plan.optString("mode")))
            return java.util.Arrays.asList("mirror", "cloudflare", "oss", "gateway");
        org.json.JSONArray list = plan.optJSONArray("routes");
        if (plan.optInt("version") != 2 || list == null || list.length() > 4 ||
                !plan.optString("receipt").matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new IOException("谱库线路信息无效，请刷新");
        java.util.List<String> order = new java.util.ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject step = list.optJSONObject(i);
            if (step == null) continue;
            String mode = step.optString("mode");
            if (("mirror".equals(mode) || "cloudflare".equals(mode) || "oss".equals(mode) ||
                    "gateway".equals(mode)) && !order.contains(mode)) order.add(mode);
        }
        return order;
    }

    private void outcome(String receipt, String kind, String session, String result, long started) {
        long ms = Math.max(0L, Math.min(600000L, SystemClock.elapsedRealtime() - started));
        try {
            account(RECEIPTS + receipt + "?route=" + kind + "&result=" + result + "&ms=" + ms,
                    session, new JSONObject());
        } catch (Exception ignored) {
            // Reporting is best effort. Never retry a verified ZIP because of a lost receipt.
        }
    }

    File downloadLibrary(String path, String session, File cache, DownloadProgress progress, long expected,
            AtomicBoolean stop) throws Exception {
        checkStopped(stop);
        if (expected > MAX_PACKAGE) throw new IOException("谱包超过 24 MiB");
        String transfer = path.replace("/download?", "/transfer?");
        JSONObject first = plan(transfer + "&route=auto&plan=2", session);
        boolean ordered = first != null && "ordered".equals(first.optString("mode"));
        String receipt = ordered ? first.optString("receipt") : "";
        String digest = first == null ? "" : first.optString("sha256", "");
        boolean known = RoomServerProfiles.SELF_HOST.equals(origin) || RoomServerProfiles.MAJDATA.equals(origin);
        if (ordered && (first.optLong("bytes") <= 0 || first.optLong("bytes") > MAX_PACKAGE ||
                expected > 0 && first.optLong("bytes") != expected ||
                !digest.isEmpty() && !digest.matches("[0-9a-f]{64}"))) throw new IOException("目录已更新，请刷新后重试");
        IOException last = null;
        for (String kind : downloadOrder(first)) {
            checkStopped(stop);
            long started = SystemClock.elapsedRealtime();
            boolean gateway = "gateway".equals(kind);
            boolean oss = "oss".equals(kind);
            HttpsURLConnection connection = null;
            try {
                String grant = null;
                long length = ordered ? first.optLong("bytes") : expected;
                JSONObject ticket = first;
                if (gateway) {
                    progress.status("正在从服务器下载");
                    connection = connect(path + (ordered ? "&receipt=" + receipt : ""), null);
                    connection.setRequestProperty("Authorization", "Bearer " + session);
                    connection.setReadTimeout(ordered ? 25000 : UPLOAD_RESPONSE_TIMEOUT);
                    checkResponse(connection);
                } else {
                    if (oss && (ordered || first == null || "routes".equals(first.optString("mode")))) {
                        ticket = plan(transfer + (ordered ? "&route=oss&receipt=" + receipt : ""), session);
                        checkStopped(stop);
                    }
                    JSONObject route = null;
                    if (oss) {
                        if (ticket == null) throw new IOException("OSS 线路暂不可用");
                        if ("miss".equals(ticket.optString("mode"))) continue;
                        if (!"oss".equals(ticket.optString("mode"))) continue;
                        if (ordered && (!receipt.equals(ticket.optString("receipt")) ||
                                length != ticket.optLong("bytes") || !digest.isEmpty() && !digest.equals(ticket.optString("sha256"))))
                            throw new IOException("下载凭证已过期");
                        route = ticket;
                    } else if (known && ticket != null && (ordered || "routes".equals(ticket.optString("mode")))
                            && digest.matches("[a-f0-9]{64}")) {
                        org.json.JSONArray routes = ticket.optJSONArray("routes");
                        for (int i = 0; routes != null && i < Math.min(4, routes.length()); i++) {
                            JSONObject candidate = routes.optJSONObject(i);
                            if (candidate != null && kind.equals(candidate.optString("mode"))) { route = candidate; break; }
                        }
                    }
                    if (route == null || ticket == null) continue;
                    length = ticket.optLong("bytes", -1);
                    if (length < 1 || length > MAX_PACKAGE || expected > 0 && expected != length) continue;
                    String endpoint = route.optString("url");
                    if (!signedTarget(kind, endpoint)) continue;
                    grant = route.optString("grant");
                    if (!oss && (!grant.startsWith("v1.") || grant.length() > 320)) continue;
                    if (digest.isEmpty()) digest = ticket.optString("sha256", "");
                    if (!digest.isEmpty() && !digest.matches("[0-9a-f]{64}")) continue;
                    progress.status("正在连接" + (oss ? " OSS" : "mirror".equals(kind) ? "谱库镜像" : " Cloudflare"));
                    connection = (HttpsURLConnection) new URL(endpoint).openConnection();
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(8500);
                    connection.setReadTimeout(15000);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("Accept-Encoding", "identity");
                    if (!oss) {
                        byte[] content = grant.getBytes(StandardCharsets.US_ASCII);
                        connection.setRequestMethod("POST");
                        connection.setRequestProperty("Content-Type", "text/plain");
                        connection.setDoOutput(true);
                        connection.setFixedLengthStreamingMode(content.length);
                        try (OutputStream out = connection.getOutputStream()) { out.write(content); }
                    }
                    int status = connection.getResponseCode();
                    if (status == 404) {
                        if (ordered) outcome(receipt, kind, session, "missing", started);
                        continue;
                    }
                    if (status != 200) throw new IOException("下载线路异常");
                }
                File verified = receive(connection, cache, progress, length, digest.isEmpty() ? null : digest, false, stop);
                if (ordered) outcome(receipt, kind, session, "ok", started);
                else if (!gateway) confirm(ticket.optString("receipt"), kind, session);
                return verified;
            } catch (IOException failed) {
                checkStopped(stop);
                if (failed instanceof HttpError) {
                    int status = ((HttpError) failed).status;
                    if (status == 401 || status == 403 || status == 429) throw failed;
                }
                if (ordered) outcome(receipt, kind, session, failed instanceof java.net.SocketTimeoutException ?
                        "timeout" : failed instanceof ChartIntegrityException ? "integrity" : "network", started);
                last = failed;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        checkStopped(stop);
        if (!ordered && last != null) throw last;
        throw new IOException("当前可用线路均未能完成下载，请稍后重试");
    }

    private static final class ChartIntegrityException extends IOException {
        ChartIntegrityException(String reason) { super(reason); }
    }

    private static File receive(HttpsURLConnection connection, File cache, DownloadProgress progress,
            long expected, String hash, boolean room, AtomicBoolean stop) throws Exception {
        checkStopped(stop);
        long length = connection.getContentLengthLong();
        if (length > MAX_PACKAGE || expected > MAX_PACKAGE || length >= 0 && expected > 0 && length != expected)
            throw new ChartIntegrityException("谱包大小异常");
        if (length < 0) length = expected;
        File directory = new File(cache, "adx-room");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建谱包缓存目录");
        File downloaded = File.createTempFile(room ? "room-" + hash.substring(0, 10) + "-" : "library-", ".adx", directory);
        boolean verified = false;
        try {
            byte[] prefix = new byte[4];
            progress.bytes(0, length);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            int size = 0;
            try (InputStream input = connection.getInputStream();
                    OutputStream output = new FileOutputStream(downloaded)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkStopped(stop);
                    if (size < 4) System.arraycopy(buffer, 0, prefix, size, Math.min(4 - size, count));
                    size += count;
                    if (size > MAX_PACKAGE || length >= 0 && size > length) throw new ChartIntegrityException("谱包大小异常");
                    output.write(buffer, 0, count);
                    if (hash != null) digest.update(buffer, 0, count);
                    progress.bytes(size, length);
                }
            }
            if (size == 0 || length >= 0 && size != length) throw new ChartIntegrityException("谱包下载不完整");
            if (!room && (prefix[0] != 'P' || prefix[1] != 'K' || prefix[2] != 3 || prefix[3] != 4))
                throw new ChartIntegrityException("下载内容不是 ZIP 谱包");
            if (hash != null && !hash.equals(hex(digest.digest()))) throw new ChartIntegrityException("谱包内容校验失败");
            progress.received(size, length);
            verified = true;
            return downloaded;
        } finally {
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
