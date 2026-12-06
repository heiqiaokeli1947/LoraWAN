package lan.lorawan;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/node-data")
public class NodeData {
    private static final int PAGE_SIZE = 100;
    private static final long MAX_BUCKETS = 600;
    private static final Set<String> METRICS = Set.of("temperature", "humidity", "externalTemperature",
            "externalHumidity", "pressure", "battery", "gasResistance", "accelerationX", "accelerationY",
            "accelerationZ", "lightLux", "latitude", "longitude", "altitude", "gpsSpeed",
            "gpsCourse", "runtimeSeconds", "powerOnCount");
    private final JdbcTemplate database;
    private final ObjectMapper json;
    private final boolean postgres;

    public NodeData(JdbcTemplate database, ObjectMapper json, @Value("${spring.datasource.url}") String url) {
        this.database = new JdbcTemplate(database.getDataSource());
        this.json = json;
        postgres = url.startsWith("jdbc:postgresql:");
    }

    @GetMapping("/rows")
    public Page rows(@RequestParam List<String> devices, @RequestParam OffsetDateTime from,
                     @RequestParam OffsetDateTime to, @RequestParam(required = false) OffsetDateTime before,
                     @RequestParam(required = false) Long beforeId) {
        devices = validate(devices, from, to);
        if ((before == null) != (beforeId == null) || (beforeId != null && beforeId < 1)) {
            throw badRequest("Invalid page cursor");
        }
        // Limit each indexed device scan before merging, even for very wide time ranges.
        var rows = new ArrayList<Row>();
        for (String device : devices) {
            var args = new ArrayList<Object>(List.of(device, from, to));
            String cursor = "";
            if (before != null) {
                cursor = " AND (recorded_at, id) < (?, ?)";
                args.add(before);
                args.add(beforeId);
            }
            rows.addAll(database.query("""
                    SELECT id, device, recorded_at, sampled_at, sample_seq, frame, fport, metrics, gateways
                    FROM readings WHERE device = ? AND recorded_at >= ? AND recorded_at < ?
                    """ + cursor + " ORDER BY recorded_at DESC, id DESC LIMIT " + (PAGE_SIZE + 1),
                    (r, i) -> new Row(r.getLong("id"), r.getString("device"),
                            r.getObject("recorded_at", OffsetDateTime.class),
                            r.getObject("sampled_at", OffsetDateTime.class), r.getObject("sample_seq", Long.class),
                            r.getInt("frame"), r.getObject("fport", Integer.class),
                            parse(r.getString("metrics")), Telemetry.decodeGatewayIds(parse(r.getString("gateways")))), args.toArray()));
        }
        rows.sort(Comparator.comparing((Row row) -> row.receivedAt().toInstant())
                .thenComparingLong(Row::id).reversed());
        return new Page(rows.subList(0, Math.min(rows.size(), PAGE_SIZE)), rows.size() > PAGE_SIZE);
    }

    @GetMapping("/trend")
    public Trend trend(@RequestParam List<String> devices, @RequestParam OffsetDateTime from,
                       @RequestParam OffsetDateTime to, @RequestParam String metric,
                       @RequestParam(defaultValue = "0") long bucketSeconds) {
        devices = validate(devices, from, to);
        if (!METRICS.contains(metric) || bucketSeconds < 0 || bucketSeconds > 86400 * 30L) {
            throw badRequest("Invalid metric or bucket size");
        }
        long span = to.toEpochSecond() - from.toEpochSecond() + 1;
        long minimum = (span + MAX_BUCKETS - 2) / (MAX_BUCKETS - 1);
        long bucket = Math.max(bucketSeconds, Math.max(60, ((minimum + 59) / 60) * 60));
        var points = postgres ? postgresTrend(devices, from, to, metric, bucket)
                : localTrend(devices, from, to, metric, bucket);
        return new Trend(bucket, points);
    }

    private List<Point> postgresTrend(List<String> devices, OffsetDateTime from, OffsetDateTime to,
                                      String metric, long bucket) {
        String placeholders = String.join(",", Collections.nCopies(devices.size(), "?"));
        var args = new ArrayList<Object>(List.of(bucket, bucket, metric));
        args.addAll(devices);
        args.add(from);
        args.add(to);
        return database.query("""
                SELECT device, bucket, AVG(value), MIN(value), MAX(value), COUNT(*)
                FROM (
                    SELECT device, (FLOOR(EXTRACT(EPOCH FROM recorded_at) / ?) * ?)::bigint AS bucket,
                           metrics::jsonb -> CAST(? AS text) AS value_json
                    FROM readings WHERE device IN (%s) AND recorded_at >= ? AND recorded_at < ?
                ) samples
                CROSS JOIN LATERAL (
                    SELECT CASE WHEN jsonb_typeof(value_json) = 'number'
                                THEN value_json::text::double precision END AS value
                ) numeric_samples
                WHERE value IS NOT NULL GROUP BY device, bucket ORDER BY device, bucket
                """.formatted(placeholders), (r, i) -> new Point(r.getString(1), Instant.ofEpochSecond(r.getLong(2)),
                r.getDouble(3), r.getDouble(4), r.getDouble(5), r.getLong(6)), args.toArray());
    }

    private List<Point> localTrend(List<String> devices, OffsetDateTime from, OffsetDateTime to,
                                  String metric, long bucket) {
        var points = new ArrayList<Point>();
        for (String device : devices) {
            var buckets = new TreeMap<Long, java.util.DoubleSummaryStatistics>();
            database.query("SELECT recorded_at, metrics FROM readings WHERE device = ? AND recorded_at >= ? AND recorded_at < ?",
                    (RowCallbackHandler) r -> {
                        JsonNode value = parse(r.getString(2)).path(metric);
                        if (value.isNumber()) {
                            long epoch = r.getObject(1, OffsetDateTime.class).toEpochSecond();
                            long start = Math.floorDiv(epoch, bucket) * bucket;
                            buckets.computeIfAbsent(start, ignored -> new java.util.DoubleSummaryStatistics())
                                    .accept(value.doubleValue());
                        }
                    }, device, from, to);
            buckets.forEach((start, summary) -> points.add(new Point(device, Instant.ofEpochSecond(start),
                    summary.getAverage(), summary.getMin(), summary.getMax(), summary.getCount())));
        }
        return points;
    }

    private static List<String> validate(List<String> devices, OffsetDateTime from, OffsetDateTime to) {
        if (devices.isEmpty() || devices.size() > 8 || devices.stream().anyMatch(id -> !id.matches("[0-9a-fA-F]{16}"))
                || !from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0) {
            throw badRequest("Select up to eight devices and a range of up to 31 days");
        }
        return devices.stream().map(id -> id.toLowerCase(Locale.ROOT)).distinct().toList();
    }

    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored telemetry JSON", e);
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    record Row(long id, String device, OffsetDateTime receivedAt, OffsetDateTime sampledAt, Long sequence,
               int frame, Integer port, JsonNode metrics, List<Telemetry.Gateway> gateways) {}
    record Page(List<Row> rows, boolean more) {}
    record Point(String device, Instant time, double average, double min, double max, long count) {}
    record Trend(long bucketSeconds, List<Point> points) {}
}
