// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

/** Minimal RFC 6455 framing for the Protect event WebSocket. No fragmentation beyond text/continuation. */
final class WebSocketCodec {
    static final int OP_CONTINUATION = 0x0;
    static final int OP_TEXT = 0x1;
    static final int OP_BINARY = 0x2;
    static final int OP_CLOSE = 0x8;
    static final int OP_PING = 0x9;
    static final int OP_PONG = 0xA;
    static final int MAX_PAYLOAD = 256 * 1024;
    static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    static final class Frame {
        final int opcode; final boolean fin; final byte[] payload;
        Frame(int opcode, boolean fin, byte[] payload) { this.opcode = opcode; this.fin = fin; this.payload = payload; }
    }

    private WebSocketCodec() {}

    static String accept(String key) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes("US-ASCII"));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) { throw new IOException("Could not compute WebSocket accept token"); }
    }

    static String nonce(SecureRandom random) {
        byte[] bytes = new byte[16]; random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** Reads a single frame from the server. Enforces unmasked and bounded. */
    static Frame readFrame(InputStream in) throws IOException {
        int b0 = readByte(in);
        if ((b0 & 0x70) != 0) throw new IOException("Unsupported WebSocket extension bits");
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        int b1 = readByte(in);
        if ((b1 & 0x80) != 0) throw new IOException("Server WebSocket frame must not be masked");
        long length = b1 & 0x7F;
        if (length == 126) length = ((long) readByte(in) << 8) | readByte(in);
        else if (length == 127) {
            long high = 0; for (int i = 0; i < 4; i++) high = (high << 8) | readByte(in);
            if (high != 0) throw new IOException("WebSocket frame length exceeds safety limit");
            length = 0; for (int i = 0; i < 4; i++) length = (length << 8) | readByte(in);
        }
        if (length < 0 || length > MAX_PAYLOAD) throw new IOException("WebSocket frame exceeds safety limit");
        byte[] payload = new byte[(int) length];
        int off = 0;
        while (off < payload.length) {
            int n = in.read(payload, off, payload.length - off);
            if (n < 0) throw new EOFException("WebSocket connection closed mid-frame");
            off += n;
        }
        if ((opcode & 0x08) != 0 && (!fin || length > 125)) throw new IOException("Malformed WebSocket control frame");
        return new Frame(opcode, fin, payload);
    }

    /** Writes one masked client frame. Mask key is freshly generated per RFC 6455 §5.3. */
    static void writeFrame(OutputStream out, int opcode, byte[] payload, SecureRandom random) throws IOException {
        byte[] header; int base = 0x80 | (opcode & 0x0F); // FIN set, no RSV bits.
        int len = payload.length;
        if (len < 126) header = new byte[] {(byte) base, (byte) (0x80 | len)};
        else if (len <= 0xFFFF) header = new byte[] {(byte) base, (byte) (0x80 | 126), (byte) ((len >> 8) & 0xFF), (byte) (len & 0xFF)};
        else {
            header = new byte[] {(byte) base, (byte) (0x80 | 127), 0, 0, 0, 0,
                (byte) ((len >> 24) & 0xFF), (byte) ((len >> 16) & 0xFF), (byte) ((len >> 8) & 0xFF), (byte) (len & 0xFF)};
        }
        byte[] mask = new byte[4]; random.nextBytes(mask);
        byte[] body = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) body[i] = (byte) ((payload[i] ^ mask[i & 3]) & 0xFF);
        out.write(header); out.write(mask); out.write(body); out.flush();
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("WebSocket connection closed");
        return b;
    }

    /** Reads one CRLF-terminated header line, bounded to prevent runaway responses. */
    static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int previous = -1;
        while (out.size() < 4096) {
            int b = in.read(); if (b < 0) throw new EOFException("Short WebSocket handshake response");
            if (previous == '\r' && b == '\n') {
                byte[] bytes = out.toByteArray();
                return new String(bytes, 0, bytes.length - 1, "US-ASCII");
            }
            out.write(b); previous = b;
        }
        throw new IOException("Handshake header line exceeds safety limit");
    }

    /** Validates the 101 response headers without including the server body in any error. */
    static void verifyHandshake(InputStream in, String nonce) throws IOException {
        String statusLine = readHeaderLine(in);
        if (!statusLine.startsWith("HTTP/1.1 101")) {
            // Status codes are always numeric; include them, never the reason phrase.
            String code = "unknown"; int sp1 = statusLine.indexOf(' ');
            int sp2 = sp1 > 0 ? statusLine.indexOf(' ', sp1 + 1) : -1;
            if (sp1 > 0 && sp2 > sp1) { String c = statusLine.substring(sp1 + 1, sp2); if (c.matches("\\d{3}")) code = c; }
            throw new IOException("Protect WebSocket upgrade rejected (HTTP " + code + ")");
        }
        String expected = accept(nonce);
        boolean seenAccept = false, seenUpgrade = false, seenConnection = false;
        int count = 0;
        while (count++ < 64) {
            String line = readHeaderLine(in);
            if (line.isEmpty()) break;
            int colon = line.indexOf(':'); if (colon < 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (name.equals("sec-websocket-accept") && value.equals(expected)) seenAccept = true;
            else if (name.equals("upgrade") && value.toLowerCase(Locale.ROOT).contains("websocket")) seenUpgrade = true;
            else if (name.equals("connection") && value.toLowerCase(Locale.ROOT).contains("upgrade")) seenConnection = true;
        }
        if (!(seenAccept && seenUpgrade && seenConnection))
            throw new IOException("Protect WebSocket handshake failed verification");
    }
}
