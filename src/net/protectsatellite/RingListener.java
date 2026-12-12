// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.*;

/** Background listener for Protect integration doorbell events. Keeps reconnecting while enabled. */
final class RingListener implements AutoCloseable {
    interface Sink { void ring(long timestamp); void status(boolean connected, String message); }
    private final Settings settings;
    private final SecureTransport tls;
    private final Sink sink;
    private final RingFilter filter;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final SecureRandom random = new SecureRandom();
    private final Thread thread;
    private volatile Socket socket;

    RingListener(Settings settings, SecureTransport tls, Sink sink) {
        this.settings = settings; this.tls = tls; this.sink = sink;
        this.filter = new RingFilter(settings.cameraId, settings.ringCooldown);
        thread = new Thread(this::run, "protect-ring-listener"); thread.setDaemon(true);
    }

    void start() { thread.start(); }

    public void close() {
        if (!running.compareAndSet(true, false)) return;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        thread.interrupt();
    }

    private void run() {
        long backoff = 2000;
        while (running.get()) {
            try {
                connectAndRead();
                backoff = 2000;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); break;
            } catch (Exception e) {
                if (!running.get()) break;
                sink.status(false, Failures.describe(e, "Doorbell listener disconnected"));
            }
            if (!running.get()) break;
            try { Thread.sleep(backoff); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            backoff = Math.min(backoff * 2, 60000);
        }
    }

    private void connectAndRead() throws Exception {
        URI base = settings.console;
        int port = base.getPort() > 0 ? base.getPort() : 443;
        String host = base.getHost();
        Socket raw = new Socket();
        SSLSocket secure = null;
        try {
            raw.connect(new InetSocketAddress(host, port), 8000);
            secure = (SSLSocket) tls.factory.createSocket(raw, host, port, true);
            SSLParameters params = secure.getSSLParameters();
            // With a pin the TrustManager verifies identity by fingerprint; without a pin default HTTPS verification applies.
            if (settings.certificatePin.isEmpty()) params.setEndpointIdentificationAlgorithm("HTTPS");
            else params.setEndpointIdentificationAlgorithm(null);
            secure.setSSLParameters(params);
            // 65s read timeout tolerates Protect's periodic keepalive; a stalled socket then reconnects.
            secure.setSoTimeout(65000);
            secure.startHandshake();
            socket = secure;
            handshake(secure, host, port);
            sink.status(true, "Listening for doorbell presses");
            readLoop(secure);
        } finally {
            socket = null;
            if (secure != null) try { secure.close(); } catch (IOException ignored) {}
            try { raw.close(); } catch (IOException ignored) {}
        }
    }

    private void handshake(Socket s, String host, int port) throws IOException {
        OutputStream out = s.getOutputStream();
        String nonce = WebSocketCodec.nonce(random);
        String path = "/proxy/protect/integration/v1/subscribe/events";
        String hostHeader = host + (port == 443 ? "" : ":" + port);
        StringBuilder req = new StringBuilder(256)
            .append("GET ").append(path).append(" HTTP/1.1\r\n")
            .append("Host: ").append(hostHeader).append("\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Key: ").append(nonce).append("\r\n")
            .append("Sec-WebSocket-Version: 13\r\n")
            .append("X-API-KEY: ").append(settings.apiKey).append("\r\n")
            .append("\r\n");
        out.write(req.toString().getBytes("US-ASCII")); out.flush();
        WebSocketCodec.verifyHandshake(s.getInputStream(), nonce);
    }

    private void readLoop(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        ByteArrayOutputStream buffer = null;
        int bufferedOpcode = 0;
        while (running.get()) {
            WebSocketCodec.Frame frame = WebSocketCodec.readFrame(in);
            switch (frame.opcode) {
                case WebSocketCodec.OP_PING:
                    synchronized (out) { WebSocketCodec.writeFrame(out, WebSocketCodec.OP_PONG, frame.payload, random); }
                    break;
                case WebSocketCodec.OP_PONG:
                    break;
                case WebSocketCodec.OP_CLOSE:
                    try { synchronized (out) { WebSocketCodec.writeFrame(out, WebSocketCodec.OP_CLOSE, new byte[0], random); } }
                    catch (IOException ignored) {}
                    return;
                case WebSocketCodec.OP_TEXT:
                case WebSocketCodec.OP_BINARY:
                    if (buffer != null) throw new IOException("Unexpected new WebSocket frame mid-message");
                    if (frame.fin) handle(frame.payload);
                    else { buffer = new ByteArrayOutputStream(); buffer.write(frame.payload); bufferedOpcode = frame.opcode; }
                    break;
                case WebSocketCodec.OP_CONTINUATION:
                    if (buffer == null) throw new IOException("Unexpected continuation frame");
                    if (buffer.size() + frame.payload.length > WebSocketCodec.MAX_PAYLOAD)
                        throw new IOException("Event message exceeds safety limit");
                    buffer.write(frame.payload);
                    if (frame.fin) { byte[] bytes = buffer.toByteArray(); buffer = null; if (bufferedOpcode == WebSocketCodec.OP_TEXT) handle(bytes); }
                    break;
                default:
                    throw new IOException("Unsupported WebSocket opcode: " + frame.opcode);
            }
        }
    }

    private void handle(byte[] payload) {
        long now = System.currentTimeMillis();
        long timestamp = filter.consider(payload, now);
        if (timestamp > 0) sink.ring(timestamp);
    }
}
