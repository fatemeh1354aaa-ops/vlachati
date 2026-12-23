/*
 * VlaChati chat data access layer.
 *
 * Uses the existing Supabase schema and relies on its RLS policies for
 * authorization. Never trust a user id supplied by a screen; use session.userId.
 */
package org.telegram.messenger;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

/** First Supabase-backed chat operations used during the Telegram-to-VlaChati migration. */
public final class VlaChatRepository {

    private VlaChatRepository() {
    }

    public interface Callback<T> {
        void onComplete(VlaSupabaseClient.Result<T> result);
    }

    /** Load chats in which the current authenticated user is a member. */
    public static void loadChats(
            VlaSupabaseClient.Session session,
            Callback<JSONArray> callback
    ) {
        if (!validSession(session, callback)) {
            return;
        }
        String userId = Uri.encode(session.userId);
        String resource = "chats?select=id,chat_type,title,description,avatar_url,created_at,"
                + "chat_members!inner(user_id,role,joined_at)"
                + "&chat_members.user_id=eq." + userId
                + "&order=created_at.desc";
        VlaSupabaseClient.requestRest(resource, "GET", null, session,
                result -> callback.onComplete(parseArray(result)));
    }

    /** Load a Supabase chat's metadata for group/channel routing and management. */
    public static void loadChatDetails(
            VlaSupabaseClient.Session session, String chatId, Callback<JSONObject> callback
    ) {
        if (!validSession(session, callback)) return;
        if (chatId == null || !chatId.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Invalid chat id.", 400));
            return;
        }
        String resource = "chats?select=id,chat_type,title,description,visibility,created_by,avatar_url,created_at"
                + "&id=eq." + Uri.encode(chatId) + "&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                callback.onComplete(VlaSupabaseClient.Result.fail(result.error, result.statusCode));
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data == null ? "[]" : result.data);
                callback.onComplete(rows.length() == 0
                        ? VlaSupabaseClient.Result.fail("Chat not found or access denied.", 404)
                        : VlaSupabaseClient.Result.ok(rows.getJSONObject(0), result.statusCode));
            } catch (Exception e) {
                callback.onComplete(VlaSupabaseClient.Result.fail("Invalid chat metadata.", 500));
            }
        });
    }

    /** Load the newest messages for a chat. RLS verifies membership on the server. */
    public static void loadMessages(
            VlaSupabaseClient.Session session,
            String chatId,
            int limit,
            Callback<JSONArray> callback
    ) {
        if (!validSession(session, callback)) {
            return;
        }
        if (chatId == null || chatId.trim().isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Chat id is required.", 0));
            return;
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String resource = "messages?select=id,chat_id,sender_id,body,message_type,created_at,"
                + "edited_at,deleted_for_everyone_at,reply_to_id,silent,delivered_at"
                + "&chat_id=eq." + Uri.encode(chatId.trim())
                + "&order=created_at.desc&limit=" + safeLimit;
        VlaSupabaseClient.requestRest(resource, "GET", null, session,
                result -> callback.onComplete(parseArray(result)));
    }

    /** Send a plain-text message as the currently authenticated user. */
    public static void sendTextMessage(
            VlaSupabaseClient.Session session,
            String chatId,
            String text,
            Callback<String> callback
    ) {
        if (session == null || session.accessToken.isEmpty() || session.userId.isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Sign in is required.", 401));
            return;
        }
        if (chatId == null || chatId.trim().isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Chat id is required.", 0));
            return;
        }
        if (text == null || text.trim().isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Message cannot be empty.", 0));
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("chat_id", chatId.trim());
            body.put("sender_id", session.userId);
            body.put("body", text);
            body.put("message_type", "text");
            VlaSupabaseClient.requestRest("messages?select=id", "POST", body, session, result -> {
                if (!result.success) {
                    callback.onComplete(VlaSupabaseClient.Result.fail(result.error, result.statusCode));
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data == null ? "[]" : result.data);
                    if (rows.length() == 0 || rows.getJSONObject(0).optString("id", "").isEmpty()) {
                        callback.onComplete(VlaSupabaseClient.Result.fail(
                                "Supabase did not confirm that the message was saved.", result.statusCode));
                    } else {
                        callback.onComplete(VlaSupabaseClient.Result.ok(
                                rows.getJSONObject(0).optString("id"), result.statusCode));
                    }
                } catch (Exception parseError) {
                    callback.onComplete(VlaSupabaseClient.Result.fail(
                            "Supabase returned an invalid message response.", result.statusCode));
                }
            });
        } catch (Exception e) {
            callback.onComplete(VlaSupabaseClient.Result.fail(
                    e.getMessage() == null ? "Could not prepare message." : e.getMessage(), 0));
        }
    }

    /** Create a private group and add the current user as its owner. */
    public static void createGroup(
            VlaSupabaseClient.Session session,
            String title,
            String description,
            Callback<String> callback
    ) {
        createChatRecord(session, "group", title, description, chatId ->
                addMember(session, chatId, session.userId, "owner", memberResult -> {
                    if (memberResult.success) {
                        callback.onComplete(VlaSupabaseClient.Result.ok(chatId, 201));
                    } else {
                        deleteUnjoinedChat(session, chatId);
                        callback.onComplete(VlaSupabaseClient.Result.fail(
                                memberResult.error, memberResult.statusCode));
                    }
                }), callback);
    }

    /** Create a one-to-one chat; the creator is made owner before the peer is added. */
    public static void createDirectChat(
            VlaSupabaseClient.Session session,
            String peerUserId,
            Callback<String> callback
    ) {
        if (peerUserId == null || peerUserId.trim().isEmpty()
                || peerUserId.trim().equals(session == null ? "" : session.userId)) {
            callback.onComplete(VlaSupabaseClient.Result.fail("A different user is required.", 400));
            return;
        }
        createChatRecord(session, "direct", null, null, chatId ->
                addMember(session, chatId, session.userId, "owner", ownerResult -> {
                    if (!ownerResult.success) {
                        deleteUnjoinedChat(session, chatId);
                        callback.onComplete(VlaSupabaseClient.Result.fail(
                                ownerResult.error, ownerResult.statusCode));
                        return;
                    }
                    addMember(session, chatId, peerUserId.trim(), "member", peerResult -> {
                        if (peerResult.success) {
                            callback.onComplete(VlaSupabaseClient.Result.ok(chatId, 201));
                        } else {
                            deleteUnjoinedChat(session, chatId);
                            callback.onComplete(VlaSupabaseClient.Result.fail(
                                    peerResult.error, peerResult.statusCode));
                        }
                    });
                }), callback);
    }

    /** Add a member to a chat. Supabase RLS verifies that the caller is allowed to do so. */
    public static void addMember(
            VlaSupabaseClient.Session session,
            String chatId,
            String memberUserId,
            String role,
            Callback<Boolean> callback
    ) {
        if (!validSession(session, callback)) return;
        if (chatId == null || chatId.trim().isEmpty()
                || memberUserId == null || memberUserId.trim().isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Chat and member are required.", 400));
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("chat_id", chatId.trim());
            body.put("user_id", memberUserId.trim());
            body.put("role", "owner".equals(role) ? "owner" : "member");
            VlaSupabaseClient.requestRest("chat_members", "POST", body, session, result ->
                    callback.onComplete(result.success
                            ? VlaSupabaseClient.Result.ok(Boolean.TRUE, result.statusCode)
                            : VlaSupabaseClient.Result.fail(result.error, result.statusCode)));
        } catch (Exception e) {
            callback.onComplete(VlaSupabaseClient.Result.fail(
                    e.getMessage() == null ? "Could not prepare chat membership." : e.getMessage(), 0));
        }
    }

    /** Load the current user's public profile from Supabase. */
    public static void loadMyProfile(
            VlaSupabaseClient.Session session,
            Callback<JSONObject> callback
    ) {
        if (!validSession(session, callback)) return;
        String resource = "profiles?select=id,username,display_name,bio,avatar_url"
                + "&id=eq." + Uri.encode(session.userId) + "&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                callback.onComplete(VlaSupabaseClient.Result.fail(result.error, result.statusCode));
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data == null ? "[]" : result.data);
                callback.onComplete(rows.length() == 0
                        ? VlaSupabaseClient.Result.fail("Profile has not been created yet.", 404)
                        : VlaSupabaseClient.Result.ok(rows.getJSONObject(0), result.statusCode));
            } catch (Exception e) {
                callback.onComplete(VlaSupabaseClient.Result.fail(
                        "Supabase returned an invalid profile.", result.statusCode));
            }
        });
    }


    // Match locally-read phone numbers against users who explicitly enabled phone discovery.
    public static void matchPhoneContacts(VlaSupabaseClient.Session s, JSONArray phoneNumbers,
            Callback<JSONArray> cb) {
        if (!validSession(s, cb)) return;
        if (phoneNumbers == null || phoneNumbers.length() == 0 || phoneNumbers.length() > 300) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Contact list must contain 1 to 300 numbers.", 400));
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("p_phone_numbers", phoneNumbers);
            VlaSupabaseClient.requestRest("rpc/match_vlachati_phone_contacts", "POST", body, s,
                    result -> cb.onComplete(parseArray(result)));
        } catch (Exception e) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Could not prepare phone contact lookup.", 0));
        }
    }

    public static void setPhoneDiscoverability(VlaSupabaseClient.Session s, boolean enabled, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        JSONObject update = json("phone_public", enabled,
                "phone_visibility", enabled ? "contacts" : "private",
                "phone_public_consented_at", enabled ? java.time.Instant.now().toString() : JSONObject.NULL);
        String resource = "private_profiles?user_id=eq." + Uri.encode(s.userId);
        VlaSupabaseClient.requestRest(resource, "PATCH", update, s, cb::onComplete);
    }

    // Contacts
    public static void loadContacts(VlaSupabaseClient.Session s, Callback<JSONArray> cb) {
        if (!validSession(s, cb)) return;
        String q = "contacts?select=contact_user_id,created_at&user_id=eq." + Uri.encode(s.userId)
                + "&order=created_at.desc";
        VlaSupabaseClient.requestRest(q, "GET", null, s, r -> cb.onComplete(parseArray(r)));
    }

    public static void addContact(VlaSupabaseClient.Session s, String contactUserId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (contactUserId == null || contactUserId.trim().isEmpty()
                || contactUserId.trim().equals(s.userId)) {
            cb.onComplete(VlaSupabaseClient.Result.fail("A different user is required.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("contacts?on_conflict=user_id,contact_user_id", "POST",
                json("user_id", s.userId, "contact_user_id", contactUserId.trim()), s, cb::onComplete);
    }

    public static void removeContact(VlaSupabaseClient.Session s, String contactUserId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        String q = "contacts?user_id=eq." + Uri.encode(s.userId)
                + "&contact_user_id=eq." + Uri.encode(contactUserId == null ? "" : contactUserId);
        VlaSupabaseClient.requestRest(q, "DELETE", null, s, cb::onComplete);
    }

    // Presence and notifications
    public static void setPresence(VlaSupabaseClient.Session s, boolean online, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        JSONObject row = json("user_id", s.userId, "is_online", online,
                "last_seen_at", java.time.Instant.now().toString());
        VlaSupabaseClient.requestRest("user_presence?on_conflict=user_id", "POST", row, s, cb::onComplete);
    }

    public static void loadNotifications(VlaSupabaseClient.Session s, int limit, Callback<JSONArray> cb) {
        if (!validSession(s, cb)) return;
        String q = "notifications?select=id,notification_type,payload,read_at,created_at"
                + "&user_id=eq." + Uri.encode(s.userId)
                + "&order=created_at.desc&limit=" + Math.max(1, Math.min(limit, 100));
        VlaSupabaseClient.requestRest(q, "GET", null, s, r -> cb.onComplete(parseArray(r)));
    }

    public static void markNotificationRead(VlaSupabaseClient.Session s, String id, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        String q = "notifications?id=eq." + Uri.encode(id == null ? "" : id)
                + "&user_id=eq." + Uri.encode(s.userId);
        VlaSupabaseClient.requestRest(q, "PATCH",
                json("read_at", java.time.Instant.now().toString()), s, cb::onComplete);
    }

    // Audio/video call records and WebRTC signalling transport. Media negotiation itself
    // remains a separate WebRTC client responsibility; Supabase stores call state/signals.
    public static void startCall(VlaSupabaseClient.Session s, String chatId, String type, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (!"audio".equals(type) && !"video".equals(type)) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Call type must be audio or video.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("calls", "POST",
                json("chat_id", chatId, "initiated_by", s.userId, "call_type", type, "status", "ringing"),
                s, cb::onComplete);
    }

    public static void updateCallStatus(VlaSupabaseClient.Session s, String callId, String status, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (!java.util.Arrays.asList("accepted", "rejected", "missed", "ended").contains(status)) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Invalid call status.", 400));
            return;
        }
        JSONObject body = json("status", status);
        if ("ended".equals(status) || "missed".equals(status) || "rejected".equals(status)) {
            try { body.put("ended_at", java.time.Instant.now().toString()); } catch (Exception ignored) { }
        }
        VlaSupabaseClient.requestRest("calls?id=eq." + Uri.encode(callId == null ? "" : callId),
                "PATCH", body, s, cb::onComplete);
    }

    public static void sendCallSignal(VlaSupabaseClient.Session s, String callId, String chatId,
            String recipientId, String signalType, JSONObject payload, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (callId == null || chatId == null || recipientId == null || signalType == null || payload == null) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Call signal fields are required.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("call_signals", "POST",
                json("call_id", callId, "chat_id", chatId, "sender_id", s.userId,
                        "recipient_id", recipientId, "signal_type", signalType, "payload", payload),
                s, cb::onComplete);
    }

    public static void loadCallSignals(VlaSupabaseClient.Session s, String callId, Callback<JSONArray> cb) {
        if (!validSession(s, cb)) return;
        String q = "call_signals?select=id,call_id,sender_id,recipient_id,signal_type,payload,created_at"
                + "&call_id=eq." + Uri.encode(callId == null ? "" : callId)
                + "&recipient_id=eq." + Uri.encode(s.userId) + "&order=created_at.asc";
        VlaSupabaseClient.requestRest(q, "GET", null, s, r -> cb.onComplete(parseArray(r)));
    }

    // Location sharing
    public static void shareLocation(VlaSupabaseClient.Session s, String chatId, double latitude,
            double longitude, double accuracyMeters, String expiresAt, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180
                || expiresAt == null || expiresAt.trim().isEmpty()) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Invalid location or expiry.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("location_shares", "POST",
                json("chat_id", chatId, "user_id", s.userId, "latitude", latitude,
                        "longitude", longitude, "accuracy_m", accuracyMeters, "expires_at", expiresAt),
                s, cb::onComplete);
    }

    public static void stopLocationShare(VlaSupabaseClient.Session s, String shareId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        VlaSupabaseClient.requestRest("location_shares?id=eq." + Uri.encode(shareId == null ? "" : shareId)
                        + "&user_id=eq." + Uri.encode(s.userId),
                "PATCH", json("ended_at", java.time.Instant.now().toString()), s, cb::onComplete);
    }

    // Read receipts and reactions
    public static void markMessageRead(VlaSupabaseClient.Session s, String messageId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        VlaSupabaseClient.requestRest("message_reads?on_conflict=message_id,user_id", "POST",
                json("message_id", messageId, "user_id", s.userId), s, cb::onComplete);
    }

    public static void setMessageReaction(VlaSupabaseClient.Session s, String messageId,
            String reaction, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (reaction == null || reaction.trim().isEmpty()) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Reaction is required.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("message_reactions?on_conflict=message_id,user_id", "POST",
                json("message_id", messageId, "user_id", s.userId, "reaction", reaction.trim()),
                s, cb::onComplete);
    }

    public static void removeMessageReaction(VlaSupabaseClient.Session s, String messageId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        VlaSupabaseClient.requestRest("message_reactions?message_id=eq." + Uri.encode(messageId == null ? "" : messageId)
                        + "&user_id=eq." + Uri.encode(s.userId),
                "DELETE", null, s, cb::onComplete);
    }

    // Account preferences, scheduled messages and chat folders
    public static void saveUserSettings(VlaSupabaseClient.Session s, JSONObject settings, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (settings == null) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Settings are required.", 400));
            return;
        }
        try { settings.put("user_id", s.userId); } catch (Exception e) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Could not prepare settings.", 0));
            return;
        }
        VlaSupabaseClient.requestRest("user_settings?on_conflict=user_id", "POST", settings, s, cb::onComplete);
    }

    public static void loadUserSettings(VlaSupabaseClient.Session s, Callback<JSONObject> cb) {
        if (!validSession(s, cb)) return;
        VlaSupabaseClient.requestRest("user_settings?select=*&user_id=eq." + Uri.encode(s.userId) + "&limit=1",
                "GET", null, s, r -> {
                    if (!r.success) { cb.onComplete(VlaSupabaseClient.Result.fail(r.error, r.statusCode)); return; }
                    try {
                        JSONArray rows = new JSONArray(r.data == null ? "[]" : r.data);
                        cb.onComplete(rows.length() == 0
                                ? VlaSupabaseClient.Result.fail("Settings not found.", 404)
                                : VlaSupabaseClient.Result.ok(rows.getJSONObject(0), r.statusCode));
                    } catch (Exception e) {
                        cb.onComplete(VlaSupabaseClient.Result.fail("Invalid settings response.", r.statusCode));
                    }
                });
    }

    public static void scheduleMessage(VlaSupabaseClient.Session s, String chatId, String body,
            String sendAt, boolean silent, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (body == null || body.trim().isEmpty() || sendAt == null || sendAt.trim().isEmpty()) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Message and send time are required.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("scheduled_messages", "POST",
                json("chat_id", chatId, "sender_id", s.userId, "body", body,
                        "send_at", sendAt, "silent", silent), s, cb::onComplete);
    }

    public static void createChatFolder(VlaSupabaseClient.Session s, String name, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (name == null || name.trim().isEmpty()) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Folder name is required.", 400));
            return;
        }
        VlaSupabaseClient.requestRest("chat_folders", "POST",
                json("user_id", s.userId, "name", name.trim()), s, cb::onComplete);
    }

    public static void addChatToFolder(VlaSupabaseClient.Session s, String folderId, String chatId, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        VlaSupabaseClient.requestRest("chat_folder_members?on_conflict=folder_id,chat_id", "POST",
                json("folder_id", folderId, "chat_id", chatId, "user_id", s.userId), s, cb::onComplete);
    }

    private static JSONObject json(Object... values) {
        try {
            JSONObject value = new JSONObject();
            for (int i = 0; i + 1 < values.length; i += 2) value.put(String.valueOf(values[i]), values[i + 1]);
            return value;
        } catch (Exception e) {
            return null;
        }
    }


    /** Send an image, video, audio clip or file through private Supabase Storage. */
    public static void sendAttachment(VlaSupabaseClient.Session s, String chatId, byte[] bytes,
            String fileName, String mimeType, String messageType, Callback<String> cb) {
        if (!validSession(s, cb)) return;
        if (chatId == null || !chatId.matches("(?i)^[0-9a-f-]{36}$")
                || bytes == null || bytes.length == 0 || bytes.length > 20 * 1024 * 1024
                || fileName == null || fileName.trim().isEmpty()
                || !java.util.Arrays.asList("image", "video", "audio", "file").contains(messageType)) {
            cb.onComplete(VlaSupabaseClient.Result.fail("Invalid file or unsupported attachment type (20 MB max).", 400));
            return;
        }
        String safeName = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        String objectPath = chatId + "/" + s.userId + "/" + java.util.UUID.randomUUID() + "_" + safeName;
        JSONObject message = json("chat_id", chatId, "sender_id", s.userId,
                "body", safeName, "message_type", messageType);
        VlaSupabaseClient.requestRest("messages?select=id", "POST", message, s, created -> {
            if (!created.success) {
                cb.onComplete(VlaSupabaseClient.Result.fail(created.error, created.statusCode));
                return;
            }
            try {
                JSONArray rows = new JSONArray(created.data == null ? "[]" : created.data);
                if (rows.length() == 0) throw new Exception("Missing message id");
                String messageId = rows.getJSONObject(0).optString("id", "");
                if (messageId.isEmpty()) throw new Exception("Missing message id");
                VlaSupabaseClient.uploadStorageObject("chat-media", objectPath, bytes, mimeType, s, uploaded -> {
                    if (!uploaded.success) {
                        VlaSupabaseClient.requestRest("messages?id=eq." + Uri.encode(messageId),
                                "DELETE", null, s, ignored -> { });
                        cb.onComplete(VlaSupabaseClient.Result.fail(uploaded.error, uploaded.statusCode));
                        return;
                    }
                    JSONObject attachment = json("message_id", messageId, "chat_id", chatId,
                            "uploaded_by", s.userId, "bucket_id", "chat-media",
                            "object_path", objectPath, "media_type", messageType,
                            "mime_type", mimeType == null ? "application/octet-stream" : mimeType,
                            "file_name", safeName, "file_size", bytes.length);
                    VlaSupabaseClient.requestRest("message_attachments?select=id", "POST",
                            attachment, s, saved -> {
                                if (saved.success) {
                                    cb.onComplete(VlaSupabaseClient.Result.ok(messageId, saved.statusCode));
                                } else {
                                    // Keep the database and Storage in sync if metadata could not be saved.
                                    VlaSupabaseClient.deleteStorageObject("chat-media", objectPath, s, deleted -> {
                                        VlaSupabaseClient.requestRest("messages?id=eq." + Uri.encode(messageId),
                                                "DELETE", null, s, ignored -> {
                                                    cb.onComplete(VlaSupabaseClient.Result.fail(
                                                            saved.error, saved.statusCode));
                                                });
                                    });
                                }
                            });
                });
            } catch (Exception e) {
                cb.onComplete(VlaSupabaseClient.Result.fail("Could not save attachment metadata.", created.statusCode));
            }
        });
    }

    /** Load attachment metadata from the actual message_attachments table. */
    public static void loadAttachments(VlaSupabaseClient.Session s, String messageId, Callback<JSONArray> cb) {
        if (!validSession(s, cb)) return;
        String q = "message_attachments?select=id,message_id,chat_id,bucket_id,object_path,media_type,mime_type,file_name,file_size,created_at"
                + "&message_id=eq." + Uri.encode(messageId == null ? "" : messageId)
                + "&order=created_at.asc";
        VlaSupabaseClient.requestRest(q, "GET", null, s, r -> cb.onComplete(parseArray(r)));
    }

    private interface ChatIdCallback {
        void onCreated(String chatId);
    }

    private static void createChatRecord(
            VlaSupabaseClient.Session session,
            String chatType,
            String title,
            String description,
            ChatIdCallback onCreated,
            Callback<String> callback
    ) {
        if (!validSession(session, callback)) return;
        try {
            JSONObject body = new JSONObject();
            body.put("chat_type", chatType);
            body.put("created_by", session.userId);
            body.put("visibility", "private");
            if (title != null && !title.trim().isEmpty()) body.put("title", title.trim());
            if (description != null && !description.trim().isEmpty()) {
                body.put("description", description.trim());
            }
            VlaSupabaseClient.requestRest("chats", "POST", body, session, result -> {
                if (!result.success) {
                    callback.onComplete(VlaSupabaseClient.Result.fail(result.error, result.statusCode));
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data == null ? "[]" : result.data);
                    if (rows.length() == 0) {
                        callback.onComplete(VlaSupabaseClient.Result.fail(
                                "Supabase did not return the new chat id.", result.statusCode));
                        return;
                    }
                    String id = rows.getJSONObject(0).optString("id", "");
                    if (id.isEmpty()) {
                        callback.onComplete(VlaSupabaseClient.Result.fail(
                                "Supabase returned a chat without an id.", result.statusCode));
                        return;
                    }
                    onCreated.onCreated(id);
                } catch (Exception e) {
                    callback.onComplete(VlaSupabaseClient.Result.fail(
                            "Supabase returned an invalid chat response.", result.statusCode));
                }
            });
        } catch (Exception e) {
            callback.onComplete(VlaSupabaseClient.Result.fail(
                    e.getMessage() == null ? "Could not prepare the chat." : e.getMessage(), 0));
        }
    }

    private static void deleteUnjoinedChat(VlaSupabaseClient.Session session, String chatId) {
        if (session == null || chatId == null || chatId.isEmpty()) return;
        VlaSupabaseClient.requestRest("chats?id=eq." + Uri.encode(chatId),
                "DELETE", null, session, ignored -> { });
    }

    private static boolean validSession(
            VlaSupabaseClient.Session session,
            Callback<?> callback
    ) {
        if (session == null || session.accessToken.isEmpty() || session.userId.isEmpty()) {
            callback.onComplete(VlaSupabaseClient.Result.fail("Sign in is required.", 401));
            return false;
        }
        return true;
    }

    private static VlaSupabaseClient.Result<JSONArray> parseArray(
            VlaSupabaseClient.Result<String> result
    ) {
        if (!result.success) {
            return VlaSupabaseClient.Result.fail(result.error, result.statusCode);
        }
        try {
            JSONArray array = new JSONArray(result.data == null ? "[]" : result.data);
            return VlaSupabaseClient.Result.ok(array, result.statusCode);
        } catch (Exception e) {
            return VlaSupabaseClient.Result.fail(
                    "Supabase returned an invalid list response.", result.statusCode);
        }
    }
}
