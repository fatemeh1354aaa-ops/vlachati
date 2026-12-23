/*
 * Supabase messaging data layer for VlaChati.
 *
 * Text rows live in public.messages. Binary media lives in the private
 * "chat-media" Storage bucket; public.message_attachments stores metadata.
 * Callers must pass a Supabase chat UUID and an authenticated Supabase session.
 */
package org.telegram.messenger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

public final class VlaSupabaseMessaging {
    public static final String MEDIA_BUCKET = "chat-media";
    private static final int SIGNED_URL_SECONDS = 900;

    private VlaSupabaseMessaging() { }

    public interface Callback<T> {
        void onComplete(VlaSupabaseClient.Result<T> result);
    }


    /**
     * Mirror an outgoing plain-text message to Supabase when this Telegram
     * dialog already has a verified per-user UUID mapping. Telegram's existing
     * send path remains intact during the staged migration.
     */
    public static void mirrorOutgoingText(long telegramDialogId, String text) {
        if (text == null || text.trim().isEmpty()) return;
        android.content.Context context = ApplicationLoader.applicationContext;
        if (context == null) return;
        VlaSupabaseClient.Result<VlaSupabaseClient.Session> restored =
                VlaSupabaseClient.restoreSession(context);
        if (!restored.success || restored.data == null) return;

        VlaSupabaseChatIdMapper.resolve(telegramDialogId, restored.data, mapping -> {
            if (!mapping.success || mapping.data == null) return;
            sendText(mapping.data, text, null, restored.data, result -> {
                // Supabase mirroring is best-effort; do not interrupt Telegram's
                // established local/MTProto send flow if migration is incomplete.
            });
        });
    }

    /** Send a text message to a Supabase chat. */
    public static void sendText(String chatId, String text, String replyToId,
            VlaSupabaseClient.Session session, Callback<JSONObject> callback) {
        if (!isUuid(chatId) || text == null || text.trim().isEmpty()) {
            fail(callback, "A valid chat and non-empty message are required.", 400);
            return;
        }
        if (session == null || session.userId == null || session.userId.isEmpty()) {
            fail(callback, "Sign in to Supabase before sending messages.", 401);
            return;
        }
        try {
            JSONObject row = new JSONObject();
            row.put("chat_id", chatId);
            row.put("sender_id", session.userId);
            row.put("body", text);
            row.put("message_type", "text");
            if (isUuid(replyToId)) row.put("reply_to_id", replyToId);
            VlaSupabaseClient.requestRest("messages?select=*", "POST", row, session, result -> {
                if (!result.success) {
                    fail(callback, result.error, result.statusCode);
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() == 0) {
                        fail(callback, "Supabase did not return the saved message.", result.statusCode);
                    } else {
                        ok(callback, rows.getJSONObject(0), result.statusCode);
                    }
                } catch (Exception e) {
                    fail(callback, "Invalid message response from Supabase.", result.statusCode);
                }
            });
        } catch (Exception e) {
            fail(callback, "Could not prepare the message.", 0);
        }
    }

    /** Load the newest messages from a Supabase chat. */
    public static void loadMessages(String chatId, int limit,
            VlaSupabaseClient.Session session, Callback<JSONArray> callback) {
        if (!isUuid(chatId)) {
            fail(callback, "A valid Supabase chat ID is required.", 400);
            return;
        }
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String resource = "messages?select=*&chat_id=eq." + chatId
                + "&deleted_for_everyone_at=is.null&order=created_at.desc&limit=" + safeLimit;
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                fail(callback, result.error, result.statusCode);
                return;
            }
            try {
                ok(callback, new JSONArray(result.data), result.statusCode);
            } catch (Exception e) {
                fail(callback, "Invalid message list from Supabase.", result.statusCode);
            }
        });
    }

    /**
     * Upload media for an already-created message. The path starts with the
     * Supabase chat UUID so Storage RLS can verify chat membership.
     */
    public static void uploadMedia(String chatId, String messageId, byte[] bytes,
            String fileName, String mimeType, String mediaType,
            VlaSupabaseClient.Session session, Callback<JSONObject> callback) {
        if (!isUuid(chatId) || !isUuid(messageId) || bytes == null || bytes.length == 0) {
            fail(callback, "Chat, message, or media data is missing.", 400);
            return;
        }
        if (!("image".equals(mediaType) || "video".equals(mediaType)
                || "audio".equals(mediaType) || "file".equals(mediaType))) {
            fail(callback, "Unsupported media type.", 400);
            return;
        }
        if (bytes.length > 50 * 1024 * 1024) {
            fail(callback, "Media exceeds the 50 MB upload limit.", 413);
            return;
        }
        String safeName = sanitizeFileName(fileName);
        String objectPath = chatId + "/" + session.userId + "/"
                + UUID.randomUUID().toString() + "_" + safeName;
        VlaSupabaseClient.uploadStorageObject(MEDIA_BUCKET, objectPath, bytes, mimeType, session, upload -> {
            if (!upload.success) {
                fail(callback, upload.error, upload.statusCode);
                return;
            }
            try {
                JSONObject attachment = new JSONObject();
                attachment.put("message_id", messageId);
                attachment.put("chat_id", chatId);
                attachment.put("uploaded_by", session.userId);
                attachment.put("bucket_id", MEDIA_BUCKET);
                attachment.put("object_path", objectPath);
                attachment.put("media_type", mediaType);
                attachment.put("mime_type", mimeType == null ? JSONObject.NULL : mimeType);
                attachment.put("file_name", safeName);
                attachment.put("file_size", bytes.length);
                VlaSupabaseClient.requestRest("message_attachments?select=*", "POST",
                        attachment, session, saved -> {
                            if (!saved.success) {
                                fail(callback, "Media uploaded, but its message attachment record failed: "
                                        + saved.error, saved.statusCode);
                                return;
                            }
                            try {
                                JSONArray rows = new JSONArray(saved.data);
                                if (rows.length() == 0) {
                                    fail(callback, "Attachment metadata was not returned.", saved.statusCode);
                                } else {
                                    ok(callback, rows.getJSONObject(0), saved.statusCode);
                                }
                            } catch (Exception e) {
                                fail(callback, "Invalid attachment response.", saved.statusCode);
                            }
                        });
            } catch (Exception e) {
                fail(callback, "Could not save media metadata.", 0);
            }
        });
    }

    /** Resolve a private media object to a short-lived download URL. */
    public static void getMediaUrl(String objectPath, VlaSupabaseClient.Session session,
            Callback<String> callback) {
        if (objectPath == null || objectPath.isEmpty()) {
            fail(callback, "Media path is missing.", 400);
            return;
        }
        VlaSupabaseClient.createSignedStorageUrl(MEDIA_BUCKET, objectPath,
                SIGNED_URL_SECONDS, session, result -> {
                    if (result.success) ok(callback, result.data, result.statusCode);
                    else fail(callback, result.error, result.statusCode);
                });
    }

    private static boolean isUuid(String value) {
        if (value == null) return false;
        try { UUID.fromString(value); return true; }
        catch (Exception ignored) { return false; }
    }

    private static String sanitizeFileName(String value) {
        String name = value == null ? "media" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty()) name = "media";
        return name.length() > 100 ? name.substring(name.length() - 100) : name;
    }

    private static <T> void ok(Callback<T> callback, T data, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.ok(data, status));
    }

    private static <T> void fail(Callback<T> callback, String error, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.fail(error, status));
    }
}
