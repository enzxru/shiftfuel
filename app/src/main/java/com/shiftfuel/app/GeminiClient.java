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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Calls Gemini with the on-device key. The key is sent as a header and is
 * never written to logs or returned to the page.
 */
final class GeminiClient {

    private static final String TAG = "ShiftFuel";
    private static final String API_BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
    private static final String[] MODELS = {
            "gemini-helium"
    };
    private static final int PAYLOAD_MAX = 80_000;
    private static final int RESPONSE_MAX = 250_000;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 35_000;

    private GeminiClient() {
    }

    static String ask(GeminiKeyStore keys, String requestJson) {
        String requestId = "";
        if (requestJson != null && requestJson.length() <= PAYLOAD_MAX) {
            try {
                requestId = new JSONObject(requestJson).optString("id", "");
            } catch (Exception ignored) {
                // Handled below with a clean bad_request error.
            }
        }
        String key = keys == null ? "" : keys.read();
        if (key.isEmpty()) {
            return error("missing_key", "Add your Gemini key to use chat.", requestId);
        }
        if (requestJson == null || requestJson.length() > PAYLOAD_MAX) {
            return error("bad_request", "That chat message is too long.", requestId);
        }
        JSONObject request;
        try {
            request = new JSONObject(requestJson);
            requestId = request.optString("id", "");
        } catch (Exception ex) {
            return error("bad_request", "Could not read that chat message.", requestId);
        }
        JSONObject body;
        try {
            body = geminiBody(request);
        } catch (Exception ex) {
            return error("bad_request", "Could not build the Gemini request.", requestId);
        }

        String lastReason = "failed";
        String lastError = "Gemini did not answer.";
        for (String model : MODELS) {
            HttpResult result = post(model, key, body.toString());
            if (result.code == 0) {
                return error("offline", "Could not reach Gemini. Check your connection and try again.", requestId);
            }
            if (result.code == 401 || result.code == 403 || (result.code == 400 && isKeyError(result.body))) {
                return error("bad_key", "Gemini rejected the saved key. Check it and save it again.", requestId);
            }
            if (result.code == 400) {
                String apiMsg = extractErrorMessage(result.body);
                return error(
                        "bad_request",
                        apiMsg.isEmpty() ? "Gemini could not process that request." : apiMsg,
                        requestId
                );
            }
            if (result.code == 404) {
                lastReason = "unavailable";
                lastError = "Gemini model is unavailable right now.";
                continue;
            }
            if (result.code == 429) {
                lastReason = "rate_limit";
                lastError = "Gemini rate limit reached. Wait a moment, then try again.";
                continue;
            }
            if (result.code >= 500) {
                lastReason = "unavailable";
                lastError = "Gemini is temporarily busy. Try again in a moment.";
                continue;
            }
            if (result.code != 200 || result.body == null) {
                lastReason = "failed";
                lastError = "Gemini did not answer (HTTP " + result.code + ").";
                continue;
            }
            ExtractedAnswer extracted = extractAnswer(result.body);
            if (!extracted.text.isEmpty()) {
                try {
                    JSONObject ok = new JSONObject();
                    ok.put("ok", true);
                    ok.put("text", extracted.text);
                    ok.put("model", model);
                    if (!requestId.isEmpty()) {
                        ok.put("id", requestId);
                    }
                    return ok.toString();
                } catch (Exception ex) {
                    return error("failed", "Could not read the Gemini answer.", requestId);
                }
            }
            lastReason = "empty";
            lastError = extracted.issue.isEmpty() ? "Gemini returned an empty answer." : extracted.issue;
        }
        return error(lastReason, lastError, requestId);
    }

