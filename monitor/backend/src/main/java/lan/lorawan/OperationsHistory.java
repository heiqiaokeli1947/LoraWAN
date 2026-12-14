package lan.lorawan;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@org.springframework.context.annotation.Profile("!collector")
@RestController
class OperationsHistory {
    private static final Map<String, String> HOST_METRICS = Map.of(
            "cpu", "cpu", "memory", "memory_pct", "disk", "disk_pct",
            "rx", "rx_bps", "tx", "tx_bps", "wifi", "wifi_rssi",
            "rssi", "lora_rssi", "snr", "lora_snr");
    private static final Map<String, String> STORAGE_METRICS = Map.of(
            "database", "database_bytes", "free", "disk_free",
            "hour", "records_hour", "day", "records_day");
    private final JdbcTemplate database;
    private final Operations operations;

    OperationsHistory(JdbcTemplate database, Operations operations) {
        this.database = database;
        this.operations = operations;
    }

    @Scheduled(initialDelay = 15_000, fixedDelay = 30_000)
    void sample() {
        var overview = operations.overview();
        for (var gateway : overview.gateways()) {
            var host = gateway.host();
            var radio = gateway.radio();
            boolean radioFresh = radio != null && radio.time().isAfter(overview.time().minusSeconds(180));
            if (gateway.online() || radioFresh) {
                database.update("""
                        INSERT INTO operation_samples(source, sample_at, cpu, memory_pct, disk_pct,
                            rx_bps, tx_bps, wifi_rssi, lora_rssi, lora_snr)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, gateway.id(), overview.time().toEpochMilli(),
                        gateway.online() ? host.cpu() : null,
                        gateway.online() ? memory(host) : null,
                        gateway.online() ? disk(host.diskUsed(), host.diskFree()) : null,
                        gateway.online() ? network(host, "rxBytesPerSecond") : null,
                        gateway.online() ? network(host, "txBytesPerSecond") : null,
                        gateway.online() ? wifi(host) : null,
                        radioFresh ? radio.rssi() : null,
                        radioFresh ? radio.snr() : null);
            }
        }
        var storage = overview.storage();
        if (storage != null && storage.time().isAfter(overview.time().minusSeconds(90))) {
            database.update("""
                    INSERT INTO operation_samples(source, sample_at, database_bytes, disk_free, records_hour, records_day)
                    VALUES ('storage', ?, ?, ?, ?, ?)
                    """, overview.time().toEpochMilli(), storage.databaseBytes(), storage.diskFree(),
                    storage.hour(), storage.day());
        }
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    void prune() {
        long cutoff = System.currentTimeMillis() - 30L * 86_400_000;
        database.update("DELETE FROM operation_samples WHERE sample_at < ?", cutoff);
        database.update("DELETE FROM operation_alerts WHERE resolved_at < ?", cutoff);
    }

    @GetMapping("/api/operations/trend")
    Trend trend(@RequestParam String source, @RequestParam String metric,
                @RequestParam(defaultValue = "24") int hours, @RequestParam(defaultValue = "15") int minutes,
                @RequestParam(required = false) Long windowEnd) {
        boolean storage = source.equals("storage");
        var column = (storage ? STORAGE_METRICS : HOST_METRICS).get(metric);
        if ((!storage && !Devices.validId(source)) || column == null
                || !List.of(1, 6, 24, 168, 720).contains(hours)
                || !List.of(1, 5, 15, 60, 360, 1440).contains(minutes)
                || hours * 60 / minutes > 720 || minutes > hours * 60 / 3 || hours * 60 % minutes != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid trend selection");
        }
        long step = minutes * 60_000L;
        long latest = Math.floorDiv(System.currentTimeMillis(), step) * step + step;
        if (windowEnd != null && (windowEnd % step != 0 || windowEnd > latest || windowEnd < latest - step)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid trend window");
        }
        long end = windowEnd == null ? latest : windowEnd;
        long start = end - hours * 3_600_000L;
        // Divide elapsed milliseconds from the range start to keep arithmetic exact in both databases.
        var points = database.query("""
                SELECT FLOOR((sample_at - ?) / ?) AS bucket,
                       AVG(%1$s), MIN(%1$s), MAX(%1$s), COUNT(%1$s)
                FROM operation_samples
                WHERE source = ? AND sample_at >= ? AND sample_at < ? AND %1$s IS NOT NULL
                GROUP BY bucket ORDER BY bucket
                """.formatted(column), (row, index) -> new Point(start + row.getLong(1) * step,
                row.getDouble(2), row.getDouble(3), row.getDouble(4), row.getLong(5)),
                start, step, source, start, end);
        return new Trend(start, end, step, points);
    }

    static Double memory(Operations.HostSample host) {
        return host.memoryTotal() == null || host.memoryAvailable() == null || host.memoryTotal() <= 0
                ? null : 100.0 * (host.memoryTotal() - host.memoryAvailable()) / host.memoryTotal();
    }

    static Double disk(Long used, Long free) {
        return used == null || free == null || used + free <= 0 ? null : 100.0 * used / (used + free);
    }

    private static Double network(Operations.HostSample host, String key) {
        return number(host.network() == null ? null : host.network().path(key));
    }

    static Double wifi(Operations.HostSample host) {
        return number(host.network() == null ? null : host.network().path("wifi").path("rssi"));
    }

    private static Double number(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null) return null;
        double value = node.asDouble(Double.NaN);
        return Double.isFinite(value) ? value : null;
    }

    record Point(long time, double average, double min, double max, long count) {}
    record Trend(long start, long end, long step, List<Point> points) {}
}
