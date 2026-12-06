package lan.lorawan;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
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
    private final Set<String> pilotDevices;
    private final SecureRandom ids = new SecureRandom();

    RemoteNodeConfig(JdbcTemplate database, ObjectProvider<Telemetry> telemetry,
                     @Value("${MONITOR_REMOTE_CONFIG_DEVICES:02f3421a2be96f46}") String devices) {
        this.database = database;
        this.telemetry = telemetry;
        this.pilotDevices = Arrays.stream(devices.split(",")).map(String::strip)
                .map(value -> value.toLowerCase(Locale.ROOT)).filter(Devices::validId).collect(Collectors.toUnmodifiableSet());
    }

    @GetMapping("/api/devices/remote-config")
    Set<String> enabledDevices() {
        return pilotDevices;
    }

    @GetMapping("/api/devices/{device}/remote-config")
    Status status(@PathVariable String device) {
        requirePilot(device);
        var records = database.query("""
                SELECT state, requested_at, interval_seconds, gps_seconds FROM remote_node_config WHERE device = ?
                """, (row, index) -> new Status(row.getString(1), row.getLong(2),
                row.getObject(3, Integer.class), row.getObject(4, Integer.class)), device);
        return records.isEmpty() ? new Status("idle", 0, null, null) : records.get(0);
    }

    @PostMapping("/api/devices/{device}/remote-config")
    synchronized Status queue(@PathVariable String device, @RequestBody Request command) {
        requirePilot(device);
        var capabilities = database.query("""
                SELECT metrics FROM readings WHERE device = ? AND fport IN (5, 22) ORDER BY id DESC LIMIT 1
                """, (row, index) -> row.getString(1), device);
        if (capabilities.isEmpty() || !capabilities.get(0).contains("\"lightStatus\"")) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "尚未收到新版固件的环境报文");
        }
        var interval = command.intervalSeconds();
        var gps = command.gpsSeconds();
        boolean query = interval == null && gps == null;
        if (!query && (interval == null || gps == null || interval < 10 || interval > 3600 || gps < 1 || gps > 300)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上报周期须为 10–3600 秒，GPS 超时须为 1–300 秒");
        }
        var current = status(device);
        if (current.state().equals("pending") || current.state().equals("delivery_unknown")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上一条指令还未确认");
        }
        var link = telemetry.getObject();
        if (!link.connected()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MQTT 尚未连接");
        int id = ids.nextInt();
        long now = System.currentTimeMillis();
        if (database.update("""
                UPDATE remote_node_config SET request_id = ?, state = 'pending', requested_at = ? WHERE device = ?
                """, id, now, device) == 0) {
            database.update("""
                    INSERT INTO remote_node_config(device, request_id, state, requested_at) VALUES (?, ?, 'pending', ?)
                    """, device, id, now);
        }
        var buffer = ByteBuffer.allocate(query ? 6 : 10);
        buffer.put((byte) 1).put((byte) (query ? 0 : 1)).putInt(id);
        if (!query) buffer.putShort(interval.shortValue()).putShort(gps.shortValue());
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
        if (!pilotDevices.contains(device) || payload.length != 10 || payload[0] != 1) return;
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
                UPDATE remote_node_config SET state = ?, interval_seconds = ?, gps_seconds = ?
                WHERE device = ? AND request_id = ? AND state IN ('pending', 'delivery_unknown')
                """, state, interval, gps, device, id);
    }

    private void requirePilot(String device) {
        if (!pilotDevices.contains(device)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "该设备未启用远程配置");
    }

    record Request(Integer intervalSeconds, Integer gpsSeconds) {}
    record Status(String state, long requestedAt, Integer intervalSeconds, Integer gpsSeconds) {}
}
