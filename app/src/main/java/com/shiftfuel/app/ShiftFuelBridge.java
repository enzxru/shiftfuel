package com.shiftfuel.app;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.util.function.Consumer;

/**
 * Narrow bridge for the meal page. Methods take and return JSON strings.
 * Guide foods stay in the page. Activity is a foreground Health Connect read.
 */
final class ShiftFuelBridge {

    private static final String TAG = "ShiftFuel";
    private static final String NOT_CONNECTED =
            "{\"available\":false,\"reason\":\"not_connected\"}";

    private final Context appContext;
    private final MealLogDb db;
    private final ActivityReader activityReader;
    private final Runnable requestAccess;
    private final Consumer<String> requestScan;

    ShiftFuelBridge(Context context, Runnable requestAccess, Consumer<String> requestScan) {
        appContext = context.getApplicationContext();
        db = new MealLogDb(context);
        activityReader = new ActivityReader(context);
        this.requestAccess = requestAccess;
        this.requestScan = requestScan;
        Thread warmer = new Thread(db::warmCatalog, "shiftfuel-catalog");
        warmer.setDaemon(true);
        warmer.start();
    }

    @JavascriptInterface
    public String getLog(String date) {
        return guard(() -> db.getLog(date));
    }

    @JavascriptInterface
    public String addLog(String entry) {
        String result = guard(() -> db.addLog(entry));
        publishFood(result);
        return result;
    }

    @JavascriptInterface
    public String removeLog(String id) {
        String result = guard(() -> db.removeLog(id));
        publishFood(result);
        return result;
    }

    @JavascriptInterface
    public String listFoods() {
        return guard(db::listFoods);
    }

    @JavascriptInterface
    public String saveFood(String food) {
        return guard(() -> db.saveFood(food));
    }

    @JavascriptInterface
    public String deleteFood(String id) {
        return guard(() -> db.deleteFood(id));
    }

    /** USDA catalog on the phone, plus packaged foods saved from a search or barcode. */
    @JavascriptInterface
    public String searchFoods(String query) {
        return guard(() -> FoodLookup.search(db, query));
    }

    @JavascriptInterface
    public void requestBarcodeScan() {
        if (requestScan != null) {
            requestScan.accept("barcode");
        }
    }

    @JavascriptInterface
    public void requestPlateScan() {
        if (requestScan != null) {
            requestScan.accept("plate");
        }
    }

    /**
     * Health Connect readings for one local date. {@code available:false} when Health
     * Connect cannot be read. This does not write nutrition.
     */
    @JavascriptInterface
    public String getActivity(String date) {
        try {
            String json = activityReader.read(date);
            try {
                ShiftIronSyncBroadcaster.noteActivity(appContext, json, MealLogDb.today(), db.getLog(MealLogDb.today()));
            } catch (RuntimeException ex) {
                Log.w(TAG, "ShiftIron step sync skipped", ex);
            }
            return json;
        } catch (Throwable ex) {
            Log.e(TAG, "Health Connect read failed", ex);
            return NOT_CONNECTED;
        }
    }

    /** Re-sends today's stored totals and the latest known step count to ShiftIron. */
    @JavascriptInterface
    public void syncShiftIron() {
        try {
            String today = MealLogDb.today();
            ShiftIronSyncBroadcaster.resendToday(appContext, today, db.getLog(today));
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron sync skipped", ex);
        }
    }

    /** Shift for one local date: a saved tap, or the weekday default. */
    @JavascriptInterface
    public String getShiftType(String date) {
        return guard(() -> ShiftIronSyncBroadcaster.describeShift(appContext, shiftDay(date)));
    }

    /** Saves a manual shift for that date and, when it is today, sends it to ShiftIron. */
    @JavascriptInterface
    public void setShiftType(String date, String shiftType) {
        try {
            String day = shiftDay(date);
            ShiftIronSyncBroadcaster.rememberShift(appContext, day, shiftType);
            if (MealLogDb.today().equals(day)) {
                ShiftIronSyncBroadcaster.resendToday(appContext, day, db.getLog(day));
            }
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron shift type skipped", ex);
        }
    }

    private static String shiftDay(String date) {
        if (date == null || date.trim().isEmpty()) {
            return MealLogDb.today();
        }
        return date.trim();
    }

    private void publishFood(String result) {
        try {
            String today = MealLogDb.today();
            ShiftIronSyncBroadcaster.afterFoodResult(appContext, result, today, db.getLog(today));
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron food sync skipped", ex);
        }
    }

    /** Opens the Health Connect permission screen. The page reads again after it closes. */
    @JavascriptInterface
    public void requestActivityAccess() {
        if (requestAccess == null) {
            return;
        }
        try {
            requestAccess.run();
        } catch (RuntimeException ex) {
            Log.e(TAG, "Could not open Health Connect permissions", ex);
        }
    }

    void close() {
        db.close();
    }

    private String guard(JsonCall call) {
        try {
            return call.run();
        } catch (IllegalArgumentException ex) {
            return error(ex.getMessage() == null ? "Could not update the meal log" : ex.getMessage());
        } catch (RuntimeException ex) {
            Log.e(TAG, "Meal log call failed", ex);
            return error("Could not update the meal log");
        }
    }

    private static String error(String message) {
        try {
            JSONObject result = new JSONObject();
            result.put("ok", false);
            result.put("error", message);
            return result.toString();
        } catch (org.json.JSONException ex) {
            return "{\"ok\":false,\"error\":\"Could not update the meal log\"}";
        }
    }

    private interface JsonCall {
        String run();
    }
}
