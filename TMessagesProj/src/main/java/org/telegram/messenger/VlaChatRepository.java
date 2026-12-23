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
            VlaSupabaseClient.requestRest("messages", "POST", body, session, callback::onComplete);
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
                }, callback), callback);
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
                    }, callback);
                }, callback), callback);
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
