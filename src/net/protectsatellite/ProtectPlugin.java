// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.content.Context;
import android.view.View;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import me.jxl.kiosk.plugins.*;

public final class ProtectPlugin implements KioskPlugin {
    private volatile PluginHost host;
    private volatile Settings settings;
    private volatile CameraView view;
    private volatile SetupView setupView;
    private HaLocks locks;
    private volatile int setupToken = -1;
    private volatile boolean setupReturnsToViewer;
    private final Object configLock = new Object();
    private Map<String, Object> values;
    private int configRevision;
    private RemoteSetupAdapter remoteSetup;
    private final AtomicInteger generation = new AtomicInteger();
    private volatile RingListener ringListener;
    private volatile RingChime ringChime;
    private volatile UdpSync ringSync;
    private volatile boolean ringSensorPublished;
    private volatile String ringStatus = "";
    private ScheduledExecutorService ringSchedule;

    public void start(PluginHost host, Map<String, Object> values) {
        this.host = host;
        // Rewrite legacy 1.1.x/1.2.0 chime labels to the new ones so the manifest picker shows a current option.
        Map<String, Object> migrated = new java.util.HashMap<>(values);
        Object storedSound = migrated.get("ringSound");
        String mapped = null;
        if ("Ding dong".equals(storedSound)) mapped = "Dingdong 2";
        else if ("Classic".equals(storedSound)) mapped = "Doorbell";
        else if ("Chime".equals(storedSound)) mapped = "Rrring";
        if (mapped != null) {
            migrated.put("ringSound", mapped);
            try { host.saveSettings(migrated); } catch (RuntimeException | LinkageError ignored) {}
        }
        settings = new Settings(migrated); this.values = migrated;
        locks = new HaLocks(host, new HaLocks.Listener() {
            public void changed(String state, boolean busy) { CameraView current = view; if (current != null) current.lockStatus(state, busy); }
            public void error(String message) { CameraView current = view; if (current != null) current.showError(message); }
        });
        locks.select(settings.lockEntity);
        remoteSetup = new RemoteSetupAdapter(host, this.values, this::saveRemote);
        ringChime = new RingChime(host);
        ringSchedule = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "protect-ring-schedule"); t.setDaemon(true); return t; });
        restartRingListener();
        restartRingSync();
        status("Open Protect doorbell to view or set up your connection");
    }
    public void configure(Map<String, Object> values) {
        Map<String, Object> next = TalkbackAddress.changedSelection(values, settings);
        Settings candidate = new Settings(next); hide();
        synchronized (configLock) { settings = candidate; this.values = next; configRevision++; if (!next.equals(values) && host != null) SettingsSave.apply(host, values, next); }
        remoteSetup.configured(next);
        locks.select(candidate.lockEntity);
        restartRingListener();
        restartRingSync();
        status("Settings saved");
    }
    public void execute(String command, Map<String, Object> arguments) {
        if ("setup".equals(command)) { setup(""); return; } // Legacy internal alias, no separate menu action.
        if ("hide".equals(command)) { hide(); return; }
        if (!"show".equals(command)) throw new IllegalArgumentException("Unknown Protect plugin command");
        Settings snapshot = settings;
        try { snapshot.requireCamera(); } catch (Exception e) { setup(Failures.describe(e, "Configure the connection before opening the viewer")); return; }
        // Ring auto-open passes fromRing=true so one kiosk racing another doesn't silence every chime immediately; broadcast only on explicit human opens.
        boolean fromRing = arguments != null && Boolean.TRUE.equals(arguments.get("fromRing"));
        hide();
        final int token = generation.get(); PluginHost h = host; if (h == null) return;
        h.showOverlay("camera", OverlaySpec.fullScreen().closeOnBack(true), new OverlayFactory() {
            public View create(Context context, KsTheme theme) {
                final CameraView[] owner = new CameraView[1];
                CameraView created = new CameraView(context, theme, snapshot,
                    () -> { if (generation.get() == token && view == owner[0]) { stopChimeLoop(); hide(); } },
                    reason -> { if (generation.get() == token && view == owner[0]) { if (!reason.isEmpty()) remoteSetup.failed(snapshot); setup(reason, reason.isEmpty()); } },
                    (source, address) -> view == owner[0] && rememberAddress(source, address, token),
                    () -> { if (generation.get() == token && view == owner[0]) locks.toggle(); },
                    (cameras, streams) -> { if (generation.get() == token && view == owner[0]) remoteSetup.discovered(snapshot, cameras, streams); });
                owner[0] = created;
                if (generation.get() != token || host == null) { created.dispose(); return created; }
                view = created; locks.refresh(); return created;
            }
            public void onDestroy(View destroyed) {
                if (destroyed instanceof CameraView) ((CameraView) destroyed).dispose();
                if (view == destroyed) { view = null; locks.cancelAction(); }
            }
            public void onThemeChanged(View changed, KsTheme theme) { if (changed instanceof CameraView) ((CameraView) changed).applyTheme(theme); }
        });
        if (!fromRing) announceAnswered();
    }
    private boolean rememberAddress(Settings source, String address, int token) {
        synchronized (configLock) {
            if (host == null || generation.get() != token || !TalkbackAddress.current(source, settings)) return false;
            if (address.equals(settings.cameraAddress)) return true;
            Map<String, Object> next = new java.util.HashMap<>(values); next.put("cameraAddress", address);
            Settings candidate = new Settings(next);
            SettingsSave.apply(host, values, next);
            values = next; settings = candidate; configRevision++;
            return true;
        }
    }
    private boolean saveRemote(Settings source, Map<String, Object> patch) {
        synchronized (configLock) {
            if (host == null || !TalkbackAddress.current(source, settings)) return false;
            if (patch.isEmpty()) return true;
            for (String key : patch.keySet()) if (!"certificatePin".equals(key) && !"certificatePinConsole".equals(key) && !"connectionState".equals(key)) return false;
            Map<String, Object> next = new java.util.HashMap<>(values); next.putAll(patch); Settings candidate = new Settings(next);
            SettingsSave.apply(host, values, next); values = next; settings = candidate; configRevision++; return true;
        }
    }
    private void setup(String reason) {
        setup(reason, false);
    }
    private void setup(String reason, boolean returnToViewer) {
        hide();
        final int token = generation.get(); final int revision; final Map<String, Object> snapshot;
        setupToken = token; setupReturnsToViewer = returnToViewer;
        synchronized (configLock) { revision = configRevision; snapshot = new java.util.HashMap<>(values); }
        PluginHost h = host; if (h == null) return;
        h.showOverlay("setup", OverlaySpec.fullScreen().closeOnBack(true), new OverlayFactory() {
            public View create(Context context, KsTheme theme) {
                final SetupView[] owner = new SetupView[1];
                SetupView created = new SetupView(context, theme, snapshot, reason, selected -> {
                    synchronized (configLock) {
                        if (host == null || setupView != owner[0] || generation.get() != token || configRevision != revision) return false;
                        Settings candidate = new Settings(selected);
                        SettingsSave.apply(host, values, selected);
                        values = new java.util.HashMap<>(selected); settings = candidate; configRevision++;
                        locks.select(candidate.lockEntity);
                        status("Doorbell settings saved");
                    }
                    remoteSetup.configured(selected); restartRingListener(); return true;
                }, () -> { if (setupView == owner[0]) closeSetup(token, returnToViewer); }, () -> { if (generation.get() == token && setupView == owner[0]) execute("show", java.util.Collections.emptyMap()); },
                    () -> { if (generation.get() == token && setupView == owner[0]) hide(); },
                    () -> { if (setupView == owner[0]) previewChimeFromPreferences(setupView); }, locks);
                owner[0] = created;
                if (generation.get() != token || host == null) { created.dispose(); return created; }
                setupView = created; return created;
            }
            public void onDestroy(View destroyed) {
                if (destroyed instanceof SetupView) ((SetupView) destroyed).dispose();
                if (setupView == destroyed) setupView = null;
            }
            public void onThemeChanged(View changed, KsTheme theme) { if (changed instanceof SetupView) ((SetupView) changed).applyTheme(theme); }
        });
    }
    private void closeSetup(int token, boolean returnToViewer) {
        if (generation.get() != token) return;
        if (returnToViewer) execute("show", java.util.Collections.emptyMap()); else hide();
    }
    private void status(String message) {
        PluginHost h = host; if (h == null) return;
        h.status(DisplayText.limit(message, 1000), false);
    }
    private void hide() {
        setupToken = -1;
        generation.incrementAndGet(); CameraView current = view; view = null;
        if (locks != null) { locks.cancelAction(); locks.closePicker(); }
        if (current != null) { current.stopTransports(); current.post(current::dispose); }
        SetupView setup = setupView; setupView = null;
        if (setup != null) { setup.cancelWork(); setup.post(setup::dispose); }
        PluginHost h = host; if (h != null) { h.hideOverlay("camera"); h.hideOverlay("setup"); }
    }
    /** User-dismissed chime loop: announce so peer kiosks silence too. Receive-driven stops call stopChimeLoop(false) instead. */
    private void stopChimeLoop() { stopChimeLoop(true); }
    private void stopChimeLoop(boolean announce) {
        RingChime chime = ringChime; if (chime != null) chime.stop();
        if (announce) announceAnswered();
    }
    private void announceAnswered() {
        UdpSync sync = ringSync; if (sync != null) sync.announceAnswered();
    }
    private void onAnswered() {
        RingChime chime = ringChime; if (chime != null) chime.stop();
        status("Doorbell handled on another kiosk");
    }
    private void previewChimeFromPreferences(SetupView view) {
        RingChime chime = ringChime; if (chime == null) return;
        Map<String, Object> merged;
        synchronized (configLock) { merged = new java.util.HashMap<>(values); }
        merged.putAll(view.currentPreferences());
        try { Settings preview = new Settings(merged); chime.play(preview.ringSound, preview.ringCustomPath, preview.ringVolume, 1, 0); }
        catch (Exception ignored) { /* Preview is best-effort; invalid in-progress edits are silently skipped. */ }
    }
    private void previewChimeFromSaved() {
        RingChime chime = ringChime; if (chime == null) return;
        Settings snapshot = settings; chime.play(snapshot.ringSound, snapshot.ringCustomPath, snapshot.ringVolume, 1, 0);
    }
    private void restartRingListener() {
        RingListener old = ringListener; ringListener = null;
        if (old != null) old.close();
        Settings snapshot = settings; PluginHost h = host;
        if (h == null) return;
        boolean canListen = snapshot.ringDetect && !snapshot.console.getHost().endsWith(".invalid")
            && !snapshot.apiKey.isEmpty() && !snapshot.cameraId.isEmpty();
        if (!canListen) {
            if (ringSensorPublished) { try { h.removeBinarySensor("doorbell_ring"); } catch (RuntimeException | LinkageError ignored) {} ringSensorPublished = false; }
            return;
        }
        try { h.publishBinarySensor("doorbell_ring", "Doorbell ring", "", Boolean.FALSE); ringSensorPublished = true; }
        catch (RuntimeException | LinkageError ignored) { /* Entities are optional on older hosts; detection still works locally. */ }
        try {
            SecureTransport tls = new SecureTransport(snapshot);
            final RingListener[] owner = new RingListener[1];
            RingListener candidate = new RingListener(snapshot, tls, new RingListener.Sink() {
                public void ring(long timestamp) { if (host != null && ringListener == owner[0]) handleRing(); }
                public void status(boolean connected, String message) {
                    if (host == null || ringListener != owner[0]) return;
                    String prefix = connected ? "Doorbell detection connected" : "Doorbell detection: ";
                    ringStatus = connected ? prefix : (prefix + message);
                    ProtectPlugin.this.status(ringStatus);
                }
            });
            owner[0] = candidate;
            ringListener = candidate;
            candidate.start();
        } catch (Exception ignored) { /* Starting is best-effort; the viewer and setup remain usable. */ }
    }
    private void restartRingSync() {
        UdpSync old = ringSync; ringSync = null;
        if (old != null) old.close();
        Settings snapshot = settings;
        if (snapshot == null || !snapshot.ringSyncEnabled || !snapshot.ringDetect) return;
        try {
            final UdpSync[] owner = new UdpSync[1];
            UdpSync candidate = new UdpSync(snapshot.ringSyncPort, snapshot.ringSyncToken,
                () -> { if (ringSync == owner[0]) onAnswered(); });
            owner[0] = candidate;
            ringSync = candidate;
            candidate.start();
        } catch (Exception ignored) { /* Best-effort; detection still works locally without sync. */ }
    }
    private void handleRing() {
        Settings snapshot = settings; PluginHost h = host;
        if (h == null) return;
        status("Doorbell ring detected");
        if (ringSensorPublished) try { h.publishBinarySensor("doorbell_ring", "Doorbell ring", "", Boolean.TRUE); } catch (RuntimeException | LinkageError ignored) {}
        ScheduledExecutorService schedule = ringSchedule;
        if (schedule != null && ringSensorPublished) try {
            schedule.schedule(() -> {
                PluginHost later = host;
                if (later == null || !ringSensorPublished) return;
                try { later.publishBinarySensor("doorbell_ring", "Doorbell ring", "", Boolean.FALSE); } catch (RuntimeException | LinkageError ignored) {}
            }, 3, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {}
        // Open the viewer FIRST: execute("show") hides any old overlay, which would otherwise cancel a chime we just started.
        if (snapshot.ringOpensViewer()) {
            try { execute("show", Collections.singletonMap("fromRing", Boolean.TRUE)); } catch (RuntimeException ignored) {}
        }
        if (snapshot.ringPlaysChime()) {
            RingChime chime = ringChime;
            if (chime != null) chime.play(snapshot.ringSound, snapshot.ringCustomPath, snapshot.ringVolume, snapshot.ringRepeatCount, snapshot.ringRepeatSeconds);
        }
    }
    public void onEvent(String event, Map<String, Object> payload) {
        if ("settings.button".equals(event) && "previewChime".equals(payload.get("id"))) {
            previewChimeFromSaved();
            PluginHost h = host; Object run = payload.get("run");
            if (h != null && run instanceof String) try { h.setupResult((String) run, "success", "Playing chime preview"); } catch (Exception ignored) {}
            return;
        }
        if (event.startsWith("settings.") && remoteSetup != null) {
            final Map<String, Object> snapshot;
            synchronized (configLock) { snapshot = new java.util.HashMap<>(values); }
            if (remoteSetup.event(event, payload, snapshot)) return;
        }
        if (locks != null) locks.event(event, payload);
        if ("overlay.closed".equals(event)) {
            if ("setup".equals(payload.get("key"))) closeSetup(setupToken, setupReturnsToViewer);
            else if ("camera".equals(payload.get("key")) && view != null) { stopChimeLoop(); hide(); }
        }
    }
    public void stop() {
        // The SDK revokes host access before stop. Resource cleanup must not call it.
        RingListener ring = ringListener; ringListener = null;
        if (ring != null) ring.close();
        UdpSync sync = ringSync; ringSync = null;
        if (sync != null) sync.close();
        RingChime chime = ringChime; ringChime = null;
        if (chime != null) chime.close();
        ScheduledExecutorService schedule = ringSchedule; ringSchedule = null;
        if (schedule != null) schedule.shutdownNow();
        ringSensorPublished = false;
        generation.incrementAndGet(); synchronized (configLock) { host = null; configRevision++; } remoteSetup.close();
        if (locks != null) locks.stop();
        SetupView setup = setupView; setupView = null;
        if (setup != null) { setup.cancelWork(); setup.post(setup::dispose); }
        CameraView current = view; view = null; if (current != null) { current.stopTransports(); current.post(current::dispose); }
    }
}
