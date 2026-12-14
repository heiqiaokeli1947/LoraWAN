package lan.lorawan;

import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@org.springframework.context.annotation.Profile("!collector")
@Component
class Retention {
    private static final Logger LOG = LoggerFactory.getLogger(Retention.class);
    private final JdbcTemplate database;
    private final Period retention;

    Retention(JdbcTemplate database, @Value("${monitor.retention-days}") int days,
              @Value("${monitor.retention-months}") int months) {
        if (months < 0 || (months == 0 && days < 1)) {
            throw new IllegalArgumentException("Retention must be at least one day");
        }
        this.database = database;
        retention = months > 0 ? Period.ofMonths(months) : Period.ofDays(days);
        LOG.info("Sensor readings retention configured to {}", retention);
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    void purge() {
        var cutoff = OffsetDateTime.now(ZoneOffset.UTC).minus(retention);
        int removed = database.update("""
                DELETE FROM readings WHERE id IN (
                    SELECT id FROM readings WHERE recorded_at < ?
                    ORDER BY recorded_at, id LIMIT 2000
                )
                """, cutoff);
        if (removed > 0) LOG.info("Removed {} readings recorded before {}", removed, cutoff);
    }
}
