package io.chartroom.adxpatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

final class OfficialDataSync {
    private static final String TAG = "AdxDataSync";
    private static final String PREFS = "adx.data.sync";
    private static final String STAGED = "official-data-pending";
    private static final String SHIZUKU_CACHE = "shizuku-official-cache";
    private static final String TEMP_PREFIX = "adx-data-copy-";
    private static final String STAGED_CHART_HASH = "_adx_staged_chart_hash";
    private static final String[] FOLDERS = {"levels", "collections", "skins"};
    private static final String[] SETTINGS = {"Theme", "Metrics", "Gameplay", "Judgement", "Mixer", "Graphics",
            "System", "SongSelect", "Mods"};
    private static final String[] SCORE_MAXIMA = {"clearType", "dxScore", "maxCombo", "clearedPlays", "completePlays"};
    private static final int THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final int JSON_LIMIT = 48 * 1024 * 1024;
    private static final long ARCHIVE_LIMIT = 3L * 1024 * 1024 * 1024;
    private static final int CHART_HEADER_LIMIT = 128 * 1024;
    private static final Pattern CHART_HEADER = Pattern.compile(
            "(?m)^[\\t ]*&(title|lv_([1-9]))[\\t ]*=([^\\r\\n]*)");
    private static final Pattern JSON_TOKEN = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final Object DISK = new Object();
    private static boolean prepared;

    private final Activity activity;
    private final WirelessDebugAccess access;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshRetry = this::tryRefreshCharts;
    private boolean refreshPending;
    private boolean refreshPosted;
    private int refreshGeneration;
    private long refreshUntil;
    private boolean running;
    private boolean closed;

    OfficialDataSync(Activity activity) {
        this.activity = activity;
        access = new WirelessDebugAccess(activity);
    }

    static void migratePatchData(Context context, File previous, File local) throws Exception {
        if (previous == null || !previous.isDirectory() || previous.getCanonicalFile().equals(local.getCanonicalFile())) return;
        synchronized (DISK) {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (prefs.getBoolean("migratedSharedData", false)) return;
            copyLibrary(previous, local, new Change());
            File settings = new File(local, "settings.json");
            if (!settings.exists()) {
                File old = new File(previous, "settings.json");
                if (old.isFile()) copyFile(old, settings, JSON_LIMIT);
            }
            mergeCache(new File(previous, "cache"), new File(local, "cache"), previous, local, null);
            prefs.edit().putBoolean("migratedSharedData", true).apply();
        }
    }

    static void beforeGameStarts(Activity activity) {
        synchronized (DISK) {
            if (prepared) return;
            prepared = true;
            File local = activity.getExternalFilesDir(null);
            if (local == null) return;
            File staged = new File(activity.getFilesDir(), STAGED);
            try {
                if (staged.isDirectory()) {
                    mergeSettings(staged, local);
                    mergeCache(new File(staged, "cache"), new File(local, "cache"), null, local, null);
                    remove(staged);
                }
                File shizukuCache = new File(activity.getFilesDir(), SHIZUKU_CACHE);
                mergeCache(shizukuCache, new File(local, "cache"), null, local, null);
            } catch (Exception error) {
                Log.w(TAG, "Could not apply pending game data", error);
                Toast.makeText(activity, "部分官方版数据未能同步，可在联机菜单里重试", Toast.LENGTH_LONG).show();
            }
        }
    }

    static int configuredFrameRate(File root) {
        if (root == null) return 0;
        File settings = new File(root, "settings.json");
        if (!settings.isFile() || settings.length() > 64 * 1024) return 0;
        try {
            JSONObject graphics = readJson(settings).optJSONObject("Graphics");
            return graphics == null ? 0 : graphics.optInt("frame_rate_v2");
        } catch (Exception error) {
            Log.w(TAG, "Could not read the game's frame rate setting", error);
            return 0;
        }
    }

    void close() {
        closed = true;
        main.removeCallbacks(refreshRetry);
        access.close();
        worker.shutdownNow();
    }

