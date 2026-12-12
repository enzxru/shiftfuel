package com.shiftfuel.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Private meal log. Guide combos are stored as entry snapshots, not as foods.
 * Custom foods use {@code source = custom}. The database file stays in app-private storage.
 */
final class MealLogDb extends SQLiteOpenHelper {

    private static final String DB_NAME = "shiftfuel.db";
    private static final int DB_VERSION = 4;
    private static final String TAG = "ShiftFuel";
    private static final Object IMPORT_LOCK = new Object();
    private static volatile boolean catalogReady;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final int NAME_MAX = 120;
    private static final int KCAL_MAX = 20000;
    private static final int MACRO_MAX = 2000;

    private static final String DAY_HEALTH_SQL =
            "CREATE TABLE IF NOT EXISTS day_health ("
                    + "local_date TEXT PRIMARY KEY,"
                    + "payload TEXT NOT NULL)";

    private static final String CATALOG_SQL =
            "CREATE TABLE catalog ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "name TEXT NOT NULL,"
                    + "brand TEXT NOT NULL DEFAULT '',"
                    + "barcode TEXT,"
                    + "kcal100 REAL,"
                    + "protein100 REAL,"
                    + "carbs100 REAL,"
                    + "fat100 REAL,"
                    + "kcal_srv REAL,"
                    + "protein_srv REAL,"
                    + "carbs_srv REAL,"
                    + "fat_srv REAL,"
                    + "serving_grams REAL,"
                    + "serving_label TEXT NOT NULL,"
                    + "source TEXT NOT NULL)";

    private final Object lock = new Object();
    private final Context appContext;

