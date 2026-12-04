package com.shiftfuel.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Private meal log. Guide combos are stored as entry snapshots, not as foods.
 * Custom foods use {@code source = custom}. The database file stays in app-private storage.
 */
final class MealLogDb extends SQLiteOpenHelper {

    private static final String DB_NAME = "shiftfuel.db";
    private static final int DB_VERSION = 1;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final int NAME_MAX = 120;
    private static final int KCAL_MAX = 20000;
    private static final int MACRO_MAX = 2000;

    private final Object lock = new Object();

    MealLogDb(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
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
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Version 1 is the first schema.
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
            return result.toString();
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
            return result.toString();
        }
    }

    String removeLog(String id) {
        synchronized (lock) {
            long entryId = requireId(id, "Meal not found");
            SQLiteDatabase db = getWritableDatabase();
            int removed = db.delete("entries", "id = ?", new String[]{Long.toString(entryId)});
            if (removed == 0) {
                throw new IllegalArgumentException("Meal not found");
            }
            JSONObject result = ok();
            put(result, "id", entryId);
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
            JSONObject result = ok();
            put(result, "id", foodId);
            return result.toString();
        }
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
