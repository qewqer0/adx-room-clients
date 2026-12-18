package io.chartroom.adxpatch;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class ImportInbox {
    private static final String TAG = "AdxImport";
    private static final Map<String, Long> ARCHIVE_RETRIES = new HashMap<>();

    static final class Result {
        int imported;
        int failedArchives;
    }

    static synchronized Result scan(Context context, boolean manual) throws Exception {
        return scan(PatchStorage.ROOT.getCanonicalFile(),
                context.getSharedPreferences("adx.import.inbox", Context.MODE_PRIVATE), manual);
    }

    private static Result scan(File root, SharedPreferences index, boolean manual) throws Exception {
        File inbox = new File(root, "import");
        if (!inbox.equals(inbox.getCanonicalFile())) throw new IOException("导入目录必须位于 " + inbox);
        if (!inbox.isDirectory() && !inbox.mkdir()) throw new IOException("无法创建 " + inbox);
        File levels = new File(root, "levels");
        if (!levels.equals(levels.getCanonicalFile()) || !levels.isDirectory() && !levels.mkdir()) {
            throw new IOException("无法访问联机版谱面目录");
        }
        List<File> songs = new ArrayList<>();
        List<File> archives = new ArrayList<>();
        File[] folders = children(inbox);
        if (folders == null) throw new IOException("无法读取 " + inbox);
        for (File item : folders) discover(item, songs, archives);
        Result result = new Result();
        LocalChartIndex.Batch batch = new LocalChartIndex.Batch();
        for (File folder : songs) {
            RoomClient.checkCancelled();
            try {
                if (importSong(root, levels, folder, index, batch)) result.imported++;
            } catch (java.io.InterruptedIOException cancelled) {
                throw cancelled;
            } catch (Exception error) {
                // Keep incomplete or unreadable input in the inbox so the next scan can try it again.
                Log.w(TAG, "Could not import " + folder.getName(), error);
            }
        }
        long now = SystemClock.elapsedRealtime();
        ARCHIVE_RETRIES.values().removeIf(retryAt -> retryAt <= now);
        for (File archive : archives) {
            RoomClient.checkCancelled();
            String stamp = archiveStamp(archive);
            String retryKey = archive.getPath() + "\n" + stamp;
            if (!manual && ARCHIVE_RETRIES.containsKey(retryKey)) {
                result.failedArchives++;
                continue;
            }
            try {
                importArchive(root, levels, archive, index, stamp, result, batch);
                ARCHIVE_RETRIES.remove(retryKey);
            } catch (java.io.InterruptedIOException cancelled) {
                throw cancelled;
            } catch (Exception error) {
                result.failedArchives++;
                ARCHIVE_RETRIES.put(retryKey, SystemClock.elapsedRealtime() + 30_000);
                Log.w(TAG, "Could not import " + archive.getName(), error);
            }
        }
        if (result.imported > 0) Log.i(TAG, "Imported " + result.imported + " chart folder(s)");
        return result;
    }

    private static void discover(File directory, List<File> songs, List<File> archives) throws IOException {
        RoomClient.checkCancelled();
        if (!directory.isDirectory()) {
            if (archives != null && directory.getName().toLowerCase(Locale.ROOT).endsWith(".zip")
                    && directory.isFile() && directory.length() > 0 && directory.equals(directory.getCanonicalFile())) {
                archives.add(directory);
            }
            return;
        }
        if (!directory.equals(directory.getCanonicalFile())) return;
        File[] entries = children(directory);
        if (entries == null) return;
        boolean chart = false;
        boolean audio = false;
        for (File item : entries) {
            if (!item.isFile() || item.length() == 0 || !item.equals(item.getCanonicalFile())) continue;
            String name = item.getName().toLowerCase(Locale.ROOT);
            chart |= "maidata.txt".equals(name);
            audio |= name.matches("track\\.(mp3|ogg|wav|aac|opus)");
        }
        if (archives == null && chart != audio) throw new IOException("合集包含不完整的谱面");
        if (chart && audio) songs.add(directory);
        else for (File child : entries) discover(child, songs, archives);
    }

    private static boolean importSong(File root, File levels, File folder, SharedPreferences index, LocalChartIndex.Batch batch) throws Exception {
        List<File> files = new ArrayList<>();
        collect(folder, files);
        String signature = signature(folder, files);
        String old = index.getString(folder.getPath(), "");
        if (old.startsWith(signature + ":")) {
            String previous = old.substring(signature.length() + 1);
            if (previous.matches("[a-f0-9]{64}")) previous = "导入谱面-" + previous;
            if (installedChart(levels, previous)) return false;
        }

        File staged = new File(root, ".importing-" + UUID.randomUUID());
        if (!staged.mkdir()) throw new IOException("无法创建导入暂存目录");
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            MessageDigest part = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (File file : files) {
                String path = relative(folder, file);
                if (!file.equals(file.getCanonicalFile())) throw new IOException("导入目录已变化");
                File output = new File(staged, path);
                File parent = output.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("无法创建谱面子目录");
                try (FileInputStream input = new FileInputStream(file); FileOutputStream out = new FileOutputStream(output)) {
                    for (int size; (size = input.read(buffer)) != -1;) {
                        RoomClient.checkCancelled();
                        part.update(buffer, 0, size);
                        out.write(buffer, 0, size);
                    }
                }
                hash.update(path.getBytes(StandardCharsets.UTF_8));
                hash.update((byte) 0);
                hash.update(part.digest());
            }
            List<File> current = new ArrayList<>();
            collect(folder, current);
            if (!signature.equals(signature(folder, current))) throw new IOException("谱面仍在写入，下次扫描重试");
            File destination = new File(levels, "导入谱面-" + RoomClient.hex(hash.digest()));
            File installed = batch.install(levels, staged, destination);
            index.edit().putString(folder.getPath(), signature + ":" + relative(levels, installed)).apply();
            return !staged.exists();
        } finally {
            clean(staged);
        }
    }

    private static void importArchive(File root, File levels, File archive, SharedPreferences index, String stamp,
            Result result, LocalChartIndex.Batch batch) throws Exception {
        String key = "zip:" + archive.getPath();
        byte[] original = OriginalChartPackage.digest(archive);
        File staged = new File(root, ".importing-" + UUID.randomUUID());
        if (!staged.mkdir()) throw new IOException("无法创建解压暂存目录");
        try {
            InboxZip.extract(archive, staged);
            if (!stamp.equals(archiveStamp(archive)) || !archive.equals(archive.getCanonicalFile())) {
                throw new IOException("谱包仍在写入，下次扫描重试");
            }
            List<File> songs = new ArrayList<>();
            discover(staged, songs, null);
            if (songs.isEmpty()) throw new IOException("ZIP 里没有同目录的 maidata.txt 和 track 音乐文件");

            for (File song : songs) {
                String identity = LocalChartIndex.identity(song);
                if (identity.isEmpty()) throw new IOException("ZIP 中的谱面或音乐文件不完整");
                File destination = new File(levels, "导入谱面-" + identity.replace(':', '-'));
                batch.install(levels, song, destination);
                if (!song.exists()) result.imported++;
            }
            if (!archive.equals(archive.getCanonicalFile()) || !stamp.equals(archiveStamp(archive))
                    || !MessageDigest.isEqual(original, OriginalChartPackage.digest(archive)) || !archive.delete()) {
                throw new IOException("ZIP 已变化或无法清理");
            }
            index.edit().remove(key).apply();
        } finally {
            clean(staged);
        }
    }

    private static String archiveStamp(File archive) { return archive.length() + ":" + archive.lastModified(); }

    private static boolean installedChart(File levels, String path) throws IOException {
        File item = new File(levels, path).getCanonicalFile();
        return item.getPath().startsWith(levels.getPath() + File.separator) && item.isDirectory();
    }

    private static void collect(File directory, List<File> result) throws IOException {
        RoomClient.checkCancelled();
        File[] items = children(directory);
        if (items == null) throw new IOException("无法读取谱面文件夹");
        Arrays.sort(items);
        for (File item : items) {
            if (!item.equals(item.getCanonicalFile())) continue;
            if (item.isDirectory()) collect(item, result);
            else if (item.isFile()) result.add(item);
        }
    }

    private static File[] children(File directory) {
        return directory.listFiles(file -> !file.isHidden() && !"__MACOSX".equals(file.getName()));
    }

    private static String signature(File folder, List<File> files) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (File file : files) {
            String tag = relative(folder, file) + "\0" + file.length() + "\0" + file.lastModified() + "\0";
            digest.update(tag.getBytes(StandardCharsets.UTF_8));
        }
        return RoomClient.hex(digest.digest());
    }

    private static String relative(File parent, File file) { return file.getPath().substring(parent.getPath().length() + 1); }

    private static void clean(File directory) throws IOException {
        File[] files = directory.equals(directory.getCanonicalFile()) ? directory.listFiles() : null;
        if (files != null) {
            for (File item : files) clean(item);
        }
        if (!directory.delete() && directory.exists()) throw new IOException("无法清理导入暂存目录");
    }
}
