package lan.lorawan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class Operations {
    static final String HOST_TOPIC = "monitor/gateway/+/host";
    private static final Logger LOG = LoggerFactory.getLogger(Operations.class);
    private final JdbcTemplate database;
    private final GatewayDirectory directory;
    private final ObjectMapper json;
    private final Path diskPath;
    private final boolean postgres;
    private final ConcurrentHashMap<String, HostSample> hosts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RadioSample> radios = new ConcurrentHashMap<>();
    private volatile Storage storage;
    private volatile IngressJournal.Status collector;
    private final boolean worker;

    Operations(JdbcTemplate database, GatewayDirectory directory, ObjectMapper json,
               org.springframework.core.env.Environment environment,
               @Value("${spring.datasource.url}") String url,
               @Value("${MONITOR_STORAGE_PATH:.}") String diskPath) {
        this.database = database;
        worker = environment.matchesProfiles("collector");
        this.directory = directory;
        this.json = json;
        this.diskPath = Path.of(diskPath);
        postgres = url.startsWith("jdbc:postgresql:");
    }

    void collector(byte[] payload) {
        try {
            collector = payload.length == 0 ? null : json.readValue(payload, IngressJournal.Status.class);
        } catch (Exception invalid) {
            LOG.warn("Invalid collector status");
        }
    }

    boolean collectorOnline() {
        var sample = collector;
        return sample != null && sample.time() != null && sample.time().isAfter(Instant.now().minusSeconds(30))
                && sample.time().isBefore(Instant.now().plusSeconds(30));
    }

    void radioMessage(String topic, byte[] payload) {
        try {
            var sample = json.readValue(payload, RadioSample.class);
            if (sample.time() != null && Devices.validId(sample.device()))
                radio(sample.device(), sample.time(), new Telemetry.Gateway(topic.split("/")[2], sample.rssi(), sample.snr()));
        } catch (Exception invalid) {
            LOG.debug("Invalid radio status");
        }
    }

    void host(String topic, byte[] payload) {
        String id = topic.split("/")[2].toLowerCase(Locale.ROOT);
        if (!Devices.validId(id) || payload.length > 8192) return;
        try {
            var sample = json.readValue(payload, HostSample.class);
            if (sample.time() == null || sample.time().isAfter(Instant.now().plusSeconds(60))) return;
            if (hosts.size() >= 256 && !hosts.containsKey(id)) return;
            hosts.compute(id, (key, old) -> old == null || sample.time().isAfter(old.time()) ? sample : old);
        } catch (Exception error) {
            LOG.debug("Invalid host sample for gateway {}", id);
        }
    }

    void radio(String device, Instant time, Telemetry.Gateway gateway) {
        String id = gateway.id().toLowerCase(Locale.ROOT);
        if (Devices.validId(id) && directory.names().containsKey(id)) {
            radios.put(id, new RadioSample(time, device, gateway.rssi(), gateway.snr()));
        }
    }

    @Scheduled(fixedDelay = 30_000)
    void refreshStorage() {
        if (worker) return;
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        Long databaseBytes = null;
        Long readingsBytes = null;
        Long diskTotal = null;
        Long diskFree = null;
        Long diskUsed = null;
        try {
            var disk = Files.getFileStore(diskPath);
            diskTotal = disk.getTotalSpace();
            diskFree = disk.getUsableSpace();
            diskUsed = diskTotal - disk.getUnallocatedSpace();
        } catch (Exception error) {
            LOG.debug("Storage filesystem unavailable", error);
        }
        try {
            if (postgres) {
                databaseBytes = database.queryForObject("SELECT pg_database_size(current_database())", Long.class);
                readingsBytes = database.queryForObject("SELECT pg_total_relation_size('readings')", Long.class);
            }
            var counts = database.queryForObject("""
                    SELECT (SELECT count(*) FROM readings),
                           (SELECT count(*) FROM readings WHERE recorded_at >= ?),
                           (SELECT count(*) FROM readings WHERE recorded_at >= ?)
                    """, (row, index) -> new long[]{row.getLong(1), row.getLong(2), row.getLong(3)},
                    now.minusHours(1), now.minusDays(1));
            storage = new Storage(now.toInstant(), counts[0], counts[1], counts[2],
                    databaseBytes, readingsBytes, diskTotal, diskUsed, diskFree);
        } catch (Exception error) {
            LOG.warn("Could not refresh storage metrics: {}", error.toString());
        }
    }

    @GetMapping("/api/operations")
    Overview overview() {
        var now = Instant.now();
        var gateways = directory.locations().stream().map(location -> {
            var host = hosts.get(location.id());
            return new GatewayStatus(location.id(), location.name(), host != null
                    && host.time().isAfter(now.minusSeconds(90)), host, radios.get(location.id()));
        }).toList();
        return new Overview(now, storage, gateways, collector, collectorOnline());
    }

    record Storage(Instant time, long total, long hour, long day, Long databaseBytes, Long readingsBytes,
                   Long diskTotal, Long diskUsed, Long diskFree) {}
    record HostSample(Instant time, Double cpu, Long memoryTotal, Long memoryAvailable, Long diskTotal,
                      Long diskUsed, Long diskFree, Long uptime, JsonNode network, JsonNode spool) {}
    record RadioSample(Instant time, String device, Double rssi, Double snr) {}
    record GatewayStatus(String id, String name, boolean online, HostSample host, RadioSample radio) {}
    record Overview(Instant time, Storage storage, java.util.List<GatewayStatus> gateways,
                    IngressJournal.Status collector, boolean collectorOnline) {}
}
