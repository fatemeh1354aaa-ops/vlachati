package org.telegram.messenger;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/** Main-thread group call roster. Connect onMembers to the audio mesh. */
public final class VlaGroupCallRoster {
    public interface Listener {
        void onMembers(List<String> ids);
        void onError(String error);
        void onCallEnded();
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final VlaSupabaseClient.Session session;
    private final String callId;
    private final Listener listener;
    private boolean active;
    private final Runnable tick = () -> refresh();

    public VlaGroupCallRoster(VlaSupabaseClient.Session session, String callId, Listener listener) {
        this.session = session;
        this.callId = callId;
        this.listener = listener;
    }

    private String filter() {
        return "call_participants?call_id=eq." + Uri.encode(callId)
                + "&user_id=eq." + Uri.encode(session.userId);
    }

    public void join() {
        if (active) return;
        active = true;
        JSONObject body = new JSONObject();
        try {
            body.put("call_id", callId);
            body.put("user_id", session.userId);
        } catch (Exception e) {
            active = false;
            listener.onError("Invalid call");
            return;
        }
        VlaSupabaseClient.requestRest("call_participants", "POST", body, session, r -> {
            if (!active) {
                if (r.success) remove();
                return;
            }
            if (!r.success) {
                active = false;
                listener.onError(r.error);
                return;
            }
            refresh();
        });
    }

    private void refresh() {
        if (!active) return;
        String callResource = "calls?select=status&id=eq." + Uri.encode(callId) + "&limit=1";
        VlaSupabaseClient.requestRest(callResource, "GET", null, session, call -> {
            if (!active) return;
            if (call.success) {
                try {
                    JSONArray calls = new JSONArray(call.data);
                    if (calls.length() == 0
                            || "ended".equals(calls.getJSONObject(0).optString("status", ""))
                            || "rejected".equals(calls.getJSONObject(0).optString("status", ""))) {
                        active = false;
                        main.removeCallbacks(tick);
                        remove();
                        listener.onCallEnded();
                        return;
                    }
                } catch (Exception e) {
                    listener.onError("Invalid group call status");
                }
            } else {
                listener.onError(call.error);
            }
            refreshMembers();
        });
    }

    private void refreshMembers() {
        if (!active) return;
        String resource = "call_participants?select=user_id&call_id=eq." + Uri.encode(callId);
        VlaSupabaseClient.requestRest(resource, "GET", null, session, r -> {
            if (!active) return;
            if (r.success) {
                try {
                    JSONArray rows = new JSONArray(r.data);
                    List<String> ids = new ArrayList<>();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row != null) ids.add(row.getString("user_id"));
                    }
                    listener.onMembers(ids);
                } catch (Exception e) { listener.onError("Invalid roster"); }
            } else listener.onError(r.error);
            if (active) main.postDelayed(tick, 1000);
        });
    }

    public void setMuted(boolean muted) {
        if (!active) return;
        JSONObject body = new JSONObject();
        try { body.put("muted", muted); } catch (Exception e) { return; }
        VlaSupabaseClient.requestRest(filter(), "PATCH", body, session, r -> {
            if (!r.success && active) listener.onError(r.error);
        });
    }

    private void remove() {
        VlaSupabaseClient.requestRest(filter(), "DELETE", null, session, r -> {
            if (!r.success) listener.onError(r.error);
        });
    }

    public void leave() {
        if (!active) return;
        active = false;
        main.removeCallbacks(tick);
        remove();
    }
}
