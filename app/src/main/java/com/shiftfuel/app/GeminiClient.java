package com.shiftfuel.app;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Calls Gemini with the on-device key. The key is sent as a header and is
 * never written to logs or returned to the page.
 */
final class GeminiClient {

    private static final String TAG = "ShiftFuel";
    private static final String[] MODELS = {
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash"
    };
    private static final int PAYLOAD_MAX = 80_000;
    private static final int RESPONSE_MAX = 200_000;

    private GeminiClient() {
    }

    static String ask(GeminiKeyStore keys, String requestJson) {
        String key = keys == null ? "" : keys.read();
        if (key.isEmpty()) {
            return error("missing_key", "Add your Gemini key to use chat.");
        }
        if (requestJson == null || requestJson.length() > PAYLOAD_MAX) {
            return error("bad_request", "That chat message is too long.");
        }
        JSONObject request;
        try {
            request = new JSONObject(requestJson);
        } catch (Exception ex) {
            return error("bad_request", "Could not read that chat message.");
        }
        JSONObject body;
        try {
            body = geminiBody(request);
        } catch (Exception ex) {
            return error("bad_request", "Could not build the Gemini request.");
        }
        String lastError = "Gemini did not answer.";
        for (String model : MODELS) {
            HttpResult result = post(model, key, body.toString());
            if (result.code == 404) {
                lastError = "Gemini model is unavailable.";
                continue;
            }
            if (result.code == 400 || result.code == 401 || result.code == 403) {
                return error("bad_key", "Gemini rejected the saved key. Enter it again.");
            }
            if (result.code == 429) {
                return error("rate_limit", "Gemini asked to wait, then try again.");
            }
            if (result.code != 200 || result.body == null) {
                lastError = "Gemini did not answer.";
                continue;
            }
            String text = extractText(result.body);
            if (text.isEmpty()) {
                lastError = "Gemini returned an empty answer.";
                continue;
            }
            try {
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("text", text);
                if (request.has("id")) {
                    ok.put("id", request.optString("id", ""));
                }
                return ok.toString();
            } catch (Exception ex) {
                return error("failed", "Could not read the Gemini answer.");
            }
        }
        return error("failed", lastError);
    }

    private static JSONObject geminiBody(JSONObject request) throws Exception {
        JSONObject body = new JSONObject();
        String system = request.optString("system", "").trim();
        if (!system.isEmpty()) {
            JSONObject instruction = new JSONObject();
            JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("text", system));
            instruction.put("parts", parts);
            body.put("systemInstruction", instruction);
        }
        JSONArray contents = new JSONArray();
        JSONArray turns = request.optJSONArray("contents");
        if (turns != null) {
            for (int i = 0; i < turns.length(); i++) {
                JSONObject turn = turns.optJSONObject(i);
                if (turn == null) {
                    continue;
                }
                String role = turn.optString("role", "user");
                if (!"model".equals(role)) {
                    role = "user";
                }
                String text = turn.optString("text", "").trim();
                if (text.isEmpty()) {
                    continue;
                }
                JSONObject content = new JSONObject();
                content.put("role", role);
                JSONArray parts = new JSONArray();
                parts.put(new JSONObject().put("text", text));
                content.put("parts", parts);
                contents.put(content);
            }
        }
        if (contents.length() == 0) {
            throw new IllegalArgumentException("empty");
        }
        body.put("contents", contents);
        JSONObject generation = new JSONObject();
        generation.put("temperature", 0.2);
        generation.put("maxOutputTokens", 1024);
        generation.put("responseMimeType", "application/json");
        body.put("generationConfig", generation);
        return body;
    }

    private static String extractText(String raw) {
        try {
            JSONObject parsed = new JSONObject(raw);
            JSONArray candidates = parsed.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return "";
            }
            JSONObject content = candidates.optJSONObject(0).optJSONObject("content");
            if (content == null) {
                return "";
            }
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null) {
                return "";
            }
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) {
                    continue;
                }
                String piece = part.optString("text", "");
                if (!piece.isEmpty()) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(piece);
                }
            }
            return text.toString().trim();
        } catch (Exception ex) {
            return "";
        }
    }

    private static HttpResult post(String model, String key, String body) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/"
                    + model + ":generateContent");
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(25000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("x-goog-api-key", key);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String response = readLimited(stream);
            return new HttpResult(code, response);
        } catch (Exception ex) {
            Log.w(TAG, "Gemini request failed");
            return new HttpResult(0, null);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readLimited(InputStream stream) throws Exception {
        if (stream == null) {
            return "";
        }
        try (InputStream input = stream) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            int total = 0;
            while ((read = input.read(chunk)) != -1) {
                total += read;
                if (total > RESPONSE_MAX) {
                    return "";
                }
                buffer.write(chunk, 0, read);
            }
            return buffer.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String error(String reason, String message) {
        try {
            JSONObject result = new JSONObject();
            result.put("ok", false);
            result.put("reason", reason);
            result.put("error", message);
            return result.toString();
        } catch (Exception ex) {
            return "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Gemini did not answer.\"}";
        }
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }
}
