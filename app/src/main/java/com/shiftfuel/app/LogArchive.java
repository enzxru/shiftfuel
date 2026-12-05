package com.shiftfuel.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A copy of the meal log in Downloads/ShiftFuel. Uninstall leaves that folder
 * in place. Nothing here is sent off the phone.
 */
final class LogArchive {

    static final String FOLDER = "ShiftFuel";
    static final String FILE_NAME = "shiftfuel-log.json";

    private static final String TAG = "ShiftFuel";
    private static final String PREFS = "shiftfuel-archive";
    private static final String ASKED = "asked_files";

    private LogArchive() {
    }

    /** Restores when this install has no meals or custom foods. Otherwise refreshes the file. */
    static boolean sync(Context context) {
        MealLogDb db = new MealLogDb(context);
        try {
            return db.syncArchive();
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not sync the on-phone log copy", ex);
            return false;
        } finally {
            db.close();
        }
    }

    static boolean shouldAsk(Context context) {
        if (canWritePublic()) {
            return false;
        }
        return !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ASKED, false);
    }

    static void markAsked(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(ASKED, true)
                .apply();
    }

    static void ask(Activity activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
                return;
            } catch (RuntimeException ex) {
                Log.w(TAG, "App file-access screen did not open", ex);
            }
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (RuntimeException ex) {
                Log.w(TAG, "All-files screen did not open", ex);
            }
            return;
        }
        activity.requestPermissions(
                new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                },
                41
        );
    }

    static String read(Context context) {
        File file = publicFile();
        if (file != null && file.isFile() && file.canRead()) {
            try {
                return readStream(new FileInputStream(file));
            } catch (Exception ex) {
                Log.w(TAG, "Could not read the Downloads log copy", ex);
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            return readMediaStore(context);
        }
        return null;
    }

    static void write(Context context, String json) {
        if (json == null) {
            return;
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (canWritePublic()) {
            writePublicFile(bytes);
            return;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            writeMediaStore(context, bytes);
        }
    }

    private static boolean canWritePublic() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        File dir = publicDir();
        return dir != null && (dir.isDirectory() || dir.mkdirs()) && dir.canWrite();
    }

    private static File publicDir() {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (downloads == null) {
            return null;
        }
        return new File(downloads, FOLDER);
    }

    private static File publicFile() {
        File dir = publicDir();
        if (dir == null) {
            return null;
        }
        return new File(dir, FILE_NAME);
    }

    private static void writePublicFile(byte[] bytes) {
        File dir = publicDir();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
            return;
        }
        File dest = new File(dir, FILE_NAME);
        File tmp = new File(dir, FILE_NAME + ".tmp");
        File bak = new File(dir, FILE_NAME + ".bak");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (Exception ex) {
            Log.w(TAG, "Could not write the Downloads log copy", ex);
            tmp.delete();
            return;
        }
        if (bak.exists() && !bak.delete()) {
            Log.w(TAG, "Could not clear the previous Downloads log copy");
        }
        if (dest.exists() && !dest.renameTo(bak)) {
            Log.w(TAG, "Could not replace the Downloads log copy");
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(dest)) {
            Log.w(TAG, "Could not move the Downloads log copy into place");
            if (bak.exists() && !bak.renameTo(dest)) {
                Log.w(TAG, "Could not restore the previous Downloads log copy");
            }
            tmp.delete();
            return;
        }
        if (bak.exists() && !bak.delete()) {
            Log.w(TAG, "Could not remove the previous Downloads log copy");
        }
    }

    private static String readMediaStore(Context context) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String[] projection = new String[]{MediaStore.Downloads._ID};
        String selection = MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?";
        String[] args = new String[]{FILE_NAME, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/"};
        try (Cursor cursor = context.getContentResolver().query(collection, projection, selection, args, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                return null;
            }
            long id = cursor.getLong(0);
            Uri uri = Uri.withAppendedPath(collection, Long.toString(id));
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) {
                    return null;
                }
                return readStream(input);
            }
        } catch (Exception ex) {
            Log.w(TAG, "Could not read the Downloads log copy", ex);
            return null;
        }
    }

    private static void writeMediaStore(Context context, byte[] bytes) {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String relative = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/";
        Uri existing = findDownload(resolver, collection, relative);
        try {
            if (existing == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                values.put(MediaStore.Downloads.RELATIVE_PATH, relative);
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                existing = resolver.insert(collection, values);
                if (existing == null) {
                    return;
                }
            }
            try (OutputStream out = resolver.openOutputStream(existing, "w")) {
                if (out == null) {
                    return;
                }
                out.write(bytes);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(existing, done, null, null);
        } catch (Exception ex) {
            Log.w(TAG, "Could not write the Downloads log copy", ex);
        }
    }

    private static Uri findDownload(ContentResolver resolver, Uri collection, String relative) {
        String[] projection = new String[]{MediaStore.MediaColumns._ID};
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?";
        String[] args = new String[]{FILE_NAME, relative};
        try (Cursor cursor = resolver.query(collection, projection, selection, args, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                return null;
            }
            return Uri.withAppendedPath(collection, Long.toString(cursor.getLong(0)));
        } catch (Exception ex) {
            return null;
        }
    }

    private static String readStream(InputStream input) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8.name());
    }
}
