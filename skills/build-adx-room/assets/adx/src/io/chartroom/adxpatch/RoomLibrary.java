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
            if (account != null) return updateProfile(session, account);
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
        if (!register) RoomStyle.add(body, button("忘记密码", this::passwordHelp), 6);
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

    private synchronized String updateProfile(Session previous, JSONObject profile) throws Exception {
        JSONObject saved = new JSONObject(preferences.getString(previous.key, "{}"));
        if (!previous.token.equals(saved.optString("token")) || !previous.username().equals(profile.getString("username"))) {
            throw new IOException("登录状态已变化，请重试");
        }
        saveSession(previous.key, saved.put("account", profile));
        return new Session(previous.key, previous.token, profile).displayName();
    }

    void editName(String origin, String pin, Runnable changed) {
        Session active = session(origin, pin);
        if (active == null) {
            showAccount(origin, pin, false, () -> editName(origin, pin, changed));
            return;
        }
        LinearLayout body = layout("编辑联机名称");
        body.addView(label("登录用户名  " + active.username() + "\n名称下次进房生效，登录仍用原用户名。", 14));
        EditText input = field("名称（1 至 18 个字符）", InputType.TYPE_CLASS_TEXT);
        input.setText(active.displayName());
        body.addView(input);
        TextView status = label("", 13);
        body.addView(status);
        AlertDialog page = show(body);
        Button save = button("保存名称", () -> {});
        RoomStyle.button(save, true);
        RoomStyle.add(body, save, 8);
        save.setOnClickListener(v -> {
            String next = input.getText().toString().trim();
            if (next.isEmpty() || next.length() > 18 || next.contains("<") || next.contains(">")) {
                status.setText("请输入 1 至 18 个字符，不含尖括号");
                return;
            }
            save.setEnabled(false);
            status.setText("正在保存…");
            run(() -> {
                JSONObject reply = new RoomClient(origin, pin).account(ACCOUNT + "display-name", active.token,
                        new JSONObject().put("displayName", next));
                JSONObject profile = reply.getJSONObject("account");
                if (profile.optString("displayName").isEmpty()) throw new IOException("服务器未确认改名");
                return updateProfile(active, profile);
            }, name -> {
                if (!page.isShowing()) return;
                page.dismiss();
                changed.run();
                inform("名称已更新，下次进房生效");
            }, error -> {
                if (expired(error)) clearSession(active);
                if (!page.isShowing()) return;
                save.setEnabled(true);
                status.setText(error instanceof RoomClient.HttpError && ((RoomClient.HttpError)error).status == 404
                        ? "当前服务器尚未支持改名" : errorText(error));
            });
        });
    }

    /** In-person recovery is handled by the administrator. This form can change only the active account. */
    void changePassword(String origin, String pin, Runnable changed) {
        Session signedIn = session(origin, pin);
        if (signedIn == null) {
            showAccount(origin, pin, false, () -> changePassword(origin, pin, changed));
            return;
        }
        LinearLayout body = layout("修改谱库密码");
        body.addView(label("当前账号  " + signedIn.username() + "\n修改后 ADX、Maj 和谱库网页都需要重新登录。", 14));
        EditText current = secretField("当前密码或管理员设置的临时密码");
        EditText replacement = secretField("新密码（至少 10 个字符）");
        EditText confirmation = secretField("再次输入新密码");
        body.addView(current);
        body.addView(replacement);
        body.addView(confirmation);
        TextView status = label("", 13);
        body.addView(status);
        AlertDialog page = show(body);
        Button submit = button("修改并退出所有设备", () -> {});
        RoomStyle.button(submit, true);
        RoomStyle.add(body, submit, 8);
        submit.setOnClickListener(view -> {
            String oldValue = current.getText().toString();
            String newValue = replacement.getText().toString();
            if (oldValue.isEmpty()) {
                status.setText("请填写当前密码或临时密码");
                return;
            }
            if (newValue.length() < 10 || newValue.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256) {
                status.setText("新密码至少 10 个字符，最长 256 字节");
                return;
            }
            if (oldValue.equals(newValue)) {
                status.setText("新密码不能与当前密码相同");
                return;
            }
            if (!newValue.equals(confirmation.getText().toString())) {
                status.setText("两次输入的新密码不一致");
                return;
            }
            submit.setEnabled(false);
            status.setText("正在修改密码…");
            current.setText("");
            replacement.setText("");
            confirmation.setText("");
            run(() -> {
                JSONObject response = new RoomClient(origin, pin).account(ACCOUNT + "change-password", signedIn.token,
                        new JSONObject().put("currentPassword", oldValue).put("newPassword", newValue));
                if (!response.optBoolean("ok")) throw new IOException("服务器未确认密码修改");
                clearSession(signedIn);
                return response;
            }, result -> {
                page.dismiss();
                if (session(origin, pin) == null) changed.run();
                inform("密码已修改，请用新密码重新登录");
            }, error -> {
                if (expired(error)) {
                    clearSession(signedIn);
                    page.dismiss();
                    if (session(origin, pin) == null) changed.run();
                    inform("登录已失效，请重新登录");
                    return;
                }
                if (!page.isShowing()) return;
                status.setText(error instanceof RoomClient.HttpError && ((RoomClient.HttpError)error).status == 404
                        ? "当前服务器暂未支持修改密码" : errorText(error));
                submit.setEnabled(true);
            });
        });
    }

    private EditText secretField(String hint) {
        EditText value = field(hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        value.setTransformationMethod(PasswordTransformationMethod.getInstance());
        value.setSaveEnabled(false);
        return value;
    }

    void passwordHelp() {
        new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("忘记谱库密码")
                .setMessage("请联系管理员核实账号身份，由管理员重置为临时密码。用临时密码登录后，打开“设置 → 修改密码”，给自己设置新密码。\n\n请勿在群内发送密码。")
                .setPositiveButton("知道了", null).show();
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
        if (!catalog.canBrowse() || selection != null && !catalog.canDownload()) {
            String message = catalog.canBrowse() ? "当前账号没有下载权限" : "当前账号没有谱库浏览权限";
            LinearLayout panel = layout("在线谱库");
            panel.addView(label(message, 14));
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
            if (catalog.canUpload()) {
                actions.add(new ChartPicker.AuxiliaryAction("上传单曲 ZIP 到谱库", () -> chooseFile(
                        new FileSelection(origin, pin, session, CHARTS + "?source=all", false, null, catalog.cache::invalidate))));
            }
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
            int saved = 0, skipped = 0;
            LocalChartIndex.Batch index = new LocalChartIndex.Batch();
            int failed = 0;
            String lastError = "";
            for (int i = 0; !stop.get() && i < keys.size(); i++) {
                RoomClient.checkCancelled();
                JSONObject song = catalog.songs.get(keys.get(i));
                download.begin("第 " + (i + 1) + " / " + keys.size() + " 张 · " + song.optString("title"),
                        "正在查询谱面和音乐指纹");
                try {
                    if (importIfMissing(new Pick(origin, pin, session, song, 0), download, index, stop)) saved++;
                    else if (!stop.get()) skipped++;
                } catch (Exception error) {
                    RoomClient.checkCancelled();
                    if (stop.get()) break;
                    failed++;
                    lastError = errorText(error);
                    if (error.getCause() instanceof RoomClient.HttpError && expired((RoomClient.HttpError) error.getCause())) break;
                }
            }
            return new DownloadResult(saved, skipped, failed, lastError);
        }, result -> {
            progress.dismiss();
            inform((stop.get() ? "已停止 · " : "") + "已导入 " + result.saved + " 张"
                    + (result.saved > 0 ? "，联机可直接准备，单机请手动刷新" : "")
                    + (result.skipped > 0 ? "，本地已有，跳过 " + result.skipped + " 张" : "")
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
        final int saved, skipped, failed;
        final String error;
        DownloadResult(int saved, int skipped, int failed, String error) { this.saved = saved; this.skipped = skipped; this.failed = failed; this.error = error; }
    }

    /** Authenticated metadata only. A catalog ID may refer to a member of a much larger ZIP. */
    JSONObject identity(Pick pick, boolean forRoom) throws Exception {
        String id = pick.song.getString("id");
        String source = pick.song.getString("source");
        if (!id.matches("[a-f0-9]{64}") || !("pc".equals(source) || "server".equals(source))) {
            throw new IOException("谱库返回的曲目或来源无效");
        }
        try {
            RoomClient target = new RoomClient(pick.origin, pick.pin, 15000, 26000);
            JSONObject meta = target.account(resource(id, source, "identity"), pick.session.token, null);
            if (!id.equals(meta.optString("id")) || !source.equals(meta.optString("source"))
                    || !meta.optString("chartSha256").matches("[a-f0-9]{64}")
                    || !meta.optString("musicSha256").matches("[a-f0-9]{64}")
                    || meta.optLong("chartBytes") <= 0 || meta.optLong("musicBytes") <= 0) {
                throw new IOException("谱面信息已变动，请刷新谱库");
            }
            if (forRoom && !meta.optString("roomHash").matches("[a-f0-9]{64}")) {
                throw new IOException("该谱包过大或格式不支持房间直取，可下载后从本地选曲");
            }
            return meta;
        } catch (RoomClient.HttpError error) {
            if (expired(error)) clearSession(pick.session);
            if (error.status == 404 || error.status == 405) {
                // Older self-hosted libraries support download with install-time checks only.
                if (!forRoom) return null;
                throw new IOException("谱面已下架或服务器不支持房间直取。请刷新后重试，或从本地选曲。");
            }
            throw new IOException(errorText(error), error);
        }
    }

    JSONObject nomination(Pick pick) throws Exception {
        JSONObject meta = identity(pick, true);
        if (pick.song.optBoolean("hasCover")) {
            try {
                RoomClient target = new RoomClient(pick.origin, pick.pin);
                byte[] cover = target.libraryThumbnail(resource(meta.getString("id"), meta.getString("source"),
                        "thumbnail"), pick.session.token);
                meta.put("thumbnail", CloudChartPackage.thumbnail(cover));
            } catch (Exception missingCover) {
                RoomClient.checkCancelled();
            }
        }
        return meta;
    }

    private boolean importIfMissing(Pick pick, DownloadProgress progress, LocalChartIndex.Batch index,
            java.util.concurrent.atomic.AtomicBoolean stop) throws Exception {
        JSONObject meta = identity(pick, false);
        if (stop.get()) return false;
        String expected = null;
        if (meta != null) {
            progress.status("正在比对本地谱面和音乐");
            expected = meta.getString("chartSha256") + ":" + meta.getString("musicSha256");
            File root = new File(activity.getExternalFilesDir(null), "levels").getCanonicalFile();
            if (index.contains(root, expected, meta.getLong("chartBytes"), meta.getLong("musicBytes"), stop)) {
                progress.status("本地已有相同谱面和音乐，已跳过");
                return false;
            }
        }
        if (stop.get()) return false;
        RoomClient.checkCancelled();
        String id = pick.song.getString("id");
        String source = pick.song.getString("source");
        RoomClient target = new RoomClient(pick.origin, pick.pin);
        try {
            progress.status("正在请求谱包");
            File archive = target.downloadLibrary(resource(id, source, "download"),
                    pick.session.token, activity.getCacheDir(), progress, pick.song.optLong("bytes", -1), stop);
            try {
                if (stop.get()) return false;
                progress.status("正在校验并导入谱面");
                OriginalChartPackage.installCheckedLibrary(activity.getExternalFilesDir(null), archive, expected, index);
                return true;
            } finally {
                archive.delete();
            }
        } catch (RoomClient.HttpError error) {
            if (expired(error)) clearSession(pick.session);
            throw new IOException(errorText(error), error);
        }
    }

    void openReviews(String origin, String pin) {
        Session account = session(origin, pin);
        if (account == null) {
            showAccount(origin, pin, false, () -> openReviews(origin, pin));
            return;
        }
        showReviews(origin, pin, account);
    }

    private File reviewFolder(Session account) throws Exception {
        String scope = account.key + "\n" + account.username();
        String name = RoomClient.hex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return new File(activity.getNoBackupFilesDir(), "reviews/" + name);
    }

    void reviewSelection(String origin, String pin) {
        Session account = session(origin, pin);
        if (account == null) {
            showAccount(origin, pin, false, () -> reviewSelection(origin, pin));
            return;
        }
        OriginalSelection selected = OriginalSelection.read();
        if (selected == null) {
            inform("请先在 ADX 选曲页选中要提交的曲目");
            return;
        }
        LinearLayout body = layout("提交当前谱面审核");
        RoomStyle.add(body, RoomStyle.text(activity, selected.title, 18, RoomStyle.ACCENT, true), 12);
        RoomStyle.add(body, label("账号 " + account.username() + " · 提交整首曲目的全部难度。审核通过后，在「我的上传审核」发布原包。", 14), 10);
        TextView status = label("", 13);
        body.addView(status);
        AlertDialog page = show(body);
        Button submit = button("确认提交", () -> {});
        RoomStyle.button(submit, true);
        RoomStyle.add(body, submit, 8);
        submit.setOnClickListener(view -> {
            submit.setEnabled(false);
            status.setText("正在打包并校验谱面…");
            run(() -> {
                CloudChartPackage chart = CloudChartPackage.fromSelection(activity.getExternalFilesDir(null), selected);
                File folder = reviewFolder(account);
                if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("无法保存送审谱包");
                File saved = new File(folder, chart.packageHash + ".zip");
                File temp = File.createTempFile("review-", ".tmp", folder);
                try {
                    try (FileOutputStream out = new FileOutputStream(temp)) { out.write(chart.payload); }
                    JSONObject metadata = OriginalChartPackage.reviewMetadata(temp, chart.packageHash + ".zip");
                    RoomClient api = new RoomClient(origin, pin);
                    JSONArray requests = api.account(REQUESTS, account.token, null).optJSONArray("requests");
                    for (int i = 0; requests != null && i < requests.length(); i++) {
                        JSONObject item = requests.getJSONObject(i);
                        if (chart.packageHash.equals(item.optString("archiveSha256"))
                                && !"rejected".equals(item.optString("status"))) {
                            if (!"published".equals(item.optString("status")) && !temp.renameTo(saved))
                                throw new IOException("无法恢复送审谱包");
                            return "已提交过该谱面，请查看审核记录";
                        }
                    }
                    if (!temp.renameTo(saved)) throw new IOException("无法保存送审谱包");
                    api.account(REQUESTS, account.token, metadata);
                    return "谱面信息已提交，等待审核";
                } finally { temp.delete(); }
            }, message -> {
                boolean visible = page.isShowing();
                page.dismiss();
                inform(message);
                if (visible) showReviews(origin, pin, account);
            }, error -> {
                if (expired(error)) clearSession(account);
                status.setText(errorText(error));
                submit.setEnabled(true);
            });
        });
    }

    private void publishSaved(File saved, FileSelection upload, Button publish) {
        publish.setEnabled(false);
        publish.setText("正在校验并发布…");
        run(() -> {
            byte[] bytes;
            try (InputStream in = new java.io.FileInputStream(saved)) {
                bytes = RoomClient.read(in, RoomClient.MAX_PACKAGE);
            }
            if (!upload.expected.equals(RoomClient.hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))) {
                throw new IOException("原包校验失败，请重新选择当前谱面提交以恢复原包");
            }
            return new RoomClient(upload.origin, upload.pin).uploadLibrary(upload.path, upload.session.token, bytes);
        }, response -> {
            saved.delete();
            inform("谱包已发布");
            upload.finished.run();
        }, error -> {
            if (expired(error)) clearSession(upload.session);
            inform(errorText(error));
            publish.setEnabled(true);
            publish.setText("重试发布");
        });
    }

    private void showReviews(String origin, String pin, Session session) {
        LinearLayout body = layout("我的上传审核");
        Button choose = button("选择 ZIP 提交审核", () -> {});
        RoomStyle.add(body, choose, 8);
        TextView status = label("正在查询…", 13);
        body.addView(status);
        AlertDialog page = show(body);
        choose.setOnClickListener(view -> chooseFile(new FileSelection(origin, pin, session, REQUESTS, true, null, () -> {
            page.dismiss();
            openReviews(origin, pin);
        })));
        run(() -> new RoomClient(origin, pin).account(REQUESTS, session.token, null), result -> {
            if (!page.isShowing()) return;
            JSONArray requests = result.optJSONArray("requests");
            status.setText(requests == null || requests.length() == 0 ? "暂无申请" : "当前选曲可直接发布，手动提交的 ZIP 需重新选择原文件。");
            for (int i = 0; requests != null && i < requests.length(); i++) {
                JSONObject item = requests.optJSONObject(i);
                if (item == null) continue;
                String state = item.optString("status");
                String title = item.optString("title");
                String id = item.optString("id");
                String hash = item.optString("archiveSha256");
                if (!hash.matches("[a-f0-9]{64}")) continue;
                File saved;
                try { saved = new File(reviewFolder(session), hash + ".zip"); }
                catch (Exception error) { status.setText(errorText(error)); return; }
                if ("approved".equals(state) && id.matches("[a-f0-9]{48}")) {
                    FileSelection upload = new FileSelection(origin, pin, session, REQUESTS + "/" + id + "/package",
                            false, hash, () -> {
                                catalogCache(session).invalidate();
                                page.dismiss();
                                showReviews(origin, pin, session);
                            });
                    Button publish = button(title + (saved.isFile() ? " · 发布" : " · 选择原 ZIP 发布"), () -> {});
                    publish.setOnClickListener(view -> {
                        if (saved.isFile()) publishSaved(saved, upload, publish);
                        else chooseFile(upload);
                    });
                    RoomStyle.add(body, publish, 6);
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
        String displayName() {
            String value = account.optString("displayName", "").trim();
            if (value.isEmpty()) value = username();
            return value.length() <= 18 ? value : value.substring(0, Character.isHighSurrogate(value.charAt(17)) ? 17 : 18);
        }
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
