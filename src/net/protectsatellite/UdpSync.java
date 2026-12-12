// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** LAN broadcast between kiosks so only one answers a ring. Best-effort; a dropped packet keeps everything working. */
final class UdpSync implements AutoCloseable {
    interface Sink { void answered(); }
    static final String MAGIC = "KSP-DOORBELL-ANSWERED";
    private final int port;
    private final String token;
    final String kioskId;
    private final Sink sink;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread thread;
    private volatile DatagramSocket socket;

    UdpSync(int port, String token, Sink sink) { this(port, token, sink, UUID.randomUUID().toString()); }
    UdpSync(int port, String token, Sink sink, String kioskId) {
        this.port = port; this.token = token; this.sink = sink; this.kioskId = kioskId;
        thread = new Thread(this::run, "protect-ring-sync"); thread.setDaemon(true);
    }

    void start() { thread.start(); }

    void announceAnswered() {
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        try {
            byte[] data = (MAGIC + " " + kioskId + " " + token).getBytes(StandardCharsets.UTF_8);
            s.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), port));
        } catch (IOException ignored) { /* best-effort; the next answer broadcast will retry */ }
    }

    public void close() {
        if (!running.compareAndSet(true, false)) return;
        DatagramSocket s = socket; socket = null;
        if (s != null) s.close();
        thread.interrupt();
    }

    /** Package-private so unit tests can exercise the parser without opening a socket. */
    boolean accepts(String msg) {
        if (msg == null) return false;
        String[] parts = msg.trim().split(" ", 3);
        if (parts.length < 2 || !MAGIC.equals(parts[0])) return false;
        String senderId = parts[1];
        String senderToken = parts.length == 3 ? parts[2] : "";
        if (kioskId.equals(senderId)) return false; // ignore own broadcast reflected by the OS
        return token.equals(senderToken);
    }

    private void run() {
        long backoff = 2000;
        while (running.get()) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress((InetAddress) null, port));
                s.setBroadcast(true);
                socket = s;
                backoff = 2000;
                byte[] buf = new byte[512];
                while (running.get()) {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    s.receive(packet);
                    String msg = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                    if (accepts(msg)) sink.answered();
                }
            } catch (Exception ignored) {
                if (!running.get()) return;
            } finally {
                socket = null;
                if (s != null) try { s.close(); } catch (Exception ignored) {}
            }
            if (!running.get()) break;
            try { Thread.sleep(backoff); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            backoff = Math.min(backoff * 2, 60000);
        }
    }
}
