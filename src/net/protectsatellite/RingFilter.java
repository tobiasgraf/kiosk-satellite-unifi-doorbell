// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import org.json.*;

/** Interprets Protect integration events. "add" messages for modelKey=event, type=ring, matching the configured camera. */
final class RingFilter {
    private final String cameraId;
    private final long cooldownMs;
    private long last;

    RingFilter(String cameraId, int cooldownSeconds) {
        this.cameraId = cameraId;
        this.cooldownMs = Math.max(1, cooldownSeconds) * 1000L;
    }

    /** Returns the ring timestamp (ms) if this message should trigger, or 0 if it should be ignored. */
    synchronized long consider(byte[] payload, long now) {
        if (payload.length == 0 || payload.length > WebSocketCodec.MAX_PAYLOAD) return 0;
        Object parsed;
        try { parsed = new JSONTokener(new String(payload, "UTF-8")).nextValue(); }
        catch (Exception e) { return 0; }
        if (!(parsed instanceof JSONObject)) return 0;
        JSONObject root = (JSONObject) parsed;
        // Only initial "add" messages count as a new ring: later "update" entries only annotate the same event.
        if (!"add".equals(root.optString("type"))) return 0;
        JSONObject item = root.optJSONObject("item");
        if (item == null) return 0;
        if (!"event".equals(item.optString("modelKey"))) return 0;
        if (!"ring".equals(item.optString("type"))) return 0;
        if (!cameraId.equals(item.optString("device"))) return 0;
        // Cooldown applies to repeated presses within the user-configured window.
        if (last != 0 && now - last < cooldownMs) return 0;
        last = now;
        long start = item.optLong("start", now);
        return start > 0 ? start : now;
    }
}
