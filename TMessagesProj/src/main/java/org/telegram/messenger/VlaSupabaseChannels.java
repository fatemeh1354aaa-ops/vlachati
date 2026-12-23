/*
 * Supabase-backed channel directory and lifecycle for VlaChati.
 * Channels are rows in public.chats (chat_type = channel); posts are rows
 * in public.messages. The current user's JWT and database RLS authorize all
 * operations. No service-role key or Telegram identity is used here.
 */
package org.telegram.messenger;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class VlaSupabaseChannels {
    private VlaSupabaseChannels() { }

    public interface Callback<T> {
        void onComplete(VlaSupabaseClient.Result<T> result);
    }

    /** Create a channel and register its creator as owner. */
    public static void createChannel(String title, String description, boolean isPublic,
            VlaSupabaseClient.Session session, Callback<JSONObject> callback) {
        if (!validSession(session)) {
            fail(callback, "برای ساخت کانال ابتدا وارد حساب شو.", 401);
            return;
        }
        String cleanTitle = title == null ? "" : title.trim();
        String cleanDescription = description == null ? "" : description.trim();
        if (cleanTitle.isEmpty() || cleanTitle.length() > 100 || cleanDescription.length() > 500) {
            fail(callback, "نام کانال باید ۱ تا ۱۰۰ نویسه و توضیحات حداکثر ۵۰۰ نویسه باشد.", 400);
            return;
        }
        try {
            JSONObject row = new JSONObject();
            row.put("chat_type", "channel");
            row.put("created_by", session.userId);
            row.put("title", cleanTitle);
            row.put("description", cleanDescription);
            row.put("visibility", isPublic ? "public" : "private");
            VlaSupabaseClient.requestRest("chats?select=*", "POST", row, session, created -> {
                if (!created.success) {
                    fail(callback, created.error, created.statusCode);
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(created.data);
                    if (rows.length() == 0) {
                        fail(callback, "شناسه کانال از سوپابیس برنگشت.", created.statusCode);
                        return;
                    }
                    JSONObject channel = rows.getJSONObject(0);
                    String channelId = channel.optString("id", "");
                    if (channelId.isEmpty()) {
                        fail(callback, "شناسه کانال نامعتبر است.", 500);
                        return;
                    }
                    JSONObject owner = new JSONObject();
                    owner.put("chat_id", channelId);
                    owner.put("user_id", session.userId);
                    owner.put("role", "owner");
                    VlaSupabaseClient.requestRest("chat_members?on_conflict=chat_id,user_id",
                            "POST", owner, session, membership -> {
                                if (membership.success) {
                                    ok(callback, channel, membership.statusCode);
                                } else {
                                    fail(callback, "کانال ساخته شد اما ثبت مالک ناموفق بود: "
                                            + membership.error, membership.statusCode);
                                }
                            });
                } catch (Exception e) {
                    fail(callback, "پاسخ ساخت کانال قابل خواندن نیست.", 500);
                }
            });
        } catch (Exception e) {
            fail(callback, "آماده‌سازی اطلاعات کانال ناموفق بود.", 0);
        }
    }

    /** Search only public Supabase channels. */
    public static void searchPublicChannels(String searchText, int limit,
            VlaSupabaseClient.Session session, Callback<JSONArray> callback) {
        if (!validSession(session)) {
            fail(callback, "برای جست‌وجوی کانال وارد حساب شو.", 401);
            return;
        }
        String term = searchText == null ? "" : searchText.trim();
        int safeLimit = Math.max(1, Math.min(limit, 50));
        String resource = "chats?select=id,title,description,avatar_url,visibility,created_by,created_at"
                + "&chat_type=eq.channel&visibility=eq.public"
                + (term.isEmpty() ? "" : "&title=ilike.*" + encode(term) + "*")
                + "&order=created_at.desc&limit=" + safeLimit;
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (result.success) parseArray(result.data, callback, result.statusCode);
            else fail(callback, result.error, result.statusCode);
        });
    }

    /** Load only channels this Supabase user has joined (not Telegram dialogs). */
    public static void loadMyChannels(VlaSupabaseClient.Session session,
            Callback<JSONArray> callback) {
        if (!validSession(session)) {
            fail(callback, "برای دیدن کانال‌ها وارد حساب شو.", 401);
            return;
        }
        String memberships = "chat_members?select=chat_id&user_id=eq." + session.userId;
        VlaSupabaseClient.requestRest(memberships, "GET", null, session, result -> {
            if (!result.success) {
                fail(callback, result.error, result.statusCode);
                return;
            }
            try {
                JSONArray memberRows = new JSONArray(result.data);
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < memberRows.length(); i++) {
                    String id = memberRows.getJSONObject(i).optString("chat_id", "");
                    if (!id.isEmpty()) ids.add(id);
                }
                if (ids.isEmpty()) {
                    ok(callback, new JSONArray(), result.statusCode);
                    return;
                }
                StringBuilder in = new StringBuilder();
                for (String id : ids) {
                    if (in.length() > 0) in.append(',');
                    in.append(id);
                }
                String resource = "chats?select=id,title,description,avatar_url,visibility,created_by,created_at"
                        + "&id=in.(" + in + ")&chat_type=eq.channel&order=created_at.desc";
                VlaSupabaseClient.requestRest(resource, "GET", null, session, channels -> {
                    if (channels.success) parseArray(channels.data, callback, channels.statusCode);
                    else fail(callback, channels.error, channels.statusCode);
                });
            } catch (Exception e) {
                fail(callback, "فهرست عضویت‌های کانال نامعتبر است.", 500);
            }
        });
    }

    /** Load the details of one channel; RLS allows public channels or members. */
    public static void loadChannel(String channelId, VlaSupabaseClient.Session session,
            Callback<JSONObject> callback) {
        if (!isUuid(channelId) || !validSession(session)) {
            fail(callback, "شناسه کانال یا نشست کاربر نامعتبر است.", 400);
            return;
        }
        String resource = "chats?select=id,title,description,avatar_url,visibility,created_by,created_at"
                + "&id=eq." + channelId + "&chat_type=eq.channel&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                fail(callback, result.error, result.statusCode);
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data);
                if (rows.length() == 0) fail(callback, "کانال پیدا نشد یا خصوصی است.", 404);
                else ok(callback, rows.getJSONObject(0), result.statusCode);
            } catch (Exception e) {
                fail(callback, "اطلاعات کانال قابل خواندن نیست.", 500);
            }
        });
    }

    /** Join a discoverable public channel. Private channels require an invite flow. */
    public static void joinPublicChannel(String channelId, VlaSupabaseClient.Session session,
            Callback<Boolean> callback) {
        if (!isUuid(channelId) || !validSession(session)) {
            fail(callback, "شناسه کانال یا نشست کاربر نامعتبر است.", 400);
            return;
        }
        try {
            JSONObject row = new JSONObject();
            row.put("chat_id", channelId);
            row.put("user_id", session.userId);
            row.put("role", "member");
            VlaSupabaseClient.requestRest("chat_members?on_conflict=chat_id,user_id",
                    "POST", row, session, result -> {
                        if (result.success) ok(callback, Boolean.TRUE, result.statusCode);
                        else fail(callback, result.error, result.statusCode);
                    });
        } catch (Exception e) {
            fail(callback, "آماده‌سازی عضویت ناموفق بود.", 0);
        }
    }

    /** Leave a group or channel; RLS permits users to remove only their own membership. */
    public static void leaveChat(String chatId, VlaSupabaseClient.Session session,
            Callback<Boolean> callback) {
        if (!isUuid(chatId) || !validSession(session)) {
            fail(callback, "شناسه گفتگو یا نشست کاربر نامعتبر است.", 400);
            return;
        }
        String resource = "chat_members?chat_id=eq." + Uri.encode(chatId)
                + "&user_id=eq." + Uri.encode(session.userId);
        VlaSupabaseClient.requestRest(resource, "DELETE", null, session, result -> {
            if (result.success) ok(callback, Boolean.TRUE, result.statusCode);
            else fail(callback, result.error, result.statusCode);
        });
    }

    /** Search public profile fields only; phone numbers are never returned. */
    public static void searchProfiles(String searchText, int limit,
            VlaSupabaseClient.Session session, Callback<JSONArray> callback) {
        if (!validSession(session)) {
            fail(callback, "برای جست‌وجوی کاربران وارد حساب شو.", 401);
            return;
        }
        String term = searchText == null ? "" : searchText.trim();
        if (term.isEmpty()) {
            ok(callback, new JSONArray(), 200);
            return;
        }
        int safeLimit = Math.max(1, Math.min(limit, 40));
        String encoded = encode(term);
        String resource = "profiles?select=id,username,display_name,bio,avatar_url"
                + "&or=(display_name.ilike.*" + encoded + "*,username.ilike.*" + encoded + "*)"
                + "&id=neq." + encode(session.userId)
                + "&order=display_name.asc&limit=" + safeLimit;
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (result.success) parseArray(result.data, callback, result.statusCode);
            else fail(callback, result.error, result.statusCode);
        });
    }

    /** Add a Supabase profile to a channel; server-side admin RLS is authoritative. */
    public static void addChannelMember(String channelId, String userId,
            VlaSupabaseClient.Session session, Callback<Boolean> callback) {
        if (!isUuid(channelId) || !isUuid(userId) || !validSession(session)) {
            fail(callback, "شناسه کانال یا کاربر نامعتبر است.", 400);
            return;
        }
        try {
            JSONObject row = new JSONObject();
            row.put("chat_id", channelId);
            row.put("user_id", userId);
            row.put("role", "member");
            VlaSupabaseClient.requestRest("chat_members?on_conflict=chat_id,user_id",
                    "POST", row, session, result -> {
                        if (result.success) ok(callback, Boolean.TRUE, result.statusCode);
                        else fail(callback, result.error, result.statusCode);
                    });
        } catch (Exception e) {
            fail(callback, "آماده‌سازی عضویت ناموفق بود.", 0);
        }
    }

    /** Update channel metadata; chats RLS permits channel admins only. */
    public static void updateChannel(String channelId, String title, String description,
            String visibility, VlaSupabaseClient.Session session, Callback<Boolean> callback) {
        if (!isUuid(channelId) || !validSession(session)
                || title == null || title.trim().isEmpty() || title.trim().length() > 100
                || description != null && description.length() > 500
                || !("public".equals(visibility) || "private".equals(visibility))) {
            fail(callback, "اطلاعات کانال نامعتبر است.", 400);
            return;
        }
        try {
            JSONObject patch = new JSONObject();
            patch.put("title", title.trim());
            patch.put("description", description == null ? "" : description.trim());
            patch.put("visibility", visibility);
            VlaSupabaseClient.requestRest("chats?id=eq." + channelId + "&chat_type=eq.channel",
                    "PATCH", patch, session, result -> {
                        if (result.success) ok(callback, Boolean.TRUE, result.statusCode);
                        else fail(callback, result.error, result.statusCode);
                    });
        } catch (Exception e) {
            fail(callback, "آماده‌سازی ویرایش کانال ناموفق بود.", 0);
        }
    }

    /** Load channel members and their public profile fields. */
    /** Load channel memberships and resolve public profile fields without relying on an implicit FK join. */
    public static void loadChannelMembers(String channelId,
            VlaSupabaseClient.Session session, Callback<JSONArray> callback) {
        if (!isUuid(channelId) || !validSession(session)) {
            fail(callback, "شناسه کانال نامعتبر است.", 400);
            return;
        }
        String membershipQuery = "chat_members?select=user_id,role,joined_at"
                + "&chat_id=eq." + channelId + "&order=joined_at.asc";
        VlaSupabaseClient.requestRest(membershipQuery, "GET", null, session, members -> {
            if (!members.success) {
                fail(callback, members.error, members.statusCode);
                return;
            }
            try {
                JSONArray rows = new JSONArray(members.data);
                if (rows.length() == 0) {
                    ok(callback, rows, members.statusCode);
                    return;
                }
                StringBuilder ids = new StringBuilder();
                for (int i = 0; i < rows.length(); i++) {
                    String id = rows.getJSONObject(i).optString("user_id", "");
                    if (id.isEmpty()) continue;
                    if (ids.length() > 0) ids.append(',');
                    ids.append(id);
                }
                if (ids.length() == 0) {
                    ok(callback, rows, members.statusCode);
                    return;
                }
                String profileQuery = "profiles?select=id,display_name,username,avatar_url"
                        + "&id=in.(" + ids + ")";
                VlaSupabaseClient.requestRest(profileQuery, "GET", null, session, profiles -> {
                    if (!profiles.success) {
                        fail(callback, profiles.error, profiles.statusCode);
                        return;
                    }
                    try {
                        JSONArray profileRows = new JSONArray(profiles.data);
                        java.util.HashMap<String, JSONObject> byId = new java.util.HashMap<>();
                        for (int i = 0; i < profileRows.length(); i++) {
                            JSONObject profile = profileRows.optJSONObject(i);
                            if (profile != null) byId.put(profile.optString("id", ""), profile);
                        }
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject member = rows.optJSONObject(i);
                            if (member == null) continue;
                            JSONObject profile = byId.get(member.optString("user_id", ""));
                            member.put("profiles", profile == null ? JSONObject.NULL : profile);
                        }
                        ok(callback, rows, profiles.statusCode);
                    } catch (Exception e) {
                        fail(callback, "پروفایل اعضای کانال قابل خواندن نیست.", 500);
                    }
                });
            } catch (Exception e) {
                fail(callback, "فهرست اعضای کانال نامعتبر است.", 500);
            }
        });
    }

    /** Read posts for a channel using the same Supabase message store. */
    public static void loadChannelPosts(String channelId, int limit,
            VlaSupabaseClient.Session session, VlaSupabaseMessaging.Callback<JSONArray> callback) {
        loadChannel(channelId, session, channel -> {
            if (!channel.success) {
                if (callback != null) callback.onComplete(
                        VlaSupabaseClient.Result.fail(channel.error, channel.statusCode));
                return;
            }
            VlaSupabaseMessaging.loadMessages(channelId, limit, session, callback);
        });
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, StandardCharsets.UTF_8.name()); }
        catch (Exception ignored) { return Uri.encode(value); }
    }

    private static boolean isUuid(String value) {
        return value != null && value.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    }

    private static boolean validSession(VlaSupabaseClient.Session session) {
        return session != null && session.userId != null && !session.userId.isEmpty()
                && session.accessToken != null && !session.accessToken.isEmpty();
    }

    private static <T> void parseArray(String json, Callback<T> callback, int status) {
        try {
            @SuppressWarnings("unchecked")
            T value = (T) new JSONArray(json);
            ok(callback, value, status);
        } catch (Exception e) {
            fail(callback, "پاسخ فهرست کانال‌ها نامعتبر است.", 500);
        }
    }

    private static <T> void ok(Callback<T> callback, T value, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.ok(value, status));
    }

    private static <T> void fail(Callback<T> callback, String error, int status) {
        if (callback != null) callback.onComplete(VlaSupabaseClient.Result.fail(error, status));
    }
}
