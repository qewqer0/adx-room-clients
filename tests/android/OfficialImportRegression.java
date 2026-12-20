package io.chartroom.adxpatch;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;
import org.json.JSONObject;

/** Test-only Activity for API 26+. All files belong to an isolated fixture in the test app's cache. */
public final class OfficialImportRegression extends Activity {
    private static final String TAG = "AdxImportTests";
    private static final String HASH = "18446744073709551614";
    private static final String PENDING = "official-data-pending/cache";
    private static final String RETAINED = "shizuku-official-cache";
    private OfficialDataSync sync;
    private File base;
    private int passed;
    private String test;

    @Override public boolean hasWindowFocus() { return false; } // Do not start the Unity refresh callback.
    @Override public File getFilesDir() {
        return base == null ? super.getFilesDir() : new File(base, "private");
    }
    @Override public File getExternalFilesDir(String type) {
        return base == null ? super.getExternalFilesDir(type) : new File(base, "game");
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        setContentView(view);
        sync = new OfficialDataSync(this);
        new Thread(() -> {
            try {
                runChecks();
                String result = "PASS " + passed + " cases";
                Log.i(TAG, result);
                runOnUiThread(() -> view.setText(result));
            } catch (Throwable failure) {
                Log.e(TAG, "FAIL " + test, failure);
                runOnUiThread(() -> view.setText("FAIL " + test + " " + failure));
            } finally {
                runOnUiThread(sync::close);
            }
        }).start();
    }

    private void begin(String name) throws Exception {
        test = name;
        base = Files.createTempDirectory(getCacheDir().toPath(), "import-").toFile();
    }
    private void ok() {
        passed++;
        Log.i(TAG, "OK " + test);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static byte[] text(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static byte[] read(File path) throws IOException { return Files.readAllBytes(path.toPath()); }
    private static void write(File path, byte[] data) throws IOException {
        Files.createDirectories(path.getParentFile().toPath());
        Files.write(path.toPath(), data);
    }
    private File game(String path) { return new File(getExternalFilesDir(null), path); }
    private File saved(String path) { return new File(getFilesDir(), path); }
    private static byte[] compress(String body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(6, true);
        try (DeflaterOutputStream z = new DeflaterOutputStream(out, deflater)) {
            z.write(text(body));
        } finally { deflater.end(); }
        return out.toByteArray();
    }
    private static String inflate(File file) throws IOException {
        Inflater inflater = new Inflater(true);
        try (InputStream in = new InflaterInputStream(new FileInputStream(file), inflater)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) >= 0) out.write(chunk, 0, n);
            return out.toString("UTF-8");
        } finally { inflater.end(); }
    }
    private static byte[] score(String version, int rate, int points) throws Exception {
        return scoreFor("A", version, rate, points);
    }
    private static byte[] scoreFor(String chart, String version, int rate, int points) throws Exception {
        return compress("{\"version\":" + version + ",\"cache_hash\":\"fixture\",\"level_metadata\":{"
                + "\"" + chart + "\":{\"path\":\"" + chart + "\",\"data\":\"maidata.txt\",\"difficulties\":["
                + "{\"id\":5,\"hash\":" + HASH + ",\"stats\":{\"achievementRate\":" + rate
                + ",\"dxScore\":" + points + "}}]}}}");
    }
    private static final class Source implements OfficialFiles {
        byte[] cache;
        byte[] settings;
        boolean interrupted;
        boolean missing;
        final List<String> requests = new ArrayList<>();
        Source(byte[] cache) { this.cache = cache; }
        @Override public List<String> list(String dir) {
            check(dir.startsWith("levels/"), "unexpected listing " + dir);
            if (missing && dir.equals("levels/B")) return Collections.singletonList("Ftrack.ogg");
            return Arrays.asList("Fmaidata.txt", "Ftrack.ogg");
        }
        static byte[] item(String path) { return text("fixture " + path); }
        @Override public long copy(String path, OutputStream to, long limit) throws IOException {
            requests.add(path);
            if (path.equals("cache") && interrupted) {
                to.write(0);
                throw new IOException("interrupted cache transfer");
            }
            byte[] data = path.equals("cache") ? cache : path.equals("settings.json") ? settings : item(path);
            if (data == null) return -1;
            check(data.length <= limit, "unexpected limit");
            to.write(data);
            return data.length;
        }
    }
    private Object invoke(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = OfficialDataSync.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try { return m.invoke(sync, args); }
        catch (InvocationTargetException ex) { throw (Exception) ex.getCause(); }
    }
    private String charts(Source source, String... names) throws Exception {
        String message = (String) invoke("importCharts",
                new Class<?>[]{OfficialFiles.class, List.class, Map.class},
                source, Arrays.asList(names), Collections.emptyMap());
        check(!source.requests.contains("settings.json"), "chart import fetched settings");
        check(source.requests.get(source.requests.size() - 1).equals("cache"), "cache was not read last");
        check(message.contains("已处理 " + names.length + " 张"), message);
        return message;
    }
    private void restart() throws Exception {
        Field guard = OfficialDataSync.class.getDeclaredField("prepared");
        guard.setAccessible(true);
        guard.setBoolean(null, false);
        OfficialDataSync.beforeGameStarts(this);
    }
    private void installed(String chart) throws IOException {
        for (String name : Arrays.asList("maidata.txt", "track.ogg")) {
            String path = "levels/" + chart + "/" + name;
            check(Arrays.equals(read(game(path)), Source.item(path)), path);
        }
    }

