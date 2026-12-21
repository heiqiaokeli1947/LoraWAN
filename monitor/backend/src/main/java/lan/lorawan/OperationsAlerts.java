package lan.lorawan;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

@org.springframework.context.annotation.Profile("!collector")
@RestController
class OperationsAlerts {
    private static final String COLUMNS = "id, rule_key, source, title, severity, started_at, changed_at, resolved_at, acknowledged_at, muted_until, closed_by_mode";
    private final JdbcTemplate database;
    private final Operations operations;
    private final Telemetry telemetry;
    private final int nodeWarning;
    private final int nodeCritical;
    private volatile Map<String,Integer> reasons = Map.of();
    private final Instant started = Instant.now();
    private final Map<String, Pending> pending = new LinkedHashMap<>();

    OperationsAlerts(JdbcTemplate database, Operations operations, Telemetry telemetry,
                     @Value("${MONITOR_NODE_WARN_SECONDS:300}") int nodeWarning,
                     @Value("${MONITOR_NODE_CRITICAL_SECONDS:900}") int nodeCritical) {
        if (nodeWarning < 30 || nodeCritical <= nodeWarning) throw new IllegalArgumentException("Invalid node alert thresholds");
        this.database = database;
        this.operations = operations;
        this.telemetry = telemetry;
        this.nodeWarning = nodeWarning;
        this.nodeCritical = nodeCritical;
    }

    @Scheduled(initialDelay = 20_000, fixedDelay = 30_000)
    synchronized void evaluate() {
        var overview = operations.overview();
        var now = overview.time();
        var rules = new LinkedHashMap<String, Rule>();
        boolean brokerOnline = telemetry.connected();
        rules.put("broker", new Rule("监控服务", "MQTT 或采集服务中断", brokerOnline ? Level.OK : Level.CRITICAL, 2));
        var queue = overview.collector();
        if (queue != null && overview.collectorOnline()) {
            check(rules, "inbox-delay", "采集服务", "采集队列积压",
                    queue.oldest() == null ? 0.0 : (now.toEpochMilli()-queue.oldest())/1000.0, 60, 300, 2);
            if (queue.recentReasons() != null) {
                reasons = queue.recentReasons();
                check(rules, "inbox-invalid", "采集服务", "存在隔离报文",
                        reasons.values().stream().mapToDouble(Integer::doubleValue).sum(), 1, 100, 1);
            }
        }
        long storageAge = age(now, overview.storage() == null ? started : overview.storage().time());
        check(rules, "storage-stale", "监控服务", "数据库统计未刷新", (double) storageAge, 90, 180, 1);
        if (overview.storage() != null && storageAge < 90) {
            var storage = overview.storage();
            check(rules, "storage-disk", "监控数据库", "数据库磁盘空间不足",
                    OperationsHistory.disk(storage.diskUsed(), storage.diskFree()), 80, 90, 3);
        }
        for (var gateway : overview.gateways()) {
            var host = gateway.host();
            String prefix = gateway.id() + ":";
            if (brokerOnline) {
                check(rules, prefix + "offline", gateway.name(), "网关采集断连",
                        (double) age(now, host == null ? started : host.time()), 90, 180, 1);
            }
            if (!gateway.online()) continue;
            var spool = host.spool();
            if (spool != null && !spool.isNull()) {
                check(rules, prefix + "spool-stale", gateway.name(), "上行缓存进程异常",
                        (double)(now.getEpochSecond()-spool.path("time").asLong()), 90, 180, 1);
                check(rules, prefix + "spool-age", gateway.name(), "网关缓存等待补传",
                        spool.path("oldest").isNumber() ? (now.toEpochMilli()-spool.get("oldest").asLong())/1000.0 : 0.0,
                        120, 600, 2);
                check(rules, prefix + "spool-fill", gateway.name(), "上行缓存容量不足",
                        spool.path("pending").asDouble()*100 / Math.max(1, spool.path("capacity").asDouble()), 70, 90, 1);
                if (spool.has("lastPush")) check(rules, prefix + "forwarder", gateway.name(), "转发器无上行或统计包",
                        (double)(now.getEpochSecond() - spool.path("lastPush").asLong()), 120, 240, 2);
                check(rules, prefix + "spool-errors", gateway.name(), "上行副本写入异常",
                        spool.has("recentErrors") ? spool.path("recentErrors").asDouble() : null, 1, 5, 1);
            }
            check(rules, prefix + "cpu", gateway.name(), "CPU 使用率过高", host.cpu(), 80, 95, 3);
            check(rules, prefix + "memory", gateway.name(), "内存使用率过高", OperationsHistory.memory(host), 80, 90, 3);
            check(rules, prefix + "disk", gateway.name(), "根分区空间不足",
                    OperationsHistory.disk(host.diskUsed(), host.diskFree()), 80, 90, 3);
            var network = host.network();
            if (network != null && !network.isNull()) {
                var addresses = network.path("addresses");
                var disconnected = network.path("interface").asText("").isBlank() || addresses.isEmpty();
                rules.put(prefix + "route", new Rule(gateway.name(), "默认网络接口无 IPv4 地址",
                        disconnected ? Level.WARNING : Level.OK, 3));
            }
            var wifi = OperationsHistory.wifi(host);
            check(rules, prefix + "wifi", gateway.name(), "Wi-Fi 信号弱", wifi == null ? null : -wifi, 75, 85, 3);
            var radio = gateway.radio();
            if (radio != null && radio.rssi() != null && age(now, radio.time()) < 180) {
                check(rules, prefix + "radio", gateway.name(), "LoRa 上行信号弱", -radio.rssi(), 115, 125, 3);
            }
        }
        if (brokerOnline) {
            var limits = limits();
            database.query("SELECT d.dev_eui, d.name, " + Devices.LAST_SEEN_SQL + " FROM devices d", row -> {
                String id = row.getString(1);
                var limit = limits.get(id);
                var last = row.getObject(3, OffsetDateTime.class);
                if (limit != null && limit.mode() == Mode.ACTIVE && last != null)
                    check(rules, id + ":device", row.getString(2), "传感器上报中断",
                            (double) age(now, last.toInstant()), limit.warning(), limit.critical(), 1);
            });
        }
        updateAlerts(rules, now.toEpochMilli());
    }