    boolean onRequestPermissionsResult(int request) { return access.permissionResult(request); }

    void show() {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add("读取官方版设置与最佳成绩");
        actions.add(() -> run("正在读取官方版设置与成绩…", this::importSettings));
        labels.add("导入官方谱面");
        actions.add(this::pickCharts);
        new AlertDialog.Builder(activity, THEME).setTitle("沿用官方版数据")
                .setItems(labels.toArray(new String[0]), (dialog, index) -> actions.get(index).run())
                .setNegativeButton("返回", null).show();
    }

    void pickCharts() {
        run("正在读取官方版谱面列表…", files -> {
            List<String> paths = new ArrayList<>();
            collectCharts(files, "levels", paths, 0);
            Map<String, JSONObject> metadata = paths.isEmpty() ? Collections.emptyMap() : chartMetadata(files);
            List<ChartPicker.Chart> charts = new ArrayList<>(paths.size());
            Map<String, String> dataNames = new HashMap<>();
            for (String path : paths) {
                JSONObject level = metadata.get(path);
                charts.add(officialChart(files, path, level));
                if (level != null && level.has("data")) dataNames.put(path, level.optString("data"));
            }
            activity.runOnUiThread(() -> showOfficialCharts(charts, dataNames));
            return "";
        });
    }

    private File local() throws IOException {
        File root = activity.getExternalFilesDir(null);
        if (root == null) throw new IOException("补丁版存档暂不可用");
        return root;
    }

    private static void collectCharts(OfficialFiles files, String path, List<String> result,
                                      int depth) throws IOException {
        if (depth > 20) return;
        List<String> children = files.list(path);
        if (depth > 0 && children.contains("Fmaidata.txt")) {
            result.add(path.substring("levels/".length()));
            return;
        }
        for (String child : children) if (child.startsWith("D")) {
            collectCharts(files, path + "/" + child.substring(1), result, depth + 1);
        }
    }

