/*
 * Maps Telegram's numeric dialog IDs to Supabase chat UUIDs.
 *
 * A mapping is scoped to the signed-in Supabase user. It never grants chat
 * membership: the database only permits mappings for chats the user already
 * belongs to.
 */
package org.telegram.messenger;

import org.json.JSONArray;
import org.json.JSONObject;

public final class VlaSupabaseChatIdMapper {
    private VlaSupabaseChatIdMapper() { }

    public interface Callback<T> {
        void onComplete(VlaSupabaseClient.Result<T> result);
    }

    /** Resolve an existing numeric Telegram dialog ID to its Supabase UUID. */
    public static void resolve(long telegramDialogId,
            VlaSupabaseClient.Session session, Callback<String> callback) {
        if (!validSession(session)) {
            fail(callback, "A signed-in Supabase session is required.", 401);
            return;
        }

        String legacyId = Long.toString(telegramDialogId);
        String resource = "telegram_chat_map?select=chat_id"
                + "&user_id=eq." + session.userId
                + "&legacy_dialog_id=eq." + legacyId
                + "&limit=1";

        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                fail(callback, result.error, result.statusCode);
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data);
                if (rows.length() == 0) {
                    fail(callback, "No UUID mapping exists for this dialog yet.", 404);
                    return;
                }
                String uuid = rows.getJSONObject(0).optString("chat_id", "");
                if (!isUuid(uuid)) {
                    fail(callback, "The saved chat UUID is invalid.", 500);
                    return;
                }
                ok(callback, uuid, result.statusCode);
            } catch (Exception e) {
                fail(callback, "Invalid dialog mapping response.", 0);
            }
        });
    }

    /**
     * Save the mapping after the Supabase chat and the current user's
     * chat_members row have already been created successfully.
     */
    public static void register(long telegramDialogId, String supabaseChatUuid,
            VlaSupabaseClient.Session session, Callback<String> callback) {
        if (!validSession(session)) {
            fail(callback, "A signed-in Supabase session is required.", 401);
            return;
        }
        if (!isUuid(supabaseChatUuid)) {
            fail(callback, "A valid Supabase chat UUID is required.", 400);
            return;
        }

        try {
            JSONObject row = new JSONObject();
            row.put("user_id", session.userId);
            row.put("legacy_dialog_id", Long.toString(telegramDialogId));
            row.put("chat_id", supabaseChatUuid);

            String resource = "telegram_chat_map?on_conflict=user_id,legacy_dialog_id&select=chat_id";
            VlaSupabaseClient.requestRest(resource, "POST", row, session, result -> {
                if (!result.success) {
                    fail(callback, result.error, result.statusCode);
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() == 0) {
                        fail(callback, "Supabase did not return the saved UUID mapping.", result.statusCode);
                    } else {
                        ok(callback, rows.getJSONObject(0).optString("chat_id", ""), result.statusCode);
                    }
                } catch (Exception e) {
                    fail(callback, "Invalid saved mapping response.", result.statusCode);
                }
            });
        } catch (Exception e) {
            fail(callback, "Could not prepare the UUID mapping.", 0);
        }
    }


    /** Resolve a Supabase chat UUID to its linked Telegram dialog id. */
    public static void resolveLegacyDialogId(String supabaseChatUuid,
            VlaSupabaseClient.Session session, Callback<Long> callback) {
        if (!validSession(session)) {
            fail(callback, "A signed-in Supabase session is required.", 401);
            return;
        }
        if (!isUuid(supabaseChatUuid)) {
            fail(callback, "A valid Supabase chat UUID is required.", 400);
            return;
        }
        String resource = "telegram_chat_map?select=legacy_dialog_id"
                + "&user_id=eq." + android.net.Uri.encode(session.userId)
                + "&chat_id=eq." + android.net.Uri.encode(supabaseChatUuid)
                + "&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                fail(callback, result.error, result.statusCode);
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data);
                if (rows.length() == 0) {
                    fail(callback, "این گفتگو هنوز به گفتگوی تلگرام متصل نشده است.", 404);
                    return;
                }
                long dialogId = Long.parseLong(rows.getJSONObject(0).optString("legacy_dialog_id", ""));
                if (dialogId == 0L) {
                    fail(callback, "شناسهٔ گفتگوی تلگرام معتبر نیست.", 500);
                    return;
                }
                ok(callback, dialogId, result.statusCode);
            } catch (Exception e) {
                fail(callback, "شناسهٔ گفتگوی تلگرام نامعتبر است.", 500);
            }
        });
    }

    private static boolean isUuid(String value) {
        return value != null && value.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    }

    private static boolean validSession(VlaSupabaseClient.Session session) {
        return session != null && session.userId != null && !session.userId.isEmpty()
                && session.accessToken != null && !session.accessToken.isEmpty();
    }

    private static <T> void ok(Callback<T> callback, T value, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.ok(value, status));
    }

    private static <T> void fail(Callback<T> callback, String error, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.fail(error, status));
    }
}
