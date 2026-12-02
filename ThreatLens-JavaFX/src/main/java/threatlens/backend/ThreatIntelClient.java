package threatlens.backend;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * Optional threat-intelligence lookup using the real VirusTotal v3 API (GET /urls/{id}, header x-apikey).
 * Only used when the user selects "Online API" AND has configured a key. Free VirusTotal keys are rate limited, which is
 * why EnrichmentService limits the number of simultaneous calls with a Semaphore.
 */
final class ThreatIntelClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    String lookup(String url, ApiConfig.Snapshot cfg, int timeoutMs) throws ExternalServiceException, InterruptedException {
        // VirusTotal identifies a URL by its URL-safe Base64 (no padding).
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(stripSlash(cfg.vtBaseUrl()) + "/urls/" + id))
                .timeout(Duration.ofMillis(timeoutMs)).header("x-apikey", cfg.vtKey()).header("accept", "application/json").GET().build();
        } catch (IllegalArgumentException e) { // bad base URL or a key with illegal characters: a notice, never a crash, and never echo the key
            throw new ExternalServiceException("The VirusTotal URL or API key in the configuration is invalid.", false);
        }
        HttpResponse<String> res;
        try { res = http.send(req, HttpResponse.BodyHandlers.ofString()); }
        catch (HttpTimeoutException e) { throw new ExternalServiceException("VirusTotal did not answer within " + timeoutMs + " ms.", true); }
        catch (IOException e) { throw new ExternalServiceException("VirusTotal could not be reached (no internet connection?).", true); }
        return switch (res.statusCode()) {
            case 200 -> summarize(res.body());
            case 404 -> "VirusTotal has no report for this URL yet (not the same as safe).";
            case 401, 403 -> throw new ExternalServiceException("VirusTotal rejected the API key. Check the key in your configuration.", false);
            case 429 -> throw new ExternalServiceException("VirusTotal quota exceeded. Try again later.", false);
            default -> throw new ExternalServiceException("VirusTotal returned HTTP " + res.statusCode() + ".", res.statusCode() >= 500);
        };
    }

    private static String summarize(String body) throws ExternalServiceException {
        int mal = MiniJson.intIn(body, "last_analysis_stats", "malicious"), sus = MiniJson.intIn(body, "last_analysis_stats", "suspicious"),
            ok = MiniJson.intIn(body, "last_analysis_stats", "harmless"), und = MiniJson.intIn(body, "last_analysis_stats", "undetected");
        if (mal < 0) throw new ExternalServiceException("VirusTotal answered in an unexpected format.", false);
        return "VirusTotal engines: " + mal + " malicious, " + Math.max(sus, 0) + " suspicious, " + Math.max(ok, 0) + " harmless, " + Math.max(und, 0) + " undetected.";
    }

    private static String stripSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
}
