// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.*;
import java.security.SecureRandom;
import java.util.*;

final class RingTest {
    static void run() throws Exception {
        Map<String, Object> m = new HashMap<>();
        m.put("console", "https://console.example"); m.put("apiKey", "test"); m.put("cameraId", "cam1");
        Settings defaults = new Settings(m);
        CoreTest.check(!defaults.ringDetect, "Ring detection defaults off");
        m.put("ringDetect", "On"); CoreTest.check(new Settings(m).ringDetect, "Ring detection enables on \"On\"");
        m.put("ringDetect", "Yes please"); CoreTest.rejects(() -> new Settings(m), "Unknown ring detect option rejected");
        m.remove("ringDetect");
        CoreTest.check(defaults.ringAction.equals("Play chime"), "Ring action defaults to chime");
        CoreTest.check(defaults.ringSound.equals("Dingdong 2"), "Default chime");
        for (String legacy : new String[] {"Ding dong", "Classic", "Chime"}) {
            m.put("ringSound", legacy); CoreTest.check(new Settings(m).ringSound.equals(legacy), "Legacy label " + legacy + " still accepted");
        }
        m.put("ringSound", "Modern dingdong"); CoreTest.check(new Settings(m).ringSound.equals("Modern dingdong"), "New label Modern dingdong accepted");
        m.put("ringSound", "Unknown"); CoreTest.rejects(() -> new Settings(m), "Unknown chime rejected");
        m.remove("ringSound");
        CoreTest.check(defaults.ringVolume == 70 && defaults.ringCooldown == 5, "Default ring volume/cooldown");
        CoreTest.check(defaults.ringRepeat.equals("Once") && defaults.ringRepeatCount == 1 && defaults.ringRepeatSeconds == 0, "Default ringRepeat is Once");
        m.put("ringRepeat", "5 times"); Settings five = new Settings(m);
        CoreTest.check(five.ringRepeatCount == 5 && five.ringRepeatSeconds == 0, "Count repeats translate to repeatCount");
        m.put("ringRepeat", "For 30 seconds"); Settings timed = new Settings(m);
        CoreTest.check(timed.ringRepeatCount == 0 && timed.ringRepeatSeconds == 30, "Timed repeat translates to repeatSeconds");
        m.put("ringRepeat", "Forever"); CoreTest.rejects(() -> new Settings(m), "Unknown repeat option rejected");
        m.remove("ringRepeat");
        CoreTest.check(defaults.ringPlaysChime() && !defaults.ringOpensViewer(), "Default action plays chime only");

        m.put("ringAction", "Play chime and open viewer");
        Settings combined = new Settings(m);
        CoreTest.check(combined.ringPlaysChime() && combined.ringOpensViewer(), "Combined action triggers both");
        m.put("ringAction", "Open viewer"); Settings opener = new Settings(m);
        CoreTest.check(!opener.ringPlaysChime() && opener.ringOpensViewer(), "Open viewer alone suppresses chime");
        m.put("ringAction", "nope"); CoreTest.rejects(() -> new Settings(m), "Unknown ring action rejected");
        m.put("ringAction", "Play chime");

        m.put("ringCustomPath", "etc/passwd"); CoreTest.rejects(() -> new Settings(m), "Relative custom path rejected");
        m.put("ringCustomPath", "/sdcard/chime.wav?foo"); CoreTest.rejects(() -> new Settings(m), "Query metacharacters rejected");
        m.put("ringCustomPath", "/sdcard/Download/my-chime.mp3");
        CoreTest.check(new Settings(m).ringCustomPath.equals("/sdcard/Download/my-chime.mp3"), "Safe absolute custom path accepted");
        m.remove("ringCustomPath");

        m.put("ringVolume", 150); CoreTest.rejects(() -> new Settings(m), "Out-of-range volume");
        m.remove("ringVolume");
        m.put("ringCooldown", 0); CoreTest.rejects(() -> new Settings(m), "Zero cooldown rejected");
        m.remove("ringCooldown");

        syncSettingsTests();
        filterTests();
        codecTests();
        udpSyncTests();
    }

