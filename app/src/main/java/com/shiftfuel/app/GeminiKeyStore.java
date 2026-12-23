package com.shiftfuel.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Gemini API key, encrypted with Android Keystore. The plaintext never goes
 * into logs, HTML, or a JavaScript return value.
 */
final class GeminiKeyStore {

    private static final String PREFS = "shiftfuel_gemini";
    private static final String KEY_BLOB = "blob";
    private static final String KEY_IV = "iv";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "shiftfuel-gemini";
    private static final int GCM_TAG_BITS = 128;
    private static final int KEY_MAX = 256;

    private final SharedPreferences prefs;

    GeminiKeyStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    synchronized boolean present() {
        if (!prefs.contains(KEY_BLOB) || !prefs.contains(KEY_IV)) {
            return false;
        }
        return !read().isEmpty();
    }

    synchronized void save(String key) {
        String trimmed = key == null ? "" : key.trim();
        if (trimmed.isEmpty() || trimmed.length() > KEY_MAX) {
            throw new IllegalArgumentException("Enter a valid Gemini key.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F) {
                throw new IllegalArgumentException("Gemini keys cannot contain spaces or line breaks.");
            }
        }
        try {
            encryptAndStore(trimmed, false);
        } catch (Exception first) {
            try {
                // Recover cleanly if the Keystore alias was invalidated by a device lock change.
                encryptAndStore(trimmed, true);
            } catch (Exception second) {
                throw new IllegalStateException("Could not save the Gemini key.");
            }
        }
    }

    private void encryptAndStore(String trimmed, boolean recreateKey) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(recreateKey));
        byte[] encrypted = cipher.doFinal(trimmed.getBytes(StandardCharsets.UTF_8));
        prefs.edit()
                .putString(KEY_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString(KEY_BLOB, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .apply();
    }

    synchronized void clear() {
        prefs.edit().remove(KEY_BLOB).remove(KEY_IV).apply();
    }

    /** Used only by the native Gemini client. Never returned through the bridge. */
    synchronized String read() {
        String blob = prefs.getString(KEY_BLOB, "");
        String iv = prefs.getString(KEY_IV, "");
        if (blob.isEmpty() || iv.isEmpty()) {
            return "";
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    secretKey(false),
                    new GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP))
            );
            byte[] plain = cipher.doFinal(Base64.decode(blob, Base64.NO_WRAP));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // Clear unreadable ciphertexts so the UI accurately prompts for re-entry.
            clear();
            return "";
        }
    }

    private SecretKey secretKey(boolean recreate) throws Exception {
        KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
        store.load(null);
        if (recreate && store.containsAlias(ALIAS)) {
            store.deleteEntry(ALIAS);
        }
        if (!recreate && store.containsAlias(ALIAS)) {
            KeyStore.Entry entry = store.getEntry(ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                SecretKey existing = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                if (existing != null) {
                    return existing;
                }
            }
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
