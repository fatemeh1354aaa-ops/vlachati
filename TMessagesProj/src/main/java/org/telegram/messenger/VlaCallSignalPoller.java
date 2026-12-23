package org.telegram.messenger;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;

/** Polls the signaling transport while a call is active. Use on the main thread. */
public final class VlaCallSignalPoller {
    public interface Listener {
        void onSignal(JSONObject signal);
        void onError(String error);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final VlaCallSignaling transport;
    private final String callId;
    private final Listener listener;
    private final Set<String> seen = new HashSet<>();
    private boolean running;
    private int generation;
    private final Runnable tick = () -> poll();

    public VlaCallSignalPoller(VlaCallSignaling transport, String callId, Listener listener) {
        this.transport = transport;
        this.callId = callId;
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        generation++;
        main.post(tick);
    }

    public void stop() {
        running = false;
        generation++;
        main.removeCallbacks(tick);
        seen.clear();
    }

    private void poll() {
        if (!running) return;
        final int current = generation;
        transport.fetch(callId, result -> {
            if (!running || current != generation) return;
            if (result.success) {
                try {
                    JSONArray rows = new JSONArray(result.data);
                    for (int i = 0; i < rows.length(); i++) {
                        if (!running || current != generation) return;
                        JSONObject row = rows.optJSONObject(i);
                        if (row == null) continue;
                        String id = row.optString("id", "");
                        if (!id.isEmpty() && seen.add(id)) listener.onSignal(row);
                    }
                } catch (Exception e) {
                    listener.onError("Invalid call signal response");
                }
            } else {
                listener.onError(result.error);
            }
            if (running && current == generation) main.postDelayed(tick, 1000);
        });
    }
}
