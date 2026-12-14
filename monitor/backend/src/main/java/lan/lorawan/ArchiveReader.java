package lan.lorawan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.macs.CMac;
import org.bouncycastle.crypto.params.KeyParameter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Read-only LoRaWAN 1.0 history path. Never replay late PHYPayloads into the network server. */
@Component
@Profile("collector")
final class ArchiveReader {
    private final ObjectMapper json;
    private final JdbcTemplate database;
    private final Map<String,byte[]> gateways = new HashMap<>();
    private final Map<String,Session> sessions = new HashMap<>();
    private final String password;
    private long refreshAt;

    ArchiveReader(ObjectMapper json, JdbcTemplate database, @Value("${ARCHIVE_GATEWAYS}") String keys,
                  @Value("${ARCHIVE_DB_PASSWORD}") String password) {
        this.json = json;
        this.database = database;
        this.password = password;
        for (String entry : keys.split(",")) {
            String[] pair = entry.split("=");
            if (!Devices.validId(pair[0]) || pair[1].length() != 64) throw new IllegalArgumentException("Gateway configuration");
            gateways.put(pair[0], HexFormat.of().parseHex(pair[1]));
        }
    }

    private static byte[] sign(byte[] key, byte[] body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(body);
    }

    // The receipt covers the exact ordered batch and is released only after local commit.
    String accept(String id, byte[] message, IngressJournal journal) throws Exception {
        byte[] secret = gateways.get(id);
        if (secret == null || message.length < 67 || message.length > 32768 || message[64] != ' ') return null;
        byte[] body = Arrays.copyOfRange(message, 65, message.length);
        String tag = HexFormat.of().formatHex(sign(secret, body));
        if (!MessageDigest.isEqual(tag.getBytes(StandardCharsets.US_ASCII), Arrays.copyOf(message, 64))) return null;
        JsonNode array = json.readTree(body);
        if (!array.isArray() || array.isEmpty() || array.size() > 32) return null;
        var bodies = new java.util.ArrayList<byte[]>();
        for (var rx : array) bodies.add(json.writeValueAsBytes(rx));
        journal.appendBatch(id, bodies, System.currentTimeMillis());
        return HexFormat.of().formatHex(sign(secret, ("ack:" + tag).getBytes(StandardCharsets.US_ASCII)));
    }