    MealLogDb(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        this.appContext = context.getApplicationContext();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE foods ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "name TEXT NOT NULL,"
                        + "kcal INTEGER NOT NULL,"
                        + "protein INTEGER NOT NULL,"
                        + "carbs INTEGER NOT NULL,"
                        + "fat INTEGER NOT NULL,"
                        + "source TEXT NOT NULL)"
        );
        db.execSQL(
                "CREATE TABLE entries ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "local_date TEXT NOT NULL,"
                        + "slot TEXT NOT NULL,"
                        + "name TEXT NOT NULL,"
                        + "kcal INTEGER NOT NULL,"
                        + "protein INTEGER NOT NULL,"
                        + "carbs INTEGER NOT NULL,"
                        + "fat INTEGER NOT NULL,"
                        + "food_id INTEGER)"
        );
        db.execSQL("CREATE INDEX idx_entries_date ON entries(local_date)");
        db.execSQL(DAY_HEALTH_SQL);
        db.execSQL(CATALOG_SQL);
        db.execSQL(
                "CREATE UNIQUE INDEX idx_catalog_barcode ON catalog(barcode) "
                        + "WHERE barcode IS NOT NULL AND barcode != ''"
        );
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL(CATALOG_SQL);
            db.execSQL(
                    "CREATE UNIQUE INDEX idx_catalog_barcode ON catalog(barcode) "
                            + "WHERE barcode IS NOT NULL AND barcode != ''"
            );
        }
        if (oldVersion < 4) {
            db.execSQL(DAY_HEALTH_SQL);
        }
    }

    /** Loads the bundled USDA catalog the first time a search needs it. */
    void warmCatalog() {
        synchronized (lock) {
            ensureCatalog(getWritableDatabase());
        }
    }

    String searchCatalog(String query, int limit) {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            ensureCatalog(db);
            JSONArray foods = queryCatalog(db, query, limit);
            JSONObject result = ok();
            put(result, "foods", foods);
            return result.toString();
        }
    }

    void rememberPackaged(JSONObject food) {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            ensureCatalog(db);
            String barcode = food.optString("barcode", "").trim();
            String name = food.optString("name", "").trim();
            if (name.isEmpty()) {
                return;
            }
            if (!barcode.isEmpty()) {
                try (Cursor cursor = db.query(
                        "catalog",
                        new String[]{"id"},
                        "barcode = ?",
                        new String[]{barcode},
                        null,
                        null,
                        null
                )) {
                    if (cursor.moveToFirst()) {
                        return;
                    }
                }
            }
            ContentValues values = catalogValues(food);
            db.insert("catalog", null, values);
        }
    }

    String getLog(String date) {
        synchronized (lock) {
            String day = requireDate(date);
            JSONArray entries = new JSONArray();
            int kcal = 0;
            int protein = 0;
            int carbs = 0;
            int fat = 0;
            SQLiteDatabase db = getReadableDatabase();
            try (Cursor cursor = db.query(
                    "entries",
                    null,
                    "local_date = ?",
                    new String[]{day},
                    null,
                    null,
                    "id ASC"
            )) {
                while (cursor.moveToNext()) {
                    add(entries, entryJson(cursor));
                    kcal += cursor.getInt(cursor.getColumnIndexOrThrow("kcal"));
                    protein += cursor.getInt(cursor.getColumnIndexOrThrow("protein"));
                    carbs += cursor.getInt(cursor.getColumnIndexOrThrow("carbs"));
                    fat += cursor.getInt(cursor.getColumnIndexOrThrow("fat"));
                }
            }
            JSONObject totals = new JSONObject();
            put(totals, "kcal", kcal);
            put(totals, "protein", protein);
            put(totals, "carbs", carbs);
            put(totals, "fat", fat);
            JSONObject result = ok();
            put(result, "date", day);
            put(result, "entries", entries);
            put(result, "totals", totals);
            JSONObject health = readHealth(db, day);
            if (health != null) {
                put(result, "health", health);
            }
            return result.toString();
        }
    }

    /** Distinct meal-log dates, oldest first. Used to attach Samsung Health to each day. */
    List<String> mealDates() {
        synchronized (lock) {
            List<String> dates = new ArrayList<>();
            try (Cursor cursor = getReadableDatabase().rawQuery(
                    "SELECT DISTINCT local_date FROM entries ORDER BY local_date",
                    null
            )) {
                while (cursor.moveToNext()) {
                    String day = cursor.getString(0);
                    if (day != null && !day.isEmpty()) {
                        dates.add(day);
                    }
                }
            }
            return dates;
        }
    }

    /**
     * Stores Samsung Health values that were actually returned for this date.
     * An empty payload removes any previous reading so a day with no data
     * does not keep an old number.
     */
    void replaceHealth(String date, String recordedJson) {
        synchronized (lock) {
            String day = requireDate(date);
            JSONObject clean = sanitizeHealth(recordedJson);
            SQLiteDatabase db = getWritableDatabase();
            if (clean == null) {
                int removed = db.delete("day_health", "local_date = ?", new String[]{day});
                if (removed > 0) {
                    touchArchive(db);
                }
                return;
            }
            ContentValues values = new ContentValues();
            values.put("local_date", day);
            values.put("payload", clean.toString());
            db.insertWithOnConflict("day_health", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            touchArchive(db);
        }
    }

    String addLog(String entryJson) {
        synchronized (lock) {
            JSONObject input = parseObject(entryJson, "Could not read that meal");
            String day = input.has("date") && !input.isNull("date")
                    ? requireDate(input.optString("date", ""))
                    : today();
            String name = requireName(input.optString("name", ""));
            String slot = requireSlot(input.optString("slot", ""));
            int kcal = requireWhole(input, "kcal", KCAL_MAX);
            int protein = requireWhole(input, "protein", MACRO_MAX);
            int carbs = requireWhole(input, "carbs", MACRO_MAX);
            int fat = requireWhole(input, "fat", MACRO_MAX);
            Long foodId = optionalFoodId(input);

            ContentValues values = new ContentValues();
            values.put("local_date", day);
            values.put("slot", slot);
            values.put("name", name);
            values.put("kcal", kcal);
            values.put("protein", protein);
            values.put("carbs", carbs);
            values.put("fat", fat);
            if (foodId == null) {
                values.putNull("food_id");
            } else {
                values.put("food_id", foodId);
            }

            SQLiteDatabase db = getWritableDatabase();
            long id = db.insertOrThrow("entries", null, values);
            JSONObject entry = new JSONObject();
            put(entry, "id", id);
            put(entry, "date", day);
            put(entry, "slot", slot);
            put(entry, "name", name);
            put(entry, "kcal", kcal);
            put(entry, "protein", protein);
            put(entry, "carbs", carbs);
            put(entry, "fat", fat);
            put(entry, "foodId", foodId);
            JSONObject result = ok();
            put(result, "entry", entry);
            touchArchive(db);
            return result.toString();
        }
    }

    String removeLog(String id) {
        synchronized (lock) {
            long entryId = requireId(id, "Meal not found");
            SQLiteDatabase db = getWritableDatabase();
            String day;
            try (Cursor cursor = db.query(
                    "entries",
                    new String[]{"local_date"},
                    "id = ?",
                    new String[]{Long.toString(entryId)},
                    null,
                    null,
                    null
            )) {
                if (!cursor.moveToFirst()) {
                    throw new IllegalArgumentException("Meal not found");
                }
                day = cursor.getString(0);
            }
            int removed = db.delete("entries", "id = ?", new String[]{Long.toString(entryId)});
            if (removed == 0) {
                throw new IllegalArgumentException("Meal not found");
            }
            touchArchive(db);
            JSONObject result = ok();
            put(result, "id", entryId);
            put(result, "date", day);
            return result.toString();
        }
    }

    String listFoods() {
        synchronized (lock) {
            JSONArray foods = new JSONArray();
            SQLiteDatabase db = getReadableDatabase();
            try (Cursor cursor = db.query(
                    "foods",
                    null,
                    "source = ?",
                    new String[]{"custom"},
                    null,
                    null,
                    "name COLLATE NOCASE ASC, id ASC"
            )) {
                while (cursor.moveToNext()) {
                    add(foods, foodJson(cursor));
                }
            }
            JSONObject result = ok();
            put(result, "foods", foods);
            return result.toString();
        }
    }

    String saveFood(String foodJson) {
        synchronized (lock) {
            JSONObject input = parseObject(foodJson, "Could not read that food");
            String name = requireName(input.optString("name", ""));
            int kcal = requireWhole(input, "kcal", KCAL_MAX);
            int protein = requireWhole(input, "protein", MACRO_MAX);
            int carbs = requireWhole(input, "carbs", MACRO_MAX);
            int fat = requireWhole(input, "fat", MACRO_MAX);
            Long id = input.has("id") && !input.isNull("id") ? optionalId(input) : null;

            SQLiteDatabase db = getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put("name", name);
            values.put("kcal", kcal);
            values.put("protein", protein);
            values.put("carbs", carbs);
            values.put("fat", fat);
            values.put("source", "custom");

            long savedId;
            if (id == null) {
                savedId = db.insertOrThrow("foods", null, values);
            } else {
                int updated = db.update(
                        "foods",
                        values,
                        "id = ? AND source = ?",
                        new String[]{Long.toString(id), "custom"}
                );
                if (updated == 0) {
                    throw new IllegalArgumentException("Food not found");
                }
                savedId = id;
            }

            JSONObject food = new JSONObject();
            put(food, "id", savedId);
            put(food, "name", name);
            put(food, "kcal", kcal);
            put(food, "protein", protein);
            put(food, "carbs", carbs);
            put(food, "fat", fat);
            put(food, "source", "custom");
            touchArchive(db);
            JSONObject result = ok();
            put(result, "food", food);
            return result.toString();
        }
    }

    String deleteFood(String id) {
        synchronized (lock) {
            long foodId = requireId(id, "Food not found");
            SQLiteDatabase db = getWritableDatabase();
            int removed = db.delete(
                    "foods",
                    "id = ? AND source = ?",
                    new String[]{Long.toString(foodId), "custom"}
            );
            if (removed == 0) {
                throw new IllegalArgumentException("Food not found");
            }
            touchArchive(db);
            JSONObject result = ok();
            put(result, "id", foodId);
            return result.toString();
        }
    }

    /**
     * Restores Downloads/ShiftFuel when this install has no meals or custom foods.
     * Otherwise refreshes that file from the private database. Returns true when rows were restored.
     */
    boolean syncArchive() {
        synchronized (lock) {
            SQLiteDatabase db = getWritableDatabase();
            if (!personalEmpty(db)) {
                touchArchive(db);
                return false;
            }
            String json = LogArchive.read(appContext);
            if (json == null || json.trim().isEmpty()) {
                return false;
            }
            return importPersonal(db, json) > 0;
        }
    }

    private boolean personalEmpty(SQLiteDatabase db) {
        return count(db, "SELECT COUNT(*) FROM entries") == 0
                && count(db, "SELECT COUNT(*) FROM foods WHERE source = 'custom'") == 0;
    }

    private static long count(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, null)) {
            cursor.moveToFirst();
            return cursor.getLong(0);
        }
    }

    private void touchArchive(SQLiteDatabase db) {
        try {
            LogArchive.write(appContext, exportPersonal(db));
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not update the on-phone log copy", ex);
        }
    }

    private String exportPersonal(SQLiteDatabase db) {
        JSONArray foods = new JSONArray();
        Map<Long, String> foodKeys = new HashMap<>();
        try (Cursor cursor = db.query(
                "foods",
                null,
                "source = ?",
                new String[]{"custom"},
                null,
                null,
                "id ASC"
        )) {
            while (cursor.moveToNext()) {
                long id = cursor.getLong(cursor.getColumnIndexOrThrow("id"));
                JSONObject food = new JSONObject();
                put(food, "name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
                put(food, "kcal", cursor.getInt(cursor.getColumnIndexOrThrow("kcal")));
                put(food, "protein", cursor.getInt(cursor.getColumnIndexOrThrow("protein")));
                put(food, "carbs", cursor.getInt(cursor.getColumnIndexOrThrow("carbs")));
                put(food, "fat", cursor.getInt(cursor.getColumnIndexOrThrow("fat")));
                foods.put(food);
                foodKeys.put(id, foodKey(food));
            }
        }
        JSONArray entries = new JSONArray();
        try (Cursor cursor = db.query("entries", null, null, null, null, null, "id ASC")) {
            while (cursor.moveToNext()) {
                JSONObject entry = new JSONObject();
                put(entry, "date", cursor.getString(cursor.getColumnIndexOrThrow("local_date")));
                put(entry, "slot", cursor.getString(cursor.getColumnIndexOrThrow("slot")));
                put(entry, "name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
                put(entry, "kcal", cursor.getInt(cursor.getColumnIndexOrThrow("kcal")));
                put(entry, "protein", cursor.getInt(cursor.getColumnIndexOrThrow("protein")));
                put(entry, "carbs", cursor.getInt(cursor.getColumnIndexOrThrow("carbs")));
                put(entry, "fat", cursor.getInt(cursor.getColumnIndexOrThrow("fat")));
                int foodColumn = cursor.getColumnIndexOrThrow("food_id");
                if (!cursor.isNull(foodColumn)) {
                    String key = foodKeys.get(cursor.getLong(foodColumn));
                    if (key != null) {
                        put(entry, "foodKey", key);
                    }
                }
                entries.put(entry);
            }
        }
        JSONArray healthDays = new JSONArray();
        try (Cursor cursor = db.query("day_health", null, null, null, null, null, "local_date ASC")) {
            while (cursor.moveToNext()) {
                String day = cursor.getString(cursor.getColumnIndexOrThrow("local_date"));
                String payload = cursor.getString(cursor.getColumnIndexOrThrow("payload"));
                JSONObject health = sanitizeHealth(payload);
                if (health == null || day == null) {
                    continue;
                }
                put(health, "date", day);
                healthDays.put(health);
            }
        }
        JSONObject root = new JSONObject();
        put(root, "version", 1);
        put(root, "foods", foods);
        put(root, "entries", entries);
        put(root, "health", healthDays);
        return root.toString();
    }

    private int importPersonal(SQLiteDatabase db, String json) {
        JSONObject root = parseObject(json, "Could not read the saved log");
        JSONArray foods = root.optJSONArray("foods");
        JSONArray entries = root.optJSONArray("entries");
        if (foods == null) {
            foods = new JSONArray();
        }
        if (entries == null) {
            entries = new JSONArray();
        }
        db.beginTransaction();
        try {
            Map<String, Long> ids = new HashMap<>();
            int restored = 0;
            for (int i = 0; i < foods.length(); i++) {
                JSONObject food = foods.optJSONObject(i);
                if (food == null) {
                    continue;
                }
                try {
                    String name = requireName(food.optString("name", ""));
                    int kcal = requireWhole(food, "kcal", KCAL_MAX);
                    int protein = requireWhole(food, "protein", MACRO_MAX);
                    int carbs = requireWhole(food, "carbs", MACRO_MAX);
                    int fat = requireWhole(food, "fat", MACRO_MAX);
                    ContentValues values = new ContentValues();
                    values.put("name", name);
                    values.put("kcal", kcal);
                    values.put("protein", protein);
                    values.put("carbs", carbs);
                    values.put("fat", fat);
                    values.put("source", "custom");
                    long id = db.insertOrThrow("foods", null, values);
                    JSONObject saved = new JSONObject();
                    put(saved, "name", name);
                    put(saved, "kcal", kcal);
                    put(saved, "protein", protein);
                    put(saved, "carbs", carbs);
                    put(saved, "fat", fat);
                    ids.put(foodKey(saved), id);
                    restored++;
                } catch (IllegalArgumentException ex) {
                    Log.w(TAG, "Skipped a saved custom food", ex);
                }
            }
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                try {
                    ContentValues values = new ContentValues();
                    values.put("local_date", requireDate(entry.optString("date", "")));
                    values.put("slot", requireSlot(entry.optString("slot", "")));
                    values.put("name", requireName(entry.optString("name", "")));
                    values.put("kcal", requireWhole(entry, "kcal", KCAL_MAX));
                    values.put("protein", requireWhole(entry, "protein", MACRO_MAX));
                    values.put("carbs", requireWhole(entry, "carbs", MACRO_MAX));
                    values.put("fat", requireWhole(entry, "fat", MACRO_MAX));
                    String key = entry.optString("foodKey", "");
                    Long foodId = key.isEmpty() ? null : ids.get(key);
                    if (foodId == null) {
                        values.putNull("food_id");
                    } else {
                        values.put("food_id", foodId);
                    }
                    db.insertOrThrow("entries", null, values);
                    restored++;
                } catch (IllegalArgumentException ex) {
                    Log.w(TAG, "Skipped a saved meal", ex);
                }
            }
            if (root.has("health") && !root.isNull("health")) {
                JSONArray healthDays = root.optJSONArray("health");
                db.delete("day_health", null, null);
                if (healthDays != null) {
                    for (int i = 0; i < healthDays.length(); i++) {
                        JSONObject day = healthDays.optJSONObject(i);
                        if (day == null) {
                            continue;
                        }
                        try {
                            String date = requireDate(day.optString("date", ""));
                            JSONObject clean = sanitizeHealth(day.toString());
                            if (clean == null) {
                                continue;
                            }
                            ContentValues values = new ContentValues();
                            values.put("local_date", date);
                            values.put("payload", clean.toString());
                            db.insertWithOnConflict(
                                    "day_health",
                                    null,
                                    values,
                                    SQLiteDatabase.CONFLICT_REPLACE
                            );
                            restored++;
                        } catch (IllegalArgumentException ex) {
                            Log.w(TAG, "Skipped a saved health day", ex);
                        }
                    }
                }
            }
            db.setTransactionSuccessful();
            return restored;
        } finally {
            db.endTransaction();
        }
    }

    private JSONObject readHealth(SQLiteDatabase db, String day) {
        try (Cursor cursor = db.query(
                "day_health",
                new String[]{"payload"},
                "local_date = ?",
                new String[]{day},
                null,
                null,
                null
        )) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return sanitizeHealth(cursor.getString(0));
        }
    }

    /** Keeps only numbers and workouts Health Connect actually returned. */
    private static JSONObject sanitizeHealth(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        JSONObject raw;
        try {
            raw = new JSONObject(json);
        } catch (org.json.JSONException ex) {
            return null;
        }
        JSONObject clean = new JSONObject();
        copyWhole(raw, clean, "steps", 1_000_000L);
        copyWhole(raw, clean, "active_kcal", 50_000L);
        copyWhole(raw, clean, "total_kcal", 50_000L);
        copyDecimal(raw, clean, "distance_m", 500_000d);
        copyDecimal(raw, clean, "floors", 10_000d);
        copyDecimal(raw, clean, "hydration_ml", 50_000d);
        JSONArray workouts = sanitizeWorkouts(raw.optJSONArray("workouts"));
        if (workouts != null) {
            put(clean, "workouts", workouts);
        }
        if (clean.length() == 0) {
            return null;
        }
        String readAt = clip(raw.optString("read_at", ""), 32);
        if (!readAt.isEmpty()) {
            put(clean, "read_at", readAt);
        }
        return clean;
    }

    private static void copyWhole(JSONObject raw, JSONObject clean, String key, long max) {
        Double value = finite(raw, key, max);
        if (value == null) {
            return;
        }
        put(clean, key, value.longValue());
    }

    private static void copyDecimal(JSONObject raw, JSONObject clean, String key, double max) {
        Double value = finite(raw, key, max);
        if (value == null) {
            return;
        }
        put(clean, key, value);
    }

    private static Double finite(JSONObject raw, String key, double max) {
        if (!raw.has(key) || raw.isNull(key)) {
            return null;
        }
        double value;
        try {
            value = raw.getDouble(key);
        } catch (org.json.JSONException ex) {
            return null;
        }
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0 || value > max) {
            return null;
        }
        return value;
    }

    private static JSONArray sanitizeWorkouts(JSONArray raw) {
        if (raw == null) {
            return null;
        }
        JSONArray clean = new JSONArray();
        int limit = Math.min(raw.length(), 20);
        for (int i = 0; i < limit; i++) {
            JSONObject item = raw.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String type = item.optString("type", "").replace('\n', ' ').replace('\r', ' ').trim();
            if (type.isEmpty() || type.length() > 80) {
                continue;
            }
            Double minutes = finite(item, "minutes", 24d * 60d);
            if (minutes == null) {
                continue;
            }
            JSONObject workout = new JSONObject();
            put(workout, "type", type);
            put(workout, "minutes", minutes.longValue());
            String start = clip(item.optString("start", ""), 16);
            String end = clip(item.optString("end", ""), 16);
            if (!start.isEmpty()) {
                put(workout, "start", start);
            }
            if (!end.isEmpty()) {
                put(workout, "end", end);
            }
            clean.put(workout);
        }
        return clean.length() == 0 ? null : clean;
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.replace('\n', ' ').replace('\r', ' ').trim();
        if (trimmed.length() <= max) {
            return trimmed;
        }
        return trimmed.substring(0, max);
    }

    private static String foodKey(JSONObject food) {
        return food.optString("name") + "|"
                + food.optInt("kcal") + "|"
                + food.optInt("protein") + "|"
                + food.optInt("carbs") + "|"
                + food.optInt("fat");
    }

    private void ensureCatalog(SQLiteDatabase db) {
        if (catalogReady) {
            return;
        }
        synchronized (IMPORT_LOCK) {
            if (catalogReady) {
                return;
            }
            long count;
            try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM catalog", null)) {
                cursor.moveToFirst();
                count = cursor.getLong(0);
            }
            if (count == 0) {
                importBundledCatalog(db);
            }
            importWawaFoods(db);
            importChainFoods(db);
            catalogReady = true;
        }
    }

    private void importBundledCatalog(SQLiteDatabase db) {
        try {
            String json;
            try (InputStream input = appContext.getAssets().open("catalog.json")) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                }
                json = buffer.toString(StandardCharsets.UTF_8.name());
            }
            JSONArray rows = new JSONArray(json);
            db.beginTransaction();
            try {
                SQLiteStatement statement = db.compileStatement(
                        "INSERT INTO catalog (name, brand, barcode, kcal100, protein100, carbs100, fat100, "
                                + "serving_grams, serving_label, source) VALUES (?,?,?,?,?,?,?,?,?,?)"
                );
                for (int i = 0; i < rows.length(); i++) {
                    JSONArray row = rows.getJSONArray(i);
                    statement.clearBindings();
                    statement.bindString(1, row.getString(0));
                    statement.bindString(2, "");
                    statement.bindNull(3);
                    statement.bindDouble(4, row.getDouble(1));
                    statement.bindDouble(5, row.getDouble(2));
                    statement.bindDouble(6, row.getDouble(3));
                    statement.bindDouble(7, row.getDouble(4));
                    statement.bindDouble(8, row.getDouble(5));
                    statement.bindString(9, row.getString(6));
                    statement.bindString(10, "usda");
                    statement.executeInsert();
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ex) {
            Log.e(TAG, "Could not load the food catalog", ex);
            throw new IllegalStateException("Could not load the food catalog");
        }
    }

    /**
     * Wawa ordered foods from the published interactive nutrition menu.
     * A row is skipped when a Wawa entry with the same normalized name is already stored.
     */
    private void importWawaFoods(SQLiteDatabase db) {
        try {
            String json;
            try (InputStream input = appContext.getAssets().open("wawa.json")) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                }
                json = buffer.toString(StandardCharsets.UTF_8.name());
            }
            JSONArray rows = new JSONArray(json);
            java.util.HashSet<String> present = new java.util.HashSet<>();
            try (Cursor cursor = db.rawQuery(
                    "SELECT name FROM catalog WHERE source = 'wawa' OR LOWER(brand) = 'wawa' "
                            + "OR LOWER(name) LIKE '%wawa%'",
                    null
            )) {
                while (cursor.moveToNext()) {
                    present.add(wawaKey(cursor.getString(0)));
                }
            }
            db.beginTransaction();
            try {
                SQLiteStatement statement = db.compileStatement(
                        "INSERT INTO catalog (name, brand, barcode, kcal100, protein100, carbs100, fat100, "
                                + "kcal_srv, protein_srv, carbs_srv, fat_srv, serving_grams, serving_label, source) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                );
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    String name = row.getString("name").trim();
                    String key = wawaKey(name);
                    if (key.isEmpty() || !present.add(key)) {
                        continue;
                    }
                    statement.clearBindings();
                    statement.bindString(1, name);
                    statement.bindString(2, "Wawa");
                    statement.bindNull(3);
                    statement.bindNull(4);
                    statement.bindNull(5);
                    statement.bindNull(6);
                    statement.bindNull(7);
                    statement.bindDouble(8, row.getDouble("kcal"));
                    statement.bindDouble(9, row.getDouble("protein"));
                    statement.bindDouble(10, row.getDouble("carbs"));
                    statement.bindDouble(11, row.getDouble("fat"));
                    statement.bindNull(12);
                    statement.bindString(13, row.optString("serving", "1 order"));
                    statement.bindString(14, "wawa");
                    statement.executeInsert();
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ex) {
            Log.e(TAG, "Could not load Wawa foods", ex);
            throw new IllegalStateException("Could not load Wawa foods");
        }
    }

    /**
     * Fast-food items published by chains that have a restaurant within 25 miles
     * of both Malvern and King of Prussia. A row is skipped when that chain
     * already has the same normalized name.
     */
    private void importChainFoods(SQLiteDatabase db) {
        try {
            String json;
            try (InputStream input = appContext.getAssets().open("chains.json")) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                }
                json = buffer.toString(StandardCharsets.UTF_8.name());
            }
            JSONArray rows = new JSONArray(json);
            java.util.HashSet<String> present = new java.util.HashSet<>();
            try (Cursor cursor = db.rawQuery(
                    "SELECT name, source FROM catalog WHERE source IN ('chickfila','chipotle','arbys')",
                    null
            )) {
                while (cursor.moveToNext()) {
                    present.add(cursor.getString(1) + "|" + chainKey(cursor.getString(0)));
                }
            }
            db.beginTransaction();
            try {
                SQLiteStatement statement = db.compileStatement(
                        "INSERT INTO catalog (name, brand, barcode, kcal100, protein100, carbs100, fat100, "
                                + "kcal_srv, protein_srv, carbs_srv, fat_srv, serving_grams, serving_label, source) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                );
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    String name = row.optString("name", "").trim();
                    String source = row.optString("source", "").trim();
                    String key = source + "|" + chainKey(name);
                    if (name.isEmpty() || source.isEmpty() || !present.add(key)) {
                        continue;
                    }
                    if (!row.has("kcal") || !row.has("protein") || !row.has("carbs") || !row.has("fat")) {
                        present.remove(key);
                        continue;
                    }
                    statement.clearBindings();
                    statement.bindString(1, name);
                    statement.bindString(2, row.optString("brand", ""));
                    statement.bindNull(3);
                    statement.bindNull(4);
                    statement.bindNull(5);
                    statement.bindNull(6);
                    statement.bindNull(7);
                    statement.bindDouble(8, row.getDouble("kcal"));
                    statement.bindDouble(9, row.getDouble("protein"));
                    statement.bindDouble(10, row.getDouble("carbs"));
                    statement.bindDouble(11, row.getDouble("fat"));
                    statement.bindNull(12);
                    statement.bindString(13, row.optString("serving", "1 serving"));
                    statement.bindString(14, source);
                    statement.executeInsert();
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ex) {
            Log.e(TAG, "Could not load chain foods", ex);
            throw new IllegalStateException("Could not load chain foods");
        }
    }

    /** Lowercase name key shared by a chain import and a later copy of the same item. */
    static String chainKey(String name) {
        String text = name == null ? "" : name.toLowerCase(Locale.US).trim();
        text = text.replace("&", " and ");
        text = text.replaceAll("[^a-z0-9]+", " ").trim();
        return text;
    }

    /** Same key for "Wawa Roasted Chicken Strip" and "Roasted Chicken Strip". */
    static String wawaKey(String name) {
        String text = name == null ? "" : name.toLowerCase(Locale.US).trim();
        if (text.startsWith("*")) {
            text = text.substring(1).trim();
        }
        text = text.replace("&", " and ");
        text = text.replaceAll("[^a-z0-9]+", " ").trim();
        if (text.startsWith("wawa ")) {
            text = text.substring(5).trim();
        }
        return text;
    }

    private JSONArray queryCatalog(SQLiteDatabase db, String query, int limit) {
        JSONArray foods = new JSONArray();
        String trimmed = query == null ? "" : query.trim().toLowerCase(Locale.US);
        if (trimmed.length() < 2) {
            return foods;
        }
        if (trimmed.length() > 60) {
            trimmed = trimmed.substring(0, 60);
        }
        String[] tokens = trimmed.split("\\s+");
        StringBuilder where = new StringBuilder();
        List<String> args = new ArrayList<>();
        int used = 0;
        for (String token : tokens) {
            if (token.isEmpty() || used == 5) {
                continue;
            }
            String like = "%" + escapeLike(token) + "%";
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append("(LOWER(name) LIKE ? ESCAPE '\\' OR LOWER(brand) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
            used++;
        }
        if (used == 0) {
            return foods;
        }
        int capped = Math.max(1, Math.min(limit, 30));
        String phrase = "%" + escapeLike(trimmed) + "%";
        args.add(phrase);
        args.add(phrase);
        args.add(Integer.toString(capped));
        try (Cursor cursor = db.rawQuery(
                "SELECT * FROM catalog WHERE " + where
                        + " ORDER BY CASE WHEN source = 'off' THEN 0 ELSE 1 END,"
                        + " CASE WHEN LOWER(name) LIKE ? ESCAPE '\\' OR LOWER(brand) LIKE ? ESCAPE '\\' THEN 0 ELSE 1 END,"
                        + " LENGTH(name) ASC LIMIT ?",
                args.toArray(new String[0])
        )) {
            while (cursor.moveToNext()) {
                add(foods, catalogJson(cursor));
            }
        }
        return foods;
    }

    private static ContentValues catalogValues(JSONObject food) {
        ContentValues values = new ContentValues();
        values.put("name", food.optString("name", "").trim());
        values.put("brand", food.optString("brand", ""));
        String barcode = food.optString("barcode", "").trim();
        if (barcode.isEmpty()) {
            values.putNull("barcode");
        } else {
            values.put("barcode", barcode);
        }
        putNullable(values, "kcal100", food, "kcal100");
        putNullable(values, "protein100", food, "protein100");
        putNullable(values, "carbs100", food, "carbs100");
        putNullable(values, "fat100", food, "fat100");
        putNullable(values, "kcal_srv", food, "kcalServing");
        putNullable(values, "protein_srv", food, "proteinServing");
        putNullable(values, "carbs_srv", food, "carbsServing");
        putNullable(values, "fat_srv", food, "fatServing");
        if (food.has("grams") && !food.isNull("grams")) {
            values.put("serving_grams", food.optDouble("grams"));
        } else {
            values.put("serving_grams", 100);
        }
        String serving = food.optString("serving", "").trim();
        values.put("serving_label", serving.isEmpty() ? "1 serving" : serving);
        values.put("source", "off");
        return values;
    }

    private static void putNullable(ContentValues values, String column, JSONObject food, String key) {
        if (!food.has(key) || food.isNull(key)) {
            values.putNull(column);
            return;
        }
        values.put(column, food.optDouble(key));
    }

    private static JSONObject catalogJson(Cursor cursor) {
        JSONObject food = new JSONObject();
        put(food, "name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
        put(food, "brand", cursor.getString(cursor.getColumnIndexOrThrow("brand")));
        int barcode = cursor.getColumnIndexOrThrow("barcode");
        put(food, "barcode", cursor.isNull(barcode) ? "" : cursor.getString(barcode));
        putNullableJson(food, "kcal100", cursor, "kcal100");
        putNullableJson(food, "protein100", cursor, "protein100");
        putNullableJson(food, "carbs100", cursor, "carbs100");
        putNullableJson(food, "fat100", cursor, "fat100");
        putNullableJson(food, "kcalServing", cursor, "kcal_srv");
        putNullableJson(food, "proteinServing", cursor, "protein_srv");
        putNullableJson(food, "carbsServing", cursor, "carbs_srv");
        putNullableJson(food, "fatServing", cursor, "fat_srv");
        putNullableJson(food, "grams", cursor, "serving_grams");
        put(food, "serving", cursor.getString(cursor.getColumnIndexOrThrow("serving_label")));
        put(food, "source", cursor.getString(cursor.getColumnIndexOrThrow("source")));
        return food;
    }

    private static void putNullableJson(JSONObject food, String key, Cursor cursor, String column) {
        int index = cursor.getColumnIndexOrThrow(column);
        if (cursor.isNull(index)) {
            put(food, key, null);
        } else {
            put(food, key, cursor.getDouble(index));
        }
    }

    private static String escapeLike(String token) {
        return token.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private Long optionalFoodId(JSONObject input) {
        if (!input.has("foodId") || input.isNull("foodId")) {
            return null;
        }
        long id = requireWholeId(input, "foodId");
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.query(
                "foods",
                new String[]{"id"},
                "id = ? AND source = ?",
                new String[]{Long.toString(id), "custom"},
                null,
                null,
                null
        )) {
            if (!cursor.moveToFirst()) {
                throw new IllegalArgumentException("Food not found");
            }
        }
        return id;
    }

    @Override
    public void close() {
        synchronized (lock) {
            super.close();
        }
    }

    private static JSONObject entryJson(Cursor cursor) {
        JSONObject entry = new JSONObject();
        put(entry, "id", cursor.getLong(cursor.getColumnIndexOrThrow("id")));
        put(entry, "date", cursor.getString(cursor.getColumnIndexOrThrow("local_date")));
        put(entry, "slot", cursor.getString(cursor.getColumnIndexOrThrow("slot")));
        put(entry, "name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
        put(entry, "kcal", cursor.getInt(cursor.getColumnIndexOrThrow("kcal")));
        put(entry, "protein", cursor.getInt(cursor.getColumnIndexOrThrow("protein")));
        put(entry, "carbs", cursor.getInt(cursor.getColumnIndexOrThrow("carbs")));
        put(entry, "fat", cursor.getInt(cursor.getColumnIndexOrThrow("fat")));
        int foodColumn = cursor.getColumnIndexOrThrow("food_id");
        if (cursor.isNull(foodColumn)) {
            put(entry, "foodId", null);
        } else {
            put(entry, "foodId", cursor.getLong(foodColumn));
        }
        return entry;
    }

    private static JSONObject foodJson(Cursor cursor) {
        JSONObject food = new JSONObject();
        put(food, "id", cursor.getLong(cursor.getColumnIndexOrThrow("id")));
        put(food, "name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
        put(food, "kcal", cursor.getInt(cursor.getColumnIndexOrThrow("kcal")));
        put(food, "protein", cursor.getInt(cursor.getColumnIndexOrThrow("protein")));
        put(food, "carbs", cursor.getInt(cursor.getColumnIndexOrThrow("carbs")));
        put(food, "fat", cursor.getInt(cursor.getColumnIndexOrThrow("fat")));
        put(food, "source", cursor.getString(cursor.getColumnIndexOrThrow("source")));
        return food;
    }

    private static JSONObject ok() {
        JSONObject result = new JSONObject();
        put(result, "ok", true);
        return result;
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value == null ? JSONObject.NULL : value);
        } catch (org.json.JSONException ex) {
            throw new IllegalStateException("Could not write the meal log", ex);
        }
    }

    private static void add(JSONArray array, Object value) {
        array.put(value);
    }

    private static JSONObject parseObject(String json, String message) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        try {
            return new JSONObject(json);
        } catch (org.json.JSONException ex) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String requireDate(String date) {
        if (date == null || !DATE.matcher(date).matches() || !calendarDate(date)) {
            throw new IllegalArgumentException("Date must be YYYY-MM-DD");
        }
        return date;
    }

    private static boolean calendarDate(String date) {
        int year = Integer.parseInt(date.substring(0, 4));
        int month = Integer.parseInt(date.substring(5, 7));
        int day = Integer.parseInt(date.substring(8, 10));
        if (year < 2000 || year > 2100) {
            return false;
        }
        Calendar calendar = Calendar.getInstance(TimeZone.getDefault(), Locale.US);
        calendar.setLenient(false);
        calendar.clear();
        calendar.set(Calendar.YEAR, year);
        calendar.set(Calendar.MONTH, month - 1);
        calendar.set(Calendar.DAY_OF_MONTH, day);
        try {
            calendar.getTime();
        } catch (IllegalArgumentException ex) {
            return false;
        }
        return calendar.get(Calendar.MONTH) == month - 1
                && calendar.get(Calendar.DAY_OF_MONTH) == day;
    }

    static String today() {
        Calendar calendar = Calendar.getInstance(TimeZone.getDefault(), Locale.US);
        return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH) + 1,
                calendar.get(Calendar.DAY_OF_MONTH)
        );
    }

    private static String requireName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Name is required");
        }
        String name = raw.replace('\n', ' ').replace('\r', ' ').trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Name is required");
        }
        if (name.length() > NAME_MAX) {
            throw new IllegalArgumentException("Name is too long");
        }
        return name;
    }

    private static String requireSlot(String slot) {
        if ("preshift".equals(slot) || "break".equals(slot)) {
            return slot;
        }
        throw new IllegalArgumentException("Slot must be preshift or break");
    }

    private static int requireWhole(JSONObject input, String key, int max) {
        if (!input.has(key) || input.isNull(key)) {
            throw new IllegalArgumentException("Macros must be whole numbers");
        }
        double value;
        try {
            value = input.getDouble(key);
        } catch (org.json.JSONException ex) {
            throw new IllegalArgumentException("Macros must be whole numbers");
        }
        if (Double.isNaN(value) || value < 0 || value > max || value != Math.rint(value)) {
            throw new IllegalArgumentException("Macros must be whole numbers");
        }
        return (int) value;
    }

    private static long requireId(String raw, String message) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        try {
            long id = Long.parseLong(raw.trim());
            if (id <= 0) {
                throw new IllegalArgumentException(message);
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(message);
        }
    }

    private static Long optionalId(JSONObject input) {
        return requireWholeId(input, "id");
    }

    private static long requireWholeId(JSONObject input, String key) {
        double value;
        try {
            value = input.getDouble(key);
        } catch (org.json.JSONException ex) {
            throw new IllegalArgumentException("Food not found");
        }
        if (Double.isNaN(value) || value <= 0 || value != Math.rint(value) || value > Long.MAX_VALUE) {
            throw new IllegalArgumentException("Food not found");
        }
        return (long) value;
    }
}
