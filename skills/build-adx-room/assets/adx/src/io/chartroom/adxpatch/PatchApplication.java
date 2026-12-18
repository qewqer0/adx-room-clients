package io.chartroom.adxpatch;

import android.app.Application;
import java.io.File;

public final class PatchApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        if (PatchStorage.hasAccess(this) && PatchStorage.ROOT.isDirectory()) PatchStorage.activate();
    }

    @Override public File getExternalFilesDir(String type) {
        return PatchStorage.redirects(type) ? PatchStorage.ROOT : super.getExternalFilesDir(type);
    }

    @Override public File[] getExternalFilesDirs(String type) {
        return PatchStorage.redirects(type) ? new File[]{PatchStorage.ROOT} : super.getExternalFilesDirs(type);
    }
}
