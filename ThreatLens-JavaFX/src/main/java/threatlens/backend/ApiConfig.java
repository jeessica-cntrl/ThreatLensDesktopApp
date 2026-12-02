package threatlens.backend;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Where the optional services get their credentials. NOTHING is hardcoded: keys come from environment variables or from a
 * properties file that is NOT part of the source code (see threatlens.properties.example and the README).
 * Lookup order (first non-empty value wins): environment variable, then file.
 * File search order: -Dthreatlens.config=PATH, ./threatlens.properties, ~/.threatlens/threatlens.properties.
 */
public final class ApiConfig {
    public record Snapshot(String vtKey, String vtBaseUrl, String aiKey, String aiEndpoint, String aiModel, String loadedFrom) {
        public boolean threatIntelConfigured() { return !vtKey.isBlank(); }
        public boolean aiConfigured() { return !aiKey.isBlank(); }
    }

    private volatile Snapshot snapshot = load();

    public Snapshot get() { return snapshot; }

    /** Re-reads environment and file, so the user can add a key without restarting the application. */
    public void reload() { snapshot = load(); }

    private static Snapshot load() {
        Properties p = new Properties();
        String from = "environment variables only";
        for (Path file : candidates()) {
            if (!Files.isRegularFile(file)) continue;
            try (InputStream in = Files.newInputStream(file)) { p.load(in); from = file.toString(); break; }
            catch (IOException | IllegalArgumentException e) { from = "unreadable file " + file; }
        }
        return new Snapshot(
            pick("THREATLENS_VIRUSTOTAL_API_KEY", p, "virustotal.api.key", ""),
            pick("THREATLENS_VIRUSTOTAL_URL", p, "virustotal.base.url", "https://www.virustotal.com/api/v3"),
            pick("THREATLENS_AI_API_KEY", p, "ai.api.key", ""),
            pick("THREATLENS_AI_ENDPOINT", p, "ai.endpoint", "https://api.anthropic.com/v1/messages"),
            pick("THREATLENS_AI_MODEL", p, "ai.model", "claude-haiku-5-5"),
            from);
    }

    private static Path[] candidates() {
        String explicit = System.getProperty("threatlens.config");
        Path home = Path.of(System.getProperty("user.home", "."), ".threatlens", "threatlens.properties");
        Path local = Path.of("threatlens.properties");
        return explicit == null ? new Path[] {local, home} : new Path[] {Path.of(explicit), local, home};
    }

    private static String pick(String env, Properties p, String key, String fallback) {
        String v = System.getenv(env);
        if (v == null || v.isBlank()) v = p.getProperty(key);
        if (v == null || v.isBlank()) return fallback;
        v = v.trim();
        // People often paste  key="abc"  or  key='abc': the quotes are not part of the key.
        if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) v = v.substring(1, v.length() - 1).trim();
        return v.isEmpty() ? fallback : v;
    }
}
