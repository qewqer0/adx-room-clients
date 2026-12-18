package io.chartroom.adxpatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomLibrary {
    private static final int PICK_PACKAGE = 411;
    private static final int PAGE_SIZE = 200;
    private static final String ACCOUNT = "/api/accounts/";
    private static final String CHARTS = "/api/library/charts";
    private static final String REQUESTS = ACCOUNT + "upload-requests";
    private final PatchActivity activity;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<AlertDialog> dialogs = new ArrayList<>();
    private FileSelection pending;
    private boolean closed;

    RoomLibrary(PatchActivity activity) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("adx.library.accounts", Activity.MODE_PRIVATE);
    }

    Session session(String origin, String pin) {
        try {
            String key = sessionKey(origin, pin);
            JSONObject saved = new JSONObject(preferences.getString(key, "{}"));
            return saved.optLong("expiresAt") > System.currentTimeMillis()
                    ? new Session(key, saved.getString("token"), saved.getJSONObject("account")) : null;
        } catch (Exception invalid) {
            return null;
        }
    }

    private static String sessionKey(String origin, String pin) throws Exception {
        return RoomClient.normalizeOrigin(origin) + "|" + pin.replace(":", "").replaceAll("\\s+", "")
                .toLowerCase(java.util.Locale.ROOT);
    }

    String confirmName(String origin, String pin, Session session) throws Exception {
        try {
            JSONObject me = new RoomClient(origin, pin).account(ACCOUNT + "me", session.token, null);
            JSONObject account = me.optJSONObject("account");
            if (account != null) return account.getString("username");
        } catch (RoomClient.HttpError error) {
            if (!expired(error)) throw new IOException(errorText(error), error);
        }
        clearSession(session);
        throw new IOException("谱库登录已过期，请重新登录或选择游客入口");
    }

    void showAccount(String origin, String pin, boolean register, Runnable changed) {
        LinearLayout body = layout(register ? "注册谱库账号" : "登录谱库账号");
        EditText username = field("账号名", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText password = field("密码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setTransformationMethod(PasswordTransformationMethod.getInstance());
        body.addView(username);
        body.addView(password);
        TextView status = label("", 13);
        body.addView(status);
        AlertDialog page = show(body);
        RoomStyle.add(body, accountButton(origin, pin, register, changed, username, password, status, page), 8);
    }

    Button accountButton(String origin, String pin, boolean register, Runnable changed, EditText username,
            EditText password, TextView status, AlertDialog page) {
        Button submit = button(register ? "提交注册" : "登录", () -> {});
        submit.setOnClickListener(view -> {
            String name = username.getText().toString().trim();
            String secret = password.getText().toString();
            if (name.isEmpty() || secret.isEmpty()) {
                status.setText("请填写账号名和密码");
                return;
            }
            submit.setEnabled(false);
            status.setText(register ? "正在注册…" : "正在登录…");
            run(() -> {
                RoomClient client = new RoomClient(origin, pin);
                JSONObject result = client.account(ACCOUNT + (register ? "register" : "login"), null,
                        new JSONObject().put("username", name).put("password", secret));
                if (!register) {
                    result.getString("token");
                    result.getJSONObject("account").getString("username");
                    result.getLong("expiresAt");
                }
                return result;
            }, result -> {
                if (page != null && !page.isShowing() || !username.isAttachedToWindow()) return;
                if (register) {
                    password.setText("");
                    if (page != null) page.dismiss();
                    inform("注册已提交，账号待审批。现在可以登录。");
                } else {
                    try {
                        saveSession(sessionKey(origin, pin), result);
                        password.setText("");
                        if (page != null) page.dismiss();
                        changed.run();
                    } catch (Exception error) {
                        status.setText(errorText(error));
                        submit.setEnabled(true);
                    }
                }
            }, error -> { status.setText(errorText(error)); submit.setEnabled(true); });
        });
        return submit;
    }

    void logout(String origin, String pin, Runnable changed) {
        Session session = session(origin, pin);
        if (session == null) return;
        preferences.edit().remove(session.key).apply();
        changed.run();
        run(() -> new RoomClient(origin, pin).account(ACCOUNT + "logout", session.token, null),
                ignored -> inform("已退出账号"), error -> inform("已退出本机账号。服务器撤销会话失败，" + errorText(error)));
    }

    void showCatalog(String origin, String pin, Consumer<Pick> selection) {
        showCatalog(origin, pin, selection, false);
    }

    private void showCatalog(String origin, String pin, Consumer<Pick> selection, boolean force) {
        Session session = session(origin, pin);
        if (session == null) {
            inform("请先登录谱库账号");
            return;
        }
        LinearLayout content = layout("正在打开在线谱库");
        TextView status = label("正在读取账号权限和谱面目录…", 14);
        content.addView(status);
        AlertDialog loading = show(content);
        java.util.concurrent.Future<?> load = run(() -> loadCatalog(origin, pin, session, selection != null, force), catalog -> {
            if (!loading.isShowing()) return;
            loading.dismiss();
            presentCatalog(origin, pin, session, catalog, selection);
        }, error -> {
            if (expired(error)) clearSession(session);
            status.setText(errorText(error));
        });
        loading.setOnCancelListener(ignored -> { if (load != null) load.cancel(true); });
        loading.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view -> {
            if (load != null) load.cancel(true);
            loading.dismiss();
        });
    }

    private Catalog loadCatalog(String origin, String pin, Session session, boolean forRoom, boolean force) throws Exception {
        RoomClient client = new RoomClient(origin, pin);
        JSONObject account = client.account(ACCOUNT + "me", session.token, null).optJSONObject("account");
        if (account == null) throw new RoomClient.HttpError(401, "登录已过期，请重新登录");
        CatalogCache cache = catalogCache(session);
        Catalog result = new Catalog(account, cache);
        if (!result.canBrowse() || forRoom && !result.canDownload()) return result;

        String revision = catalogRevision(client, session.token);
        CatalogCache.Entry saved = force ? null : cache.catalog();
        if (saved != null && (revision.isEmpty() || revision.equals(saved.revision))) {
            try {
                JSONObject snapshot = new JSONObject(new String(saved.bytes, java.nio.charset.StandardCharsets.UTF_8));
                populate(result, snapshot);
                result.coverKey = saved.coverKey();
                android.util.Log.d("AdxCatalog", "Using SHA-256 verified catalog cache");
                return result;
            } catch (org.json.JSONException invalid) {
                cache.invalidate();
            }
        }

        JSONObject snapshot = fetchCatalog(client, session.token);
        populate(result, snapshot);
        CatalogCache.Entry updated = new CatalogCache.Entry(revision,
                snapshot.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        result.coverKey = updated.coverKey();
        // A catalogue that changes during pagination must not be saved under an earlier digest.
        if (revision.isEmpty() ? !result.partial : revision.equals(catalogRevision(client, session.token))) {
            cache.saveCatalog(updated);
        }
        android.util.Log.d("AdxCatalog", "Fetched catalog with " + result.charts.size() + " entries");
        return result;
    }

    private CatalogCache catalogCache(Session session) {
        return new CatalogCache(activity.getCacheDir(), session.key + "\u0000" + session.username());
    }

    private static String catalogRevision(RoomClient client, String token) throws Exception {
        try {
            String sha256 = client.account(CHARTS + "/revision?source=all", token, null).optString("sha256");
            if (!sha256.matches("[a-f0-9]{64}")) throw new IOException("谱库目录摘要无效");
            return sha256;
        } catch (RoomClient.HttpError error) {
            // Older gateways and storage providers fall back to the verified local snapshot.
            if (error.status == 404 || error.status == 501) return "";
            throw error;
        }
    }

    private static JSONObject fetchCatalog(RoomClient client, String token) throws Exception {
        JSONArray merged = new JSONArray();
        boolean partial = false;
        for (int offset = 0; ; offset += PAGE_SIZE) {
            RoomClient.checkCancelled();
            JSONArray groups = client.account(CHARTS + "?source=all&limit=" + PAGE_SIZE + "&offset=" + offset,
                    token, null).getJSONArray("sources");
            boolean more = false;
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (group == null) continue;
                if (!group.optBoolean("online")) { partial = true; continue; }
                JSONArray songs = group.optJSONArray("items");
                if (songs == null || songs.length() == 0) continue;
                more |= group.optInt("total") > offset + PAGE_SIZE;
                for (int j = 0; j < songs.length(); j++) {
                    JSONObject song = songs.optJSONObject(j);
                    if (song == null) continue;
                    song.put("source", song.optString("source", group.optString("source")));
                    merged.put(song);
                }
            }
            if (!more) break;
        }
        return new JSONObject().put("songs", merged).put("partial", partial).put("loadedAt", System.currentTimeMillis());
    }

    private static void populate(Catalog result, JSONObject snapshot) throws org.json.JSONException {
        JSONArray songs = snapshot.getJSONArray("songs");
        result.partial = snapshot.optBoolean("partial");
        for (int j = 0; j < songs.length(); j++) {
            JSONObject song = songs.optJSONObject(j);
            if (song == null) continue;
            String id = song.optString("id");
            String source = song.optString("source");
            if (!id.matches("[a-f0-9]{64}") || !("pc".equals(source) || "server".equals(source))) continue;
            String key = source + "/" + id;
            if (result.songs.containsKey(key)) continue;
            String filename = song.optString("filename", "未命名谱面");
            String description = (song.optString("artist") + " " + filename).trim();
            String thumbnail = song.optBoolean("hasCover") ? resource(id, source, "thumbnail") : null;
            List<ChartPicker.Level> levels = new ArrayList<>();
            JSONObject values = song.optJSONObject("levels");
            for (int slot = 1; values != null && slot <= 7; slot++) {
                String level = values.optString(Integer.toString(slot));
                if (!level.isEmpty()) levels.add(new ChartPicker.Level(slot, level));
            }
            String name = song.optString("title", filename);
            result.charts.add(new ChartPicker.Chart(key, description, name.isEmpty() ? filename : name, thumbnail, levels));
            result.songs.put(key, song);
        }
        java.text.Collator titles = java.text.Collator.getInstance(java.util.Locale.SIMPLIFIED_CHINESE);
        result.charts.sort((left, right) -> {
            int order = titles.compare(left.title, right.title);
            return order != 0 ? order : left.path.compareTo(right.path);
        });
    }

    private static String resource(String id, String source, String operation) {
        return CHARTS + "/" + id + "/" + operation + "?source=" + source;
    }

    private void presentCatalog(String origin, String pin, Session session, Catalog catalog, Consumer<Pick> selection) {
        Runnable showReviews = () -> showReviews(origin, pin, session);
        Runnable upload = () -> chooseFile(new FileSelection(origin, pin, session,
                catalog.canUpload() ? CHARTS + "?source=pc" : REQUESTS, !catalog.canUpload(), null,
                () -> { if (catalog.canUpload()) catalog.cache.invalidate(); }));
        String uploadLabel = catalog.canUpload() ? "上传单曲 ZIP 到电脑" : "提交上传审核";
        if (!catalog.canBrowse() || selection != null && !catalog.canDownload()) {
            String message = catalog.canBrowse() ? "当前账号没有下载权限" : "当前账号没有谱库浏览权限";
            LinearLayout panel = layout("在线谱库");
            panel.addView(label(message, 14));
            if (selection == null) row(panel, button(uploadLabel, upload), button("我的上传审核", showReviews));
            show(panel);
            return;
        }
        if (catalog.partial) inform("部分谱库暂时不可用，已加载可用谱面");
        ChartArtworkLoader.Source artwork = () -> {
            RoomClient api = new RoomClient(origin, pin);
            return path -> catalog.cache.cover(catalog.coverKey, path, url -> api.libraryThumbnail(url, session.token));
        };
        List<ChartPicker.AuxiliaryAction> actions = new ArrayList<>();
        actions.add(new ChartPicker.AuxiliaryAction("刷新曲库", dismiss -> {
            dismiss.run();
            showCatalog(origin, pin, selection, true);
        }));
        if (selection != null) {
            ChartPicker.choose(activity, "从在线谱库选曲", catalog.charts, artwork, actions,
                    (chart, close) -> chooseDifficulty(chart, slot -> {
                        close.run();
                        selection.accept(new Pick(origin, pin, session, catalog.songs.get(chart.path), slot));
                    }));
        } else {
            actions.add(new ChartPicker.AuxiliaryAction(uploadLabel, upload));
            actions.add(new ChartPicker.AuxiliaryAction("我的上传审核", showReviews));
            if (catalog.canDownload()) {
                ChartPicker.show(activity, "在线谱库", "下载并导入", catalog.charts, artwork, actions,
                        keys -> downloadBatch(origin, pin, session, catalog, keys));
            } else {
                ChartPicker.browse(activity, "在线谱库", catalog.charts, artwork, actions);
            }
        }
    }

    private void chooseDifficulty(ChartPicker.Chart chart, Consumer<Integer> chosen) {
        if (chart.levels.isEmpty()) {
            inform("该谱面没有可用难度");
            return;
        }
        String[] labels = chart.levels.stream().map(level -> "难度 " + level.id + " · " + level.value)
                .toArray(String[]::new);
        AlertDialog options = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(chart.title).setItems(labels, (dialog, index) -> chosen.accept(chart.levels.get(index).id))
                .setNegativeButton("取消", null).show();
        RoomStyle.window(options, 460);
    }

    private void downloadBatch(String origin, String pin, Session session, Catalog catalog, List<String> keys) {
        LinearLayout content = layout("下载并导入谱面");
        DownloadProgress download = new DownloadProgress();
        DownloadProgress.Panel panel = new DownloadProgress.Panel(activity, download);
        RoomStyle.add(content, panel, 8);
        AlertDialog progress = show(content);
        progress.setCancelable(false);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Button cancel = progress.getButton(AlertDialog.BUTTON_NEGATIVE);
        cancel.setText("停止下载");
        cancel.setOnClickListener(view -> {
            stop.set(true);
            cancel.setEnabled(false);
            panel.stopping();
        });
        run(() -> {
            int saved = 0;
            int failed = 0;
            String lastError = "";
            for (int i = 0; !stop.get() && i < keys.size(); i++) {
                RoomClient.checkCancelled();
                JSONObject song = catalog.songs.get(keys.get(i));
                download.begin("第 " + (i + 1) + " / " + keys.size() + " 张 · " + song.optString("title"),
                        "正在连接谱包服务");
                try {
                    obtain(new Pick(origin, pin, session, song, 0), download);
                    saved++;
                } catch (IOException error) {
                    failed++;
                    lastError = errorText(error);
                    if (error.getCause() instanceof RoomClient.HttpError && expired((RoomClient.HttpError) error.getCause())) break;
                }
            }
            return new DownloadResult(saved, failed, lastError);
        }, result -> {
            progress.dismiss();
            if (result.saved > 0) activity.refreshImportedCharts();
            inform((stop.get() ? "已停止 · " : "") + "已导入 " + result.saved + " 张"
                    + (result.failed > 0 ? "，失败 " + result.failed + " 张。" + result.error : ""));
        }, error -> { progress.dismiss(); inform(errorText(error)); });
    }

    private static final class Catalog {
        final JSONObject account;
        final CatalogCache cache;
        final List<ChartPicker.Chart> charts = new ArrayList<>();
        final java.util.Map<String, JSONObject> songs = new java.util.LinkedHashMap<>();
        boolean partial;
        String coverKey;
        Catalog(JSONObject account, CatalogCache cache) { this.account = account; this.cache = cache; }
        boolean active() { return "active".equals(account.optString("status")); }
        boolean canDownload() { return active() && account.optBoolean("download"); }
        boolean canUpload() { return active() && account.optBoolean("upload"); }
        boolean canBrowse() { return canDownload() || canUpload(); }
    }

    private static final class DownloadResult {
        final int saved, failed;
        final String error;
        DownloadResult(int saved, int failed, String error) { this.saved = saved; this.failed = failed; this.error = error; }
    }

    File obtain(Pick pick, DownloadProgress progress) throws Exception {
        String id = pick.song.getString("id");
        String source = pick.song.getString("source");
        if (!id.matches("[a-f0-9]{64}") || !("pc".equals(source) || "server".equals(source))) {
            throw new IOException("谱库返回的曲目或来源无效");
        }
        RoomClient target = new RoomClient(pick.origin, pick.pin);
        try {
            File archive = target.downloadLibrary(CHARTS + "/" + id + "/download?source=" + source,
                    pick.session.token, activity.getCacheDir(), progress);
            try {
                progress.status("正在校验并导入谱面");
                return OriginalChartPackage.installLibrary(activity.getExternalFilesDir(null), archive);
            }
            finally { archive.delete(); }
        } catch (RoomClient.HttpError error) {
            if (expired(error)) clearSession(pick.session);
            throw new IOException(errorText(error), error);
        }
    }

    private void showReviews(String origin, String pin, Session session) {
        LinearLayout body = layout("我的上传审核");
        TextView status = label("正在查询…", 13);
        body.addView(status);
        AlertDialog page = show(body);
        run(() -> new RoomClient(origin, pin).account(REQUESTS, session.token, null), result -> {
            if (!page.isShowing()) return;
            JSONArray requests = result.optJSONArray("requests");
            status.setText(requests == null || requests.length() == 0 ? "暂无申请" : "审核通过后，选择申请时使用的同一个 ZIP 发布。");
            for (int i = 0; requests != null && i < requests.length(); i++) {
                JSONObject item = requests.optJSONObject(i);
                if (item == null) continue;
                String state = item.optString("status");
                String title = item.optString("title");
                String id = item.optString("id");
                if ("approved".equals(state) && id.matches("[a-f0-9]{48}")) {
                    RoomStyle.add(body, button(title + " · 选择原 ZIP 发布", () -> chooseFile(new FileSelection(
                            origin, pin, session, REQUESTS + "/" + id + "/package", false,
                            item.optString("archiveSha256"), () -> {
                                catalogCache(session).invalidate();
                                page.dismiss();
                                showReviews(origin, pin, session);
                            }))), 6);
                } else {
                    String display = "pending".equals(state) ? "待审核" : "published".equals(state) ? "已发布"
                            : "rejected".equals(state) ? "已驳回" : "发布中";
                    RoomStyle.add(body, label(title + " · " + display, 14), 6);
                }
            }
        }, error -> { if (expired(error)) clearSession(session); status.setText(errorText(error)); });
    }

    private void chooseFile(FileSelection upload) {
        if (pending != null) return;
        Intent select = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            pending = upload;
            activity.startActivityForResult(select, PICK_PACKAGE);
        } catch (android.content.ActivityNotFoundException error) {
            pending = null;
            inform("系统文件选择器不可用");
        }
    }

    boolean onActivityResult(int request, int result, Intent data) {
        if (request != PICK_PACKAGE) return false;
        FileSelection upload = pending;
        pending = null;
        if (upload == null || result != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        Uri uri = data.getData();
        inform(upload.review ? "正在读取谱包信息…" : "正在上传谱包…");
        run(() -> {
            byte[] bytes;
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                bytes = RoomClient.read(input, RoomClient.MAX_PACKAGE);
            }
            if (bytes.length == 0) throw new IOException("谱包为空");
            if (upload.expected != null && !upload.expected.equals(RoomClient.hex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))) {
                throw new IOException("请选择提交审核时的同一个 ZIP");
            }
            RoomClient api = new RoomClient(upload.origin, upload.pin);
            if (!upload.review) return api.uploadLibrary(upload.path, upload.session.token, bytes);
            String name = "chart.zip";
            try (Cursor cursor = activity.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
            }
            File zip = File.createTempFile("review-", ".zip", activity.getCacheDir());
            try {
                try (FileOutputStream output = new FileOutputStream(zip)) { output.write(bytes); }
                return api.account(REQUESTS, upload.session.token, OriginalChartPackage.reviewMetadata(zip, name));
            } finally { zip.delete(); }
        }, response -> {
            inform(upload.review ? "谱面信息已提交，等待审核" : "谱包已发布");
            upload.finished.run();
        }, error -> { if (expired(error)) clearSession(upload.session); inform(errorText(error)); });
        return true;
    }

    private boolean expired(Exception error) {
        return error instanceof RoomClient.HttpError && ((RoomClient.HttpError) error).status == 401;
    }

    private synchronized void clearSession(Session request) {
        // A failed older request must not clear a newer login for the same server.
        try {
            JSONObject saved = new JSONObject(preferences.getString(request.key, "{}"));
            if (request.token.equals(saved.optString("token"))) preferences.edit().remove(request.key).apply();
        } catch (Exception ignored) { }
    }

    private synchronized void saveSession(String key, JSONObject contents) {
        preferences.edit().putString(key, contents.toString()).apply();
    }

    private <T> java.util.concurrent.Future<?> run(Callable<T> task, Consumer<T> delivered, Consumer<Exception> failed) {
        if (closed) return null;
        return worker.submit(() -> {
            try {
                T result = task.call();
                activity.runOnUiThread(() -> { if (!closed) delivered.accept(result); });
            } catch (Exception error) {
                activity.runOnUiThread(() -> { if (!closed) failed.accept(error); });
            }
        });
    }

    void close() {
        closed = true;
        worker.shutdownNow();
        for (AlertDialog dialog : new ArrayList<>(dialogs)) dialog.dismiss();
    }

    private AlertDialog show(LinearLayout body) {
        ScrollView scroll = new ScrollView(activity);
        int pad = RoomStyle.dp(activity, 18);
        scroll.setPadding(pad, pad, pad, 0);
        scroll.addView(body);
        AlertDialog page = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setView(scroll).setNegativeButton("关闭", null).show();
        dialogs.add(page);
        page.setOnDismissListener(ignored -> dialogs.remove(page));
        RoomStyle.window(page, 520);
        return page;
    }

    private LinearLayout layout(String title) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        if (title != null) body.addView(RoomStyle.text(activity, title, 22, RoomStyle.TEXT, true));
        return body;
    }

    private EditText field(String hint, int type) {
        EditText field = new EditText(activity);
        field.setInputType(type);
        field.setSingleLine(true);
        field.setTextColor(RoomStyle.TEXT);
        field.setHintTextColor(RoomStyle.MUTED);
        field.setHint(hint);
        return field;
    }

    private TextView label(String value, int size) { return RoomStyle.text(activity, value, size, RoomStyle.MUTED, false); }

    private Button button(String title, Runnable action) {
        Button button = new Button(activity);
        RoomStyle.button(button, false);
        button.setText(title);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void row(LinearLayout parent, Button... buttons) {
        LinearLayout row = new LinearLayout(activity);
        RoomStyle.add(parent, row, 6);
        for (Button button : buttons) put(row, button);
    }

    private void put(LinearLayout row, Button button) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(0, -2, 1);
        layout.rightMargin = RoomStyle.dp(activity, 4);
        row.addView(button, layout);
    }

    private void inform(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }

    private String errorText(Exception error) { return error.getMessage() == null ? "操作失败，请重试" : error.getMessage(); }

    static final class Session {
        final String key;
        final String token;
        final JSONObject account;
        Session(String key, String token, JSONObject account) { this.key = key; this.token = token; this.account = account; }
        String username() { return account.optString("username"); }
    }

    static final class Pick {
        final String origin, pin;
        final Session session;
        final JSONObject song;
        final int difficulty;
        Pick(String origin, String pin, Session session, JSONObject song, int difficulty) {
            this.origin = origin;
            this.pin = pin;
            this.session = session;
            this.song = song;
            this.difficulty = difficulty;
        }
    }

    private static final class FileSelection {
        final String origin, pin;
        final Session session;
        final String path;
        final boolean review;
        final String expected;
        final Runnable finished;
        FileSelection(String origin, String pin, Session session, String path, boolean review, String expected, Runnable finished) {
            this.origin = origin;
            this.pin = pin;
            this.session = session;
            this.path = path;
            this.review = review;
            this.expected = expected;
            this.finished = finished;
        }
    }
}
