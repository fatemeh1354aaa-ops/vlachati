package org.telegram.messenger;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;

/** Supabase-signaled one-to-one WebRTC audio call lifecycle. Main-thread API. */
public final class VlaSupabaseDirectCall {
    public interface Listener {
        void onIncoming(String callId, String callerId);
        void onState(org.webrtc.PeerConnection.IceConnectionState state);
        void onError(String error);
        void onEnded();
    }

    private final VlaSupabaseClient.Session session;
    private final String chatId;
    private org.webrtc.PeerConnectionFactory factory;
    private org.webrtc.AudioTrack audio;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final VlaCallSignaling signaling;
    private VlaCallSignalPoller signalPoller;
    private VlaAudioPeer peer;
    private String callId;
    private boolean watching;
    private boolean active;
    private String lastIncomingId;
    private final Runnable incomingTick = this::pollIncoming;
    private final Runnable statusTick = this::pollCallStatus;

    public VlaSupabaseDirectCall(VlaSupabaseClient.Session session, String chatId,
            org.webrtc.PeerConnectionFactory factory, org.webrtc.AudioTrack audio,
            Listener listener) {
        this.session = session;
        this.chatId = chatId;
        this.factory = factory;
        this.audio = audio;
        this.listener = listener;
        this.signaling = new VlaCallSignaling(session);
    }

    public void configureMedia(org.webrtc.PeerConnectionFactory peerFactory,
            org.webrtc.AudioTrack localAudio) {
        this.factory = peerFactory;
        this.audio = localAudio;
    }

    public void watchIncoming() {
        if (watching || active) return;
        watching = true;
        main.post(incomingTick);
    }

