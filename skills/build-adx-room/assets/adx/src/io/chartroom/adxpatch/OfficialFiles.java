package io.chartroom.adxpatch;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

interface OfficialFiles extends AutoCloseable {
    String ROOT = "/sdcard/Android/data/com.Reflektone.AstroDX/files";

    List<String> list(String path) throws IOException;
    long copy(String path, OutputStream output, long limit) throws IOException;
    @Override default void close() throws IOException {}

    static boolean validName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    static String path(String relative) throws IOException {
        for (String name : relative.split("/", -1)) {
            if (!validName(name)) throw new IOException("官方版文件路径无效");
        }
        if (!relative.equals("settings.json") && !relative.equals("cache")
                && !relative.equals("levels") && !relative.startsWith("levels/")) {
            throw new IOException("路径超出官方版数据范围");
        }
        return ROOT + "/" + relative;
    }

    final class Legacy implements OfficialFiles {
        private static File resolve(String relative) throws IOException {
            File file = new File(OfficialFiles.path(relative));
            if (!file.getCanonicalPath().startsWith(new File(ROOT).getCanonicalPath() + "/")) {
                throw new IOException("路径超出官方版数据范围");
            }
            return file;
        }

        @Override public List<String> list(String path) throws IOException {
            File[] children = resolve(path).listFiles();
            if (children == null) throw new IOException("无法读取官方版谱面目录，请确认已启动过官方版");
            List<String> result = new ArrayList<>();
            for (File child : children) {
                String name = child.getName();
                if (!validName(name)
                        || !child.getCanonicalFile().equals(new File(child.getParentFile().getCanonicalFile(), name))) continue;
                if (child.isDirectory()) result.add("D" + name);
                else if (child.isFile()) result.add("F" + name);
            }
            Collections.sort(result);
            return result;
        }

        @Override public long copy(String path, OutputStream destination, long limit) throws IOException {
            File file = resolve(path);
            if (!file.isFile()) return -1;
            long total = 0;
            byte[] buffer = new byte[65536];
            try (InputStream input = new FileInputStream(file)) {
                for (int size; (size = input.read(buffer)) != -1;) {
                    if (size > limit - total) throw new IOException("官方版文件超过导入大小上限");
                    destination.write(buffer, 0, size);
                    total += size;
                }
            }
            return total;
        }
    }
}
