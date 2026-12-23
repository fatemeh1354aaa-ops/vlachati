package org.telegram.messenger;

import android.os.Looper;
import org.json.JSONObject;
import org.webrtc.AudioTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import java.util.*;

/** Audio-only mesh for an already joined call. Main-thread API.
 * The caller supplies the authorized participant IDs and owns the factory/track.
 * Call updateMembers whenever membership changes, and close on leaving.
 */
public final class VlaAudioMesh {
    public interface Listener {
        void onState(String peerId, PeerConnection.IceConnectionState state);
        void onError(String error);
    }
    private final String self, callId, chatId;
    private final PeerConnectionFactory factory;
    private final AudioTrack audio;
    private final List<PeerConnection.IceServer> servers;
    private final VlaCallSignaling signaling;
    private final Listener listener;
    private final Map<String,VlaAudioPeer> peers = new HashMap<>();
    private final VlaCallSignalPoller poller;
    private boolean closed;

    public VlaAudioMesh(PeerConnectionFactory factory, AudioTrack audio,
            List<PeerConnection.IceServer> servers, VlaSupabaseClient.Session session,
            String callId, String chatId, Listener listener) {
        this.factory = factory;
        this.audio = audio;
        this.servers = servers;
        this.self = session.userId;
        this.callId = callId;
        this.chatId = chatId;
        this.listener = listener;
        signaling = new VlaCallSignaling(session);
        poller = new VlaCallSignalPoller(signaling, callId, new VlaCallSignalPoller.Listener() {
            public void onSignal(JSONObject signal) {
                if (!chatId.equals(signal.optString("chat_id"))) return;
                VlaAudioPeer peer = peers.get(signal.optString("sender_id"));
                if (peer != null) peer.receive(signal);
            }
            public void onError(String error) { listener.onError(error); }
        });
    }

    private void checkMain() {
        if (Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Use main thread");
    }

    public void updateMembers(Collection<String> ids) {
        checkMain();
        if (closed) return;
        Set<String> wanted = new HashSet<>(ids);
        wanted.remove(self);
        Iterator<Map.Entry<String,VlaAudioPeer>> it = peers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String,VlaAudioPeer> entry = it.next();
            if (!wanted.contains(entry.getKey())) {
                entry.getValue().close();
                it.remove();
            }
        }
        for (String id : wanted) {
            if (id == null || id.isEmpty() || peers.containsKey(id)) continue;
            try {
                VlaAudioPeer peer = new VlaAudioPeer(factory, audio, servers, signaling,
                        callId, chatId, id, new VlaAudioPeer.Listener() {
                    public void onState(PeerConnection.IceConnectionState state) {
                        listener.onState(id, state);
                    }
                    public void onError(String error) { listener.onError(error); }
                });
                peers.put(id, peer);
                // Only one side offers, avoiding simultaneous offers.
                if (self.compareTo(id) < 0) peer.offer();
            } catch (RuntimeException e) { listener.onError("Could not create audio peer"); }
        }
        poller.start();
    }

    public void setMuted(boolean muted) {
        checkMain();
        if (!closed) audio.setEnabled(!muted);
    }

    public void close() {
        checkMain();
        if (closed) return;
        closed = true;
        poller.stop();
        for (VlaAudioPeer peer : peers.values()) peer.close();
        peers.clear();
    }
}
