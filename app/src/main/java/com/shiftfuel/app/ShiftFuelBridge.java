package com.shiftfuel.app;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

/**
 * Narrow bridge for the meal page. Methods take and return JSON strings.
 * Guide foods stay in the page. {@code getActivity} stays disconnected until Health Connect.
 */
final class ShiftFuelBridge {

    private static final String TAG = "ShiftFuel";
    private static final String NOT_CONNECTED =
            "{\"available\":false,\"reason\":\"not_connected\"}";

    private final MealLogDb db;

    ShiftFuelBridge(Context context) {
        db = new MealLogDb(context);
    }

    @JavascriptInterface
    public String getLog(String date) {
        return guard(() -> db.getLog(date));
    }

    @JavascriptInterface
    public String addLog(String entry) {
        return guard(() -> db.addLog(entry));
    }

    @JavascriptInterface
    public String removeLog(String id) {
        return guard(() -> db.removeLog(id));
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

    /** Health Connect is a later APK. The page hides activity when this is the answer. */
    @JavascriptInterface
    public String getActivity(String date) {
        return NOT_CONNECTED;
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