    static void syncSettingsTests() throws Exception {
        Map<String, Object> m = new HashMap<>();
        m.put("console", "https://console.example"); m.put("apiKey", "test"); m.put("cameraId", "cam1");
        Settings defaults = new Settings(m);
        CoreTest.check(!defaults.ringSyncEnabled, "Sync defaults off");
        CoreTest.check(defaults.ringSyncPort == 56789, "Default sync port");
        CoreTest.check(defaults.ringSyncToken.isEmpty(), "Default sync token empty");
        m.put("ringSync", "On"); CoreTest.check(new Settings(m).ringSyncEnabled, "ringSync=On turns sync on");
        m.put("ringSync", "Maybe"); CoreTest.rejects(() -> new Settings(m), "Unknown sync option rejected");
        m.remove("ringSync");
        m.put("ringSyncPort", 1023); CoreTest.rejects(() -> new Settings(m), "Sync port below 1024 rejected");
        m.put("ringSyncPort", 70000); CoreTest.rejects(() -> new Settings(m), "Sync port above 65535 rejected");
        m.put("ringSyncPort", 12345); CoreTest.check(new Settings(m).ringSyncPort == 12345, "Custom sync port accepted");
        m.remove("ringSyncPort");
        m.put("ringSyncToken", "my-house_42.lab");
        CoreTest.check(new Settings(m).ringSyncToken.equals("my-house_42.lab"), "Token allows letters/digits/_.-");
        m.put("ringSyncToken", "has space"); CoreTest.rejects(() -> new Settings(m), "Token with space rejected");
        m.put("ringSyncToken", "has;semicolon"); CoreTest.rejects(() -> new Settings(m), "Token with semicolon rejected");
        StringBuilder tooLong = new StringBuilder(); for (int i = 0; i < 65; i++) tooLong.append('x');
        m.put("ringSyncToken", tooLong.toString()); CoreTest.rejects(() -> new Settings(m), "Token longer than 64 rejected");
    }

    static void udpSyncTests() {
        UdpSync self = new UdpSync(56789, "", () -> {}, "self-id");
        CoreTest.check(self.accepts("KSP-DOORBELL-ANSWERED other-id "), "Default token accepts no-token sender");
        CoreTest.check(self.accepts("KSP-DOORBELL-ANSWERED other-id"), "Missing trailing space still accepted");
        CoreTest.check(!self.accepts("KSP-DOORBELL-ANSWERED self-id "), "Own kiosk ID skipped");
        CoreTest.check(!self.accepts("KSP-DOORBELL-ANSWERED other wrong-token"), "Wrong token rejected with empty local token");
        CoreTest.check(!self.accepts("OTHER-PROTO other-id token"), "Non-magic prefix rejected");
        CoreTest.check(!self.accepts(""), "Empty packet rejected");
        CoreTest.check(!self.accepts(null), "Null packet rejected");

        UdpSync tokened = new UdpSync(56789, "secret", () -> {}, "me");
        CoreTest.check(tokened.accepts("KSP-DOORBELL-ANSWERED peer secret"), "Matching token accepted");
        CoreTest.check(!tokened.accepts("KSP-DOORBELL-ANSWERED peer other"), "Wrong token rejected");
        CoreTest.check(!tokened.accepts("KSP-DOORBELL-ANSWERED peer"), "Missing token rejected when token required");
    }

    static void filterTests() {
        RingFilter filter = new RingFilter("cam1", 5);
        byte[] ring = ringPayload("add", "ring", "cam1").getBytes();
        CoreTest.check(filter.consider(ring, 1_000) > 0, "Doorbell add fires");
        CoreTest.check(filter.consider(ring, 2_000) == 0, "Cooldown suppresses second ring within window");
        CoreTest.check(filter.consider(ring, 10_000) > 0, "Fresh ring after cooldown fires again");
        CoreTest.check(filter.consider(ringPayload("update", "ring", "cam1").getBytes(), 20_000) == 0, "Update messages never fire");
        CoreTest.check(filter.consider(ringPayload("add", "motion", "cam1").getBytes(), 30_000) == 0, "Motion events ignored");
        CoreTest.check(filter.consider(ringPayload("add", "ring", "other").getBytes(), 40_000) == 0, "Other cameras ignored");
        CoreTest.check(filter.consider("not json {".getBytes(), 50_000) == 0, "Malformed JSON ignored");
        CoreTest.check(filter.consider("\"just-a-string\"".getBytes(), 60_000) == 0, "Non-object JSON ignored");
        CoreTest.check(filter.consider(new byte[0], 70_000) == 0, "Empty payload ignored");
        byte[] big = new byte[WebSocketCodec.MAX_PAYLOAD + 1];
        CoreTest.check(filter.consider(big, 80_000) == 0, "Oversized payload ignored");
    }