    enum Mode { ACTIVE, MAINTENANCE, DISABLED }
    record Limits(Mode mode, int warning, int critical) {}
    private Map<String, Limits> limits() {
        var result = new LinkedHashMap<String, Limits>();
        database.query("""
                SELECT d.dev_eui,d.monitoring,c.interval_seconds FROM devices d
                LEFT JOIN remote_node_config c ON c.device=d.dev_eui
                """, row -> {
            int interval = row.getInt(3);
            result.put(row.getString(1), new Limits(Mode.valueOf(row.getString(2)),
                    Math.max(nodeWarning, 2*interval+30), Math.max(nodeCritical, 3*interval+60)));
        });
        return result;
    }

    @PutMapping(value="/api/operations/alerts/device/{id}", consumes="application/json")
    @org.springframework.transaction.annotation.Transactional
    public synchronized void monitor(@PathVariable String id, @RequestBody Mode mode) {
        if (database.update("UPDATE devices SET monitoring=? WHERE dev_eui=?", mode.name(), id) != 1)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        if (mode != Mode.ACTIVE) {
            long now = System.currentTimeMillis();
            database.update("UPDATE operation_alerts SET closed_by_mode=TRUE,resolved_at=?,changed_at=? WHERE rule_key=? AND resolved_at IS NULL",
                    now, now, id + ":device");
        }
    }

