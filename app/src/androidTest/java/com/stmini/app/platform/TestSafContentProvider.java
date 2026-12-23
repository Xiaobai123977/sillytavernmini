package com.stmini.app.platform;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.content.res.AssetFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public final class TestSafContentProvider extends ContentProvider {
    public static final String AUTHORITY = "com.stmini.app.test.saf";

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (firstSegment(uri).equals("denied")) throw new SecurityException("test permission expired");
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "asset.bin";
        MatrixCursor cursor = new MatrixCursor(new String[] { OpenableColumns.DISPLAY_NAME });
        cursor.addRow(new Object[] { name });
        return cursor;
    }

    @Override public String getType(Uri uri) { return "application/octet-stream"; }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) {
        if (firstSegment(uri).equals("denied")) throw new SecurityException("test permission expired");
        try {
            File file = fileFor(uri);
            if (firstSegment(uri).equals("partial") && mode.indexOf('w') >= 0) {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                pipe[0].close();
                return new AssetFileDescriptor(pipe[1], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
            }
            if (mode.indexOf('w') >= 0) {
                File parent = file.getParentFile();
                if (parent != null) parent.mkdirs();
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                Thread writer = new Thread(() -> copyPipeToFile(pipe[0], file), "test-saf-provider-writer");
                writer.start();
                return new AssetFileDescriptor(pipe[1], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
            }
            if (!file.exists()) {
                File parent = file.getParentFile();
                if (parent != null) parent.mkdirs();
                file.createNewFile();
                FileOutputStream seed = new FileOutputStream(file);
                seed.write(firstSegment(uri).equals("unknown") ? new byte[64] : "real content".getBytes());
                seed.close();
            }
            ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            long length = firstSegment(uri).equals("unknown") ? AssetFileDescriptor.UNKNOWN_LENGTH : file.length();
            return new AssetFileDescriptor(descriptor, 0, length);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void copyPipeToFile(ParcelFileDescriptor descriptor, File file) {
        try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
             FileOutputStream output = new FileOutputStream(file, false)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
            output.flush();
        } catch (IOException ignored) {
            // The partial-failure URI intentionally closes the reader.
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) {
        return openAssetFile(uri, mode).getParcelFileDescriptor();
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }

    private String firstSegment(Uri uri) {
        return uri.getPathSegments().isEmpty() ? "" : uri.getPathSegments().get(0);
    }

    private File fileFor(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "asset.bin";
        name = name.replaceAll("[^A-Za-z0-9._-]", "");
        if (name.isEmpty()) name = "asset.bin";
        return new File(getContext().getCacheDir(), "test-saf-provider/" + name);
    }
}