    private java.sql.Connection connect(String db) throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/" + db +
                "?connectTimeout=4&socketTimeout=6", "orchard_history", password);
    }

    private void refresh() throws Exception {
        Map<String,Session> next = new HashMap<>();
        try (var as = connect("chirpstack_as"); var ns = connect("chirpstack_ns");
             var apps = as.createStatement(); var rows = apps.executeQuery("SELECT * FROM public.orchard_sessions");
             var keys = ns.prepareStatement("SELECT integrity_key FROM public.orchard_sessions WHERE eui=? AND addr=?")) {
            while (rows.next()) {
                String device = rows.getString("eui");
                String addr = rows.getString("addr");
                keys.setString(1, device);
                keys.setString(2, addr);
                try (var network = keys.executeQuery()) {
                    if (network.next()) next.put(addr, new Session(device, rows.getBytes("app_key"),
                            network.getBytes(1), database.query("""
                                SELECT frame FROM readings WHERE device=? ORDER BY recorded_at DESC LIMIT 1
                                """, r -> r.next() ? r.getInt(1) : 0, device)));
                }
            }
        }
        sessions.clear();
        sessions.putAll(next);
        refreshAt = System.currentTimeMillis() + 60000;
    }

    Recovered recover(String gateway, JsonNode rx) throws Exception {
        long time = rx.path("time").asLong();
        long now = System.currentTimeMillis();
        if (time > now + 60000 || time < now - 365L * 86400000) throw new IllegalArgumentException("Invalid capture time");
        byte[] phy = Base64.getDecoder().decode(rx.path("phy").asText());
        if (phy.length < 14 || phy.length > 255 || (phy[0] != 0x40 && phy[0] != (byte)0x80))
            throw new IllegalArgumentException("Invalid uplink");
        int portIndex = 8 + (phy[5] & 15);
        if (portIndex + 5 >= phy.length) throw new IllegalArgumentException("Empty frame");
        byte[] address = {phy[4], phy[3], phy[2], phy[1]};
        String addr = HexFormat.of().formatHex(address);
        if (now >= refreshAt) refresh();
        Session session = sessions.get(addr);
        if (session == null) {
            if (alreadyStored(addr, gateway, time, phy, portIndex, rx)) return null;
            throw new MissingSession();
        }
        int frame = verify(phy, session);
        if (frame < 0) throw new IllegalArgumentException("Invalid MIC");
        int port = Byte.toUnsignedInt(phy[portIndex]);
        if (port != 22 && !Rak5205.supportsPort(port)) throw new IllegalArgumentException("Unsupported port");
        byte[] data = decrypt(phy, portIndex + 1, frame, session.app());
        var event = json.createObjectNode();
        event.put("devAddr", address).put("fCnt", frame).put("fPort", port).put("data", data);
        var info = event.putArray("rxInfo").addObject().put("gatewayID", gateway);
        info.set("rssi", rx.get("rssi"));
        info.set("loRaSNR", rx.get("snr"));
        return new Recovered(session.device(), event, Instant.ofEpochMilli(time));
    }

    // ChirpStack replaces AppSKey at a new join. For retired addresses only
    // recognize a signed copy of an existing observation. Never write or
    // modify a measurement based on this metadata-only match.
    private boolean alreadyStored(String addr, String gateway, long time, byte[] phy, int port, JsonNode rx) throws Exception {
        if (!rx.path("rssi").isNumber() || !rx.path("snr").isNumber()) return false;
        var captured = Instant.ofEpochMilli(time).atOffset(java.time.ZoneOffset.UTC);
        try (var ns = connect("chirpstack_ns"); var query = ns.prepareStatement("""
                SELECT eui FROM public.orchard_activation_times
                WHERE addr=? AND started<=? AND ended>? LIMIT 2
                """)) {
            query.setString(1, addr);
            query.setObject(2, captured);
            query.setObject(3, captured);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return false;
                String device = rows.getString(1);
                if (rows.next()) return false;
                int counter = Short.toUnsignedInt(ByteBuffer.wrap(phy).order(ByteOrder.LITTLE_ENDIAN).getShort(6));
                var observations = database.query("""
                        SELECT gateways FROM readings WHERE device=? AND recorded_at BETWEEN ? AND ?
                        AND fport=? AND (frame & 65535)=?
                        """, (r, i) -> r.getString(1), device, captured.minusSeconds(2),
                        captured.plusSeconds(2), Byte.toUnsignedInt(phy[port]), counter);
                if (observations.size() != 1) return false;
                return Telemetry.decodeGatewayIds(json.readTree(observations.get(0))).stream()
                        .anyMatch(g -> gateway.equals(g.id()) && g.rssi() != null && g.snr() != null
                                && g.rssi() == rx.get("rssi").asDouble()
                                && Math.abs(g.snr() - rx.get("snr").asDouble()) < 0.01);
            }
        }
    }

    // LoRaWAN 1.0.x §4.3.3 and §4.4. FCnt16 is extended against the recorded
    // session counter. Authenticate the complete data frame before decryption.
    static int verify(byte[] phy, Session session) {
        int low = Short.toUnsignedInt(ByteBuffer.wrap(phy).order(ByteOrder.LITTLE_ENDIAN).getShort(6));
        byte[] tag = Arrays.copyOfRange(phy, phy.length - 4, phy.length);
        int high = session.frame() >>> 16;
        for (int upper : new int[]{high, high + 1, high - 1, 0}) {
            if (upper < 0 || upper >= 32768) continue;
            int frame = (upper << 16) | low;
            byte[] b0 = block(phy, frame, 0x49);
            b0[15] = (byte)(phy.length - 4);
            var mac = new CMac(AESEngine.newInstance(), 32);
            mac.init(new KeyParameter(session.network()));
            mac.update(b0, 0, 16);
            mac.update(phy, 0, phy.length - 4);
            var calculated = new byte[4];
            mac.doFinal(calculated, 0);
            if (MessageDigest.isEqual(calculated, tag)) return frame;
        }
        return -1;
    }

    private static byte[] block(byte[] phy, int frame, int type) {
        return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).put((byte)type)
                .position(6).put(phy, 1, 4).putInt(frame).array();
    }

    static byte[] decrypt(byte[] phy, int start, int frame, byte[] app) {
        byte[] clear = Arrays.copyOfRange(phy, start, phy.length - 4);
        byte[] a = block(phy, frame, 1);
        byte[] stream = new byte[16];
        var aes = AESEngine.newInstance();
        aes.init(true, new KeyParameter(app));
        for (int i = 0; i < clear.length; i++) {
            if (i % 16 == 0) {
                a[15]++;
                aes.processBlock(a, 0, stream, 0);
            }
            clear[i] ^= stream[i % 16];
        }
        return clear;
    }

    static final class MissingSession extends Exception {}
    record Session(String device, byte[] app, byte[] network, int frame) {}
    record Recovered(String device, JsonNode event, Instant received) {}
}
