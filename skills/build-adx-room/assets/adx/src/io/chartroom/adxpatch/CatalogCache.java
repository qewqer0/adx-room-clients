package io.chartroom.adxpatch;

import android.util.AtomicFile;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;

final class CatalogCache {
    private static final int CATALOG_LIMIT = 16 * 1024 * 1024;
    private static final int COVER_LIMIT = 2 * 1024 * 1024;
    private static final long COVER_BUDGET = 32L * 1024 * 1024;
    private final File catalog;
    private final File covers;
    private final String identity;

    CatalogCache(File root, String scope) {
        identity = digest(scope.getBytes(StandardCharsets.UTF_8));
        catalog = new File(new File(root, "adx-catalog"), identity + ".v1");
        covers = new File(root, "adx-catalog-covers");
    }

    Entry catalog() { return read(catalog, CATALOG_LIMIT); }

    void saveCatalog(Entry entry) { write(catalog, entry, CATALOG_LIMIT); }

    void invalidate() { new AtomicFile(catalog).delete(); }

    byte[] cover(String catalogKey, String path, CoverDownload download) throws Exception {
        String key = digest((identity + "\u0000" + catalogKey + "\u0000" + path).getBytes(StandardCharsets.UTF_8));
        File file = new File(covers, key + ".cover");
        Entry cached = read(file, COVER_LIMIT);
        if (cached != null) {
            file.setLastModified(System.currentTimeMillis());
            return cached.bytes;
        }
        byte[] image = download.read(path);
        if (image != null && write(file, new Entry("", image), COVER_LIMIT)) trimCovers();
        return image;
    }

    private static synchronized Entry read(File file, int limit) {
        try (DataInputStream input = new DataInputStream(new AtomicFile(file).openRead())) {
            String revision = input.readUTF();
            String expected = input.readUTF();
            int size = input.readInt();
            if (size <= 0 || size > limit) return null;
            byte[] bytes = new byte[size];
            input.readFully(bytes);
            if (input.read() != -1 || !expected.equals(digest(bytes))) return null;
            return new Entry(revision, bytes, expected);
        } catch (IOException unavailable) {
            return null;
        }
    }

    private static synchronized boolean write(File file, Entry entry, int limit) {
        if (entry.bytes.length == 0 || entry.bytes.length > limit) return false;
        AtomicFile target = new AtomicFile(file);
        FileOutputStream stream = null;
        try {
            stream = target.startWrite();
            DataOutputStream output = new DataOutputStream(stream);
            output.writeUTF(entry.revision);
            output.writeUTF(entry.sha256);
            output.writeInt(entry.bytes.length);
            output.write(entry.bytes);
            target.finishWrite(stream);
            return true;
        } catch (IOException unavailable) {
            if (stream != null) target.failWrite(stream);
            return false;
        }
    }

    private void trimCovers() {
        File[] files = covers.listFiles(file -> file.getName().endsWith(".cover"));
        if (files == null) return;
        long total = 0;
        for (File file : files) total += file.length();
        if (total <= COVER_BUDGET) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            long size = file.length();
            if (file.delete()) total -= size;
            if (total <= COVER_BUDGET) break;
        }
    }

    private static String digest(byte[] data) {
        try { return RoomClient.hex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }

    static final class Entry {
        final String revision, sha256;
        final byte[] bytes;

        Entry(String revision, byte[] bytes) { this(revision, bytes, digest(bytes)); }
        private Entry(String revision, byte[] bytes, String sha256) {
            this.revision = revision;
            this.bytes = bytes;
            this.sha256 = sha256;
        }

        String coverKey() { return revision + ":" + sha256; }
    }

    interface CoverDownload { byte[] read(String path) throws Exception; }
}