    private Map<String, JSONObject> chartMetadata(OfficialFiles files) {
        File incoming = new File(activity.getCacheDir(), "adx-title-index-" + UUID.randomUUID());
        Map<String, JSONObject> metadata = new HashMap<>();
        try {
            if (download(files, incoming, "cache", JSON_LIMIT) < 0) return metadata;
            JSONObject levels = new CacheJson().read(new File(incoming, "cache")).optJSONObject("level_metadata");
            if (levels == null) return metadata;
            Iterator<String> paths = levels.keys();
            while (paths.hasNext()) {
                String path = paths.next();
                JSONObject level = levels.optJSONObject(path);
                if (level != null) metadata.put(path, level);
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not load official chart metadata", error);
        } finally {
            remove(incoming);
        }
        return metadata;
    }

    private static List<ChartPicker.Level> chartLevels(JSONObject metadata) {
        JSONArray difficulties = metadata == null ? null : metadata.optJSONArray("difficulties");
        List<ChartPicker.Level> levels = new ArrayList<>();
        if (difficulties == null) return levels;
        for (int i = 0; i < difficulties.length(); i++) {
            JSONObject difficulty = difficulties.optJSONObject(i);
            if (difficulty == null) continue;
            String value = difficulty.optString("value").trim();
            if (!value.isEmpty()) levels.add(new ChartPicker.Level(difficulty.optInt("id"), value));
        }
        return levels;
    }

    private static ChartPicker.Chart officialChart(OfficialFiles files, String path, JSONObject metadata) {
        String title = metadata == null ? "" : metadata.optString("title");
        String cover = metadata == null ? "" : metadata.optString("cover");
        List<ChartPicker.Level> levels = chartLevels(metadata);
        if (title.isEmpty() || levels.isEmpty()) {
            try {
                ByteArrayOutputStream prefix = new ByteArrayOutputStream();
                // Finish the read so the wireless ADB stream remains aligned for the next request.
                files.copy("levels/" + path + "/maidata.txt", new OutputStream() {
                    @Override public void write(int value) {
                        if (prefix.size() < CHART_HEADER_LIMIT) prefix.write(value);
                    }
                    @Override public void write(byte[] bytes, int offset, int length) {
                        int retained = Math.min(length, CHART_HEADER_LIMIT - prefix.size());
                        if (retained > 0) prefix.write(bytes, offset, retained);
                    }
                }, ARCHIVE_LIMIT);
                String text = new String(prefix.toByteArray(), StandardCharsets.UTF_8);
                Matcher fields = CHART_HEADER.matcher(text.startsWith("\ufeff") ? text.substring(1) : text);
                boolean needsLevels = levels.isEmpty();
                while (fields.find()) {
                    String value = fields.group(3).trim();
                    if (value.isEmpty()) continue;
                    if ("title".equals(fields.group(1))) {
                        if (title.isEmpty()) title = value;
                    } else if (needsLevels) {
                        levels.add(new ChartPicker.Level(Integer.parseInt(fields.group(2)), value));
                    }
                }
                if (cover.isEmpty()) {
                    for (String name : files.list("levels/" + path)) {
                        if (name.matches("(?i)F(?:bg|background|cover|jacket)\\.(?:png|jpe?g|webp)")) {
                            cover = name.substring(1);
                            break;
                        }
                    }
                }
            } catch (IOException unavailable) {
                Log.w(TAG, "Could not read a chart header from official data", unavailable);
            }
        }
        return new ChartPicker.Chart(path, title, cover, levels);
    }

    private void showOfficialCharts(List<ChartPicker.Chart> charts, Map<String, String> dataNames) {
        if (closed || activity.isFinishing()) return;
        if (charts.isEmpty()) {
            toast("官方版谱面目录没有可导入的谱面");
            return;
        }
        ChartPicker.show(activity, "选择要导入的官方谱面", "导入", charts, () -> ChartArtworkLoader.official(access.open()),
                Collections.emptyList(), selected -> {
                    if (!selected.isEmpty()) run("正在导入 " + selected.size() + " 张谱面…",
                            files -> importCharts(files, selected, dataNames));
                });
    }

    private String importSettings(OfficialFiles files) throws Exception {
        File incoming = new File(activity.getCacheDir(), "adx-official-" + UUID.randomUUID());
        try {
            boolean settings = download(files, incoming, "settings.json", JSON_LIMIT) >= 0;
            if (settings) mergeSettings(incoming, new File(activity.getFilesDir(), STAGED));
            String scores = stageScores(files, incoming, local(), Collections.emptyMap());
            if (!settings && scores.isEmpty()) throw new IOException("找不到官方版设置和成绩缓存");
            if (!settings) return scores;
            return "已读取官方版设置，重启联机版后生效" + (scores.isEmpty() ? "" : " · " + scores);
        } finally {
            remove(incoming);
        }
    }

    private String importCharts(OfficialFiles files, List<String> charts, Map<String, String> dataNames)
            throws Exception {
        File incoming = new File(activity.getCacheDir(), "adx-official-" + UUID.randomUUID());
        File scratch = new File(incoming, "chart-copy");
        Change changes = new Change();
        Map<String, String> hashes = new HashMap<>();
        int processed = 0;
        try {
            File local = local();
            for (String chart : charts) {
                String dir = "levels/" + chart;
                try {
                    downloadChart(files, scratch, dir, ARCHIVE_LIMIT, 0);
                    File folder = checked(scratch, dir);
                    if (!checked(folder, "maidata.txt").isFile()) {
                        throw new IOException("谱面缺少 maidata.txt · " + chart);
                    }
                    if (!reuseOfficialChart(scratch, local, chart, changes)) {
                        // Keep only a digest of the original chart for the later, optional score match.
                        String data = dataNames.getOrDefault(chart, "maidata.txt");
                        try {
                            File original = checked(folder, data);
                            if (original.isFile()) hashes.put(chart + "/" + data, fingerprint(original));
                        } catch (Exception error) {
                            Log.w(TAG, "Could not verify a chart for score matching", error);
                        }
                    }
                    processed++;
                } finally {
                    remove(scratch);
                }
            }
            String scores = stageScores(files, incoming, local, hashes);
            return "已处理 " + processed + " 张谱面 · 新增 " + changes.files + " 个文件"
                    + (changes.reused == 0 ? "" : " · 已复用 " + changes.reused + " 张本地同谱")
                    + conflictMessage(changes) + (scores.isEmpty() ? "" : " · " + scores);
        } catch (Exception error) {
            if (processed == 0) throw error;
            String detail = error instanceof IOException ? error.getMessage() : "无法完成官方谱面导入";
            throw new IOException("已处理 " + processed + " / " + charts.size() + " 张 · " + detail, error);
        } finally {
            if (changes.files > 0) activity.runOnUiThread(this::refreshCharts);
            remove(incoming);
        }
    }

    // Read scores last. Even an interrupted transfer must not invalidate a chart or settings import.
    private String stageScores(OfficialFiles files, File incoming, File local, Map<String, String> hashes) {
        try {
            if (download(files, incoming, "cache", JSON_LIMIT) < 0) return "";
            File source = new File(incoming, "cache");
            File staged = new File(activity.getFilesDir(), STAGED + "/cache");
            if (!mergeCache(source, staged, null, local, hashes)) return "";
            try {
                copyFile(source, new File(activity.getFilesDir(), SHIZUKU_CACHE), JSON_LIMIT);
            } catch (Exception error) {
                Log.w(TAG, "Could not retain scores for later matching", error);
                return "未能保存完整成绩缓存，部分成绩可能无法同步";
            }
            return "重启联机版后同步匹配的最佳成绩";
        } catch (IncompatibleCache error) {
            Log.w(TAG, "Skipping incompatible scores", error);
            return "成绩缓存格式不兼容，已跳过成绩同步";
        } catch (Exception error) {
            Log.w(TAG, "Could not prepare optional scores", error);
            return "成绩缓存读写失败，已跳过成绩同步";
        }
    }

    private static long downloadChart(OfficialFiles files, File target, String path, long limit,
                                      int depth) throws Exception {
        if (depth > 20) throw new IOException("谱面目录层级过深");
        long total = 0;
        for (String entry : files.list(path)) {
            String child = path + "/" + entry.substring(1);
            if (entry.startsWith("F")) {
                long size = download(files, target, child, limit - total);
                if (size < 0) throw new IOException("谱面文件已变化，请重新选择");
                total += size;
            } else total += downloadChart(files, target, child, limit - total, depth + 1);
        }
        return total;
    }

    private static long download(OfficialFiles files, File directory, String path, long limit)
            throws Exception {
        File target = checked(directory, path);
        mkdir(target.getParentFile());
        long size;
        try (OutputStream output = new FileOutputStream(target)) {
            size = files.copy(path, output, limit);
        }
        if (size < 0) target.delete();
        return size;
    }

    private static void copyFile(File from, File to, long limit) throws Exception {
        replace(to, output -> {
            try (InputStream input = new FileInputStream(from)) {
                transfer(input, output, limit);
            }
        });
    }

    private static void mergeSettings(File source, File target) throws Exception {
        JSONObject incoming = gameSettings(new File(source, "settings.json"));
        if (incoming == null) return;
        File file = new File(target, "settings.json");
        JSONObject current = file.isFile() ? readJson(file) : new JSONObject();
        Iterator<String> groups = incoming.keys();
        while (groups.hasNext()) {
            String key = groups.next();
            JSONObject changed = incoming.getJSONObject(key);
            JSONObject group = current.optJSONObject(key);
            if (group == null) group = new JSONObject();
            Iterator<String> entries = changed.keys();
            while (entries.hasNext()) {
                String entry = entries.next();
                group.put(entry, changed.get(entry));
            }
            current.put(key, group);
        }
        write(file, current.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject gameSettings(File file) throws Exception {
        if (!file.isFile()) return null;
        JSONObject source = readJson(file);
        JSONObject settings = new JSONObject();
        for (String key : SETTINGS) {
            JSONObject group = source.optJSONObject(key);
            if (group == null) continue;
            if (key.equals("SongSelect")) {
                group.remove("DefaultSongsExtracted");
                group.remove("extracted_default_songs");
            } else if (key.equals("System")) {
                group.remove("enableSentryAsked");
                group.remove("sentry_on");
            }
            settings.put(key, group);
        }
        return settings;
    }

    private static JSONObject readJson(File file) throws Exception {
        try (InputStream input = new FileInputStream(file)) {
            return parseJson(new String(read(input, JSON_LIMIT), StandardCharsets.UTF_8));
        }
    }

    private static JSONObject parseJson(String text) throws Exception {
        return new JSONObject(text.startsWith("\ufeff") ? text.substring(1) : text);
    }

    private static final class IncompatibleCache extends IOException {
        IncompatibleCache() { super("成绩缓存格式不兼容"); }
    }

    // A non-null hash map identifies an import. Never trust a staged marker from the official cache.
    private static boolean mergeCache(File source, File target, File sourceLevels, File actualTarget,
                                      Map<String, String> imported) throws Exception {
        if (!source.isFile()) return false;
        boolean staging = imported != null;
        CacheJson numbers = new CacheJson();
        JSONObject incoming = numbers.readScores(source);
        JSONObject levels = incoming.getJSONObject("level_metadata");
        if (levels.length() == 0) return false;
        if (staging) {
            File active = new File(actualTarget, "cache");
            if (active.isFile()) numbers.readScores(active);
        }
        JSONObject current = target.isFile() ? numbers.readScores(target) : null;
        if (current == null) current = new JSONObject().put("version", 4).put("cache_hash", incoming.getString("cache_hash"))
                .put("level_metadata", new JSONObject());
        JSONObject targetLevels = current.getJSONObject("level_metadata");
        Iterator<String> sourcePaths = levels.keys();
        Map<String, List<JSONObject>> byChart = new HashMap<>();
        boolean modified = false;
        while (sourcePaths.hasNext()) {
            String path = sourcePaths.next();
            JSONObject level = levels.optJSONObject(path);
            if (level == null) continue;
            JSONArray difficulties = level.optJSONArray("difficulties");
            if (difficulties == null) continue;
            for (int i = 0; i < difficulties.length(); i++) {
                JSONObject difficulty = difficulties.optJSONObject(i);
                if (difficulty == null) continue;
                String key = chartKey(difficulty);
                if (!key.isEmpty()) byChart.computeIfAbsent(key, k -> new ArrayList<>()).add(difficulty);
            }
            String installedPath = staging ? officialChartFolder(path) : sharedPath(path);
            if (targetLevels.has(installedPath)) continue;
            String verifiedHash = verifiedLevel(sourceLevels, actualTarget, path, installedPath, level, imported);
            if (verifiedHash == null) continue;
            if (!installedPath.equals(path)) level.put("path", installedPath);
            if (level.has("data")) level.put("data", sharedPath(level.getString("data")));
            if (staging) level.put(STAGED_CHART_HASH, verifiedHash);
            else level.remove(STAGED_CHART_HASH);
            targetLevels.put(installedPath, level);
            modified = true;
        }
        Iterator<String> targetPaths = targetLevels.keys();
        while (targetPaths.hasNext()) {
            JSONObject level = targetLevels.optJSONObject(targetPaths.next());
            JSONArray charts = level == null ? null : level.optJSONArray("difficulties");
            if (charts == null) continue;
            for (int i = 0; i < charts.length(); i++) {
                JSONObject chart = charts.optJSONObject(i);
                if (chart == null) continue;
                List<JSONObject> sources = byChart.get(chartKey(chart));
                if (sources == null) continue;
                for (JSONObject candidate : sources) {
                    if (candidate == chart) continue;
                    JSONObject best = candidate.optJSONObject("stats");
                    JSONObject existing = chart.optJSONObject("stats");
                    if (best == null || existing == null) continue;
                    JSONObject merged = mergeStats(existing, best);
                    if (merged != null) {
                        chart.put("stats", merged);
                        modified = true;
                    }
                }
            }
        }
        if (modified) write(target, numbers.encode(current));
        return true;
    }

    private static String verifiedLevel(File source, File target, String relative, String installed,
                                        JSONObject level, Map<String, String> imported) throws Exception {
        String metadataPath = level.optString("path", relative);
        if (!metadataPath.equals(relative)) return null;
        String chartFile = level.optString("data", "maidata.txt");
        File localLevels = new File(target, "levels");
        File localChart = checked(localLevels, installed + "/" + sharedPath(chartFile));
        if (!localChart.isFile()) return null;
        if (source == null) {
            String expected = imported == null ? level.optString(STAGED_CHART_HASH)
                    : imported.getOrDefault(relative + "/" + chartFile, "");
            return expected.isEmpty() || !expected.equals(fingerprint(localChart)) ? null : expected;
        }
        File sourceChart = checked(new File(source, "levels"), relative + "/" + chartFile);
        if (!sourceChart.isFile() || sourceChart.length() != localChart.length()) return null;
        String hash = fingerprint(sourceChart);
        return hash.equals(fingerprint(localChart)) ? hash : null;
    }

    private static String chartKey(JSONObject chart) {
        String hash = chart.optString("hash");
        int id = chart.optInt("id", -1);
        return id < 1 || hash.isEmpty() || hash.equals("0") ? "" : id + ":" + hash;
    }

    static JSONObject mergeStats(JSONObject current, JSONObject incoming) throws Exception {
        double existingAchievement = current.optDouble("achievementRate", -1);
        double incomingAchievement = incoming.optDouble("achievementRate", -1);
        if (!Double.isFinite(incomingAchievement) || incomingAchievement < 0 || incomingAchievement > 110) return null;
        boolean better = incomingAchievement > existingAchievement || incomingAchievement == existingAchievement
                && incoming.optInt("dxScore") > current.optInt("dxScore");
        JSONObject merged = new JSONObject((better ? incoming : current).toString());
        boolean modified = better;
        for (String field : SCORE_MAXIMA) {
            int value = Math.max(current.optInt(field), incoming.optInt(field));
            if (value != merged.optInt(field)) merged.put(field, value);
            modified |= value != current.optInt(field);
        }
        return modified ? merged : null;
    }

    private static final class CacheJson {
        // Android's JSONObject converts unsigned 64-bit chart hashes to imprecise doubles.
        // Protect large integer tokens during editing and restore them before writing the game cache.
        private final String marker = "adx-cache-integer-" + UUID.randomUUID() + "-";
        private final Pattern encoded = Pattern.compile("\"" + Pattern.quote(marker) + "(-?[0-9]+)\"");

        JSONObject readScores(File file) throws Exception {
            JSONObject cache = read(file);
            if (cache.optDouble("version", -1) != 4 || cache.optJSONObject("level_metadata") == null) {
                throw new IncompatibleCache();
            }
            return cache;
        }

        JSONObject read(File file) throws Exception {
            Inflater inflater = new Inflater(true);
            try (InputStream input = new InflaterInputStream(new FileInputStream(file), inflater)) {
                String text = new String(OfficialDataSync.read(input, JSON_LIMIT), StandardCharsets.UTF_8);
                Matcher tokens = JSON_TOKEN.matcher(text);
                StringBuffer safe = new StringBuffer(text.length());
                while (tokens.find()) {
                    String token = tokens.group();
                    if (token.length() >= 19 && token.matches("-?[0-9]+")) {
                        tokens.appendReplacement(safe, Matcher.quoteReplacement('"' + marker + token + '"'));
                    }
                }
                tokens.appendTail(safe);
                return parseJson(safe.toString());
            } finally {
                inflater.end();
            }
        }

        byte[] encode(JSONObject value) throws Exception {
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (OutputStream output = new DeflaterOutputStream(bytes, deflater)) {
                output.write(encoded.matcher(value.toString()).replaceAll("$1").getBytes(StandardCharsets.UTF_8));
            } finally {
                deflater.end();
            }
            return bytes.toByteArray();
        }
    }

    private static void copyLibrary(File source, File target, Change changes) throws Exception {
        for (String folder : FOLDERS) {
            File from = new File(source, folder);
            if (from.isDirectory()) copyFolder(source, from, checked(target, folder), changes, 0);
        }
    }

    // The game scans only immediate children of levels. A wrapper directory without
    // its own maidata.txt is moved wholesale to failed-installs during a refresh.
    private static String officialChartFolder(String chart) throws Exception {
        int slash = chart.lastIndexOf('/');
        if (slash < 0) return sharedName(chart);
        String leaf = sharedName(chart.substring(slash + 1));
        // Keep distinct same-named songs from different packs and cap the UTF-8 name length.
        if (leaf.codePointCount(0, leaf.length()) > 48) leaf = leaf.substring(0, leaf.offsetByCodePoints(0, 48));
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(chart.getBytes(StandardCharsets.UTF_8));
        return "官方谱面-" + RoomClient.hex(hash).substring(0, 16) + " · " + leaf.trim();
    }

    private static boolean reuseOfficialChart(File scratch, File local, String chart, Change changes) throws Exception {
        File levels = checked(local, "levels").getCanonicalFile();
        File preferred = checked(levels, officialChartFolder(chart));
        File incoming = checked(scratch, "levels/" + chart);
        synchronized (LocalChartIndex.INSTALL) {
            File duplicate = LocalChartIndex.find(levels, incoming, preferred);
            if (duplicate != null && !duplicate.equals(preferred.getCanonicalFile())) {
                // The original score cache is retained and merged by difficulty hash on next launch.
                changes.reused++;
                return true;
            }
            LocalChartIndex.libraryChanged();
            copyFolder(scratch, incoming, preferred, changes, 0);
            return false;
        }
    }

    private static void copyFolder(File root, File source, File target, Change changes, int depth) throws Exception {
        if (depth > 20 || !contained(root, source) || target.exists() && !target.isDirectory()) return;
        File sourceChart = new File(source, "maidata.txt");
        File targetChart = new File(target, "maidata.txt");
        if (sourceChart.isFile() && targetChart.isFile() && !sameFile(sourceChart, targetChart)) {
            changes.conflicts++;
            return;
        }
        mkdir(target);
        File[] children = source.listFiles();
        if (children == null) throw new IOException("无法读取谱面目录");
        for (File file : children) {
            String name = file.getName();
            if (name.startsWith(".adx-data-") || name.startsWith(TEMP_PREFIX) && name.endsWith(".tmp")
                    || !contained(root, file)) continue;
            String compatible = sharedName(name);
            if (!compatible.equals(name)) {
                File abandoned = checked(target, name);
                // An interrupted migration could have created an empty directory with the original name.
                if (abandoned.isDirectory()) abandoned.delete();
            }
            File dest = checked(target, compatible);
            if (file.isDirectory()) copyFolder(root, file, dest, changes, depth + 1);
            else if (file.isFile() && !dest.exists()) {
                replace(dest, temp -> {
                    try (InputStream input = new FileInputStream(file)) { transfer(input, temp, ARCHIVE_LIMIT); }
                });
                changes.files++;
            }
        }
    }

    private static void write(File file, byte[] bytes) throws Exception {
        replace(file, output -> output.write(bytes));
    }

    private static String sharedName(String name) {
        String cleaned = name.trim().replaceAll("[\\p{Cntrl}\"*:<>?|]", "_");
        return cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..") ? "__" : cleaned;
    }

    private static String sharedPath(String path) {
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) segments[i] = sharedName(segments[i]);
        return String.join("/", segments);
    }

    private static void replace(File file, Writer writer) throws Exception {
        File parent = file.getParentFile();
        mkdir(parent);
        File temp = File.createTempFile(TEMP_PREFIX, ".tmp", parent);
        try {
            try (FileOutputStream output = new FileOutputStream(temp)) {
                writer.write(output);
                output.getFD().sync();
            }
            if (!temp.renameTo(file)) throw new IOException("无法写入 " + file.getName());
        } finally {
            if (temp.isFile()) temp.delete();
        }
    }

    private static boolean sameFile(File left, File right) throws Exception {
        return left.length() == right.length() && fingerprint(left).equals(fingerprint(right));
    }

    private static String fingerprint(File file) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            for (int size; (size = input.read(buffer)) != -1;) hash.update(buffer, 0, size);
        }
        return android.util.Base64.encodeToString(hash.digest(), android.util.Base64.NO_WRAP);
    }

