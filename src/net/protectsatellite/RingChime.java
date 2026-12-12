// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.media.*;
import java.util.Locale;
import me.jxl.kiosk.plugins.PluginHost;

/** Plays the doorbell chime, optionally repeated N times or looped until a deadline. Best-effort: never propagates playback errors. */
final class RingChime implements AutoCloseable {
    private final PluginHost host;
    private final Object lock = new Object();
    private MediaPlayer current;
    private String activeBundled = "", activeCustom = "";
    private int activeVolume, playsLeft;
    private long deadline;
    private volatile boolean disposed;

    RingChime(PluginHost host) { this.host = host; }

    /** Maps a bundled label to its MP3 asset. Legacy labels from 1.1.x/1.2.0 remain mapped so old settings keep working. */
    static String asset(String bundled) {
        switch (bundled) {
            case "Ding ding ding ding": return "sounds/dingdingdingding.mp3";
            case "Dingdong 2": return "sounds/dingdong2.mp3";
            case "Dingdong 3": return "sounds/dingdong3.mp3";
            case "Dingdong 4": return "sounds/dingdong4.mp3";
            case "Dingdong fast": return "sounds/dingdongfast.mp3";
            case "Doorbell": return "sounds/doorbell.mp3";
            case "Modern dingdong": return "sounds/modern_dingdong.mp3";
            case "Rrring": return "sounds/riiing.mp3";
            // Legacy labels from 1.1.x/1.2.0; same files, preserved for upgrades.
            case "Ding dong": return "sounds/dingdong2.mp3";
            case "Classic": return "sounds/doorbell.mp3";
            case "Chime": return "sounds/riiing.mp3";
            default: return "sounds/dingdong2.mp3";
        }
    }

    /** Count-based (repeatSeconds=0) plays exactly that many times; duration-based (repeatCount=0) loops until the deadline. */
    void play(String bundled, String customPath, int volumePercent, int repeatCount, int repeatSeconds) {
        if (disposed) return;
        stopActive();
        synchronized (lock) {
            activeBundled = bundled; activeCustom = customPath; activeVolume = volumePercent;
            if (repeatSeconds > 0) { playsLeft = Integer.MAX_VALUE; deadline = System.currentTimeMillis() + repeatSeconds * 1000L; }
            else { playsLeft = Math.max(1, repeatCount); deadline = 0; }
        }
        playOne();
    }

    private void playOne() {
        String bundled, customPath; int volumePercent;
        synchronized (lock) {
            if (disposed || playsLeft <= 0) return;
            if (deadline > 0 && System.currentTimeMillis() >= deadline) { playsLeft = 0; return; }
            playsLeft--;
            bundled = activeBundled; customPath = activeCustom; volumePercent = activeVolume;
        }
        float volume = Math.max(0f, Math.min(1f, volumePercent / 100f));
        if (volume == 0f) return;
        MediaPlayer player = new MediaPlayer();
        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            player.setVolume(volume, volume);
            player.setOnCompletionListener(mp -> { release(mp); playOne(); });
            player.setOnErrorListener((mp, what, extra) -> { release(mp); return true; });
            if (!customPath.isEmpty()) player.setDataSource(customPath);
            else player.setDataSource(host.assetPath(asset(bundled)));
            player.prepare();
            synchronized (lock) {
                if (disposed) { player.release(); return; }
                current = player;
            }
            player.start();
        } catch (Throwable ignored) { try { player.release(); } catch (Throwable ignored2) {} }
    }

    /** Cancels any active repeat loop. Called when the user closes the viewer. */
    void stop() {
        synchronized (lock) { playsLeft = 0; deadline = 0; }
        stopActive();
    }

    private void release(MediaPlayer mp) {
        synchronized (lock) { if (current == mp) current = null; }
        try { mp.release(); } catch (Throwable ignored) {}
    }

    private void stopActive() {
        MediaPlayer old; synchronized (lock) { old = current; current = null; }
        if (old == null) return;
        try { old.stop(); } catch (Throwable ignored) {}
        try { old.release(); } catch (Throwable ignored) {}
    }

    public void close() { disposed = true; stop(); }
}
