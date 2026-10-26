package com.stuart.walkietalkie;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves the shared log file (cacheDir/shared/walkie-log.txt) to the
 * share sheet (v1.26). This project builds without AndroidX, so a
 * framework ContentProvider stands in for FileProvider: the share
 * intent grants read access to this provider's URIs only.
 */
public class LogProvider extends ContentProvider {
    static final String AUTHORITY = "com.stuart.walkietalkie.logprovider";

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File f = new File(getContext().getCacheDir(), "shared/walkie-log.txt");
        if (!f.exists()) throw new FileNotFoundException("no log file yet");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "text/plain"; }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) { return null; }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) { return 0; }
}
