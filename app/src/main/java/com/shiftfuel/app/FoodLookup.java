package com.shiftfuel.app;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Open Food Facts is only the packaged-food lookup. Hits are saved into the on-device catalog.
 * Plate photos never come through here.
 */
final class FoodLookup {

    private static final String TAG = "ShiftFuel";
    private static final String USER_AGENT = "ShiftFuel (https://github.com/enzxru/shiftfuel)";
    private static final int LOCAL_LIMIT = 12;
    private static final int TOTAL_LIMIT = 20;

    private FoodLookup() {
    }

    static String search(MealLogDb db, String query) {
        String trimmed = query == null ? "" : query.trim();
        JSONObject local;
        try {
            local = new JSONObject(db.searchCatalog(trimmed, LOCAL_LIMIT));
        } catch (org.json.JSONException ex) {
            local = new JSONObject();
        }
        JSONArray foods = local.optJSONArray("foods");
        if (foods == null) {
            foods = new JSONArray();
        }
        boolean remote = false;
        if (trimmed.length() >= 3) {
            JSONArray packaged = searchPackaged(trimmed);
            if (packaged != null) {
                remote = true;
                for (int i = 0; i < packaged.length() && foods.length() < TOTAL_LIMIT; i++) {
                    JSONObject food = packaged.optJSONObject(i);
                    if (food == null || alreadyListed(foods, food)) {
                        continue;
                    }
                    db.rememberPackaged(food);
                    foods.put(food);
                }
            }
        }
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("foods", foods);
            result.put("remote", remote);
        } catch (org.json.JSONException ex) {
            throw new IllegalStateException("Could not search foods", ex);
        }
        return result.toString();
    }

    static JSONObject lookupBarcode(MealLogDb db, String code) {
        String digits = code == null ? "" : code.replaceAll("\\D", "");
        if (digits.length() < 6 || digits.length() > 14) {
            return null;
        }
        JSONObject product = fetchProduct("https://world.openfoodfacts.org/api/v2/product/"
                + digits
                + ".json?fields=code,product_name,brands,nutriments,serving_size,serving_quantity");
        if (product == null) {
            return null;
        }
        int status = product.optInt("status", 0);
        JSONObject raw = product.optJSONObject("product");
        if (status != 1 || raw == null) {
            return null;
        }
        JSONObject food = fromProduct(raw);
        if (food == null) {
            return null;
        }
        db.rememberPackaged(food);
        return food;
    }

    static JSONArray matchLabels(MealLogDb db, JSONArray labels) {
        JSONArray foods = new JSONArray();
        for (int i = 0; i < labels.length(); i++) {
            String label = labels.optString(i, "").trim();
            if (label.length() < 3) {
                continue;
            }
            JSONObject found;
            try {
                found = new JSONObject(db.searchCatalog(label, 3));
            } catch (org.json.JSONException ex) {
                continue;
            }
            JSONArray matches = found.optJSONArray("foods");
            if (matches == null) {
                continue;
            }
            for (int j = 0; j < matches.length() && foods.length() < 12; j++) {
                JSONObject food = matches.optJSONObject(j);
                if (food == null || alreadyListed(foods, food)) {
                    continue;
                }
                try {
                    food.put("label", label);
                } catch (org.json.JSONException ignored) {
                    // The suggestion still logs without the camera label.
                }
                foods.put(food);
            }
        }
        return foods;
    }

    private static JSONArray searchPackaged(String query) {
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name());
            String url = "https://world.openfoodfacts.org/cgi/search.pl?search_terms="
                    + encoded
                    + "&search_simple=1&action=process&json=1&page_size=10"
                    + "&fields=code,product_name,brands,nutriments,serving_size,serving_quantity";
            JSONObject body = fetchProduct(url);
            if (body == null) {
                return null;
            }
            JSONArray products = body.optJSONArray("products");
            if (products == null) {
                return new JSONArray();
            }
            JSONArray foods = new JSONArray();
            for (int i = 0; i < products.length(); i++) {
                JSONObject food = fromProduct(products.optJSONObject(i));
                if (food != null) {
                    foods.put(food);
                }
            }
            return foods;
        } catch (Exception ex) {
            Log.w(TAG, "Packaged food search failed", ex);
            return null;
        }
    }

    private static JSONObject fromProduct(JSONObject product) {
        if (product == null) {
            return null;
        }
        String name = product.optString("product_name", "").replace('\n', ' ').trim();
        if (name.isEmpty()) {
            return null;
        }
        if (name.length() > 140) {
            name = name.substring(0, 140).trim();
        }
        JSONObject nutriments = product.optJSONObject("nutriments");
        if (nutriments == null) {
            return null;
        }
        Double kcal100 = number(nutriments, "energy-kcal_100g");
        Double protein100 = number(nutriments, "proteins_100g");
        Double carbs100 = number(nutriments, "carbohydrates_100g");
        Double fat100 = number(nutriments, "fat_100g");
        Double kcalServing = number(nutriments, "energy-kcal_serving");
        Double proteinServing = number(nutriments, "proteins_serving");
        Double carbsServing = number(nutriments, "carbohydrates_serving");
        Double fatServing = number(nutriments, "fat_serving");
        if (kcal100 == null && kcalServing == null) {
            return null;
        }
        String brand = product.optString("brands", "").split(",")[0].trim();
        if (brand.length() > 40) {
            brand = brand.substring(0, 40).trim();
        }
        String serving = product.optString("serving_size", "").trim();
        if (serving.isEmpty()) {
            serving = kcal100 != null ? "100 g" : "1 serving";
        }
        if (serving.length() > 48) {
            serving = serving.substring(0, 48).trim();
        }
        double grams = 100;
        if (product.has("serving_quantity") && !product.isNull("serving_quantity")) {
            double quantity = product.optDouble("serving_quantity", 0);
            if (quantity >= 8 && quantity <= 500) {
                grams = quantity;
            }
        }
        JSONObject food = new JSONObject();
        try {
            food.put("name", name);
            food.put("brand", brand);
            food.put("barcode", product.optString("code", "").trim());
            food.put("kcal100", kcal100 == null ? JSONObject.NULL : kcal100);
            food.put("protein100", protein100 == null ? JSONObject.NULL : protein100);
            food.put("carbs100", carbs100 == null ? JSONObject.NULL : carbs100);
            food.put("fat100", fat100 == null ? JSONObject.NULL : fat100);
            food.put("kcalServing", kcalServing == null ? JSONObject.NULL : kcalServing);
            food.put("proteinServing", proteinServing == null ? JSONObject.NULL : proteinServing);
            food.put("carbsServing", carbsServing == null ? JSONObject.NULL : carbsServing);
            food.put("fatServing", fatServing == null ? JSONObject.NULL : fatServing);
            food.put("grams", grams);
            food.put("serving", serving);
            food.put("source", "off");
        } catch (org.json.JSONException ex) {
            return null;
        }
        return food;
    }

    private static Double number(JSONObject object, String key) {
        if (!object.has(key) || object.isNull(key)) {
            return null;
        }
        double value = object.optDouble(key, Double.NaN);
        if (Double.isNaN(value) || value < 0 || value > 20000) {
            return null;
        }
        return value;
    }

    private static boolean alreadyListed(JSONArray foods, JSONObject candidate) {
        String barcode = candidate.optString("barcode", "");
        String name = candidate.optString("name", "").toLowerCase(Locale.US);
        for (int i = 0; i < foods.length(); i++) {
            JSONObject food = foods.optJSONObject(i);
            if (food == null) {
                continue;
            }
            if (!barcode.isEmpty() && barcode.equals(food.optString("barcode", ""))) {
                return true;
            }
            if (name.equals(food.optString("name", "").toLowerCase(Locale.US))) {
                return true;
            }
        }
        return false;
    }

    private static JSONObject fetchProduct(String url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            if (code != 200) {
                return null;
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                int total = 0;
                while ((read = input.read(chunk)) != -1) {
                    total += read;
                    if (total > 1_000_000) {
                        return null;
                    }
                    buffer.write(chunk, 0, read);
                }
                return new JSONObject(buffer.toString(StandardCharsets.UTF_8.name()));
            }
        } catch (Exception ex) {
            Log.w(TAG, "Food lookup failed", ex);
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
