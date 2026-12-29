package io.chartroom.adxpatch;

import android.util.AtomicFile;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

final class OriginalChartPackage {
    private static final long MAX_EXPANDED = 64L * 1024 * 1024;
    private static final int MAX_ENTRIES = 256;

    static byte[] publish(File dataRoot, OriginalSelection selection) throws Exception {
        File folder = selectedFolder(dataRoot, selection);
        List<File> files = new ArrayList<>();
        collect(folder, folder, files);
        File selectedFolder = folder;
        if (files.stream().noneMatch(file -> file.getParentFile().equals(selectedFolder)
                && file.getName().equalsIgnoreCase("maidata.txt"))) {
            throw new IOException("当前选中的谱面找不到 maidata.txt");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        long expanded = 0;
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (File file : files) {
                ZipEntry entry = new ZipEntry(folder.getName() + "/" + relative(folder, file));
                entry.setTime(315532800000L);
                zip.putNextEntry(entry);
                try (InputStream input = new FileInputStream(file)) {
                    expanded = copy(input, zip, expanded);
                }
                zip.closeEntry();
                if (bytes.size() > RoomClient.MAX_PACKAGE) throw new IOException("谱包超过 24 MiB");
            }
        }
        if (bytes.size() > RoomClient.MAX_PACKAGE) throw new IOException("谱包超过 24 MiB");
        return bytes.toByteArray();
    }

    static File selectedFolder(File dataRoot, OriginalSelection selection) throws IOException {
        File root = levels(dataRoot);
        File path = new File(selection.relativePath);
        File folder = (path.isAbsolute() ? path : new File(dataRoot, selection.relativePath)).getCanonicalFile();
        if (!inside(root, folder) || !folder.isDirectory()) {
            folder = new File(root, selection.relativePath).getCanonicalFile();
        }
        if (!inside(root, folder) || !folder.isDirectory()) {
            throw new IOException("当前选中的谱面没有可读取的本地目录");
        }
        return folder;
    }

    static File install(File dataRoot, File archive, String hash, String contentHash) throws Exception {
        return install(dataRoot, archive, hash, contentHash, false);
    }

    static File installLibrary(File dataRoot, File archive) throws Exception {
        return install(dataRoot, archive, RoomClient.hex(digest(archive)), "", true);
    }

    static File installCheckedLibrary(File dataRoot, File archive, String expected,
            LocalChartIndex.Batch batch) throws Exception {
        return install(dataRoot, archive, RoomClient.hex(digest(archive)), "", true, expected, batch);
    }

    private static File install(File dataRoot, File archive, String hash, String contentHash, boolean library) throws Exception {
        return install(dataRoot, archive, hash, contentHash, library, null, null);
    }

