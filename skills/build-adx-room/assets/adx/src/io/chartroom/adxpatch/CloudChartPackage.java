package io.chartroom.adxpatch;

import org.json.JSONObject;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

final class CloudChartPackage {
    private static final String MAIDATA = "maidata.txt";
    private static final Pattern AUDIO = Pattern.compile("track\\.(mp3|ogg|wav|aac|opus)");
    private static final Pattern COVER = Pattern.compile("bg\\.(jpg|png)");
    private static final Pattern NAMED_COVER =
            Pattern.compile("(bg|background|cover|jacket)\\.(jpg|jpeg|png|webp|bmp)");
    private static final int COVER_LIMIT = 4 * 1024 * 1024;
    private static final int COVER_EDGE = 1280;
    private static final Pattern DIFFICULTY = Pattern.compile("(?m)^\\s*&inote_([1-8])\\s*=\\s*[^&\\s]");
    final byte[] payload;
    final String packageHash;
    final String chartHash;

    private CloudChartPackage(Map<String, byte[]> files) throws Exception {
        chartHash = contentHash(files);
        if (!DIFFICULTY.matcher(new String(files.get(MAIDATA), StandardCharsets.UTF_8)).find()) {
            throw new IOException("谱包没有可选的 Simai 难度");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                byte[] data = file.getValue();
                CRC32 crc = new CRC32();
                crc.update(data);
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setTime(315532800000L);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(data.length);
                entry.setCrc(crc.getValue());
                zip.putNextEntry(entry);
                zip.write(data);
                zip.closeEntry();
            }
        }
        if (bytes.size() > RoomClient.MAX_PACKAGE) throw new IOException("云谱包超过 24 MiB");
        payload = bytes.toByteArray();
        packageHash = hash(payload);
    }

    static CloudChartPackage fromSelection(File root, OriginalSelection selection) throws Exception {
        return fromFolder(OriginalChartPackage.selectedFolder(root, selection), selection.cover);
    }

    static CloudChartPackage fromFolder(File folder, String cover) throws Exception {
        return new CloudChartPackage(packageFiles(folder, cover));
    }

    static String nominationHash(File folder, String cover, int difficulty) throws Exception {
        return nominationHash(folder, cover, difficulty, null);
    }

    static String nominationHash(File folder, String cover, int difficulty, JSONObject payload) throws Exception {
        Map<String, byte[]> files = packageFiles(folder, cover);
        if (payload != null) {
            for (String key : files.keySet()) {
                if (COVER.matcher(key).matches()) payload.put("thumbnail", thumbnail(files.get(key)));
            }
        }
        byte[] chart = files.get(MAIDATA);
        if (chart == null || difficulty < 1 || difficulty > 8
                || !Pattern.compile("(?m)^\\s*&inote_" + difficulty + "\\s*=\\s*[^&\\s]")
                        .matcher(new String(chart, StandardCharsets.UTF_8)).find()) {
            throw new IOException("当前谱面难度不适用于随机房间");
        }
        return contentHash(files);
    }

    private static String thumbnail(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int longest = Math.max(options.outWidth, options.outHeight);
        if (longest <= 0) return "";
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (longest / options.inSampleSize > 160) options.inSampleSize *= 2;
        Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (image == null) return "";
        float scale = Math.min(1f, 72f / Math.max(image.getWidth(), image.getHeight()));
        Bitmap small = Bitmap.createScaledBitmap(image, Math.max(1, Math.round(image.getWidth() * scale)),
                Math.max(1, Math.round(image.getHeight() * scale)), true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int quality : new int[]{75, 52, 30}) {
            out.reset();
            if (small.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= 3600)
                return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);
        }
        return "";
    }

    private static Map<String, byte[]> packageFiles(File folder, String cover) throws Exception {
        Map<String, byte[]> files = readFolder(folder, false);
        int bytes = files.values().stream().mapToInt(data -> data.length).sum();
        addArtwork(folder, cover, Math.min(COVER_LIMIT, RoomClient.MAX_PACKAGE - bytes - 1024), files);
        return files;
    }

    static boolean matchesFolder(File folder, String expected) throws Exception {
        return expected.equals(contentHash(readFolder(folder, true)));
    }

    private static Map<String, byte[]> readFolder(File folder, boolean includeCanonicalCover) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        File[] contents = folder.listFiles();
        if (contents == null) throw new IOException("无法读取当前谱面");
        Arrays.sort(contents);
        for (File file : contents) {
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (limit(name) == 0 || !file.isFile() || !file.getCanonicalFile().equals(file)) continue;
            if (!includeCanonicalCover && COVER.matcher(name).matches()) continue;
            try (InputStream input = new FileInputStream(file)) {
                add(files, name, input);
            }
        }
        return files;
    }

    private static void addArtwork(File folder, String selected, int budget, Map<String, byte[]> files)
            throws IOException {
        if (budget <= 0) return;
        List<File> candidates = new ArrayList<>();
        if (selected != null && !selected.isEmpty()) {
            File path = new File(selected.replace('\\', '/'));
            candidates.add(path.isAbsolute() ? path : new File(folder, path.getPath()));
            candidates.add(new File(folder, path.getName()));
        }
        File[] entries = folder.listFiles();
        if (entries != null) {
            Arrays.sort(entries);
            for (File entry : entries) {
                if (NAMED_COVER.matcher(entry.getName().toLowerCase(Locale.ROOT)).matches()) candidates.add(entry);
            }
        }
        String prefix = folder.getCanonicalPath() + File.separator;
        for (File candidate : candidates) {
            RoomClient.checkCancelled();
            try {
                File image = candidate.getCanonicalFile();
                if (!image.getPath().startsWith(prefix) || !image.isFile()) continue;
                if (addArtworkFile(image, budget, files)) return;
            } catch (java.io.InterruptedIOException cancelled) {
                throw cancelled;
            } catch (IOException | IllegalArgumentException unreadable) {
                // Artwork is optional. A playable package can still be shared.
            }
        }
    }

    private static boolean addArtworkFile(File source, int budget, Map<String, byte[]> files) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getPath(), options);
        int longest = Math.max(options.outWidth, options.outHeight);
        if (options.outWidth <= 0 || options.outHeight <= 0) return false;
        boolean jpeg = "image/jpeg".equals(options.outMimeType);
        boolean png = "image/png".equals(options.outMimeType);
        if ((jpeg || png) && source.length() <= budget) {
            try (InputStream input = new FileInputStream(source)) {
                files.put(jpeg ? "bg.jpg" : "bg.png", RoomClient.read(input, budget));
                return true;
            }
        }

        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        options.inSampleSize = 1;
        while (longest / options.inSampleSize > COVER_EDGE) options.inSampleSize *= 2;
        Bitmap bitmap = BitmapFactory.decodeFile(source.getPath(), options);
        if (bitmap == null) return false;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (bitmap.hasAlpha() && bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                    && bytes.size() <= budget) {
                files.put("bg.png", bytes.toByteArray());
                return true;
            }
            bytes.reset();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, bytes) || bytes.size() > budget) return false;
            files.put("bg.jpg", bytes.toByteArray());
            return true;
        } finally {
            bitmap.recycle();
        }
    }

    static String verify(File archive, String expected) throws Exception {
        Map<String, byte[]> files = readArchive(archive);
        if (!expected.matches("[a-f0-9]{64}") || !expected.equals(contentHash(files))) {
            throw new IOException("云谱包内容指纹不一致");
        }
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            if (AUDIO.matcher(entry.getKey()).matches()) return hash(files.get(MAIDATA)) + ":" + hash(entry.getValue());
        }
        throw new IOException("云谱包缺少音频");
    }

    private static Map<String, byte[]> readArchive(File archive) throws Exception {
        Map<String, byte[]> files = new TreeMap<>();
        try (ZipFile zip = new ZipFile(archive, StandardCharsets.UTF_8)) {
            if (zip.size() > 3) throw new IOException("谱包内文件过多");
            for (ZipEntry entry : Collections.list(zip.entries())) {
                String path = entry.getName();
                if (entry.isDirectory() || limit(path) == 0) {
                    throw new IOException("云谱包含不支持的文件");
                }
                try (InputStream input = zip.getInputStream(entry)) {
                    add(files, path, input);
                }
            }
        }
        return files;
    }

    private static void add(Map<String, byte[]> files, String name, InputStream input) throws IOException {
        if (files.containsKey(name)) throw new IOException("云谱包含同名文件");
        files.put(name, RoomClient.read(input, limit(name)));
        if (files.values().stream().mapToInt(data -> data.length).sum() > RoomClient.MAX_PACKAGE) {
            throw new IOException("云谱包超过 24 MiB");
        }
    }

    private static int limit(String name) {
        if (MAIDATA.equals(name)) return 256 * 1024;
        if (COVER.matcher(name).matches()) return COVER_LIMIT;
        return AUDIO.matcher(name).matches() ? RoomClient.MAX_PACKAGE : 0;
    }

    private static String contentHash(Map<String, byte[]> files) throws Exception {
        if (!files.containsKey(MAIDATA) || files.keySet().stream().filter(key -> AUDIO.matcher(key).matches()).count() != 1
                || files.keySet().stream().filter(key -> COVER.matcher(key).matches()).count() > 1) {
            throw new IOException("云谱包需要 maidata.txt 和一份 track 音频，可附一张 bg 封面");
        }
        StringBuilder manifest = new StringBuilder();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            byte[] data = file.getValue();
            if (data.length == 0) throw new IOException("谱包包含空文件");
            manifest.append(file.getKey()).append('\t').append(data.length).append('\t')
                    .append(hash(data)).append('\n');
        }
        return hash(manifest.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(byte[] bytes) throws Exception {
        return RoomClient.hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
