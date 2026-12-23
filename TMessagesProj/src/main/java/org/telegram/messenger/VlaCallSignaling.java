package org.telegram.messenger;

import android.net.Uri;
import org.json.JSONObject;

/** Supabase transport for WebRTC SDP and ICE messages. Media is not sent through REST. */
public final class VlaCallSignaling {
    private final VlaSupabaseClient.Session session;

    public VlaCallSignaling(VlaSupabaseClient.Session session) {
        this.session = session;
    }

    public void send(String callId, String chatId, String recipientId,
                     String type, JSONObject payload,
                     VlaSupabaseClient.Callback<String> callback) {
        try {
            JSONObject body = new JSONObject();
            body.put("call_id", callId);
            body.put("chat_id", chatId);
            body.put("sender_id", session.userId);
            body.put("recipient_id", recipientId);
            body.put("signal_type", type);
            body.put("payload", payload == null ? new JSONObject() : payload);
            VlaSupabaseClient.requestRest("call_signals", "POST", body, session, callback);
        } catch (Exception e) {
            if (callback != null) {
                callback.onComplete(VlaSupabaseClient.Result.<String>fail("Invalid signal", 0));
            }
        }
    }

    /** Fetch signals for this user. Caller must deduplicate by signal id and manage polling. */
    public void fetch(String callId, VlaSupabaseClient.Callback<String> callback) {
        if (session == null) {
            VlaSupabaseClient.requestRest("call_signals", "GET", null, null, callback);
            return;
        }
        String resource = "call_signals?select=*&call_id=eq." + Uri.encode(callId)
                + "&recipient_id=eq." + Uri.encode(session.userId)
                + "&order=created_at.asc,id.asc";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, callback);
    }
}
