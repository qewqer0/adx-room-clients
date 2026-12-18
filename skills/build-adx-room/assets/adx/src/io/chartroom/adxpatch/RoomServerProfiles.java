package io.chartroom.adxpatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomServerProfiles {
    static final String SELF_HOST = "https://rooms.example.org";
    static final String MAJDATA = "https://maj.example.org";
    private static final int IMPORT_PROFILE = 412;
    private static final int EXPORT_PROFILE = 413;
    private static final int THEME = android.R.style.Theme_Material_Dialog_Alert;
    private final PatchActivity activity;
    private final SharedPreferences settings;
    private final List<Profile> builtins = new ArrayList<>();
    private EditText name, address, pin;
    private AlertDialog dialog;
    private Profile exporting;

    RoomServerProfiles(PatchActivity activity, JSONObject defaults) {
        this.activity = activity;
        settings = activity.getSharedPreferences("adx.rooms.servers", Activity.MODE_PRIVATE);
        builtins.add(new Profile("自建服务器", SELF_HOST, ""));
        try {
            if (defaults.has("address")) builtins.add(validate("局域网服务器", defaults.getString("address"),
                    defaults.optString("fingerprint")));
        } catch (Exception ignored) { }
        builtins.add(new Profile("Maj 自建服务器", MAJDATA, ""));
    }

    Profile current(String previousAddress, String previousPin) {
        try { return parse(new JSONObject(settings.getString("current", ""))); }
        catch (Exception absent) { return fromAddress(previousAddress, previousPin); }
    }

    Profile fromAddress(String address, String pin) {
        try {
            Profile remote = validate("", address, pin);
            for (Profile builtIn : builtins) {
                if (builtIn.address.equals(remote.address) && builtIn.pin.equals(remote.pin)) return builtIn;
            }
            return remote;
        } catch (Exception invalid) {
            return builtins.get(0);
        }
    }

    void remember(Profile profile) {
        settings.edit().putString("current", profile.json().toString()).apply();
    }

    void edit(Profile current, Consumer<Profile> applied) {
        if (dialog != null) return;
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = RoomStyle.dp(activity, 18);
        body.setPadding(pad, 0, pad, RoomStyle.dp(activity, 6));
        name = field(body, "配置名称", InputType.TYPE_CLASS_TEXT);
        address = field(body, "房间服务地址（HTTPS）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pin = field(body, "证书指纹（公网可留空）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        fill(current);
        buttons(body, button("加载预设", this::loadPreset), button("保存为预设", this::savePreset));
        buttons(body, button("导入配置", this::pickImport), button("导出配置", this::pickExport));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        dialog = new AlertDialog.Builder(activity, THEME).setTitle("服务器配置").setView(scroll)
                .setPositiveButton("应用", null).setNegativeButton("返回", null).create();
        dialog.setOnDismissListener(event -> { dialog = null; name = address = pin = null; });
        dialog.show();
        RoomStyle.window(dialog, 540);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> withProfile(profile -> {
            remember(profile);
            dialog.dismiss();
            applied.accept(profile);
        }));
    }

    private void loadPreset() {
        List<Profile> choices = new ArrayList<>(builtins);
        choices.addAll(saved());
        String[] labels = choices.stream().map(item -> item.name + "\n" + item.address).toArray(String[]::new);
        AlertDialog load = new AlertDialog.Builder(activity, THEME).setTitle("加载预设")
                .setItems(labels, (event, index) -> fill(choices.get(index))).setNegativeButton("返回", null).show();
        RoomStyle.window(load, 520);
    }

    private void savePreset() {
        withProfile(profile -> {
            List<Profile> choices = saved();
            for (int i = 0; i < choices.size(); i++) {
                Profile existing = choices.get(i);
                if (!existing.name.equalsIgnoreCase(profile.name)) continue;
                int index = i;
                AlertDialog replace = new AlertDialog.Builder(activity, THEME).setTitle("更新同名预设？")
                        .setMessage(profile.name).setPositiveButton("更新", (event, button) -> {
                            choices.set(index, profile);
                            store(choices);
                        }).setNegativeButton("取消", null).show();
                RoomStyle.window(replace, 430);
                return;
            }
            choices.add(profile);
            store(choices);
        });
    }

    private List<Profile> saved() {
        List<Profile> result = new ArrayList<>();
        try {
            JSONArray entries = new JSONArray(settings.getString("presets", "[]"));
            for (int i = 0; i < entries.length(); i++) {
                try { result.add(parse(entries.getJSONObject(i))); }
                catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        return result;
    }

    private void store(List<Profile> profiles) {
        JSONArray entries = new JSONArray();
        for (Profile profile : profiles) entries.put(profile.json());
        settings.edit().putString("presets", entries.toString()).apply();
        inform("服务器预设已保存");
    }

    private void pickImport() {
        launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_PROFILE);
    }

    private void pickExport() {
        withProfile(profile -> {
            exporting = profile;
            launch(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/json").putExtra(Intent.EXTRA_TITLE, "adx-server.json"), EXPORT_PROFILE);
        });
    }

    private void launch(Intent intent, int request) {
        try { activity.startActivityForResult(intent, request); }
        catch (android.content.ActivityNotFoundException unavailable) { exporting = null; inform("系统文件选择器不可用"); }
    }

    boolean onActivityResult(int request, int result, Intent intent) {
        if (request != IMPORT_PROFILE && request != EXPORT_PROFILE) return false;
        Profile profile = exporting;
        exporting = null;
        if (result != Activity.RESULT_OK || intent == null || intent.getData() == null) return true;
        Uri uri = intent.getData();
        try {
            if (request == IMPORT_PROFILE && dialog != null) {
                try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                    fill(parse(new JSONObject(new String(RoomClient.read(in, 8192), StandardCharsets.UTF_8))));
                }
                inform("配置已加载，点「应用」切换");
            } else if (request == EXPORT_PROFILE && profile != null) {
                try (OutputStream out = activity.getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new IOException("无法写入配置文件");
                    out.write(profile.json().toString(2).getBytes(StandardCharsets.UTF_8));
                }
                inform("服务器配置已导出");
            }
        } catch (Exception error) { inform(error.getMessage() == null ? "无法读取或保存服务器配置" : error.getMessage()); }
        return true;
    }

    private void fill(Profile profile) {
        name.setText(profile.name);
        address.setText(profile.address);
        pin.setText(profile.pin);
    }

    private void withProfile(Consumer<Profile> accepted) {
        try { accepted.accept(validate(name.getText().toString(), address.getText().toString(), pin.getText().toString())); }
        catch (Exception error) { inform(error.getMessage() == null ? "服务器配置无效" : error.getMessage()); }
    }

    private static Profile parse(JSONObject data) throws Exception {
        return validate(data.optString("name"), data.getString("address"), data.optString("fingerprint"));
    }

    private static Profile validate(String name, String address, String pin) throws Exception {
        String origin = RoomClient.normalizeOrigin(address);
        String fingerprint = pin.replace(":", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (!fingerprint.isEmpty() && !fingerprint.matches("[a-f0-9]{64}")) throw new IOException("证书指纹应为 64 位十六进制");
        String label = name.trim();
        return new Profile(label.isEmpty() ? origin : OriginalChartPackage.trimTo(label, 40), origin, fingerprint);
    }

    void close() { if (dialog != null) dialog.dismiss(); }

    private EditText field(LinearLayout body, String title, int type) {
        RoomStyle.add(body, RoomStyle.text(activity, title, 13, RoomStyle.MUTED, false), 7);
        EditText edit = new EditText(activity);
        edit.setSingleLine(true);
        edit.setInputType(type);
        edit.setTextColor(RoomStyle.TEXT);
        RoomStyle.add(body, edit, 1);
        return edit;
    }

    private Button button(String label, Runnable action) {
        Button button = new Button(activity);
        RoomStyle.button(button, false);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void buttons(LinearLayout body, Button left, Button right) {
        LinearLayout line = new LinearLayout(activity);
        LinearLayout.LayoutParams start = new LinearLayout.LayoutParams(0, -2, 1);
        start.rightMargin = RoomStyle.dp(activity, 8);
        line.addView(left, start);
        line.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        RoomStyle.add(body, line, 7);
    }

    private void inform(String message) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show(); }

    static final class Profile {
        final String name, address, pin;
        Profile(String name, String address, String pin) { this.name = name; this.address = address; this.pin = pin; }
        JSONObject json() {
            try { return new JSONObject().put("name", name).put("address", address).put("fingerprint", pin); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }
}
