package lan.lorawan;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Set;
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
                SELECT state, requested_at, interval_seconds, gps_seconds, gps_enabled, requested_gps_enabled
                FROM remote_node_config WHERE device = ?
                """, (row, index) -> new Status(row.getString(1), row.getLong(2),
                row.getObject(3, Integer.class), row.getObject(4, Integer.class),
                row.getObject(5, Boolean.class), row.getObject(6, Boolean.class)), device);
        return records.isEmpty() ? new Status("idle", 0, null, null, null, null) : records.get(0);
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
        if (current.pending() && (timing || toggle != null || !current.canRequery())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上一条指令还未确认");
        }
        if (toggle != null && current.gpsEnabled() == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "请先查询支持 GPS 开关的新固件");
        }
        var link = telemetry.getObject();
        if (!link.connected()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MQTT 尚未连接");
        int id = ids.nextInt();
        long now = System.currentTimeMillis();
        if (database.update("""
                UPDATE remote_node_config SET request_id = ?, state = 'pending', requested_at = ?,
                    requested_gps_enabled = ? WHERE device = ?
                """, id, now, toggle, device) == 0) {
            database.update("""
                    INSERT INTO remote_node_config(device, request_id, state, requested_at) VALUES (?, ?, 'pending', ?)
                    """, device, id, now);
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
                UPDATE remote_node_config SET state = CASE WHEN requested_gps_enabled IS NOT NULL
                    AND requested_gps_enabled IS DISTINCT FROM ? AND ? = 'applied' THEN 'rejected' ELSE ? END,
                    interval_seconds = ?, gps_seconds = ?, gps_enabled = ?, requested_gps_enabled = NULL
                WHERE device = ? AND request_id = ? AND state IN ('pending', 'delivery_unknown')
                """, enabled, state, state, interval, gps, enabled, device, id);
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
                  Boolean gpsEnabled, Boolean requestedGpsEnabled) {
        boolean pending() {
            return state.equals("pending") || state.equals("delivery_unknown");
        }

        // A lost Class A receipt must not permanently lock configuration. Only
        // allow a read here, never replay a write or infer the requested state.
        @com.fasterxml.jackson.annotation.JsonProperty
        boolean canRequery() {
            long waitMs = Math.max(120_000L, 2000L * (intervalSeconds == null ? 60 : intervalSeconds));
            return pending() && System.currentTimeMillis() - requestedAt >= waitMs;
        }
    }
}
