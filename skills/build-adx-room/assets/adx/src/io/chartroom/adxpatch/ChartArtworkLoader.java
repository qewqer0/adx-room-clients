package io.chartroom.adxpatch;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ChartArtworkLoader implements AutoCloseable {
    private static final int IMAGE_LIMIT = 8 * 1024 * 1024;
    private static final int SAMPLE_SIZE = 512;
    private final Source source;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<ImageView, String> visible = new WeakHashMap<>();
    private final Set<String> unavailable = new HashSet<>();
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override protected int sizeOf(String path, Bitmap image) { return image.getByteCount(); }
    };
    private CoverSession files;
    private boolean loading;
    private boolean closed;
    private boolean sourceFailed;

    ChartArtworkLoader(Source source) { this.source = source; }

    static CoverSession official(OfficialFiles files) {
        return new CoverSession() {
            @Override public byte[] read(String path) throws Exception {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                return files.copy(path, bytes, IMAGE_LIMIT) > 0 ? bytes.toByteArray() : null;
            }
            @Override public void close() throws IOException { files.close(); }
        };
    }

    void clearPage() { visible.clear(); }

    void bind(ImageView view, String path) {
        visible.remove(view);
        view.setImageBitmap(path == null ? null : images.get(path));
        if (path == null || sourceFailed || closed) return;
        visible.put(view, path);
        main.post(this::loadNext);
    }

    void loadNext() {
        if (closed || loading || sourceFailed) return;
        for (Map.Entry<ImageView, String> entry : visible.entrySet()) {
            ImageView view = entry.getKey();
            String path = entry.getValue();
            if (view != null && view.isShown() && images.get(path) == null && !unavailable.contains(path)) {
                loading = true;
                worker.execute(() -> load(path));
                return;
            }
        }
    }

    private void load(String path) {
        Bitmap image = null;
        boolean connectionFailed = false;
        try {
            if (files == null) files = source.open();
            byte[] bytes = files.read(path);
            if (bytes != null) image = thumbnail(bytes);
        } catch (Exception | LinkageError error) {
            connectionFailed = files == null;
            release();
        }
        Bitmap result = image;
        boolean failed = connectionFailed;
        main.post(() -> {
            loading = false;
            if (closed) return;
            sourceFailed = failed;
            if (result == null) unavailable.add(path);
            else images.put(path, result);
            for (Map.Entry<ImageView, String> entry : visible.entrySet()) {
                ImageView view = entry.getKey();
                if (view != null && path.equals(entry.getValue())) view.setImageBitmap(result);
            }
            loadNext();
        });
    }

    private static Bitmap thumbnail(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int longest = Math.max(options.outWidth, options.outHeight);
        if (longest <= 0) return null;
        options.inSampleSize = 1;
        while (longest / options.inSampleSize > SAMPLE_SIZE * 2) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private void release() {
        if (files == null) return;
        try { files.close(); }
        catch (IOException ignored) {}
        finally { files = null; }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        visible.clear();
        images.evictAll();
        worker.execute(this::release);
        worker.shutdown();
    }

    interface Source { CoverSession open() throws Exception; }

    interface CoverSession extends AutoCloseable {
        byte[] read(String path) throws Exception;
        @Override default void close() throws IOException {}
    }
}