    private void runChecks() throws Exception {
        byte[] valid = score("4", 99, 75);
        byte[] future = score("5", 100, 90);
        byte[] local = score("4", 98, 80);
        Map<String, byte[]> cases = new LinkedHashMap<>();
        cases.put("old", score("3", 90, 60));
        cases.put("future", future);
        cases.put("fractional", score("4.5", 90, 60));
        cases.put("missing-version", compress("{\"level_metadata\":{}}"));
        cases.put("invalid-index", compress("{\"version\":4,\"level_metadata\":[]}"));
        cases.put("not-deflate", text("bad stream"));
        cases.put("invalid-json", compress("{broken"));
        cases.put("interrupted", valid);
        cases.put("absent", null);
        for (Map.Entry<String, byte[]> sample : cases.entrySet()) {
            begin("source-" + sample.getKey());
            Source source = new Source(sample.getValue());
            source.interrupted = sample.getKey().equals("interrupted");
            write(game("cache"), local);
            write(game("settings.json"), text("{\"Theme\":{\"unchanged\":1}}"));
            write(saved(RETAINED), local);
            String msg = charts(source, "A", "B");
            installed("A");
            installed("B");
            check(!saved(PENDING).exists(), "invalid scores staged");
            check(Arrays.equals(read(saved(RETAINED)), local), "previous snapshot overwritten");
            check(!msg.contains("重启") && (source.cache == null || msg.contains("跳过成绩同步")), msg);
            restart();
            check(Arrays.equals(read(game("cache")), local), "local score changed");
            check(Arrays.equals(read(game("settings.json")), text("{\"Theme\":{\"unchanged\":1}}")), "settings changed");
            ok();
        }

        begin("compatible-staging");
        Source source = new Source(valid);
        check(charts(source, "A").contains("最佳成绩"), "expected restart message");
        installed("A");
        check(saved(PENDING).isFile() && !game("cache").exists(), "game cache changed before restart");
        check(Arrays.equals(read(saved(RETAINED)), valid), "lost wire image");
        restart();
        String result = inflate(game("cache"));
        check(result.contains("\"hash\":" + HASH) && !result.contains("_adx_staged_chart_hash"), result);
        check(!saved(PENDING).exists(), "staging file survived");
        ok();

        begin("best-score-and-maxima");
        write(game("cache"), local);
        charts(new Source(valid), "A");
        check(Arrays.equals(read(game("cache")), local), "changed live scores");
        restart();
        JSONObject stats = new JSONObject(inflate(game("cache"))).getJSONObject("level_metadata").getJSONObject("A")
                .getJSONArray("difficulties").getJSONObject(0).getJSONObject("stats");
        check(stats.getInt("achievementRate") == 99 && stats.getInt("dxScore") == 80, stats.toString());
        ok();

        begin("keep-better-local");
        write(game("cache"), valid);
        charts(new Source(score("4", 90, 60)), "A");
        restart();
        check(Arrays.equals(read(game("cache")), valid), "downgraded local scores");
        ok();

        begin("replaced-chart-before-restart");
        charts(new Source(valid), "A");
        write(game("levels/A/maidata.txt"), text("changed after import"));
        restart();
        check(!game("cache").exists(), "score attributed to different chart");
        ok();

        begin("pending-and-retained-preserved");
        charts(new Source(valid), "A");
        byte[] previous = read(saved(PENDING));
        charts(new Source(future), "B");
        check(Arrays.equals(read(saved(PENDING)), previous) && Arrays.equals(read(saved(RETAINED)), valid),
                "incompatible input replaced valid pending data");
        restart();
        check(inflate(game("cache")).contains(HASH), "valid pending score lost");
        ok();

        begin("unsupported-live-cache");
        write(game("cache"), future);
        check(charts(new Source(valid), "A").contains("跳过成绩同步"), "unsupported target accepted");
        installed("A");
        check(!saved(PENDING).exists() && !saved(RETAINED).exists(), "score staged against unsupported target");
        restart();
        check(Arrays.equals(read(game("cache")), future), "unsupported target overwritten");
        ok();

        begin("settings-despite-unsupported-scores");
        source = new Source(future);
        source.settings = text("{\"Theme\":{\"new\":2},\"System\":{\"sentry_on\":1}}");
        write(game("settings.json"), text("{\"Theme\":{\"old\":1}}"));
        String status = (String)invoke("importSettings", new Class<?>[]{OfficialFiles.class}, source);
        check(status.contains("设置") && status.contains("跳过成绩同步"), status);
        restart();
        String settings = new String(read(game("settings.json")), StandardCharsets.UTF_8);
        check(settings.contains("\"old\":1") && settings.contains("\"new\":2") && !settings.contains("sentry_on"), settings);
        check(!game("cache").exists() && !saved(RETAINED).exists(), "unsupported snapshot retained");
        ok();

        begin("same-name-conflict");
        write(game("levels/A/maidata.txt"), text("local chart"));
        check(charts(new Source(valid), "A").contains("已保留本地"), "missing conflict notice");
        check(Arrays.equals(read(game("levels/A/maidata.txt")), text("local chart")), "local file overwritten");
        restart();
        check(!game("cache").exists(), "different chart score was staged");
        ok();

        begin("duplicate-in-another-folder");
        for (String name : Arrays.asList("maidata.txt", "track.ogg")) {
            write(game("levels/old/" + name), Source.item("levels/A/" + name));
        }
        check(charts(new Source(future), "A").contains("已复用 1 张"), "duplicate not recognized");
        check(!game("levels/A").exists(), "duplicate was created");
        ok();

        begin("nested-same-leaf");
        String[] packed = {"one/Album/A", "two/Album/A", "A"};
        check(charts(new Source(future), packed).contains("跳过成绩同步"), "nested copy skipped");
        File[] folders = game("levels").listFiles();
        check(folders != null && folders.length == 3, "missing same-name song");
        Set<String> inputs = new HashSet<>(Arrays.asList(packed));
        for (File folder : folders) {
            // A game refresh moves wrappers with no chart to failed-installs.
            String data = new String(read(new File(folder, "maidata.txt")), StandardCharsets.UTF_8);
            String original = data.substring("fixture levels/".length(), data.length() - "/maidata.txt".length());
            check(inputs.remove(original), "unexpected or duplicate song");
            check(Arrays.equals(read(new File(folder, "track.ogg")), Source.item("levels/" + original + "/track.ogg")),
                    "song and audio no longer match");
        }
        installed("A");
        check(charts(new Source(null), packed).contains("新增 0 个文件"), "second import copied files");
        ok();

        begin("nested-score-after-restart");
        charts(new Source(scoreFor("pack/A", "4", 95, 70)), "pack/A");
        restart();
        JSONObject levels = new JSONObject(inflate(game("cache"))).getJSONObject("level_metadata");
        String installed = levels.keys().next();
        check(levels.length() == 1 && !installed.contains("/") && game("levels/" + installed + "/maidata.txt").isFile(),
                "score did not point to a playable folder");
        check(installed.equals(levels.getJSONObject(installed).getString("path")), "wrong stored score path");
        check(!inflate(game("cache")).contains("_adx_staged_chart_hash"), "internal marker leaked");
        ok();

        begin("nested-unicode-long-name");
        StringBuilder longName = new StringBuilder("曲包/中文/");
        for (int i = 0; i < 69; i++) longName.append("歌");
        String longChart = longName.toString();
        charts(new Source(null), longChart);
        File[] unicode = game("levels").listFiles();
        check(unicode != null && unicode.length == 1 && text(unicode[0].getName()).length <= 255, "unsafe name");
        check(Arrays.equals(read(new File(unicode[0], "maidata.txt")), Source.item("levels/" + longChart + "/maidata.txt")),
                "long title failed");
        ok();

        begin("real-chart-error");
        source = new Source(future);
        source.missing = true;
        try {
            charts(source, "A", "B");
            throw new AssertionError("missing chart file did not fail");
        } catch (IOException expected) {
            check(expected.getMessage().contains("1 / 2") && expected.getMessage().contains("maidata.txt"), expected.toString());
        }
        installed("A");
        check(!game("levels/B").exists() && !source.requests.contains("cache"), "partial import not isolated");
        ok();
        File[] leftovers = getCacheDir().listFiles((dir,name) -> name.startsWith("adx-official-"));
        check(leftovers != null && leftovers.length == 0, "scratch data left in test cache");
    }
}