    private static File install(File dataRoot, File archive, String hash, String contentHash, boolean library,
            String expected, LocalChartIndex.Batch batch) throws Exception {
        File root = levels(dataRoot);
        File staged = new File(root.getParentFile(), "adx-room-" + UUID.randomUUID());
        if (!staged.mkdir()) throw new IOException("无法暂存新谱面");
        try (ZipFile zip = new ZipFile(archive, StandardCharsets.UTF_8)) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            if (entries.size() > MAX_ENTRIES) throw new IOException("谱包内文件过多");
            String prefix = chartPrefix(entries);
            if (library) libraryTrack(entries, prefix);
            Set<String> names = new HashSet<>();
            long expanded = 0;
            for (ZipEntry entry : entries) {
                String name = checkedName(entry);
                if (entry.isDirectory() || !name.startsWith(prefix) || extras(name)) continue;
                String path = name.substring(prefix.length());
                if (!names.add(path.toLowerCase(Locale.ROOT))) throw new IOException("谱包内有同名文件");
                File destination = new File(staged, path).getCanonicalFile();
                if (!inside(staged, destination)) throw new IOException("谱包文件路径有误");
                File parent = destination.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("无法创建曲库子目录");
                try (InputStream input = zip.getInputStream(entry);
                        FileOutputStream output = new FileOutputStream(destination)) {
                    expanded = copy(input, output, expanded, library ? 128L * 1024 * 1024 : MAX_EXPANDED);
                }
            }
            String base = !contentHash.isEmpty() ? "云房间谱面-" + contentHash
                    : prefix.isEmpty() ? "房间谱面" : new File(prefix.substring(0, prefix.length() - 1)).getName();
            if (expected != null && !expected.equals(LocalChartIndex.identity(staged))) {
                throw new IOException("下载期间谱面已变化，请刷新谱库后重试");
            }
            if (library) base = "在线谱面-" + hash.substring(0, 24);
            if (base.isEmpty() || base.startsWith(".")) base = "房间谱面";
            synchronized (LocalChartIndex.INSTALL) {
                File destination = new File(root, base);
                if (batch != null && !destination.exists()) return batch.install(root, staged, destination);
                File existing = LocalChartIndex.find(root, staged, destination);
                if (existing != null) return existing;
                if (destination.exists()) {
                    if (destination.isDirectory() && sameContents(staged, destination)) return destination;
                    destination = new File(root, base + " · " + hash.substring(0, 10));
                    if (destination.exists()) {
                        if (destination.isDirectory() && sameContents(staged, destination)) return destination;
                        throw new IOException("曲库已有同名房间谱面");
                    }
                }
                if (!staged.renameTo(destination)) throw new IOException("无法把谱面放入原版曲库");
                LocalChartIndex.libraryChanged();
                return destination;
            }
        } finally {
            clean(staged);
            archive.delete();
        }
    }

    static JSONObject reviewMetadata(File archive, String filename) throws Exception {
        try (ZipFile zip = new ZipFile(archive, StandardCharsets.UTF_8)) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            if (entries.size() > MAX_ENTRIES) throw new IOException("谱包内文件过多");
            String prefix = chartPrefix(entries);
            ZipEntry chart = null;
            for (ZipEntry entry : entries) {
                if (!entry.isDirectory() && checkedName(entry).equalsIgnoreCase(prefix + "maidata.txt")) chart = entry;
            }
            if (chart == null) throw new IOException("谱包里没有 maidata.txt");
            byte[] chartBytes;
            try (InputStream input = zip.getInputStream(chart)) { chartBytes = RoomClient.read(input, 256 * 1024); }
            ZipEntry track = libraryTrack(entries, prefix);
            String musicSha;
            try (InputStream input = zip.getInputStream(track)) {
                musicSha = RoomClient.hex(digest(input, 128L * 1024 * 1024 - chartBytes.length));
            }
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(chartBytes))
                    .toString().replaceFirst("^\uFEFF", "");
            Map<String, String> fields = new HashMap<>();
            Matcher lines = Pattern.compile("(?m)^&([a-zA-Z0-9_]+)\\s*=[ \\t]*([^\\r\\n]*)").matcher(text);
            while (lines.find()) fields.put(lines.group(1), lines.group(2).trim());
            JSONObject levels = new JSONObject();
            for (int slot = 1; slot <= 7; slot++) {
                String level = trimTo(fields.getOrDefault("lv_" + slot, ""), 24);
                if (!level.isEmpty() && fields.containsKey("inote_" + slot)) levels.put(Integer.toString(slot), level);
            }
            if (levels.length() == 0) throw new IOException("谱包没有可用难度");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return new JSONObject().put("title", trimTo(fields.getOrDefault("title", ""), 200))
                    .put("artist", trimTo(fields.getOrDefault("artist", ""), 180)).put("levels", levels)
                    .put("filename", trimTo(filename, 240)).put("note", "")
                    .put("bytes", archive.length()).put("archiveSha256", RoomClient.hex(digest(archive)))
                    .put("chartSha256", RoomClient.hex(sha.digest(chartBytes)))
                    .put("musicSha256", musicSha);
        }
    }

    static String trimTo(String value, int max) {
        return value.substring(0, value.offsetByCodePoints(0, Math.min(value.codePointCount(0, value.length()), max)));
    }

    private static ZipEntry libraryTrack(List<? extends ZipEntry> entries, String prefix) throws IOException {
        ZipEntry result = null;
        for (ZipEntry entry : entries) {
            String path = checkedName(entry);
            if (entry.isDirectory() || !path.startsWith(prefix)
                    || !path.substring(prefix.length()).toLowerCase(Locale.ROOT).matches("track\\.(mp3|ogg|wav|aac|opus)")) continue;
            if (result != null) throw new IOException("谱包包含多份音乐文件");
            result = entry;
        }
        if (result == null) throw new IOException("谱包没有同目录的 track 音乐文件");
        return result;
    }

    // Hints may outlive a move or an edit. Never accept a path on name alone.
    static File roomCopy(File dataRoot, File cache, String contentHash, String core) throws Exception {
        File root = levels(dataRoot);
        if (!contentHash.isEmpty()) {
            File cached = cachedCloud(dataRoot, cache, contentHash, core);
            if (cached != null) return cached;
        }
        File found = LocalChartIndex.findIdentity(root, core);
        if (found != null && !contentHash.isEmpty()) rememberCloud(dataRoot, cache, contentHash, core, found);
        return found;
    }

    static File cachedCloud(File dataRoot, File cache, String contentHash) throws Exception {
        return cachedCloud(dataRoot, cache, contentHash, "");
    }

    private static File cachedCloud(File dataRoot, File cache, String contentHash, String core) throws Exception {
        if (!contentHash.matches("[a-f0-9]{64}")) throw new IOException("云谱指纹无效");
        File root = levels(dataRoot);
        File folder = new File(root, "云房间谱面-" + contentHash);
        try {
            if (folder.isDirectory() && folder.equals(folder.getCanonicalFile())
                    && (core.isEmpty() ? CloudChartPackage.matchesFolder(folder, contentHash)
                                       : core.equals(LocalChartIndex.identity(folder)))) return folder;
        } catch (java.io.InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException ignored) { }
        AtomicFile link = new AtomicFile(new File(new File(cache, "room-chart-links"), contentHash));
        try (InputStream input = link.openRead()) {
            JSONObject record = new JSONObject(new String(RoomClient.read(input, 8192), StandardCharsets.UTF_8));
            File local = new File(root, record.getString("path")).getCanonicalFile();
            String expected = record.getString("identity");
            return inside(root, local) && (core.isEmpty() || core.equals(expected)) && expected.matches("[a-f0-9]{64}:[a-f0-9]{64}")
                    && expected.equals(LocalChartIndex.identity(local)) ? local : null;
        } catch (java.io.InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException | org.json.JSONException changed) {
            return null;
        }
    }

    static void rememberCloud(File dataRoot, File cache, String contentHash, String identity, File folder) {
        if (!contentHash.matches("[a-f0-9]{64}") || !identity.matches("[a-f0-9]{64}:[a-f0-9]{64}")) return;
        AtomicFile link = new AtomicFile(new File(new File(cache, "room-chart-links"), contentHash));
        FileOutputStream output = null;
        try {
            File root = levels(dataRoot);
            if (!inside(root, folder)) return;
            byte[] record = new JSONObject().put("path", relative(root, folder)).put("identity", identity)
                    .toString().getBytes(StandardCharsets.UTF_8);
            output = link.startWrite();
            output.write(record);
            link.finishWrite(output);
        } catch (IOException | org.json.JSONException ignored) {
            if (output != null) link.failWrite(output);
        }
    }

    private static File levels(File dataRoot) throws IOException {
        if (dataRoot == null) throw new IOException("原版存储暂不可用");
        File root = new File(dataRoot, "levels").getCanonicalFile();
        if (!inside(dataRoot.getCanonicalFile(), root)) throw new IOException("曲库目录超出应用存储范围");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法访问原版曲库");
        return root;
    }

    private static boolean inside(File root, File child) {
        return child.getPath().startsWith(root.getPath() + File.separator);
    }

    private static String relative(File root, File file) {
        return file.getPath().substring(root.getPath().length() + 1).replace(File.separatorChar, '/');
    }

    private static void collect(File root, File directory, List<File> files) throws IOException {
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("无法读取当前谱面目录");
        Arrays.sort(children);
        for (File file : children) {
            if (extras(file.getName())) continue;
            File absolute = file.getCanonicalFile();
            if (!inside(root, absolute) || !absolute.equals(file)) {
                throw new IOException("谱面目录中含有指向别处的文件");
            }
            if (file.isDirectory()) collect(root, file, files);
            else if (file.isFile()) {
                if (files.size() >= MAX_ENTRIES) throw new IOException("当前谱面文件过多");
                files.add(file);
            }
        }
    }

    private static String checkedName(ZipEntry entry) throws IOException {
        String path = entry.getName().replace('\\', '/');
        if (path.startsWith("/") || path.contains(":") || path.indexOf('\0') >= 0
                || Arrays.asList(path.split("/")).contains("..")) {
            throw new IOException("谱包内包含不安全的路径");
        }
        return path;
    }

    private static boolean extras(String name) {
        for (String segment : name.split("/")) {
            if (segment.startsWith(".") || "__MACOSX".equals(segment)) return true;
        }
        return false;
    }

    private static String chartPrefix(List<? extends ZipEntry> entries) throws IOException {
        String prefix = null;
        for (ZipEntry entry : entries) {
            String name = checkedName(entry);
            int cut = name.lastIndexOf('/') + 1;
            if (!entry.isDirectory() && !extras(name) && name.substring(cut).equalsIgnoreCase("maidata.txt")) {
                if (prefix != null) throw new IOException("房间谱包只能包含一首曲目");
                prefix = name.substring(0, cut);
            }
        }
        if (prefix == null) throw new IOException("谱包里没有 maidata.txt");
        return prefix;
    }

    private static boolean sameContents(File incoming, File existing) throws Exception {
        List<File> files = new ArrayList<>();
        collect(incoming, incoming, files);
        for (File source : files) {
            File peer = new File(existing, relative(incoming, source)).getCanonicalFile();
            if (!inside(existing.getCanonicalFile(), peer) || !peer.isFile() || source.length() != peer.length()
                    || !MessageDigest.isEqual(digest(source), digest(peer))) return false;
        }
        return true;
    }

    static byte[] digest(File file) throws Exception {
        try (InputStream input = new FileInputStream(file)) {
            return digest(input, Long.MAX_VALUE);
        }
    }

    private static byte[] digest(InputStream input, long remaining) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[16384];
        int size;
        while ((size = input.read(buffer)) != -1) {
            RoomClient.checkCancelled();
            remaining -= size;
            if (remaining < 0) throw new IOException("文件展开后超过大小限制");
            hash.update(buffer, 0, size);
        }
        return hash.digest();
    }

    private static long copy(InputStream input, java.io.OutputStream output, long expanded) throws IOException {
        return copy(input, output, expanded, MAX_EXPANDED);
    }

    private static long copy(InputStream input, java.io.OutputStream output, long expanded, long limit) throws IOException {
        byte[] buffer = new byte[16384];
        int size;
        while ((size = input.read(buffer)) != -1) {
            RoomClient.checkCancelled();
            expanded += size;
            if (expanded > limit) throw new IOException("解包资料超过 " + limit / (1024 * 1024) + " MiB");
            output.write(buffer, 0, size);
        }
        return expanded;
    }

    private static void clean(File item) {
        File[] children = item.listFiles();
        if (children != null) for (File child : children) clean(child);
        item.delete();
    }
}
