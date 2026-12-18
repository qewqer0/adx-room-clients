package io.chartroom.adxpatch;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import java.io.File;
import java.io.IOException;

final class PatchStorage {
    static final File ROOT = new File("/sdcard/data/ADX");
    private static volatile boolean ready;

    private PatchStorage() {}

    static boolean hasAccess(Context context) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    static void prepare() throws IOException {
        if ((!ROOT.isDirectory() && !ROOT.mkdirs()) || !ROOT.canWrite()) {
            throw new IOException("无法写入 " + ROOT);
        }
        File marker = new File(ROOT, ".nomedia");
        try {
            if (marker.createNewFile()) android.util.Log.i("AdxImport", "Created media exclusion marker");
        } catch (IOException error) {
            android.util.Log.w("AdxImport", "Could not hide chart artwork", error);
        }
    }

    static void activate() { ready = true; }

    static boolean redirects(String type) { return type == null && ready; }
}