    private void pollIncoming() {
        if (!watching || active) return;
        String resource = "calls?select=id,initiated_by&chat_id=eq." + Uri.encode(chatId)
                + "&status=eq.ringing&initiated_by=neq." + Uri.encode(session.userId)
                + "&order=started_at.desc&limit=1";
        VlaSupabaseClient.requestRest(resource, "GET", null, session, result -> {
            if (!watching || active) return;
            if (result.success) {
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() > 0) {
                        JSONObject row = rows.getJSONObject(0);
                        String id = row.optString("id", "");
                        if (!id.isEmpty() && !id.equals(lastIncomingId)) {
                            lastIncomingId = id;
                            listener.onIncoming(id, row.optString("initiated_by", ""));
                        }
                    }
                } catch (Exception e) {
                    listener.onError("پاسخ تماس ورودی معتبر نیست.");
                }
            } else {
                listener.onError(result.error);
            }
            if (watching && !active) main.postDelayed(incomingTick, 1800);
        });
    }

    public void startOutgoing(String remoteUserId, VlaSupabaseClient.Callback<String> callback) {
        if (active || factory == null || audio == null || !isUuid(remoteUserId) || !isUuid(chatId)) {
            fail(callback, "گفتگوی مستقیم یا مخاطب معتبر نیست.");
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("chat_id", chatId);
            body.put("initiated_by", session.userId);
            body.put("call_type", "audio");
            body.put("status", "ringing");
            VlaSupabaseClient.requestRest("calls?select=id", "POST", body, session, result -> {
                if (!result.success) {
                    fail(callback, result.error);
                    return;
                }
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() == 0) throw new IllegalStateException("missing call id");
                    callId = rows.getJSONObject(0).getString("id");
                    active = true;
                    watching = false;
                    main.removeCallbacks(incomingTick);
                    createPeer(remoteUserId);
                    peer.offer();
                    startSignalPolling();
                    startStatusPolling();
                    if (callback != null) callback.onComplete(VlaSupabaseClient.Result.ok(callId, 200));
                } catch (Exception e) {
                    fail(callback, "ساخت تماس ناموفق بود.");
                    finishLocal();
                }
            });
        } catch (Exception e) {
            fail(callback, "آماده‌سازی تماس ناموفق بود.");
        }
    }

    public void accept(String incomingCallId, String callerId,
            VlaSupabaseClient.Callback<Boolean> callback) {
        if (active || factory == null || audio == null || !isUuid(incomingCallId) || !isUuid(callerId)) {
            if (callback != null) callback.onComplete(
                    VlaSupabaseClient.Result.<Boolean>fail("تماس ورودی معتبر نیست.", 400));
            return;
        }
        rpcStatus(incomingCallId, "accepted", accepted -> {
            if (!accepted.success) {
                if (callback != null) callback.onComplete(accepted);
                return;
            }
            callId = incomingCallId;
            active = true;
            watching = false;
            main.removeCallbacks(incomingTick);
            createPeer(callerId);
            startSignalPolling();
            startStatusPolling();
            if (callback != null) callback.onComplete(VlaSupabaseClient.Result.ok(Boolean.TRUE, 200));
        });
    }

    public void reject(String incomingCallId, VlaSupabaseClient.Callback<Boolean> callback) {
        rpcStatus(incomingCallId, "rejected", callback);
        lastIncomingId = incomingCallId;
    }

    private void createPeer(String remoteId) {
        peer = new VlaAudioPeer(factory, audio, VlaIceServers.publicStunServers(),
                signaling, callId, chatId, remoteId, new VlaAudioPeer.Listener() {
            @Override public void onState(org.webrtc.PeerConnection.IceConnectionState state) {
                listener.onState(state);
            }
            @Override public void onError(String error) { listener.onError(error); }
        });
    }

    private void startSignalPolling() {
        signalPoller = new VlaCallSignalPoller(signaling, callId,
                new VlaCallSignalPoller.Listener() {
            @Override public void onSignal(JSONObject signal) {
                if (peer != null) peer.receive(signal);
            }
            @Override public void onError(String error) { listener.onError(error); }
        });
        signalPoller.start();
    }

    private void startStatusPolling() {
        main.removeCallbacks(statusTick);
        main.postDelayed(statusTick, 1500);
    }

    private void pollCallStatus() {
        if (!active || callId == null) return;
        String id = callId;
        VlaSupabaseClient.requestRest("calls?select=status&id=eq." + Uri.encode(id)
                + "&limit=1", "GET", null, session, result -> {
            if (!active || !id.equals(callId)) return;
            if (result.success) {
                try {
                    JSONArray rows = new JSONArray(result.data);
                    if (rows.length() == 0) {
                        finishLocal();
                        listener.onEnded();
                        return;
                    }
                    String status = rows.getJSONObject(0).optString("status", "");
                    if ("ended".equals(status) || "rejected".equals(status)) {
                        finishLocal();
                        listener.onEnded();
                        return;
                    }
                } catch (Exception e) {
                    listener.onError("وضعیت تماس قابل‌خواندن نیست.");
                }
            } else {
                listener.onError(result.error);
            }
            if (active) main.postDelayed(statusTick, 1800);
        });
    }

    public void end() {
        if (!active || callId == null) return;
        String endingId = callId;
        finishLocal();
        rpcStatus(endingId, "ended", result -> {
            if (!result.success) listener.onError(result.error);
            listener.onEnded();
        });
    }

    public void stopWatching() {
        watching = false;
        main.removeCallbacks(incomingTick);
    }

    private void finishLocal() {
        active = false;
        main.removeCallbacks(statusTick);
        if (signalPoller != null) {
            signalPoller.stop();
            signalPoller = null;
        }
        if (peer != null) {
            peer.close();
            peer = null;
        }
    }

    private void rpcStatus(String id, String status, VlaSupabaseClient.Callback<Boolean> callback) {
        try {
            JSONObject args = new JSONObject();
            args.put("p_call_id", id);
            args.put("p_status", status);
            VlaSupabaseClient.requestRest("rpc/vlachati_set_direct_call_status", "POST",
                    args, session, result -> {
                if (callback == null) return;
                if (result.success) callback.onComplete(VlaSupabaseClient.Result.ok(Boolean.TRUE, result.statusCode));
                else callback.onComplete(VlaSupabaseClient.Result.<Boolean>fail(result.error, result.statusCode));
            });
        } catch (Exception e) {
            if (callback != null) callback.onComplete(
                    VlaSupabaseClient.Result.<Boolean>fail("تغییر وضعیت تماس ناموفق بود.", 0));
        }
    }

    private static void fail(VlaSupabaseClient.Callback<String> callback, String error) {
        if (callback != null) callback.onComplete(
                VlaSupabaseClient.Result.<String>fail(error, 0));
    }

    private static boolean isUuid(String value) {
        return value != null && value.matches(
                "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }
}
