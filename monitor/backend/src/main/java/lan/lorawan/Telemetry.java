package lan.lorawan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.springframework.core.env.Environment;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@Service
@RestController
public class Telemetry {
    private static final Logger LOG = LoggerFactory.getLogger(Telemetry.class);
    private final JdbcTemplate database;
    private final Devices devices;
    private final ObjectMapper json;
    private final MqttClient mqtt;
    private final String topic;
    private final GatewayDirectory gatewayDirectory;
    private final Operations operations;
    private final RemoteNodeConfig remoteConfig;
    private final String application;
    private final ConcurrentHashMap<String, ConcurrentSkipListSet<Long>> sampleAcks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> lastClock = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ClockReference> clockReferences = new ConcurrentHashMap<>();
    private final IngressJournal journal;
    private final ArchiveReader archive;
    private final boolean web;
    private final String heartbeat;
    private final ConcurrentHashMap<String, String> receipts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Operations.RadioSample> recentRadio = new ConcurrentHashMap<>();
    private volatile boolean subscribed;

    public Telemetry(JdbcTemplate database, Devices devices, ObjectMapper json, Environment environment,
                     Optional<IngressJournal> inbox, Optional<ArchiveReader> history,
                     @Value("${monitor.broker}") String broker,
                     @Value("${monitor.application}") String application,
                     GatewayDirectory gatewayDirectory, Operations operations, RemoteNodeConfig remoteConfig,
                     @Value("${spring.datasource.url}") String databaseUrl) throws Exception {
        this.database = database;
        journal = inbox.orElse(null);
        archive = history.orElse(null);
        web = environment.matchesProfiles("web");
        if (web && journal != null) throw new IllegalStateException("Choose web or collector, never both");
        heartbeat = "monitor/collector/" + application + "/status";
        // Keep time-window and latest-sample lookups indexed even when a device
        // mixes timestamped backlog, live packets and legacy untimed packets.
        if (journal == null && databaseUrl.startsWith("jdbc:postgresql:")) {
            database.execute("""
                    CREATE INDEX IF NOT EXISTS readings_effective_time
                    ON readings(device, (COALESCE(sampled_at, recorded_at)) DESC, id DESC)
                    """);
            database.execute("""
                    CREATE INDEX IF NOT EXISTS readings_effective_fix
                    ON readings(device, (COALESCE(sampled_at, recorded_at)) DESC, id DESC) WHERE gps_fix
                    """);
        }
        this.devices = devices;
        this.json = json;
        String client = journal == null ? "sensor-monitor-" + UUID.randomUUID() : "orchard-collector-" + application;
        mqtt = new MqttClient(broker, client, new MemoryPersistence());
        topic = "application/" + application + "/device/+/event/up";
        this.gatewayDirectory = gatewayDirectory;
        this.operations = operations;
        this.remoteConfig = remoteConfig;
        this.application = application;
        mqtt.setTimeToWait(5000);
        // Persistent sessions can deliver queued messages before subscribe() returns.
        mqtt.setCallback(new MqttCallback() {
            public void connectionLost(Throwable cause) { subscribed = false; }
            public void deliveryComplete(IMqttDeliveryToken token) {}
            public void messageArrived(String name, MqttMessage message) throws Exception {
                receive(name, message.getPayload());
            }
        });
    }

    @Scheduled(fixedDelay = 5000)
    void connect() {
        if (mqtt.isConnected() && subscribed) return;
        subscribed = false;
        try {
            if (!mqtt.isConnected()) {
                var options = new MqttConnectOptions();
                options.setConnectionTimeout(4);
                options.setKeepAliveInterval(15);
                options.setCleanSession(journal == null);
                if (journal != null) options.setWill(heartbeat, new byte[0], 1, true);
                mqtt.connect(options);
            }
            if (!web) mqtt.subscribe(topic, 1);
            if (journal == null) mqtt.subscribe("application/" + application + "/device/+/event/join", 1);
            if (journal != null) mqtt.subscribe("monitor/gateway/+/archive", 1);
            else mqtt.subscribe(Operations.HOST_TOPIC, 1);
            if (web) {
                mqtt.subscribe(heartbeat, 1);
                mqtt.subscribe("monitor/gateway/+/radio", 1);
            }
            subscribed = true;
        } catch (Exception error) {
            LOG.warn("MQTT connection or subscription unavailable: {}", error.getMessage());
        }
    }

