package lan.lorawan;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AmapProxy {
    private static final String PREFIX = "/_AMapService";
    private final String key;
    private final String secret;
    private final List<String> gcj02FactoryDevices;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public AmapProxy(@Value("${AMAP_WEB_KEY:}") String key,
                     @Value("${AMAP_SECURITY_CODE:}") String secret,
                     @Value("${monitor.gcj02-factory-devices}") String factoryDevices) {
        this.key = key.strip();
        this.secret = secret.strip();
        gcj02FactoryDevices = Arrays.stream(factoryDevices.split(","))
                .map(id -> id.strip().toLowerCase(Locale.ROOT))
                .filter(Devices::validId).distinct().toList();
    }

    @GetMapping("/api/map/provider")
    public Map<String, Object> provider() {
        return configured() ? Map.of("amapKey", key, "gcj02FactoryDevices", gcj02FactoryDevices)
                : Map.of("gcj02FactoryDevices", gcj02FactoryDevices);
    }

    @GetMapping(PREFIX + "/**")
    public void forward(HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        String path = request.getRequestURI().substring(PREFIX.length());
        if (!configured() || !path.equals("/v3/log/init")) {
            response.sendError(404);
            return;
        }
        String requestedKey = request.getParameter("key");
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if ((requestedKey != null && !key.equals(requestedKey))
                || (fetchSite != null && !fetchSite.equals("same-origin"))) {
            response.sendError(403);
            return;
        }
        String args = request.getParameterMap().entrySet().stream()
                .filter(item -> !item.getKey().equalsIgnoreCase("jscode"))
                .flatMap(item -> java.util.Arrays.stream(item.getValue())
                        .map(value -> encode(item.getKey()) + "=" + encode(value)))
                .collect(Collectors.joining("&", "", "&"));
        var upstream = HttpRequest.newBuilder(URI.create("https://restapi.amap.com" + path + "?"
                        + args + "jscode=" + encode(secret)))
                .timeout(Duration.ofSeconds(10));
        String referer = request.getHeader("Referer");
        if (referer != null) upstream.header("Referer", referer);
        try {
            var result = client.send(upstream.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = result.body()) {
                if (result.statusCode() >= 300 && result.statusCode() < 400) {
                    response.sendError(502);
                    return;
                }
                response.setStatus(result.statusCode());
                result.headers().firstValue("Content-Type").ifPresent(response::setContentType);
                response.setHeader("Cache-Control", "no-store");
                body.transferTo(response.getOutputStream());
            }
        } catch (IOException error) {
            if (!response.isCommitted()) response.sendError(502);
        }
    }

    private boolean configured() {
        return !key.isEmpty() && !secret.isEmpty();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
