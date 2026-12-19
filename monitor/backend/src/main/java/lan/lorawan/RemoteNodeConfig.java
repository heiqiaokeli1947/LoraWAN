package lan.lorawan;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class RemoteNodeConfig {
    static final int PORT = 20;
    private final JdbcTemplate database;
    private final ObjectProvider<Telemetry> telemetry;
    // One indexed lookup per device. GPS-only reports do not describe the environment format.
    private static final String CAPABLE = """
            (SELECT r.metrics FROM readings r WHERE r.device = d.dev_eui
             AND r.fport IN (5, 8, 22) ORDER BY r.id DESC LIMIT 1) LIKE '%"lightStatus"%'
            """;
    private static final int MAX_RETRIES = 3;
    @Value("${monitor.config-retry-ms:0}")
    private long overrideMs;
    private final SecureRandom ids = new SecureRandom();

    RemoteNodeConfig(JdbcTemplate database, ObjectProvider<Telemetry> telemetry) {
        this.database = database;
        this.telemetry = telemetry;
    }

    @GetMapping("/api/devices/remote-config")
    Set<String> enabledDevices() {
        return Set.copyOf(database.queryForList("SELECT d.dev_eui FROM devices d WHERE " + CAPABLE, String.class));
    }

    @GetMapping("/api/devices/{device}/remote-config")
    Status status(@PathVariable String device) {
        requireCapable(device);
        var records = database.query("""
                SELECT state, requested_at, interval_seconds, gps_seconds, gps_enabled, requested_gps_enabled, retry_count, retry_at
                FROM remote_node_config WHERE device = ?
                """, (row, index) -> new Status(row.getString(1), row.getLong(2),
                row.getObject(3, Integer.class), row.getObject(4, Integer.class),
                row.getObject(5, Boolean.class), row.getObject(6, Boolean.class), row.getInt(7), row.getObject(8, Long.class)), device);
        return records.isEmpty() ? new Status("idle", 0, null, null, null, null, 0, null) : records.get(0);
    }

    @PostMapping("/api/devices/{device}/remote-config")
    synchronized Status queue(@PathVariable String device, @RequestBody Request command) {
        var current = status(device);
        var interval = command.intervalSeconds();
        var gps = command.gpsSeconds();
        boolean timing = interval != null || gps != null;
        var setting = command.gpsEnabled();
        if (setting != null && (!setting.isBoolean() || timing)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请单独下发布尔值 gpsEnabled");
        }
        Boolean toggle = setting == null ? null : setting.booleanValue();
        if (timing && (interval == null || gps == null || interval < 10 || interval > 3600 || gps < 1 || gps > 300)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上报周期须为 10–3600 秒，GPS 超时须为 1–300 秒");
        }
        if ((current.pending() && (!current.canRequery() || timing || toggle != null))
                || ("timeout".equals(current.state()) && (timing || toggle != null))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上一条指令还未确认");
        }
        if (toggle != null && current.gpsEnabled() == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "请先查询支持 GPS 开关的新固件");
        }
        var link = telemetry.getObject();
        if (!link.connected()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MQTT 尚未连接");
        int id = ids.nextInt();
        long now = System.currentTimeMillis();
        long retryAt = now + delay(current.intervalSeconds(), interval, 0);
        if (database.update("""
                UPDATE remote_node_config SET request_id = ?, state = 'pending', requested_at = ?,
                    requested_gps_enabled = ?, target_interval = ?, target_gps = ?, retry_count = 0, retry_at = ?
                    WHERE device = ?
                """, id, now, toggle, interval, gps, retryAt, device) == 0) {
            database.update("""
                    INSERT INTO remote_node_config(device, request_id, state, requested_at, retry_at)
                    VALUES (?, ?, 'pending', ?, ?)
                    """, device, id, now, retryAt);
        }
        var buffer = ByteBuffer.allocate(timing ? 10 : toggle != null ? 7 : 6);
        buffer.put((byte) 1).put((byte) (timing ? 1 : toggle != null ? 2 : 0)).putInt(id);
        if (timing) buffer.putShort(interval.shortValue()).putShort(gps.shortValue());
        if (toggle != null) buffer.put((byte) (toggle ? 1 : 0));
        try {
            link.sendConfig(device, buffer.array());
        } catch (Exception error) {
            database.update("""
                    UPDATE remote_node_config SET state = 'delivery_unknown'
                    WHERE device = ? AND request_id = ? AND state = 'pending'
                    """, device, id);
        }
        return status(device);
    }

    private long delay(Integer previous, Integer target, int retry) {
        if (overrideMs > 0) return overrideMs;
        int seconds = Math.max(previous == null ? 60 : previous, target == null ? 0 : target);
        return Math.max(45_000L << retry, 2000L * seconds + 10_000L);
    }

    // On a new session ChirpStack discards queued downlinks. The MQTT callback
    // only advances the deadline. Publishing from that callback can deadlock.
    void joined(String device, long now) {
        if (!Devices.validId(device)) return;
        database.update("""
                UPDATE remote_node_config SET retry_at = ?, last_join = ?
                WHERE device = ? AND state IN ('pending','delivery_unknown') AND retry_count < ?
                AND (retry_at IS NULL OR retry_at > ?) AND (last_join IS NULL OR last_join < ?)
                """,
                now, now, device, MAX_RETRIES, now, now - 10000);
    }

    private record Retry(String device, int id, int count, Integer previous, Integer target, long created) {}

    synchronized void retryDue(Telemetry link) {
        long now = System.currentTimeMillis();
        var due = database.query("""
                SELECT device, request_id, retry_count, interval_seconds, target_interval, requested_at
                FROM remote_node_config WHERE state IN ('pending','delivery_unknown')
                AND (retry_at <= ? OR (retry_at IS NULL AND requested_at <= ?))
                ORDER BY requested_at LIMIT 8
                """, (r, i) -> new Retry(r.getString(1), r.getInt(2), r.getInt(3),
                r.getObject(4, Integer.class), r.getObject(5, Integer.class), r.getLong(6)), now, now - 120000);
        for (var item : due) {
            boolean done = item.count() >= MAX_RETRIES || now - item.created() >= 86_400_000L;
            if (!done && !link.connected()) continue;
            Long next = done ? null : now + delay(item.previous(), item.target(), item.count() + 1);
            int changed = database.update("""
                    UPDATE remote_node_config SET state = ?, retry_count = ?, retry_at = ?
                    WHERE device = ? AND request_id = ? AND retry_count = ?
                    AND state IN ('pending','delivery_unknown')
                    """, done ? "timeout" : "pending", done ? item.count() : item.count() + 1,
                    next, item.device(), item.id(), item.count());
            if (done || changed != 1) continue;
            try {
                // Always query, including for lost writes. Retain the correlation ID
                // so an in-flight original reply can still resolve this request.
                link.sendConfig(item.device(), ByteBuffer.allocate(6).put((byte)1).put((byte)0)
                        .putInt(item.id()).array());
            } catch (Exception error) {
                database.update("""
                        UPDATE remote_node_config SET state = 'delivery_unknown'
                        WHERE device = ? AND request_id = ? AND state = 'pending'
                        """, item.device(), item.id());
            }
        }
    }

    void receive(String device, byte[] payload) {
        if (!Devices.validId(device) || (payload.length != 10 && payload.length != 11) || payload[0] != 1) return;
        if (payload.length == 11 && Byte.toUnsignedInt(payload[10]) > 1) return;
        Boolean enabled = payload.length == 11 ? payload[10] == 1 : null;
        var buffer = ByteBuffer.wrap(payload);
        buffer.get();
        String state = switch (buffer.get()) {
            case 0 -> "applied";
            case 1 -> "rejected";
            case 2 -> "storage_error";
            default -> null;
        };
        if (state == null) return;
        int id = buffer.getInt();
        int interval = Short.toUnsignedInt(buffer.getShort());
        int gps = Short.toUnsignedInt(buffer.getShort());
        database.update("""
                UPDATE remote_node_config SET state = CASE WHEN ? = 'applied' AND (
                    (requested_gps_enabled IS NOT NULL AND requested_gps_enabled IS DISTINCT FROM ?)
                    OR (target_interval IS NOT NULL AND (target_interval <> ? OR target_gps <> ?)))
                    THEN 'mismatch' ELSE ? END,
                    interval_seconds = ?, gps_seconds = ?, gps_enabled = ?, requested_gps_enabled = NULL,
                    target_interval = NULL, target_gps = NULL, retry_at = NULL
                WHERE device = ? AND request_id = ? AND state IN ('pending', 'delivery_unknown', 'timeout')
                """, state, enabled, interval, gps, state, interval, gps, enabled, device, id);
    }

    private void requireCapable(String device) {
        if (!Devices.validId(device) || !Boolean.TRUE.equals(database.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM devices d WHERE d.dev_eui = ? AND " + CAPABLE + ")",
                Boolean.class, device))) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "尚未收到支持远程配置的环境报文");
        }
    }

    record Request(Integer intervalSeconds, Integer gpsSeconds, JsonNode gpsEnabled) {}
    record Status(String state, long requestedAt, Integer intervalSeconds, Integer gpsSeconds,
                  Boolean gpsEnabled, Boolean requestedGpsEnabled, int retryCount, Long retryAt) {
        boolean pending() {
            return state.equals("pending") || state.equals("delivery_unknown");
        }

        @com.fasterxml.jackson.annotation.JsonProperty
        boolean canRequery() {
            return state.equals("timeout") || pending() && System.currentTimeMillis() - requestedAt
                    >= Math.max(120000L, 2000L * (intervalSeconds == null ? 60 : intervalSeconds));
        }
    }
}
