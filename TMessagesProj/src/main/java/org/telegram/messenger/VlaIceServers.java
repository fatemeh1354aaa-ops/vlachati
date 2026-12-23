package org.telegram.messenger;

import org.webrtc.PeerConnection;
import java.util.ArrayList;
import java.util.List;

/** Shared ICE configuration for VlaChati WebRTC calls.
 * Public STUN is a best-effort fallback only. Production TURN credentials must
 * be short-lived and supplied by a trusted backend, never embedded in the APK.
 */
public final class VlaIceServers {
    private VlaIceServers() {}

    public static List<PeerConnection.IceServer> publicStunServers() {
        ArrayList<PeerConnection.IceServer> servers = new ArrayList<>();
        servers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        return servers;
    }

    /** Build an ICE list with optional short-lived TURN credentials from a trusted backend. */
    public static List<PeerConnection.IceServer> withOptionalTurn(
            String turnUrl, String username, String credential) {
        ArrayList<PeerConnection.IceServer> servers = new ArrayList<>(publicStunServers());
        if (turnUrl != null && !turnUrl.trim().isEmpty()
                && username != null && !username.isEmpty()
                && credential != null && !credential.isEmpty()) {
            servers.add(PeerConnection.IceServer.builder(turnUrl.trim())
                    .setUsername(username).setPassword(credential).createIceServer());
        }
        return servers;
    }
}
