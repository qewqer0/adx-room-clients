package io.chartroom.adxpatch;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class InboxZip {
    private static final int MAX_ENTRIES = 20_000;
    private static final int MAX_DEPTH = 32;
    private static final long MAX_EXPANDED = 1024L * 1024 * 1024;

    static void extract(File archive, File directory) throws IOException {
        Set<String> files = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        long remaining = MAX_EXPANDED;
        try (ZipFile zip = new ZipFile(archive, StandardCharsets.UTF_8)) {
            if (zip.size() > MAX_ENTRIES) throw new IOException("ZIP 内文件过多");
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                RoomClient.checkCancelled();
                ZipEntry entry = entries.nextElement();
                String path = entryPath(entry.getName());
                if (path.isEmpty() || entry.isDirectory()) continue;
                if (!files.add(path.toLowerCase(Locale.ROOT))) throw new IOException("ZIP 内有同名文件");
                if (entry.getSize() > remaining) throw new IOException("ZIP 解压后超过 1 GiB");
                File target = new File(directory, path).getCanonicalFile();
                if (!target.getPath().startsWith(directory.getPath() + File.separator)) {
                    throw new IOException("ZIP 内文件路径有误");
                }
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("无法创建解压目录");
                CRC32 crc = new CRC32();
                long bytes = 0;
                try (InputStream input = zip.getInputStream(entry); FileOutputStream output = new FileOutputStream(target)) {
                    for (int size; (size = input.read(buffer)) != -1;) {
                        RoomClient.checkCancelled();
                        remaining -= size;
                        if (remaining < 0) throw new IOException("ZIP 解压后超过 1 GiB");
                        crc.update(buffer, 0, size);
                        bytes += size;
                        output.write(buffer, 0, size);
                    }
                }
                if (bytes != entry.getSize() || crc.getValue() != entry.getCrc()) {
                    throw new IOException("ZIP 内文件未通过完整性校验");
                }
            }
        }
    }

    private static String entryPath(String raw) throws IOException {
        String name = raw.replace('\\', '/');
        if (name.startsWith("/") || name.contains(":") || name.indexOf('\0') >= 0) {
            throw new IOException("ZIP 内文件路径有误");
        }
        String[] pieces = name.split("/");
        if (pieces.length > MAX_DEPTH) throw new IOException("ZIP 内目录层数过多");
        StringBuilder path = new StringBuilder();
        boolean hidden = false;
        for (String piece : pieces) {
            if (piece.isEmpty() || ".".equals(piece)) continue;
            if ("..".equals(piece)) throw new IOException("ZIP 内文件路径有误");
            hidden |= piece.startsWith(".") || "__MACOSX".equals(piece);
            if (path.length() > 0) path.append('/');
            path.append(piece);
        }
        return hidden ? "" : path.toString();
    }
}
