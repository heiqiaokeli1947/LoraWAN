package lan.lorawan;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class GatewayDirectory {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayDirectory.class);
    private final String url;
    private final String user;
    private final String password;
    private final List<Location> configured;
    private volatile List<Location> locations;

    GatewayDirectory(@Value("${monitor.chirpstack-database}") String url,
                     @Value("${spring.datasource.username}") String user,
                     @Value("${spring.datasource.password}") String password,
                     @Value("${monitor.gateway-203}") String location203,
                     @Value("${monitor.gateway-153}") String location153) {
        this.url = url;
        this.user = user;
        this.password = password;
        configured = List.of(configured("dca632fffe1ab580", "树莓派 4 · .203", location203),
                configured("b827ebfffe36d2db", "树莓派 3 · .153", location153),
                configured("b827ebfffe821a70", "树莓派 3 · .146", ""));
        locations = configured;
    }

    @Scheduled(fixedDelay = 60_000)
    void refresh() {
        if (url.isBlank()) return;
        Map<String, Location> registry = new LinkedHashMap<>();
        configured.forEach(location -> registry.put(location.id(), location));
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.setQueryTimeout(4);
            try (var rows = statement.executeQuery("""
                    SELECT id, name, latitude, longitude
                    FROM public.monitor_gateway_locations ORDER BY name, id
                    """)) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    String name = rows.getString(2);
                    var latitude = rows.getObject(3, Double.class);
                    var longitude = rows.getObject(4, Double.class);
                    var fallback = registry.get(id);
                    if (!valid(latitude, longitude)) {
                        latitude = fallback == null ? null : fallback.latitude();
                        longitude = fallback == null ? null : fallback.longitude();
                    }
                    registry.put(id, new Location(id, name, latitude, longitude));
                }
            }
            locations = List.copyOf(registry.values());
        } catch (SQLException error) {
            LOG.warn("Could not refresh ChirpStack gateway directory (SQLState {})", error.getSQLState());
        }
    }

    List<Location> locations() {
        return locations;
    }

    Map<String, String> names() {
        Map<String, String> names = new LinkedHashMap<>();
        locations.forEach(location -> names.put(location.id(), location.name()));
        return names;
    }

    private static Location configured(String id, String name, String coordinates) {
        if (!coordinates.isBlank()) {
            try {
                String[] parts = coordinates.split(",", -1);
                if (parts.length == 2) {
                    double latitude = Double.parseDouble(parts[0]);
                    double longitude = Double.parseDouble(parts[1]);
                    if (valid(latitude, longitude)) return new Location(id, name, latitude, longitude);
                }
            } catch (NumberFormatException ignored) {
                // Report invalid input without including the configured coordinate.
            }
            LOG.warn("Invalid coordinates for gateway {}", id);
        }
        return new Location(id, name, null, null);
    }

    private static boolean valid(Double latitude, Double longitude) {
        return latitude != null && longitude != null
                && Double.isFinite(latitude) && Double.isFinite(longitude)
                && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180
                && (latitude != 0 || longitude != 0);
    }

    record Location(String id, String name, Double latitude, Double longitude) {}
}