    private void receive(String name, byte[] body) throws Exception {
        if (name.endsWith("/event/join")) {
            remoteConfig.joined(name.split("/")[3].toLowerCase(java.util.Locale.ROOT), System.currentTimeMillis());
        } else if (name.equals(heartbeat)) operations.collector(body);
        else if (name.endsWith("/host")) operations.host(name, body);
        else if (name.endsWith("/radio")) operations.radioMessage(name, body);
        else if (journal != null) {
            if (name.endsWith("/archive")) {
                String gateway = name.split("/")[2];
                String ack = archive.accept(gateway, body, journal);
                if (ack != null) receipts.put(gateway, ack);
            } else if (name.startsWith("application/")) {
                journal.append(name, body, System.currentTimeMillis());
            }
        } else if (!web) {
            try {
                ingest(name.split("/")[3], json.readTree(body), Instant.now(), false);
            } catch (Exception error) {
                LOG.warn("Could not store a sensor uplink: {}", error.toString());
            }
        }
    }

    @Scheduled(fixedDelay = 500)
    void drain() {
        if (journal == null) return;
        for (var entry : journal.ready()) {
            try {
                if (entry.topic().startsWith("application/")) {
                    ingest(entry.topic().split("/")[3], json.readTree(entry.body()),
                            Instant.ofEpochMilli(entry.received()), false);
                } else {
                    var rx = archive.recover(entry.topic(), json.readTree(entry.body()));
                    if (rx == null) journal.stored(true, false);
                    else ingest(rx.device(), rx.event(), rx.received(), true);
                }
                journal.complete(entry);
            } catch (Exception error) {
                boolean reject = error instanceof IllegalArgumentException || error instanceof java.nio.BufferUnderflowException
                        || error instanceof com.fasterxml.jackson.core.JsonProcessingException
                        || (error instanceof ArchiveReader.MissingSession && entry.attempts() >= 8);
                String reason = error.getClass().getSimpleName();
                if (error instanceof IllegalArgumentException && java.util.Set.of("Invalid MIC", "Invalid uplink",
                        "Invalid capture time", "Empty frame", "Unsupported port").contains(String.valueOf(error.getMessage())))
                    reason = error.getMessage();
                journal.fail(entry, reason, reject);
                if (reject || entry.attempts() == 0) LOG.warn("Inbox record {} {}: {}", entry.id(),
                        reject ? "quarantined" : "will retry", error.getClass().getSimpleName());
                if (error instanceof org.springframework.dao.DataAccessException || error instanceof SQLException) break;
            }
        }
    }

    @Scheduled(fixedDelay = 250)
    void acknowledgeArchives() throws Exception {
        if (journal == null || !connected()) return;
        for (var receipt : receipts.entrySet()) {
            mqtt.publish("monitor/gateway/" + receipt.getKey() + "/receipt",
                    receipt.getValue().getBytes(StandardCharsets.US_ASCII), 1, true);
            receipts.remove(receipt.getKey(), receipt.getValue());
        }
    }

    @Scheduled(fixedDelay = 5000)
    void reportCollector() throws Exception {
        if (journal == null || !connected()) return;
        mqtt.publish(heartbeat, json.writeValueAsBytes(journal.status()), 1, true);
        for (var radio : recentRadio.entrySet()) {
            mqtt.publish("monitor/gateway/" + radio.getKey() + "/radio", json.writeValueAsBytes(radio.getValue()), 1, true);
            recentRadio.remove(radio.getKey(), radio.getValue());
        }
    }