    enum Action { ACK, MUTE, UNMUTE }
    @PutMapping(value="/api/operations/alerts/{id}", consumes="application/json")
    void action(@PathVariable long id, @RequestBody Action action) {
        long now = System.currentTimeMillis();
        int changed = switch (action) {
            case ACK -> database.update("UPDATE operation_alerts SET acknowledged_at=? WHERE id=? AND resolved_at IS NULL AND acknowledged_at IS NULL", now, id);
            case MUTE, UNMUTE -> database.update("UPDATE operation_alerts SET muted_until=? WHERE id=? AND resolved_at IS NULL",
                    action == Action.MUTE ? now + 3600000 : null, id);
        };
        if (changed == 0) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT);
    }

    private void updateAlerts(Map<String, Rule> rules, long now) {
        var active = new LinkedHashMap<String, Alert>();
        query("WHERE resolved_at IS NULL").forEach(alert -> active.put(alert.key(), alert));
        pending.keySet().retainAll(rules.keySet());
        rules.forEach((key, rule) -> {
            var alert = active.get(key);
            var previous = alert == null ? Level.OK : alert.level();
            if (previous == rule.level()) {
                pending.remove(key);
                return;
            }
            var streak = pending.compute(key, (ignored, current) ->
                    new Pending(rule.level(), current != null && current.level() == rule.level() ? current.count() + 1 : 1));
            if (streak.count() < rule.samples()) return;
            if (alert == null) {
                database.update("""
                        INSERT INTO operation_alerts(rule_key, source, title, severity, started_at, changed_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, key, rule.source(), rule.title(), rule.level().name(), now, now);
            } else if (rule.level() == Level.OK) {
                database.update("UPDATE operation_alerts SET resolved_at = ?, changed_at = ? WHERE id = ?", now, now, alert.id());
            } else {
                database.update("UPDATE operation_alerts SET severity = ?, changed_at = ?, acknowledged_at=NULL, muted_until=NULL WHERE id = ?",
                        rule.level().name(), now, alert.id());
            }
            pending.remove(key);
        });
    }

    private static void check(Map<String, Rule> rules, String key, String source, String title,
                              Double value, int warning, int critical, int samples) {
        if (value != null && Double.isFinite(value)) rules.put(key, new Rule(source, title,
                value >= critical ? Level.CRITICAL : value >= warning ? Level.WARNING : Level.OK, samples));
    }

    private static long age(Instant now, Instant sample) {
        return Duration.between(sample, now).toSeconds();
    }

    @GetMapping("/api/operations/alerts/summary")
    AlertCounts counts() {
        return new AlertCounts(currentSummary(), nodeWarning, nodeCritical, limits());
    }

    private Summary currentSummary() {
        return database.queryForObject("""
                    SELECT COUNT(DISTINCT source) AS sources,
                    COUNT(CASE WHEN severity = 'CRITICAL' THEN 1 END) AS critical,
                    COUNT(CASE WHEN severity = 'WARNING' THEN 1 END) AS warning
                    FROM operation_alerts WHERE resolved_at IS NULL AND (muted_until IS NULL OR muted_until<=?)
                    """, (row, index) -> new Summary(row.getLong(1), row.getLong(2), row.getLong(3)), System.currentTimeMillis());
    }

    @GetMapping("/api/operations/alerts")
    AlertOverview alerts(@RequestParam(defaultValue = "false") boolean resolved,
                         @RequestParam(defaultValue = "") String search,
                         @RequestParam(required = false) Level level,
                         @RequestParam(defaultValue = "") String type,
                         @RequestParam(defaultValue = "0") int days,
                         @RequestParam(defaultValue = "1") int page) {
        var overview = operations.overview();
        var storage = overview.storage();
        boolean stale = age(overview.time(), storage == null ? started : storage.time()) >= 90;
        try {
            var where = new StringBuilder(resolved ? " WHERE resolved_at IS NOT NULL" : " WHERE resolved_at IS NULL");
            var args = new ArrayList<Object>();
            if (!search.isBlank()) {
                where.append(" AND (LOWER(source) LIKE ? ESCAPE '!' OR LOWER(rule_key) LIKE ? ESCAPE '!')");
                String pattern = "%" + search.strip().toLowerCase(Locale.ROOT).replace("!", "!!")
                        .replace("%", "!%").replace("_", "!_") + "%";
                args.add(pattern);
                args.add(pattern);
            }
            if (level != null) {
                where.append(" AND severity = ?");
                args.add(level.name());
            }
            if (!type.isBlank()) {
                where.append(" AND title = ?");
                args.add(type);
            }
            if (resolved && days > 0) {
                where.append(" AND resolved_at >= ?");
                args.add(Instant.now().minus(Duration.ofDays(days)).toEpochMilli());
            }
            long total = database.queryForObject("SELECT COUNT(*) FROM operation_alerts" + where, Long.class, args.toArray());
            int current = (int) Math.max(1, Math.min(page, (total + 19) / 20));
            args.add((current - 1L) * 20);
            String order = resolved ? "resolved_at DESC" : "severity, changed_at DESC";
            var rows = query(where + " ORDER BY " + order + ", id DESC LIMIT 20 OFFSET ?", args.toArray());
            var summary = currentSummary();
            var types = database.queryForList("SELECT DISTINCT title FROM operation_alerts ORDER BY title", String.class);
            return new AlertOverview(rows, current, total, summary, types, stale, nodeWarning, nodeCritical, overview.collectorOnline() ? reasons : Map.of());
        } catch (org.springframework.dao.DataAccessException error) {
            return new AlertOverview(List.of(), page, 0, null, List.of(), true, nodeWarning, nodeCritical, Map.of());
        }
    }

    private List<Alert> query(String condition, Object... args) {
        return database.query("SELECT " + COLUMNS + " FROM operation_alerts " + condition,
                (row, index) -> new Alert(row.getLong(1), row.getString(2), row.getString(3), row.getString(4),
                        Level.valueOf(row.getString(5)), row.getLong(6), row.getLong(7), row.getObject(8, Long.class),
                        row.getObject(9, Long.class), row.getObject(10, Long.class), row.getBoolean(11)), args);
    }

    enum Level { OK, WARNING, CRITICAL }
    record Rule(String source, String title, Level level, int samples) {}
    record Pending(Level level, int count) {}
    record Alert(long id, String key, String source, String title, Level level, long startedAt, long changedAt, Long resolvedAt,
                 Long acknowledgedAt, Long mutedUntil, boolean closedByMode) {}
    record Summary(long sources, long critical, long warning) {}
    record AlertCounts(Summary summary, int nodeWarning, int nodeCritical, Map<String,Limits> limits) {}
    record AlertOverview(List<Alert> rows, int page, long total, Summary summary, List<String> types,
                         boolean storageStale, int nodeWarning, int nodeCritical, Map<String,Integer> recentReasons) {}
}
