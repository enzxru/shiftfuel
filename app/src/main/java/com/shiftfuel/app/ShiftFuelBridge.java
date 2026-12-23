package com.shiftfuel.app;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    private final GeminiKeyStore geminiKeys;
    private final Runnable requestAccess;
    private final Consumer<String> requestScan;
    private final Consumer<String> deliverGemini;
    private final Consumer<String> deliverGeminiTest;
    private final ExecutorService geminiExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shiftfuel-gemini");
        t.setDaemon(true);
        return t;
    });

    ShiftFuelBridge(
            Context context,
            Runnable requestAccess,
            Consumer<String> requestScan,
            Consumer<String> deliverGemini,
            Consumer<String> deliverGeminiTest
    ) {
        appContext = context.getApplicationContext();
        db = new MealLogDb(context);
        activityReader = new ActivityReader(context);
        geminiKeys = new GeminiKeyStore(context);
        this.requestAccess = requestAccess;
        this.requestScan = requestScan;
        this.deliverGemini = deliverGemini;
        this.deliverGeminiTest = deliverGeminiTest;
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

    /** Stores the manual shift for one date and sends that day's updated summary to ShiftIron. */
    @JavascriptInterface
    public void setShiftType(String date, String shiftType) {
        try {
            ShiftIronSyncBroadcaster.rememberShift(appContext, date, shiftType);
            if (ShiftIronSyncBroadcaster.isValidDate(date)) {
                ShiftIronSyncBroadcaster.resendDate(appContext, date, db.getLog(date));
            }
        } catch (RuntimeException ex) {
            Log.w(TAG, "Shift type was not stored", ex);
        }
    }

    /** `{ok, shift_type, override}` for one date. Override is false on the weekday default. */
    @JavascriptInterface
    public String getShiftType(String date) {
        try {
            return ShiftIronSyncBroadcaster.describeShift(appContext, date);
        } catch (RuntimeException ex) {
            Log.w(TAG, "Shift type was not read", ex);
            return "{\"ok\":false}";
        }
    }

    /** Sends today's log again. Received stays false until ShiftIron acks that date. */
    @JavascriptInterface
    public String checkShare() {
        try {
            String today = MealLogDb.today();
            return ShiftIronSyncBroadcaster.checkShare(appContext, today, db.getLog(today));
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron share check skipped", ex);
            return ShiftIronSyncBroadcaster.describeShare(appContext);
        }
    }

    /** Last meal send, and whether ShiftIron has acked that date. */
    @JavascriptInterface
    public String getShareStatus() {
        try {
            return ShiftIronSyncBroadcaster.describeShare(appContext);
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron share status skipped", ex);
            return "{\"ok\":false,\"installed\":false,\"sent\":false,\"received\":false}";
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

    private void publishFood(String result) {
        try {
            String day = ShiftIronSyncBroadcaster.extractFoodDate(result);
            if (day == null) {
                return;
            }
            ShiftIronSyncBroadcaster.afterFoodChange(appContext, day, db.getLog(day));
        } catch (RuntimeException ex) {
            Log.w(TAG, "ShiftIron food sync skipped", ex);
        }
    }

    /** `{ok, present}` — never includes the key. */
    @JavascriptInterface
    public String hasGeminiKey() {
        try {
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("present", geminiKeys.present());
            return result.toString();
        } catch (Exception ex) {
            return "{\"ok\":false,\"present\":false}";
        }
    }

    /** Saves the key in Android Keystore. The return value never echoes it. */
    @JavascriptInterface
    public String setGeminiKey(String key) {
        try {
            geminiKeys.save(key);
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("present", true);
            return result.toString();
        } catch (IllegalArgumentException ex) {
            return error(ex.getMessage() == null ? "Enter a Gemini key." : ex.getMessage());
        } catch (Exception ex) {
            Log.w(TAG, "Gemini key was not stored");
            return error("Could not save the Gemini key.");
        }
    }

    @JavascriptInterface
    public String clearGeminiKey() {
        try {
            geminiKeys.clear();
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("present", false);
            return result.toString();
        } catch (Exception ex) {
            Log.w(TAG, "Gemini key was not cleared");
            return error("Could not remove the Gemini key.");
        }
    }

    /**
     * Starts a Gemini call on the worker executor. The page receives the answer
     * through {@code ShiftFuelOnGemini}. The key stays in native storage.
     */
    @JavascriptInterface
    public void askGemini(String requestJson) {
        final String payload = requestJson;
        if (geminiExecutor.isShutdown()) {
            return;
        }
        geminiExecutor.execute(() -> {
            String result;
            try {
                result = GeminiClient.ask(geminiKeys, payload);
            } catch (RuntimeException ex) {
                Log.w(TAG, "Gemini chat failed");
                result = "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Gemini did not answer.\"}";
            }
            if (deliverGemini != null) {
                deliverGemini.accept(result);
            }
        });
    }

    /**
     * Verifies the saved Gemini key against the models endpoint (zero tokens).
     * Result arrives through {@code ShiftFuelOnGeminiTest}.
     */
    @JavascriptInterface
    public void testGeminiKey() {
        if (geminiExecutor.isShutdown()) {
            return;
        }
        geminiExecutor.execute(() -> {
            String result;
            try {
                result = GeminiClient.testKey(geminiKeys);
            } catch (RuntimeException ex) {
                Log.w(TAG, "Gemini key test failed");
                result = "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Could not verify the Gemini key.\"}";
            }
            if (deliverGeminiTest != null) {
                deliverGeminiTest.accept(result);
            }
        });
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
        geminiExecutor.shutdownNow();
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