    private void ingest(String id, JsonNode event, Instant instant, boolean history) throws Exception {
        String eui = id.toLowerCase(java.util.Locale.ROOT);
        if (!Devices.validId(eui)) throw new IllegalArgumentException("Invalid device");
        int port = event.path("fPort").asInt(-1);
        if (port == RemoteNodeConfig.PORT) {
            remoteConfig.receive(eui, Base64.getDecoder().decode(event.path("data").asText()));
            return;
        }
        if ((port != 22 && !Rak5205.supportsPort(port)) || !event.path("fCnt").canConvertToInt()) return;
        String data = event.path("data").asText();
        byte[] bytes = Base64.getDecoder().decode(data);
        var sample = port == 22 ? Rak5205.decodeSample(bytes) : null;
        var metrics = sample == null ? Rak5205.decode(port, bytes) : sample.metrics();
        if (metrics.isEmpty()) return;
        devices.discover(eui);
        int frame = event.path("fCnt").asInt();
        String address = event.path("devAddr").asText("");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String key = sample == null ? eui + ":" + address + ":" + frame + ":" + digest
                : eui + ":sample:" + sample.sequence();
        var gateways = new ArrayList<Gateway>();
        for (JsonNode rx : event.path("rxInfo")) {
            gateways.add(new Gateway(rx.path("gatewayID").asText(),
                    number(rx.path("rssi")), number(rx.path("loRaSNR"))));
        }
        var received = instant.atOffset(ZoneOffset.UTC);
        var reportedTime = sample == null ? metrics.get("gpsTime") : sample.time();
        OffsetDateTime sampled = reportedTime != null && reportedTime.longValue() >= 1704067200L
                && reportedTime.longValue() <= received.toEpochSecond() + 60
                ? Instant.ofEpochSecond(reportedTime.longValue()).atOffset(ZoneOffset.UTC) : null;
        // Both paths use the same unique key. Only a committed insert or confirmed
        // duplicate can release a sample ACK or retire a journal entry.
        boolean inserted;
        try {
            inserted = database.update("""
                    INSERT INTO readings(event_key, device, recorded_at, frame, metrics, gateways, gps_fix, fport, sampled_at, sample_seq)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """ + (journal != null ? " ON CONFLICT(event_key) DO NOTHING" : ""),
                    key, eui, received, frame, json.writeValueAsString(metrics), json.writeValueAsString(gateways),
                    metrics.containsKey("latitude"), port, sampled, sample == null ? null : sample.sequence()) == 1;
        } catch (DuplicateKeyException duplicate) {
            if (journal != null) throw duplicate;
            inserted = false;
        }
        if (!inserted) {
            if (sample != null && sampled != null)
                database.update("UPDATE readings SET sampled_at=? WHERE event_key=? AND sampled_at IS NULL", sampled, key);
            if (journal != null) mergeReception(key, frame, received, gateways);
        }
        if (journal != null) journal.stored(history, inserted);
        if (history) return;
        if (sample != null) {
            if (sample.live()) clockReferences.put(eui, new ClockReference(sample.sequence(), received.toEpochSecond(), sample.time() == 0));
            sampleAcks.computeIfAbsent(eui, ignored -> new ConcurrentSkipListSet<>()).add(sample.sequence());
        }
        for (var gateway : gateways) {
            String gatewayId = decodeGatewayId(gateway.id());
            if (!Devices.validId(gatewayId)) continue;
            if (journal != null) recentRadio.put(gatewayId, new Operations.RadioSample(instant, eui, gateway.rssi(), gateway.snr()));
            else operations.radio(eui, instant, new Gateway(gatewayId, gateway.rssi(), gateway.snr()));
        }
    }

    private void mergeReception(String key, int frame, OffsetDateTime time, List<Gateway> gateways) throws Exception {
        var matches = database.query("SELECT gateways,recorded_at FROM readings WHERE event_key=? AND frame=?",
                (r, i) -> new Reception(r.getString(1), r.getObject(2, OffsetDateTime.class)), key, frame);
        if (matches.isEmpty()) return; // A node retransmission with another frame counter.
        var previous = matches.get(0);
        var merged = new LinkedHashMap<String, Gateway>();
        for (var g : decodeGatewayIds(parse(previous.gateways()))) merged.put(g.id(), g);
        int size = merged.size();
        for (var g : gateways) {
            String id = decodeGatewayId(g.id());
            merged.putIfAbsent(id, new Gateway(id, g.rssi(), g.snr()));
        }
        // Keep cursor timestamps stable for on-time copies. Correct a broker or
        // database outage only when it actually delayed the original receipt.
        if (size != merged.size() || time.plusSeconds(2).isBefore(previous.time())) {
            database.update("UPDATE readings SET gateways=?,recorded_at=LEAST(recorded_at,?) WHERE event_key=?",
                    json.writeValueAsString(merged.values()), time.plusSeconds(2).isBefore(previous.time()) ? time : previous.time(), key);
        }
    }

    private record Reception(String gateways, OffsetDateTime time) {}

