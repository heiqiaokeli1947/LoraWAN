package lan.lorawan;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class LightExposure {
    private static final ZoneId SITE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final double DAYLIGHT = 0.0185;
    private final JdbcTemplate database;
    private final ObjectMapper json;
    private final Devices devices;

    LightExposure(JdbcTemplate database, ObjectMapper json, Devices devices) {
        this.database = database;
        this.json = json;
        this.devices = devices;
    }

    @GetMapping("/api/devices/{device}/light-calibration")
    Calibration calibration(@PathVariable String device) {
        requireDevice(device);
        return new Calibration(database.queryForObject(
                "SELECT light_transmission FROM devices WHERE dev_eui = ?", Double.class, device));
    }

    @PutMapping("/api/devices/{device}/light-calibration")
    Calibration setCalibration(@PathVariable String device, @RequestBody Calibration body) {
        requireDevice(device);
        var value = body.transmission();
        if (value == null || !Double.isFinite(value) || value < 0.01 || value > 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "透过率须为 0.01–1");
        }
        database.update("UPDATE devices SET light_transmission = ? WHERE dev_eui = ?", value, device);
        return body;
    }

    @GetMapping("/api/devices/{device}/light-exposure")
    Exposure daily(@PathVariable String device, @RequestParam(required = false) LocalDate date) {
        var calibration = calibration(device);
        var day = date == null ? LocalDate.now(SITE_ZONE) : date;
        var start = day.atStartOfDay(SITE_ZONE).toOffsetDateTime();
        var end = day.plusDays(1).atStartOfDay(SITE_ZONE).toOffsetDateTime();
        var now = OffsetDateTime.now(SITE_ZONE);
        var window = end.isBefore(now) ? end : now;
        var intervals = database.query("""
                SELECT interval_seconds FROM remote_node_config WHERE device = ? AND interval_seconds IS NOT NULL
                """, (row, index) -> row.getInt(1), device);
        int gapLimit = Math.max(20, 2 * (intervals.isEmpty() ? 60 : intervals.get(0)));
        var samples = database.query("""
                SELECT COALESCE(sampled_at, recorded_at), metrics FROM readings
                WHERE device = ? AND fport IN (5,22) AND COALESCE(sampled_at,recorded_at) >= ?
                    AND COALESCE(sampled_at,recorded_at) < ? AND (fport <> 22 OR sampled_at IS NOT NULL)
                ORDER BY COALESCE(sampled_at,recorded_at), id
                """, (row, index) -> {
            Double lux = null;
            try {
                var field = json.readTree(row.getString(2)).path("lightLux");
                if (field.isNumber()) lux = field.asDouble();
            } catch (java.io.IOException ignored) {
                // Unreadable samples are excluded from coverage.
            }
            return new LightSample(row.getObject(1, OffsetDateTime.class), lux);
        }, device, start, window);
        long observed = 0;
        double integral = 0;
        LightSample last = null;
        for (var sample : samples) {
            if (last != null && last.lux() != null && sample.lux() != null) {
                long seconds = Duration.between(last.time(), sample.time()).toSeconds();
                if (seconds > 0 && seconds <= gapLimit) {
                    integral += (last.lux() + sample.lux()) / 2 * seconds;
                    observed += seconds;
                }
            }
            last = sample;
        }
        return new Exposure(day, calibration.transmission(), DAYLIGHT,
                observed == 0 ? null : integral * DAYLIGHT / calibration.transmission() / 1_000_000,
                observed, Math.max(0, Duration.between(start, window).toSeconds()));
    }

    private void requireDevice(String device) {
        if (!Devices.validId(device) || !devices.exists(device)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    record Calibration(Double transmission) {}
    record LightSample(OffsetDateTime time, Double lux) {}
    record Exposure(LocalDate date, double transmission, double daylightFactor, Double estimatedDli,
                    long coveredSeconds, long elapsedSeconds) {}
}
