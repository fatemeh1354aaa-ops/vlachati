package org.telegram.messenger;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import org.webrtc.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** One audio peer in a mesh call. All public methods must run on the main thread.
 * The caller owns the factory and local audio track, and routes incoming signals
 * by sender_id. Create one peer per remote participant.
 */
public final class VlaAudioPeer {
    public interface Listener {
        void onState(PeerConnection.IceConnectionState state);
        void onError(String error);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final VlaCallSignaling signaling;
    private final String callId, chatId, remoteId;
    private final Listener listener;
    private final List<IceCandidate> pending = new ArrayList<>();
    private PeerConnection pc;
    private boolean closed, remoteReady;

    /** Convenience constructor for direct one-to-one audio/video signaling peers. */
    public VlaAudioPeer(PeerConnectionFactory factory, AudioTrack localAudio,
            VlaCallSignaling signaling, String callId, String chatId,
            String remoteId, Listener listener) {
        this(factory, localAudio, VlaIceServers.publicStunServers(), signaling,
                callId, chatId, remoteId, listener);
    }

    public VlaAudioPeer(PeerConnectionFactory factory, AudioTrack localAudio,
            List<PeerConnection.IceServer> servers, VlaCallSignaling signaling,
            String callId, String chatId, String remoteId, Listener listener) {
        this.signaling = signaling;
        this.callId = callId;
        this.chatId = chatId;
        this.remoteId = remoteId;
        this.listener = listener;
        pc = factory.createPeerConnection(servers, new PeerConnection.Observer() {
            public void onSignalingChange(PeerConnection.SignalingState s) {}
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                main.post(() -> { if (!closed) listener.onState(s); });
            }
            public void onIceConnectionReceivingChange(boolean b) {}
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
            public void onIceCandidate(IceCandidate c) {
                main.post(() -> {
                    if (closed) return;
                    try {
                        JSONObject j = new JSONObject();
                        j.put("sdpMid", c.sdpMid == null ? JSONObject.NULL : c.sdpMid);
                        j.put("sdpMLineIndex", c.sdpMLineIndex);
                        j.put("candidate", c.sdp);
                        send("ice", j);
                    } catch (Exception e) { listener.onError("ICE serialization failed"); }
                });
            }
            public void onIceCandidatesRemoved(IceCandidate[] c) {}
            public void onAddStream(MediaStream s) {}
            public void onRemoveStream(MediaStream s) {}
            public void onDataChannel(DataChannel c) { c.close(); }
            public void onRenegotiationNeeded() {}
        });
        if (pc == null) throw new IllegalStateException("Could not create peer");
        pc.addTrack(localAudio, Collections.singletonList("audio"));
    }

    public void offer() {
        if (closed) return;
        pc.createOffer(new Observer() {
            @Override public void onCreateSuccess(SessionDescription s) {
                main.post(() -> setLocal(s));
            }
        }, new MediaConstraints());
    }

    private void setLocal(SessionDescription s) {
        if (closed) return;
        pc.setLocalDescription(new Observer() {
            @Override public void onSetSuccess() {
                main.post(() -> {
                    if (closed) return;
                    try {
                        send(s.type.canonicalForm(), new JSONObject().put("sdp", s.description));
                    } catch (Exception e) { listener.onError("SDP serialization failed"); }
                });
            }
        }, s);
    }

    public void receive(JSONObject row) {
        if (closed || !remoteId.equals(row.optString("sender_id"))
                || !callId.equals(row.optString("call_id"))) return;
        JSONObject p = row.optJSONObject("payload");
        if (p == null) return;
        String type = row.optString("signal_type");
        if ("ice".equals(type)) {
            String candidate = p.optString("candidate", "");
            if (candidate.isEmpty()) return;
            String mid = p.isNull("sdpMid") ? null : p.optString("sdpMid");
            IceCandidate c = new IceCandidate(mid, p.optInt("sdpMLineIndex"), candidate);
            if (!remoteReady) pending.add(c);
            else pc.addIceCandidate(c);
        } else if ("offer".equals(type) || "answer".equals(type)) {
            String sdp = p.optString("sdp", "");
            if (sdp.isEmpty()) return;
            boolean offer = "offer".equals(type);
            SessionDescription s = new SessionDescription(offer
                    ? SessionDescription.Type.OFFER : SessionDescription.Type.ANSWER, sdp);
            pc.setRemoteDescription(new Observer() {
                @Override public void onSetSuccess() {
                    main.post(() -> {
                        if (closed) return;
                        remoteReady = true;
                        for (IceCandidate c : pending) pc.addIceCandidate(c);
                        pending.clear();
                        if (offer) pc.createAnswer(new Observer() {
                            @Override public void onCreateSuccess(SessionDescription answer) {
                                main.post(() -> setLocal(answer));
                            }
                        }, new MediaConstraints());
                    });
                }
            }, s);
        }
    }

    private abstract class Observer implements SdpObserver {
        public void onCreateSuccess(SessionDescription s) {}
        public void onSetSuccess() {}
        public void onCreateFailure(String e) { main.post(() -> { if (!closed) listener.onError(e); }); }
        public void onSetFailure(String e) { main.post(() -> { if (!closed) listener.onError(e); }); }
    }

    private void send(String type, JSONObject payload) {
        signaling.send(callId, chatId, remoteId, type, payload, result -> {
            if (!closed && !result.success) listener.onError(result.error);
        });
    }

    public void close() {
        if (closed) return;
        closed = true;
        pending.clear();
        pc.close();
        pc.dispose();
        pc = null;
    }
}
