package io.chartroom.adxpatch;

import io.github.muntashirakon.adb.AdbStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The read-only subset of Android's ADB file-sync protocol. */
final class DebugFileSync implements OfficialFiles {
    private static final int TYPE_MASK = 0170000;
    private static final int DIRECTORY = 0040000;
    private static final int REGULAR = 0100000;
    private static final int BLOCK = 64 * 1024;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final AutoCloseable connection;

    DebugFileSync(AdbStream stream, AutoCloseable connection) {
        this.input = new DataInputStream(stream.openInputStream());
        this.output = new DataOutputStream(stream.openOutputStream());
        this.connection = connection;
    }

    @Override public List<String> list(String path) throws IOException {
        if (type(path) != DIRECTORY) throw new IOException("无法读取官方版谱面目录，请确认已启动过官方版");
        send("LIST", OfficialFiles.path(path));
        ArrayList<String> result = new ArrayList<>();
        int count = 0;
        for (;;) {
            String id = tag();
            if (id.equals("FAIL")) throw failed();
            if (!id.equals("DENT") && !id.equals("DONE")) throw new IOException("返回的官方版目录格式无效");
            int type = number() & TYPE_MASK;
            number(); // file size
            number(); // modification time
            int length = number();
            if (id.equals("DONE")) break;
            if (++count > 100_000 || length < 1 || length > 1024) throw new IOException("官方版目录过大或名称无效");
            String name = text(length);
            if (!OfficialFiles.validName(name)) continue;
            if (type == DIRECTORY) result.add("D" + name);
            else if (type == REGULAR) result.add("F" + name);
        }
        Collections.sort(result);
        return result;
    }

    @Override public long copy(String path, OutputStream destination, long limit) throws IOException {
        if (type(path) != REGULAR) return -1;
        send("RECV", OfficialFiles.path(path));
        long total = 0;
        byte[] buffer = new byte[BLOCK];
        for (;;) {
            String id = tag();
            if (id.equals("FAIL")) throw failed();
            int length = number();
            if (id.equals("DONE") && length == 0) return total;
            if (!id.equals("DATA") || length < 0 || length > BLOCK) throw new IOException("返回的官方版文件格式无效");
            if (length > limit - total) throw new IOException("官方版文件超过导入大小上限");
            input.readFully(buffer, 0, length);
            destination.write(buffer, 0, length);
            total += length;
        }
    }

    private int type(String path) throws IOException {
        send("STAT", OfficialFiles.path(path));
        String id = tag();
        if (id.equals("FAIL")) throw failed();
        if (!id.equals("STAT")) throw new IOException("官方版文件状态读取失败");
        int type = number() & TYPE_MASK;
        number(); // file size
        number(); // modification time
        return type;
    }

    private void send(String command, String path) throws IOException {
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        if (name.length > 1024) throw new IOException("官方版文件路径过长");
        byte[] tag = command.getBytes(StandardCharsets.US_ASCII);
        byte[] request = new byte[8 + name.length];
        System.arraycopy(tag, 0, request, 0, 4);
        request[4] = (byte) name.length;
        request[5] = (byte) (name.length >> 8);
        System.arraycopy(name, 0, request, 8, name.length);
        output.write(request);
        output.flush();
    }

    private int number() throws IOException { return Integer.reverseBytes(input.readInt()); }

    private String tag() throws IOException { return text(4); }

    private String text(int length) throws IOException {
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private IOException failed() throws IOException {
        int length = number();
        if (length < 0 || length > 4096) return new IOException("读取官方版文件失败");
        return new IOException("读取官方版文件失败 · " + text(length));
    }

    @Override public void close() throws IOException {
        try { connection.close(); }
        catch (IOException error) { throw error; }
        catch (Exception error) { throw new IOException(error); }
    }
}