    private static File checked(File root, String path) throws IOException {
        if (path.contains("\\") || path.indexOf('\0') >= 0) throw new IOException("备份含有不可用的文件路径");
        for (String part : path.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) {
            throw new IOException("备份含有不可用的文件路径");
        }
        File pathOnDisk = new File(root, path);
        if (!contained(root, pathOnDisk)) throw new IOException("文件超出存档目录");
        return pathOnDisk;
    }

    private static boolean contained(File root, File child) throws IOException {
        return child.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator);
    }

    private static void mkdir(File directory) throws IOException {
        if (directory == null || !directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建存档目录");
        }
    }

    private static byte[] read(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        transfer(input, bytes, limit);
        return bytes.toByteArray();
    }

    private static long transfer(InputStream input, OutputStream output, long limit) throws IOException {
        long length = 0;
        byte[] buffer = new byte[65536];
        for (int size; (size = input.read(buffer)) != -1;) {
            if (size > limit - length) throw new IOException("文件超过备份大小上限");
            output.write(buffer, 0, size);
            length += size;
        }
        return length;
    }

    private static void remove(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) remove(child);
        file.delete();
    }

    private void run(String progress, Operation operation) {
        if (closed || running) return;
        running = true;
        toast(progress);
        worker.execute(() -> {
            String result = "";
            boolean setup = false;
            try {
                try (OfficialFiles files = access.open()) {
                    synchronized (DISK) { result = operation.run(files); }
                }
            } catch (WirelessDebugAccess.NeedsSetup error) {
                result = error.getMessage();
                setup = true;
            } catch (Exception | LinkageError error) {
                Log.w(TAG, "Data operation failed", error);
                result = error instanceof IOException ? error.getMessage() : "游戏存档无法读取，数据互通暂停";
            }
            String message = result;
            boolean needsSetup = setup;
            activity.runOnUiThread(() -> {
                running = false;
                if (closed || message == null || message.isEmpty()) return;
                if (needsSetup) access.showSetup(message);
                else toast(message);
            });
        });
    }

    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }

    void refreshCharts() {
        refreshPending = true;
        refreshGeneration++;
        onGameFocused();
    }

    void onGameFocused() {
        if (closed || !refreshPending || !activity.hasWindowFocus()) return;
        refreshUntil = SystemClock.elapsedRealtime() + 30_000;
        main.removeCallbacks(refreshRetry);
        main.post(refreshRetry);
    }

    private void tryRefreshCharts() {
        if (closed || !refreshPending || refreshPosted || !activity.hasWindowFocus()
                || SystemClock.elapsedRealtime() >= refreshUntil) return;
        int generation = refreshGeneration;
        refreshPosted = OriginalSelection.refreshLibrary(refreshed -> {
            refreshPosted = false;
            if (closed) return;
            if (refreshed && generation == refreshGeneration) refreshPending = false;
            if (refreshPending) main.postDelayed(refreshRetry, 900);
        });
        if (!refreshPosted) main.postDelayed(refreshRetry, 900);
    }

    private static String conflictMessage(Change changes) {
        return changes.conflicts == 0 ? "" : " · 已保留本地 " + changes.conflicts + " 个同名异谱目录";
    }

    private static final class Change {
        int files;
        int conflicts;
        int reused;
    }

    private interface Operation { String run(OfficialFiles files) throws Exception; }
    private interface Writer { void write(OutputStream output) throws Exception; }
}
