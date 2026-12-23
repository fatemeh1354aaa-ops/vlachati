package org.telegram.messenger;

import android.content.Context;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import java.util.List;

/**
 * Supabase-backed audio group-call lifecycle.
 *
 * The supplied chatId MUST be the UUID of the Supabase public.chats row,
 * not Telegram's numeric dialog id. The caller owns the audio track/factory.
 * Invoke start/stop/setMuted on the Android main thread.
 */
public final class VlaSupabaseGroupCall {
    public interface Listener {
        void onJoined(String callId);
        void onPeerState(String userId, PeerConnection.IceConnectionState state);
        void onError(String error);
        void onEnded();
    }

    private final VlaSupabaseClient.Session session;
    private final String chatId;
    private final PeerConnectionFactory factory;
    private final AudioTrack localAudio;
    private final List<PeerConnection.IceServer> iceServers;
    private final Listener listener;
    private String callId;
    private VlaGroupCallRoster roster;
    private VlaAudioMesh mesh;
    private boolean stopped;

    private VlaSupabaseGroupCall(VlaSupabaseClient.Session session, String chatId,
            PeerConnectionFactory factory, AudioTrack localAudio,
            List<PeerConnection.IceServer> iceServers, Listener listener) {
        this.session = session;
        this.chatId = chatId;
        this.factory = factory;
        this.localAudio = localAudio;
        this.iceServers = iceServers;
        this.listener = listener;
    }

    public static void start(Context context, String supabaseChatId,
            PeerConnectionFactory factory, AudioTrack localAudio,
            List<PeerConnection.IceServer> iceServers, Listener listener,
            VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback) {
        VlaSupabaseClient.Result<VlaSupabaseClient.Session> saved =
                VlaSupabaseClient.restoreSession(context);
        if (!saved.success) {
            callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                    saved.error, saved.statusCode));
            return;
        }
        List<PeerConnection.IceServer> configuredIceServers =
                (iceServers == null || iceServers.isEmpty())
                        ? VlaIceServers.publicStunServers() : iceServers;
        if (!isUuid(supabaseChatId) || factory == null || localAudio == null
                || configuredIceServers.isEmpty() || listener == null) {
            callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                    "A valid Supabase group, audio track and ICE configuration are required.", 400));
            return;
        }
        VlaSupabaseGroupCall call = new VlaSupabaseGroupCall(saved.data, supabaseChatId,
                factory, localAudio, configuredIceServers, listener);
        call.create(callback);
    }

    /** Join an already active group voice call by its Supabase UUID. */
    public static void join(Context context, String supabaseChatId, String activeCallId,
            PeerConnectionFactory factory, AudioTrack localAudio,
            List<PeerConnection.IceServer> iceServers, Listener listener,
            VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback) {
        VlaSupabaseClient.Result<VlaSupabaseClient.Session> saved =
                VlaSupabaseClient.restoreSession(context);
        if (!saved.success) {
            callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                    saved.error, saved.statusCode));
            return;
        }
        List<PeerConnection.IceServer> configured =
                (iceServers == null || iceServers.isEmpty())
                        ? VlaIceServers.publicStunServers() : iceServers;
        if (!isUuid(supabaseChatId) || !isUuid(activeCallId) || factory == null
                || localAudio == null || configured.isEmpty() || listener == null) {
            callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                    "A valid active group call and audio configuration are required.", 400));
            return;
        }
        VlaSupabaseGroupCall call = new VlaSupabaseGroupCall(saved.data, supabaseChatId,
                factory, localAudio, configured, listener);
        call.callId = activeCallId;
        call.joinExisting(callback);
    }

    private void joinExisting(VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback) {
        String resource = "calls?select=id&chat_id=eq." + Uri.encode(chatId)
                + "&id=eq." + Uri.encode(callId) + "&status=eq.accepted&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!result.success) {
                callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                        result.error, result.statusCode));
                return;
            }
            try {
                JSONArray rows = new JSONArray(result.data);
                if (rows.length() == 0) {
                    callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                            "This group call is no longer active.", 404));
                    return;
                }
                join(callback);
            } catch (Exception e) {
                callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                        "Could not read the active group call.", 0));
            }
        });
    }

    private void create(VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback) {
        try {
            JSONObject body = new JSONObject();
            body.put("chat_id", chatId);
            body.put("initiated_by", session.userId);
            body.put("call_type", "audio");
            body.put("status", "accepted");
            VlaSupabaseClient.requestRest("calls", "POST", body, session, result -> {
                if (!result.success) {
                    callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                            result.error, result.statusCode));
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() == 0) throw new IllegalStateException("Call was not created");
                    callId = rows.getJSONObject(0).getString("id");
                    join(callback);
                } catch (Exception e) {
                    callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                            "Could not read the new call id: " + e.getMessage(), 0));
                }
            });
        } catch (Exception e) {
            callback.onComplete(VlaSupabaseClient.Result.<VlaSupabaseGroupCall>fail(
                    "Could not create call.", 0));
        }
    }

    private void join(VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback) {
        roster = new VlaGroupCallRoster(session, callId, new VlaGroupCallRoster.Listener() {
            @Override public void onMembers(List<String> ids) {
                if (stopped) return;
                if (mesh != null) mesh.updateMembers(ids);
            }
            @Override public void onError(String error) {
                if (!stopped) listener.onError(error);
            }
            @Override public void onCallEnded() {
                if (stopped) return;
                stopped = true;
                if (mesh != null) mesh.close();
                listener.onEnded();
            }
        });
        roster.join();
        mesh = new VlaAudioMesh(factory, localAudio, iceServers, session, callId, chatId,
                new VlaAudioMesh.Listener() {
            @Override public void onState(String peerId, PeerConnection.IceConnectionState state) {
                if (!stopped) listener.onPeerState(peerId, state);
            }
            @Override public void onError(String error) {
                if (!stopped) listener.onError(error);
            }
        });
        listener.onJoined(callId);
        callback.onComplete(VlaSupabaseClient.Result.ok(this, 200));
    }

    public String getCallId() { return callId; }

    public void setMuted(boolean muted) {
        if (stopped) return;
        localAudio.setEnabled(!muted);
        if (roster != null) roster.setMuted(muted);
    }

    public void stop() {
        if (stopped) return;
        stopped = true;
        if (mesh != null) mesh.close();
        if (roster != null) roster.leave();
        try {
            JSONObject body = new JSONObject();
            body.put("status", "ended");
            String resource = "calls?id=eq." + Uri.encode(callId)
                    + "&initiated_by=eq." + Uri.encode(session.userId);
            VlaSupabaseClient.requestRest(resource, "PATCH", body, session, result -> {
                if (!result.success) listener.onError(result.error);
                listener.onEnded();
            });
        } catch (Exception e) {
            listener.onError("Could not end the Supabase call.");
            listener.onEnded();
        }
    }

    private static boolean isUuid(String value) {
        return value != null && value.matches(
                "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }
}