    /** Lightweight key check against the models endpoint (consumes zero tokens). */
    static String testKey(GeminiKeyStore keys) {
        String key = keys == null ? "" : keys.read();
        if (key.isEmpty()) {
            return error("missing_key", "No Gemini key is saved on this phone.", "");
        }
        HttpResult result = get(MODELS[0], key);
        if (result.code == 0) {
            return error("offline", "Could not reach Gemini. Check your connection.", "");
        }
        if (result.code == 401 || result.code == 403 || (result.code == 400 && isKeyError(result.body))) {
            return error("bad_key", "Gemini rejected this key. Double-check it in Google AI Studio.", "");
        }
        if (result.code == 429) {
            return error("rate_limit", "Key is valid, but Gemini rate limit is currently active.", "");
        }
        if (result.code == 200 || result.code == 404) {
            try {
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("model", MODELS[0]);
                return ok.toString();
            } catch (Exception ex) {
                return "{\"ok\":true}";
            }
        }
        String apiMsg = extractErrorMessage(result.body);
        return error("failed", apiMsg.isEmpty() ? "Could not verify the Gemini key." : apiMsg, "");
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

        // Normalize turns: drop empty, start with user, merge consecutive same roles,
        // and never end on a model turn (disallowed in Gemini 3.5+).
        List<Turn> normalized = new ArrayList<>();
        JSONArray turns = request.optJSONArray("contents");
        if (turns != null) {
            for (int i = 0; i < turns.length(); i++) {
                JSONObject turn = turns.optJSONObject(i);
                if (turn == null) {
                    continue;
                }
                String role = "model".equals(turn.optString("role", "user")) ? "model" : "user";
                String text = turn.optString("text", "").trim();
                if (text.isEmpty()) {
                    continue;
                }
                if (normalized.isEmpty() && "model".equals(role)) {
                    continue;
                }
                if (!normalized.isEmpty() && normalized.get(normalized.size() - 1).role.equals(role)) {
                    normalized.get(normalized.size() - 1).text += "\n\n" + text;
                } else {
                    normalized.add(new Turn(role, text));
                }
            }
        }
        while (!normalized.isEmpty() && "model".equals(normalized.get(normalized.size() - 1).role)) {
            normalized.remove(normalized.size() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("empty");
        }

        JSONArray contents = new JSONArray();
        for (Turn turn : normalized) {
            JSONObject content = new JSONObject();
            content.put("role", turn.role);
            JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("text", turn.text));
            content.put("parts", parts);
            contents.put(content);
        }
        body.put("contents", contents);

        // Gemini Helium ignores sampling params (temperature/topP/topK), rejects
        // thinkingBudget/penalties/candidateCount with HTTP 400, defaults to HIGH thinking,
        // and counts thinking + output tokens against maxOutputTokens. Explicitly set
        // thinkingLevel "low" for fast mobile chat and keep maxOutputTokens >= 32768.
        JSONObject generation = new JSONObject();
        generation.put("maxOutputTokens", 32768);
        generation.put("responseMimeType", "application/json");
        generation.put("responseSchema", chatResponseSchema());
        JSONObject thinking = new JSONObject();
        thinking.put("thinkingLevel", "low");
        generation.put("thinkingConfig", thinking);
        body.put("generationConfig", generation);
        return body;
    }

    private static JSONObject chatResponseSchema() throws Exception {
        JSONObject itemProps = new JSONObject();
        itemProps.put("name", new JSONObject().put("type", "STRING"));
        itemProps.put("qty", new JSONObject().put("type", "NUMBER"));

        JSONObject itemSchema = new JSONObject();
        itemSchema.put("type", "OBJECT");
        itemSchema.put("properties", itemProps);
        itemSchema.put("required", new JSONArray().put("name").put("qty"));

        JSONObject props = new JSONObject();
        props.put("reply", new JSONObject().put("type", "STRING"));
        props.put("action", new JSONObject()
                .put("type", "STRING")
                .put("enum", new JSONArray().put("answer").put("propose_log").put("need_confirm")));
        props.put("slot", new JSONObject()
                .put("type", "STRING")
                .put("enum", new JSONArray().put("preshift").put("break").put("snack")));
        props.put("items", new JSONObject()
                .put("type", "ARRAY")
                .put("items", itemSchema));

        JSONObject schema = new JSONObject();
        schema.put("type", "OBJECT");
        schema.put("properties", props);
        schema.put("required", new JSONArray().put("reply").put("action"));
        return schema;
    }