    static String ringPayload(String action, String type, String device) {
        return "{\"type\":\"" + action + "\",\"item\":{\"id\":\"evt1\",\"modelKey\":\"event\",\"type\":\"" + type
             + "\",\"device\":\"" + device + "\",\"start\":1700000000000,\"end\":1700000003000}}";
    }

    static void codecTests() throws Exception {
        CoreTest.check(WebSocketCodec.accept("dGhlIHNhbXBsZSBub25jZQ==").equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
            "RFC 6455 handshake accept vector");

        // Round-trip: encode a client frame and decode as the server would see it (strip mask bit for test).
        SecureRandom random = new SecureRandom();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        byte[] payload = "{\"hello\":\"doorbell\"}".getBytes("UTF-8");
        WebSocketCodec.writeFrame(encoded, WebSocketCodec.OP_TEXT, payload, random);
        byte[] bytes = encoded.toByteArray();
        CoreTest.check((bytes[0] & 0xFF) == 0x81, "FIN+TEXT opcode");
        CoreTest.check((bytes[1] & 0x80) != 0, "Client frames must be masked");
        bytes[1] = (byte) (bytes[1] & 0x7F); // drop mask bit
        int maskStart = 2 + (payload.length < 126 ? 0 : payload.length <= 0xFFFF ? 2 : 8);
        byte[] rebuilt = new byte[bytes.length - 4];
        System.arraycopy(bytes, 0, rebuilt, 0, maskStart);
        for (int i = 0; i < payload.length; i++) rebuilt[maskStart + i] = (byte) ((bytes[maskStart + 4 + i] ^ bytes[maskStart + (i & 3)]) & 0xFF);
        WebSocketCodec.Frame decoded = WebSocketCodec.readFrame(new ByteArrayInputStream(rebuilt));
        CoreTest.check(decoded.opcode == WebSocketCodec.OP_TEXT && decoded.fin, "Round-trip text frame");
        CoreTest.check(Arrays.equals(decoded.payload, payload), "Payload preserved after mask reversal");

        // Server frame must not be masked.
        CoreTest.rejects(() -> WebSocketCodec.readFrame(new ByteArrayInputStream(new byte[] {(byte) 0x81, (byte) 0x82, 0, 0, 0, 0, 1, 2})),
            "Masked server frame rejected");

        // Oversized length rejected without allocating.
        byte[] huge = new byte[] {(byte) 0x81, 127, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        CoreTest.rejects(() -> WebSocketCodec.readFrame(new ByteArrayInputStream(huge)), "Frame length past safety cap rejected");

        // Control frame cannot be fragmented or long.
        byte[] fragmentedControl = new byte[] {(byte) 0x09, 0};
        CoreTest.rejects(() -> WebSocketCodec.readFrame(new ByteArrayInputStream(fragmentedControl)), "Non-final control frame rejected");

        // Handshake verification: happy path.
        String ok = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: " + WebSocketCodec.accept("dGhlIHNhbXBsZSBub25jZQ==") + "\r\n\r\n";
        WebSocketCodec.verifyHandshake(new ByteArrayInputStream(ok.getBytes("US-ASCII")), "dGhlIHNhbXBsZSBub25jZQ==");

        String badStatus = "HTTP/1.1 401 Unauthorized\r\n\r\n";
        try { WebSocketCodec.verifyHandshake(new ByteArrayInputStream(badStatus.getBytes("US-ASCII")), "k"); throw new AssertionError("401 accepted"); }
        catch (IOException e) { CoreTest.check(e.getMessage().contains("HTTP 401"), "Handshake surfaces status code only"); }

        String missing = "HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: wrong\r\n\r\n";
        CoreTest.rejects(() -> WebSocketCodec.verifyHandshake(new ByteArrayInputStream(missing.getBytes("US-ASCII")), "k"),
            "Missing Upgrade/Connection headers rejected");
    }
}
