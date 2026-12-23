/*
 * Lightweight Supabase Realtime client for VlaChati chat updates.
 *
 * Uses the existing pinned nv-websocket-client dependency and the user's
 * Supabase JWT. Row visibility remains controlled by Postgres RLS.
 */
package org.telegram.messenger;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketException;
import com.neovisionaries.ws.client.WebSocketFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

public final class VlaSupabaseRealtime {
    public interface Listener {
        void onChange();
        void onConnectionState(boolean connected);
    }

    private static final long HEARTBEAT_MS = 25000L;
    private static final long RECONNECT_MS = 5000L;

    private final VlaSupabaseClient.Session session;
    private final String chatId;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile WebSocket socket;
    private volatile boolean joined;
    private int ref = 1;

    private final Runnable reconnectTask = this::connect;
    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            if (stopped.get() || socket == null || !joined) return;
            try {
                JSONObject heartbeat = new JSONObject();
                heartbeat.put("topic", "phoenix");
                heartbeat.put("event", "heartbeat");
                heartbeat.put("payload", new JSONObject());
                heartbeat.put("ref", String.valueOf(nextRef()));
                socket.sendText(heartbeat.toString());
            } catch (Exception ignored) {
            }
            if (!stopped.get()) handler.postDelayed(this, HEARTBEAT_MS);
        }
    };

    public VlaSupabaseRealtime(VlaSupabaseClient.Session session, String chatId, Listener listener) {
        this.session = session;
        this.chatId = chatId;
        this.listener = listener;
    }

    public void start() {
        if (session == null || session.accessToken == null || session.accessToken.isEmpty()
                || chatId == null || chatId.isEmpty()) {
            notifyState(false);
            return;
        }
        stopped.set(false);
        connect();
    }

    private void connect() {
        if (stopped.get()) return;
        try {
            String url = Uri.parse(VlaSupabaseClient.PROJECT_URL).buildUpon()
                    .scheme("wss")
                    .appendPath("realtime")
                    .appendPath("v1")
                    .appendPath("websocket")
                    .appendQueryParameter("apikey", VlaSupabaseClient.PUBLISHABLE_KEY)
                    .appendQueryParameter("vsn", "1.0.0")
                    .build().toString();

            WebSocket next = new WebSocketFactory()
                    .setConnectionTimeout(15000)
                    .createSocket(url, 15000);
            next.addListener(new WebSocketAdapter() {
                @Override
                public void onConnected(WebSocket websocket, java.util.Map<String,
                        java.util.List<String>> headers) {
                    if (stopped.get()) {
                        websocket.disconnect();
                        return;
                    }
                    socket = websocket;
                    joined = false;
                    sendJoin(websocket);
                }

                @Override
                public void onTextMessage(WebSocket websocket, String message) {
                    handleMessage(websocket, message);
                }

                @Override
                public void onDisconnected(WebSocket websocket,
                        com.neovisionaries.ws.client.WebSocketFrame serverCloseFrame,
                        com.neovisionaries.ws.client.WebSocketFrame clientCloseFrame,
                        boolean closedByServer) {
                    joined = false;
                    notifyState(false);
                    if (!stopped.get()) handler.postDelayed(reconnectTask, RECONNECT_MS);
                }

                @Override
                public void onError(WebSocket websocket, WebSocketException cause) {
                    joined = false;
                    notifyState(false);
                    if (!stopped.get()) handler.postDelayed(reconnectTask, RECONNECT_MS);
                }
            });
            socket = next;
            next.connectAsynchronously();
        } catch (Exception error) {
            joined = false;
            notifyState(false);
            if (!stopped.get()) handler.postDelayed(reconnectTask, RECONNECT_MS);
        }
    }

    private void sendJoin(WebSocket websocket) {
        try {
            JSONArray changes = new JSONArray();
            changes.put(changeFilter("messages"));
            changes.put(changeFilter("message_attachments"));

            JSONObject config = new JSONObject();
            config.put("broadcast", new JSONObject().put("ack", false).put("self", false));
            config.put("presence", new JSONObject().put("key", ""));
            config.put("postgres_changes", changes);

            JSONObject payload = new JSONObject();
            payload.put("config", config);
            payload.put("access_token", session.accessToken);

            JSONObject join = new JSONObject();
            join.put("topic", "realtime:vlachati-chat-" + chatId);
            join.put("event", "phx_join");
            join.put("payload", payload);
            join.put("ref", String.valueOf(nextRef()));
            join.put("join_ref", "1");
            websocket.sendText(join.toString());
        } catch (Exception error) {
            websocket.disconnect();
        }
    }

    private JSONObject changeFilter(String table) throws Exception {
        JSONObject filter = new JSONObject();
        filter.put("event", "*");
        filter.put("schema", "public");
        filter.put("table", table);
        filter.put("filter", "chat_id=eq." + chatId);
        return filter;
    }

    private void handleMessage(WebSocket websocket, String raw) {
        try {
            JSONObject envelope = new JSONObject(raw);
            String event = envelope.optString("event", "");
            if ("phx_reply".equals(event)) {
                JSONObject payload = envelope.optJSONObject("payload");
                if (payload != null && "ok".equals(payload.optString("status", ""))) {
                    joined = true;
                    notifyState(true);
                    handler.removeCallbacks(heartbeatTask);
                    handler.post(heartbeatTask);
                }
                return;
            }
            if ("postgres_changes".equals(event) || raw.contains("\"postgres_changes\"")) {
                notifyChange();
            }
        } catch (Exception ignored) {
            // Ignore protocol frames that are not JSON event envelopes.
        }
    }

    private synchronized int nextRef() {
        return ref++;
    }

    private void notifyChange() {
        if (listener != null) handler.post(() -> {
            if (!stopped.get()) listener.onChange();
        });
    }

    private void notifyState(boolean connected) {
        if (listener != null) handler.post(() -> {
            if (!stopped.get()) listener.onConnectionState(connected);
        });
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        handler.removeCallbacks(reconnectTask);
        handler.removeCallbacks(heartbeatTask);
        joined = false;
        WebSocket current = socket;
        socket = null;
        if (current != null) {
            try { current.disconnect(); } catch (Exception ignored) { }
        }
    }
}
