/*
 * VlaChati Supabase foundation.
 *
 * The publishable key is intended for use in mobile clients. Never place a
 * Supabase secret/service-role key in this application.
 */
package org.telegram.messenger;

import android.net.Uri;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Minimal Supabase Auth + PostgREST transport for the VlaChati migration.
 *
 * This class deliberately does not call Telegram's MTProto stack. Existing
 * Telegram screens are not switched over until their data flows are migrated.
 */
public final class VlaSupabaseClient {

    public static final String PROJECT_URL = "https://dcbktdqopxxmsiwnnagx.supabase.co";
    public static final String PUBLISHABLE_KEY = "sb_publishable__-dZ-kdJPhyEzTD-zbRpew_9X6Tx7JD";

    private static final String AUTH_PATH = "/auth/v1/";
    private static final String REST_PATH = "/rest/v1/";
    private static final String PREFS = "vlachati_supabase_session";
    private static final String SESSION_KEY = "encrypted_session";
    private static final String KEY_ALIAS = "vlachati_supabase_session_key";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 20000;

    private static final ExecutorService IO = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private VlaSupabaseClient() {
    }

    public interface Callback<T> {
        void onComplete(Result<T> result);
    }

    public static final class Result<T> {
        public final boolean success;
        public final T data;
        public final String error;
        public final int statusCode;

        private Result(boolean success, T data, String error, int statusCode) {
            this.success = success;
            this.data = data;
            this.error = error;
            this.statusCode = statusCode;
        }

        static <T> Result<T> ok(T data, int statusCode) {
            return new Result<>(true, data, null, statusCode);
        }

        static <T> Result<T> fail(String error, int statusCode) {
            return new Result<>(false, null, error, statusCode);
        }
    }

    public static final class Session {
        public final String accessToken;
        public final String refreshToken;
        public final String userId;
        public final String email;
        public final long expiresIn;

        Session(String accessToken, String refreshToken, String userId, String email, long expiresIn) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.userId = userId;
            this.email = email;
            this.expiresIn = expiresIn;
        }

        JSONObject toJson() throws Exception {
            JSONObject json = new JSONObject();
            json.put("access_token", accessToken);
            json.put("refresh_token", refreshToken);
            json.put("user_id", userId);
            json.put("email", email);
            json.put("expires_in", expiresIn);
            return json;
        }