    private static Double number(JsonNode value) {
        return value.isNumber() ? value.asDouble() : null;
    }

    // Separate last receipt (connectivity) from latest sample (display value).
    @GetMapping("/api/fleet")
    public Fleet fleet() {
        var sensors = database.query("""
                SELECT d.dev_eui, d.name, d.port, r.fport, r.metrics,
                       COALESCE(r.sampled_at, r.recorded_at), COALESCE(g.sampled_at, g.recorded_at), g.metrics,
                       %s AS last_seen
                FROM devices d
                LEFT JOIN readings r ON r.id = (
                    SELECT t.id FROM readings t WHERE t.device = d.dev_eui
                      AND (t.fport IS NULL OR t.fport <> 2)
                    ORDER BY COALESCE(t.sampled_at, t.recorded_at) DESC, t.id DESC LIMIT 1)
                LEFT JOIN readings g ON g.id = (
                    SELECT t.id FROM readings t WHERE t.device = d.dev_eui AND t.gps_fix = TRUE
                    ORDER BY COALESCE(t.sampled_at, t.recorded_at) DESC, t.id DESC LIMIT 1)
                ORDER BY d.name, d.dev_eui
                """.formatted(Devices.LAST_SEEN_SQL), (row, index) -> {
            var device = new Device(row.getString(1), row.getString(2), row.getString(3));
            var position = row.getString(8) == null ? null :
                    new Position(row.getObject(7, OffsetDateTime.class), parse(row.getString(8)));
            JsonNode metrics = row.getString(5) == null ? null : parse(row.getString(5));
            var port = row.getObject(4, Integer.class);
            if (metrics != null && (port == null || port >= 3 && port <= 6)
                    && (!metrics.has("temperature") || !metrics.has("battery"))) {
                var parts = latestMetrics(recentReadings(device.id(), 48));
                var combined = json.createObjectNode();
                parts.forEach((name, item) -> combined.set(name, item.value()));
                metrics = combined;
            }
            return new FleetNode(device, row.getObject(9, OffsetDateTime.class),
                    row.getObject(6, OffsetDateTime.class), metrics, position);
        });
        return new Fleet(connected(), sensors, gatewayDirectory.names(), Instant.now());
    }

    @GetMapping("/api/dashboard")
    public Dashboard dashboard(@RequestParam(required = false) String deviceId) {
        var sensors = devices.list().stream()
                .filter(device -> deviceId == null || device.id().equalsIgnoreCase(deviceId))
                .map(device -> {
            var readings = recentReadings(device.id(), 48);
            var latest = latestMetrics(readings);
            String firmware = readings.isEmpty() ? "unknown" : firmwareOf(readings.get(0));
            var positions = database.query("""
                SELECT recorded_at, metrics FROM readings
                WHERE device = ? AND gps_fix = TRUE ORDER BY COALESCE(sampled_at, recorded_at) DESC, id DESC LIMIT 1
                """, (row, index) -> new Position(row.getObject(1, OffsetDateTime.class),
                    parse(row.getString(2))), device.id());
            return new Sensor(device, groupLegacy(readings), latest,
                    positions.stream().findFirst().orElse(null), firmware);
        }).toList();
        return new Dashboard(connected(), sensors, gatewayDirectory.names());
    }

    private List<Reading> recentReadings(String device, int limit) {
        return database.query("""
                SELECT COALESCE(sampled_at, recorded_at), frame, metrics, gateways, fport FROM readings
                WHERE device = ? AND (fport IS NULL OR fport <> 2)
                ORDER BY COALESCE(sampled_at, recorded_at) DESC, id DESC LIMIT ?
                """, this::reading, device, limit);
    }

    private static Map<String, Metric> latestMetrics(List<Reading> readings) {
        Map<String, Metric> latest = new LinkedHashMap<>();
        if (readings.isEmpty()) return latest;
        String firmware = firmwareOf(readings.get(0));
        for (Reading reading : readings) {
            if (!firmware.equals(firmwareOf(reading))) break;
            reading.metrics().fields().forEachRemaining(field ->
                    latest.putIfAbsent(field.getKey(), new Metric(field.getValue(), reading.time())));
        }
        return latest;
    }

    @GetMapping("/api/connection")
    public Map<String, Boolean> connection() {
        return Map.of("mqttConnected", connected());
    }