    private static ExtractedAnswer extractAnswer(String raw) {
        try {
            JSONObject parsed = new JSONObject(raw);
            JSONObject feedback = parsed.optJSONObject("promptFeedback");
            if (feedback != null) {
                String blocked = feedback.optString("blockReason", "");
                if (!blocked.isEmpty()) {
                    return new ExtractedAnswer("", "Gemini could not answer that prompt (" + blocked + ").");
                }
            }
            JSONArray candidates = parsed.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return new ExtractedAnswer("", "Gemini returned an empty answer.");
            }
            JSONObject first = candidates.optJSONObject(0);
            if (first == null) {
                return new ExtractedAnswer("", "Gemini returned an empty answer.");
            }
            String finishReason = first.optString("finishReason", "");
            JSONObject content = first.optJSONObject("content");
            if (content == null) {
                if (!finishReason.isEmpty() && !"STOP".equals(finishReason)) {
                    return new ExtractedAnswer("", "Gemini stopped early (" + finishReason + "). Try rephrasing.");
                }
                return new ExtractedAnswer("", "Gemini returned an empty answer.");
            }
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null) {
                return new ExtractedAnswer("", "Gemini returned an empty answer.");
            }
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null || part.optBoolean("thought", false)) {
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
            String joined = text.toString().trim();
            if (joined.isEmpty() && "MAX_TOKENS".equals(finishReason)) {
                return new ExtractedAnswer("", "Gemini hit the length limit. Try a shorter question.");
            }
            return new ExtractedAnswer(joined, "");
        } catch (Exception ex) {
            return new ExtractedAnswer("", "Could not read the Gemini answer.");
        }
    }

    private static boolean isKeyError(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) {
            return false;
        }
        String lower = rawBody.toLowerCase(Locale.US);
        return lower.contains("api_key_invalid")
                || lower.contains("api key not valid")
                || lower.contains("api key expired")
                || lower.contains("invalid api key")
                || lower.contains("permission_denied")
                || lower.contains("unauthenticated");
    }

    private static String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) {
            return "";
        }
        try {
            JSONObject root = new JSONObject(rawBody);
            JSONObject err = root.optJSONObject("error");
            if (err == null) {
                return "";
            }
            String msg = err.optString("message", "").trim();
            if (msg.length() > 180) {
                msg = msg.substring(0, 180).trim() + "…";
            }
            return msg;
        } catch (Exception ex) {
            return "";
        }
    }

    private static HttpResult get(String model, String key) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(API_BASE + model);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(12_000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("x-goog-api-key", key);
            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new HttpResult(code, readLimited(stream));
        } catch (Exception ex) {
            Log.w(TAG, "Gemini key check failed");
            return new HttpResult(0, null);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static HttpResult post(String model, String key, String body) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(API_BASE + model + ":generateContent");
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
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

    private static String error(String reason, String message, String requestId) {
        try {
            JSONObject result = new JSONObject();
            result.put("ok", false);
            result.put("reason", reason);
            result.put("error", message);
            if (requestId != null && !requestId.isEmpty()) {
                result.put("id", requestId);
            }
            return result.toString();
        } catch (Exception ex) {
            return "{\"ok\":false,\"reason\":\"failed\",\"error\":\"Gemini did not answer.\"}";
        }
    }

    private static final class Turn {
        final String role;
        String text;

        Turn(String role, String text) {
            this.role = role;
            this.text = text;
        }
    }

    private static final class ExtractedAnswer {
        final String text;
        final String issue;

        ExtractedAnswer(String text, String issue) {
            this.text = text;
            this.issue = issue;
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
