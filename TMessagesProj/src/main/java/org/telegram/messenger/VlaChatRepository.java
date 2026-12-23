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