    boolean connected() {
        return mqtt.isConnected() && subscribed && (!web || operations.collectorOnline());
    }

    @Scheduled(fixedDelay = 1000)
    void retryConfig() {
        if (journal == null) remoteConfig.retryDue(this);
    }

    void sendConfig(String device, byte[] payload) throws Exception {
        sendDownlink(device, RemoteNodeConfig.PORT, payload);
    }

    private void sendDownlink(String device, int port, byte[] payload) throws Exception {
        var command = json.createObjectNode();
        command.put("devEUI", device);
        command.put("fPort", port);
        command.put("confirmed", false);
        command.put("data", Base64.getEncoder().encodeToString(payload));
        mqtt.publish("application/" + application + "/device/" + device + "/command/down",
                json.writeValueAsBytes(command), 1, false);
    }

    @Scheduled(fixedDelay = 10_000)
    void sendSampleControl() {
        if (!connected()) return;
        var now = Instant.now();
        sampleAcks.forEach((device, queue) -> {
            try {
                var batch = queue.stream().limit(8).toList();
                if (batch.isEmpty()) return;
                var previous = lastClock.get(device);
                var reference = clockReferences.get(device);
                long clockInterval = reference != null && reference.unset() ? 120 : 86400;
                if (reference != null && queue.contains(reference.sequence()) && now.getEpochSecond() - reference.received() < 60
                        && (previous == null || previous.plusSeconds(clockInterval).isBefore(now)) && systemClockSynchronized()) {
                    sendDownlink(device, 21, ByteBuffer.allocate(10).put((byte) 1).put((byte) 0)
                            .putInt((int) reference.received()).putInt((int) reference.sequence()).array());
                    lastClock.put(device, now);
                }
                var ack = ByteBuffer.allocate(2 + 4 * batch.size()).put((byte) 1).put((byte) 1);
                batch.forEach(sequence -> ack.putInt(sequence.intValue()));
                sendDownlink(device, 21, ack.array());
                queue.removeAll(batch);
            } catch (Exception error) {
                LOG.warn("Could not send sample control to {}", device);
            }
        });
    }

    private record ClockReference(long sequence, long received, boolean unset) {}

    private static boolean systemClockSynchronized() {
        try {
            var check = new ProcessBuilder("timedatectl", "show", "-p", "NTPSynchronized", "--value")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!check.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                check.destroyForcibly();
                return false;
            }
            try (var output = check.getInputStream()) {
                return check.exitValue() == 0 && "yes".equals(new String(output.readAllBytes(),
                        java.nio.charset.StandardCharsets.US_ASCII).strip());
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.io.IOException error) {
            return false;
        }
    }

    @GetMapping("/api/map/gateways")
    public List<GatewayDirectory.Location> gateways() {
        return gatewayDirectory.locations();
    }