        static Session fromJson(JSONObject json) {
            return new Session(
                    json.optString("access_token", ""),
                    json.optString("refresh_token", ""),
                    json.optString("user_id", ""),
                    json.optString("email", ""),
                    json.optLong("expires_in", 0)
            );
        }
    }

    /**
     * Create a Supabase anonymous session. No phone, email, password or OTP is
     * sent; Supabase creates a stable guest user id for this installation.
     * Anonymous sign-ins must be enabled in the Supabase project.
     */
    public static void signInAnonymously(Context context, Callback<Session> callback) {
        JSONObject body = new JSONObject();
        try {
            body.put("data", new JSONObject());
        } catch (Exception e) {
            deliver(callback, Result.<Session>fail(e.getMessage(), 0));
            return;
        }
        authRequest(context, "signup", body, true, callback);
    }

    /** Create an account. If email confirmation is enabled, success may not include a session. */
    public static void signUp(Context context, String email, String password, Callback<Session> callback) {
        JSONObject body = new JSONObject();
        try {
            body.put("email", email == null ? "" : email.trim());
            body.put("password", password == null ? "" : password);
        } catch (Exception e) {
            deliver(callback, Result.<Session>fail(e.getMessage(), 0));
            return;
        }
        authRequest(context, "signup", body, false, callback);
    }

    /** Sign in with email and password. */
    public static void signIn(Context context, String email, String password, Callback<Session> callback) {
        JSONObject body = new JSONObject();
        try {
            body.put("email", email == null ? "" : email.trim());
            body.put("password", password == null ? "" : password);
        } catch (Exception e) {
            deliver(callback, Result.<Session>fail(e.getMessage(), 0));
            return;
        }
        authRequest(context, "token?grant_type=password", body, true, callback);
    }

    /** Restore the encrypted session saved on this device. */
    public static Result<Session> restoreSession(Context context) {
        try {
            String encrypted = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(SESSION_KEY, null);
            if (encrypted == null || encrypted.isEmpty()) {
                return Result.fail("No saved session.", 0);
            }
            byte[] packed = Base64.decode(encrypted, Base64.NO_WRAP);
            if (packed.length <= 12) {
                clearSession(context);
                return Result.fail("Saved session is invalid.", 0);
            }
            byte[] iv = new byte[12];
            System.arraycopy(packed, 0, iv, 0, iv.length);
            byte[] ciphertext = new byte[packed.length - iv.length];
            System.arraycopy(packed, iv.length, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            String json = new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
            Session session = Session.fromJson(new JSONObject(json));
            if (session.accessToken.isEmpty() || session.refreshToken.isEmpty()) {
                clearSession(context);
                return Result.fail("Saved session is incomplete.", 0);
            }
            return Result.ok(session, 200);
        } catch (Exception e) {
            clearSession(context);
            return Result.fail("Could not restore the saved session: " + safeMessage(e), 0);
        }
    }

    /** Refresh the access token using Supabase Auth. */
    public static void refreshSession(Context context, Callback<Session> callback) {
        Result<Session> saved = restoreSession(context);
        if (!saved.success) {
            deliver(callback, Result.<Session>fail(saved.error, saved.statusCode));
            return;
        }
        JSONObject body = new JSONObject();
        try {
            body.put("refresh_token", saved.data.refreshToken);
        } catch (Exception e) {
            deliver(callback, Result.<Session>fail(e.getMessage(), 0));
            return;
        }
        authRequest(context, "token?grant_type=refresh_token", body, true, callback);
    }

    /** Sign out remotely, then erase the local encrypted session. */
    public static void signOut(Context context, Callback<Boolean> callback) {
        Result<Session> saved = restoreSession(context);
        if (!saved.success) {
            clearSession(context);
            deliver(callback, Result.ok(Boolean.TRUE, 200));
            return;
        }
        IO.execute(() -> {
            Result<JSONObject> response = executeJson(
                    AUTH_PATH + "logout", "POST", new JSONObject(), saved.data.accessToken, true);
            clearSession(context);
            deliver(callback, response.success
                    ? Result.ok(Boolean.TRUE, response.statusCode)
                    : Result.<Boolean>fail(response.error, response.statusCode));
        });
    }

    /**
     * Make a PostgREST request. The resource is a path relative to /rest/v1/,
     * for example: "profiles?select=id,username".
     */
    public static void requestRest(
            String resource,
            String method,
            JSONObject body,
            Session session,
            Callback<String> callback
    ) {
        if (session == null || session.accessToken.isEmpty()) {
            deliver(callback, Result.<String>fail("Sign in is required.", 401));
            return;
        }
        IO.execute(() -> {
            Result<String> result = executeRaw(
                    REST_PATH + resource, method, body, session.accessToken);
            deliver(callback, result);
        });
    }


    /** Upload a private object using the current user's JWT and Storage RLS policies. */
    public static void uploadStorageObject(String bucket, String objectPath, byte[] bytes,
            String contentType, Session session, Callback<String> callback) {
        if (session == null || session.accessToken.isEmpty()) {
            deliver(callback, Result.<String>fail("Sign in is required.", 401));
            return;
        }
        if (bucket == null || bucket.isEmpty() || objectPath == null || objectPath.isEmpty()
                || bytes == null || bytes.length == 0) {
            deliver(callback, Result.<String>fail("File data is missing.", 400));
            return;
        }
        IO.execute(() -> {
            String endpoint = "/storage/v1/object/" + Uri.encode(bucket) + "/"
                    + Uri.encode(objectPath, "/");
            HttpURLConnection connection = null;
            try {
                URL url = new URL(PROJECT_URL + endpoint);
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(60000);
                connection.setDoOutput(true);
                connection.setRequestProperty("apikey", PUBLISHABLE_KEY);
                connection.setRequestProperty("Authorization", "Bearer " + session.accessToken);
                connection.setRequestProperty("Content-Type",
                        contentType == null || contentType.isEmpty()
                                ? "application/octet-stream" : contentType);
                connection.setRequestProperty("x-upsert", "false");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
                int status = connection.getResponseCode();
                InputStream stream = status >= 200 && status < 300
                        ? connection.getInputStream() : connection.getErrorStream();
                String response = readAll(stream);
                Result<String> result = status >= 200 && status < 300
                        ? Result.ok(response, status)
                        : Result.<String>fail("Storage upload failed (" + status + "): " + response, status);
                deliver(callback, result);
            } catch (Exception e) {
                deliver(callback, Result.<String>fail(safeMessage(e), 0));
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    /** Delete a private Storage object during rollback after a failed attachment save. */
    public static void deleteStorageObject(String bucket, String objectPath,
            Session session, Callback<Boolean> callback) {
        if (session == null || session.accessToken.isEmpty()) {
            deliver(callback, Result.<Boolean>fail("Sign in is required.", 401));
            return;
        }
        if (bucket == null || bucket.isEmpty() || objectPath == null || objectPath.isEmpty()) {
            deliver(callback, Result.<Boolean>fail("Storage object path is missing.", 400));
            return;
        }
        String endpoint = "/storage/v1/object/" + Uri.encode(bucket) + "/"
                + Uri.encode(objectPath, "/");
        IO.execute(() -> {
            Result<String> response = executeRaw(endpoint, "DELETE", null, session.accessToken);
            deliver(callback, response.success
                    ? Result.ok(Boolean.TRUE, response.statusCode)
                    : Result.<Boolean>fail(response.error, response.statusCode));
        });
    }

    /** Create a short-lived URL for reading a private Storage object. */
    public static void createSignedStorageUrl(String bucket, String objectPath, int expiresInSeconds,
            Session session, Callback<String> callback) {
        if (session == null || session.accessToken.isEmpty()) {
            deliver(callback, Result.<String>fail("Sign in is required.", 401));
            return;
        }
        JSONObject body = new JSONObject();
        try { body.put("expiresIn", Math.max(60, Math.min(expiresInSeconds, 86400))); }
        catch (Exception e) {
            deliver(callback, Result.<String>fail("Could not prepare signed URL request.", 0));
            return;
        }
        String endpoint = "/storage/v1/object/sign/" + Uri.encode(bucket) + "/"
                + Uri.encode(objectPath, "/");
        IO.execute(() -> {
            Result<String> response = executeRaw(endpoint, "POST", body, session.accessToken);
            if (!response.success) {
                deliver(callback, Result.<String>fail(response.error, response.statusCode));
                return;
            }
            try {
                JSONObject json = new JSONObject(response.data);
                String signed = json.optString("signedURL", "");
                if (signed.isEmpty()) {
                    deliver(callback, Result.<String>fail("Storage returned no signed URL.", response.statusCode));
                } else {
                    deliver(callback, Result.ok(signed.startsWith("http")
                            ? signed : PROJECT_URL + (signed.startsWith("/") ? signed : "/" + signed),
                            response.statusCode));
                }
            } catch (Exception e) {
                deliver(callback, Result.<String>fail("Invalid signed URL response.", response.statusCode));
            }
        });
    }

    /**
     * Save the onboarding profile for the current anonymous Supabase user.
     * Phone numbers are stored in private_profiles and are private by default.
     * The caller must pass an E.164 number such as +491234567890.
     */
    public static void saveOnboardingProfile(
            String displayName,
            String bio,
            String phoneE164,
            Session session,
            Callback<Boolean> callback
    ) {
        if (session == null || session.userId.isEmpty()) {
            deliver(callback, Result.<Boolean>fail("Guest session is missing.", 401));
            return;
        }
        String cleanName = displayName == null ? "" : displayName.trim();
        String cleanBio = bio == null ? "" : bio.trim();
        String cleanPhone = phoneE164 == null ? "" : phoneE164.trim();
        if (cleanName.isEmpty() || cleanName.length() > 50) {
            deliver(callback, Result.<Boolean>fail("Display name must be between 1 and 50 characters.", 400));
            return;
        }
        if (!cleanPhone.matches("^\\+[1-9][0-9]{7,14}$")) {
            deliver(callback, Result.<Boolean>fail("Enter a valid international phone number.", 400));
            return;
        }

        // A random suffix avoids collisions without exposing the phone as a username.
        String suffix = session.userId.replace("-", "");
        String username = "vc_" + suffix.substring(0, Math.min(20, suffix.length())).toLowerCase();
        JSONObject profile = new JSONObject();
        try {
            profile.put("id", session.userId);
            profile.put("username", username);
            profile.put("display_name", cleanName);
            profile.put("bio", cleanBio);
        } catch (Exception e) {
            deliver(callback, Result.<Boolean>fail(e.getMessage(), 0));
            return;
        }

        requestRest("profiles?on_conflict=id", "POST", profile, session, profileResult -> {
            if (!profileResult.success) {
                deliver(callback, Result.<Boolean>fail(profileResult.error, profileResult.statusCode));
                return;
            }
            JSONObject privateProfile = new JSONObject();
            try {
                privateProfile.put("user_id", session.userId);
                privateProfile.put("phone_e164", cleanPhone);
                privateProfile.put("phone_visibility", "private");
            } catch (Exception e) {
                deliver(callback, Result.<Boolean>fail(e.getMessage(), 0));
                return;
            }
            requestRest("private_profiles?on_conflict=user_id", "POST",
                    privateProfile, session, phoneResult -> {
                        if (phoneResult.success) {
                            deliver(callback, Result.ok(Boolean.TRUE, phoneResult.statusCode));
                        } else {
                            deliver(callback, Result.<Boolean>fail(phoneResult.error, phoneResult.statusCode));
                        }
                    });
        });
    }

    private static void authRequest(
            Context context,
            String endpoint,
            JSONObject body,
            boolean expectSession,
            Callback<Session> callback
    ) {
        IO.execute(() -> {
            Result<JSONObject> response = executeJson(
                    AUTH_PATH + endpoint, "POST", body, null, false);
            if (!response.success) {
                deliver(callback, Result.<Session>fail(response.error, response.statusCode));
                return;
            }
            JSONObject json = response.data;
            String access = json.optString("access_token", "");
            String refresh = json.optString("refresh_token", "");
            JSONObject user = json.optJSONObject("user");
            String userId = user == null ? "" : user.optString("id", "");
            String userEmail = user == null ? "" : user.optString("email", "");
            if (access.isEmpty() || refresh.isEmpty()) {
                if (expectSession) {
                    deliver(callback, Result.<Session>fail(
                            "Supabase did not return a session. Check email confirmation and account settings.",
                            response.statusCode));
                } else {
                    deliver(callback, Result.<Session>ok(null, response.statusCode));
                }
                return;
            }
            Session session = new Session(access, refresh, userId, userEmail,
                    json.optLong("expires_in", 0));
            try {
                saveSession(context, session);
                deliver(callback, Result.ok(session, response.statusCode));
            } catch (Exception e) {
                deliver(callback, Result.<Session>fail(
                        "Session received but could not be saved securely: " + safeMessage(e), 0));
            }
        });
    }

    private static Result<JSONObject> executeJson(
            String endpoint,
            String method,
            JSONObject body,
            String accessToken,
            boolean authenticated
    ) {
        Result<String> raw = executeRaw(endpoint, method, body, accessToken);
        if (!raw.success) {
            return Result.fail(raw.error, raw.statusCode);
        }
        try {
            JSONObject json = raw.data == null || raw.data.isEmpty()
                    ? new JSONObject() : new JSONObject(raw.data);
            return Result.ok(json, raw.statusCode);
        } catch (Exception e) {
            return Result.fail("Supabase returned an unexpected response.", raw.statusCode);
        }
    }

    private static Result<String> executeRaw(
            String endpoint,
            String method,
            JSONObject body,
            String accessToken
    ) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(PROJECT_URL + endpoint);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestProperty("apikey", PUBLISHABLE_KEY);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (endpoint.startsWith(REST_PATH)) {
                connection.setRequestProperty("Prefer", endpoint.contains("on_conflict=")\n                        ? "resolution=merge-duplicates,return=representation"\n                        : "return=representation");
            }
            connection.setRequestProperty("Authorization",
                    "Bearer " + (accessToken == null || accessToken.isEmpty()
                            ? PUBLISHABLE_KEY : accessToken));
            if (body != null && !"GET".equalsIgnoreCase(method) && !"DELETE".equalsIgnoreCase(method)) {
                connection.setDoOutput(true);
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            String responseText = readAll(stream);
            if (status >= 200 && status < 300) {
                return Result.ok(responseText, status);
            }
            String message = "Supabase request failed.";
            try {
                JSONObject errorJson = new JSONObject(responseText);
                message = errorJson.optString("msg",
                        errorJson.optString("message", errorJson.optString("error_description",
                                errorJson.optString("error", message))));
            } catch (Exception ignored) {
                if (!responseText.isEmpty()) {
                    message = responseText;
                }
            }
            return Result.fail(message, status);
        } catch (Exception e) {
            return Result.fail(safeMessage(e), 0);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readAll(InputStream input) throws Exception {
        if (input == null) {
            return "";
        }
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toString("UTF-8");
        }
    }

    private static void saveSession(Context context, Session session) throws Exception {
        byte[] plain = session.toJson().toString().getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(plain);
        byte[] packed = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, packed, 0, iv.length);
        System.arraycopy(encrypted, 0, packed, iv.length, encrypted.length);
        String encoded = Base64.encodeToString(packed, Base64.NO_WRAP);
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(SESSION_KEY, encoded).apply();
    }

    private static void clearSession(Context context) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(SESSION_KEY).apply();
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        Key existing = keyStore.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) {
            return (SecretKey) existing;
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private static String safeMessage(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.trim().isEmpty()
                ? "Network or encryption error." : message;
    }

    private static <T> void deliver(Callback<T> callback, Result<T> result) {
        if (callback != null) {
            MAIN.post(() -> callback.onComplete(result));
        }
    }
}
