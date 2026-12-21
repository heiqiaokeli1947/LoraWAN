package lan.lorawan;

import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

/** Local write-ahead inbox. No dependency on the availability of the readings database. */
@Component
@Profile("collector")
final class IngressJournal {
    private final SingleConnectionDataSource source;
    private final JdbcTemplate db;
    private final int limit;
    private int count;
    private long written, restored, duplicates;
    private Instant lastWrite;

    IngressJournal(@Value("${MONITOR_INBOX}") String directory,
                   @Value("${MONITOR_INBOX_LIMIT:250000}") int limit) throws Exception {
        this.limit = limit;
        Path file = Files.createDirectories(Path.of(directory)).toAbsolutePath().resolve("inbox");
        var connection = DriverManager.getConnection("jdbc:h2:file:" + file
                + ";WRITE_DELAY=0;ACCESS_MODE_DATA=rws;DB_CLOSE_ON_EXIT=FALSE", "sa", "");
        source = new SingleConnectionDataSource(connection, true);
        db = new JdbcTemplate(source);
        db.execute("""
                CREATE TABLE IF NOT EXISTS inbox (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, source VARCHAR(160),
                    body VARBINARY, received BIGINT NOT NULL, due BIGINT NOT NULL DEFAULT 0,
                    attempts INTEGER NOT NULL DEFAULT 0, failure VARCHAR(80))
                """);
        db.execute("CREATE INDEX IF NOT EXISTS inbox_due ON inbox(due,id)");
        // Recheck retired sessions once after a restart, preserving the retry budget.
        db.update("UPDATE inbox SET due=0 WHERE due=-1 AND failure='MissingSession'");
        count = db.queryForObject("SELECT COUNT(*) FROM inbox", Integer.class);
    }

    // Returning to Paho allows the inbound QoS 1 delivery to be acknowledged.
    synchronized void append(String topic, byte[] body, long received) {
        if (count >= limit) throw new IllegalStateException("Local inbox full");
        db.update("INSERT INTO inbox(source,body,received) VALUES(?,?,?)", topic, body, received);
        count++;
    }

    synchronized void appendBatch(String gateway, List<byte[]> bodies, long received) throws Exception {
        if (count + bodies.size() > limit) throw new IllegalStateException("Local inbox full");
        var connection = source.getConnection();
        connection.setAutoCommit(false);
        try {
            db.batchUpdate("INSERT INTO inbox(source,body,received) VALUES(?,?,?)",
                    bodies.stream().map(body -> new Object[]{gateway, body, received}).toList());
            connection.commit();
            count += bodies.size();
        } catch (Exception error) {
            connection.rollback();
            throw error;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    // Never age out a transient database failure. Only malformed or
    // unverifiable frames are isolated, for a bounded investigation window.
    @Scheduled(fixedDelay = 3600000)
    synchronized void expireRejected() {
        count -= db.update("DELETE FROM inbox WHERE due=-1 AND received<?",
                System.currentTimeMillis() - 7L * 86400000);
    }

    synchronized List<Entry> ready() {
        if (count == 0) return List.of();
        return db.query("""
                SELECT id,source,body,received,attempts FROM inbox
                WHERE due BETWEEN 0 AND ? ORDER BY due,id LIMIT 32
                """, (r,i) -> new Entry(r.getLong(1), r.getString(2), r.getBytes(3),
                        r.getLong(4), r.getInt(5)), System.currentTimeMillis());
    }

    synchronized void complete(Entry entry) {
        count -= db.update("DELETE FROM inbox WHERE id=?", entry.id());
    }

    synchronized void stored(boolean history, boolean inserted) {
        if (inserted) {
            written++;
            if (history) restored++;
            lastWrite = Instant.now();
        } else duplicates++;
    }

    synchronized void fail(Entry e, String reason, boolean permanent) {
        long after = permanent ? -1 : System.currentTimeMillis() + Math.min(60000, 1000L << Math.min(6, e.attempts()));
        db.update("UPDATE inbox SET attempts=attempts+1,due=?,failure=? WHERE id=?", after, reason, e.id());
    }

    synchronized Status status() {
        var reasons = new java.util.TreeMap<String, Integer>();
        db.query("SELECT failure,COUNT(*) FROM inbox WHERE due=-1 AND received>=? GROUP BY failure",
                row -> { reasons.put(row.getString(1), row.getInt(2)); }, System.currentTimeMillis()-900000);
        return db.queryForObject("""
                SELECT COUNT(*) FILTER (WHERE due>=0), COUNT(*) FILTER (WHERE due=-1),
                       COUNT(*) FILTER (WHERE due>0), MIN(received) FILTER (WHERE due>=0)
                FROM inbox
                """, (r,i) -> new Status(Instant.now(), r.getInt(1), r.getInt(2), r.getInt(3),
                        r.getObject(4, Long.class), limit, written, restored, duplicates, lastWrite, reasons));
    }

    @PreDestroy
    synchronized void close() { source.destroy(); }

    record Entry(long id, String topic, byte[] body, long received, int attempts) {}
    record Status(Instant time, int pending, int rejected, int retrying, Long oldest, int capacity,
                  long written, long restored, long duplicates, Instant lastWrite, java.util.Map<String,Integer> recentReasons) {}
}
