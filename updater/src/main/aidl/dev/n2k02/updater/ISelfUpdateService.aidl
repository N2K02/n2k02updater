package dev.n2k02.updater;

import android.os.ParcelFileDescriptor;

/** No command, path, package, installer, permission or user selection crosses this interface. */
interface ISelfUpdateService {
    void destroy() = 16777114;
    String stage(in ParcelFileDescriptor apk, long length, String sha256, long versionCode) = 1;
    void commit(String token) = 2;
    void abandon(String token) = 3;
}