    @GetMapping("/api/map/devices/{device}/history")
    public History history(@PathVariable String device, @RequestParam OffsetDateTime from,
                           @RequestParam OffsetDateTime to) {
        if (!devices.exists(device)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(7)) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a range of up to seven days");
        }
        int limit = 10_000;
        var rows = database.query("""
                SELECT COALESCE(sampled_at, recorded_at), frame, metrics, gateways, fport FROM readings
                WHERE device = ? AND COALESCE(sampled_at, recorded_at) >= ? AND COALESCE(sampled_at, recorded_at) <= ?
                ORDER BY COALESCE(sampled_at, recorded_at) DESC, id DESC LIMIT ?
                """, this::reading,
                device, from, to, limit + 1);
        return new History(groupLegacy(rows.subList(0, Math.min(rows.size(), limit))),
                rows.size() > limit);
    }

    private Reading reading(ResultSet row, int index) throws SQLException {
        return new Reading(row.getObject(1, OffsetDateTime.class), row.getInt(2),
                parse(row.getString(3)), decodeGatewayIds(parse(row.getString(4))), row.getObject(5, Integer.class));
    }

    private static String firmwareOf(Reading reading) {
        if (reading.port() != null) return reading.port() == 8 ? "factory" : "custom";
        JsonNode metrics = reading.metrics();
        // Historical rows precede fPort persistence. Factory reports combine
        // the onboard metrics, whereas the custom format carries HDC1080 or separate frames.
        return !metrics.has("externalTemperature") && metrics.has("battery")
                && metrics.has("accelerationX") && metrics.has("temperature") ? "factory" : "custom";
    }

    private List<Reading> groupLegacy(List<Reading> rows) {
        var result = new ArrayList<Reading>();
        for (int i = 0; i < rows.size(); i++) {
            Reading newest = rows.get(i);
            if (i + 3 >= rows.size() || !isLegacyCycle(rows.subList(i, i + 4))) {
                result.add(newest);
                continue;
            }
            var metrics = json.createObjectNode();
            var gateways = new LinkedHashMap<String, Gateway>();
            for (int part = i; part < i + 4; part++) {
                Reading reading = rows.get(part);
                reading.metrics().fields().forEachRemaining(field -> metrics.set(field.getKey(), field.getValue()));
                reading.gateways().forEach(gateway -> gateways.putIfAbsent(gateway.id(), gateway));
            }
            result.add(new Reading(newest.time(), newest.frame(), metrics, List.copyOf(gateways.values()), null));
            i += 3;
        }
        return result;
    }

    private static boolean isLegacyCycle(List<Reading> frames) {
        for (int i = 0; i < frames.size(); i++) {
            Integer port = frames.get(i).port();
            if (port != null && port != 6 - i) return false;
        }
        var gas = frames.get(0).metrics();
        var environment = frames.get(1).metrics();
        var acceleration = frames.get(2).metrics();
        var battery = frames.get(3).metrics();
        if (!(gas.size() == 1 && gas.has("gasResistance")
                && (environment.has("temperature") || environment.has("externalTemperature"))
                && !environment.has("battery") && !environment.has("gasResistance")
                && acceleration.size() == 3 && acceleration.has("accelerationX")
                && acceleration.has("accelerationY") && acceleration.has("accelerationZ")
                && battery.size() == (battery.has("gpsSpeed") ? 2 : 1) && battery.has("battery"))) return false;
        for (int i = 1; i < frames.size(); i++) {
            Reading previous = frames.get(i - 1);
            Reading earlier = frames.get(i);
            var gap = Duration.between(earlier.time(), previous.time());
            if (previous.frame() - earlier.frame() != 1 || gap.isNegative()
                    || gap.compareTo(Duration.ofSeconds(12)) > 0) return false;
        }
        return true;
    }

    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (Exception error) {
            throw new IllegalStateException("Invalid stored JSON", error);
        }
    }

    static List<Gateway> decodeGatewayIds(JsonNode values) {
        var gateways = new ArrayList<Gateway>();
        for (JsonNode gateway : values) {
            String id = decodeGatewayId(gateway.path("id").asText());
            gateways.add(new Gateway(id, number(gateway.path("rssi")), number(gateway.path("snr"))));
        }
        return gateways;
    }

    private static String decodeGatewayId(String id) {
        try {
            byte[] decoded = Base64.getDecoder().decode(id);
            if (decoded.length == 8) return HexFormat.of().formatHex(decoded);
        } catch (IllegalArgumentException ignored) {
            // Retain IDs already expressed as hex or supplied in another format.
        }
        return id;
    }

    @PreDestroy
    void close() throws Exception {
        if (mqtt.isConnected()) {
            if (journal != null) mqtt.publish(heartbeat, new byte[0], 1, true);
            mqtt.disconnect();
        }
        mqtt.close();
    }

    record Device(String id, String name, String port) {}
    record Gateway(String id, Double rssi, Double snr) {}
    record Reading(OffsetDateTime time, int frame, JsonNode metrics, List<Gateway> gateways, Integer port) {}
    record Metric(JsonNode value, OffsetDateTime time) {}
    record Position(OffsetDateTime time, JsonNode metrics) {}
    record Sensor(Device device, List<Reading> readings, Map<String, Metric> latestMetrics,
                  Position lastPosition, String firmware) {}
    record Dashboard(boolean mqttConnected, List<Sensor> sensors, Map<String, String> gateways) {}
    record FleetNode(Device device, OffsetDateTime lastSeen, OffsetDateTime sampledAt, JsonNode metrics,
                     Position lastPosition) {}
    record Fleet(boolean mqttConnected, List<FleetNode> sensors, Map<String, String> gateways, Instant time) {}
    record History(List<Reading> readings, boolean truncated) {}
}
