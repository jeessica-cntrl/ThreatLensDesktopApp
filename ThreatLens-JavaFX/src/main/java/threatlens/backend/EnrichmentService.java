package threatlens.backend;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import threatlens.backend.AnalysisItem.Risk;
import threatlens.backend.AnalysisItem.Status;
import threatlens.backend.AnalysisItem.Type;

/**
 * Optional layer on top of the local rules. It runs on the worker thread after the local analysis and can only ADD
 * information (externalInfo / aiInsight / notice). If anything is missing or fails the item keeps its local result.
 *
 * Concurrency: a Semaphore allows at most MAX_CONCURRENT_CALLS simultaneous network calls, even with 16 worker threads,
 * because free API plans are rate limited. A worker that cannot get a permit in time skips the optional call.
 */
public final class EnrichmentService {
    public static final int MAX_CONCURRENT_CALLS = 2;

    private final ApiConfig config = new ApiConfig();
    private final ThreatIntelClient intel = new ThreatIntelClient();
    private final AiClient ai = new AiClient();
    private final Semaphore callPermits = new Semaphore(MAX_CONCURRENT_CALLS, true);

    public ApiConfig config() { return config; }

    /** True when the selected mode has everything it needs (RULE_BASED always does). */
    public boolean isReady(Settings.Mode mode) {
        ApiConfig.Snapshot c = config.get();
        return switch (mode) { case RULE_BASED -> true; case ONLINE_API -> c.threatIntelConfigured(); case AI_ASSIST -> c.aiConfigured(); };
    }

    private interface Call { String run() throws ExternalServiceException, InterruptedException; }

    /** Never throws except InterruptedException (cancellation). Failures become a notice on the item. */
    public void enrich(AnalysisItem item, Settings settings) throws InterruptedException {
        Settings.Mode mode = settings.mode;
        if (mode == Settings.Mode.RULE_BASED) return;
        ApiConfig.Snapshot cfg = config.get();
        boolean api = mode == Settings.Mode.ONLINE_API;
        String name = mode.label;
        if (!isReady(mode)) { item.setNotice(name + " is not configured (no API key), so only the local rule-based analysis was used."); return; }
        if (api && item.type != Type.URL && item.links.isEmpty()) { item.setNotice("Online API checks links only; this message contains none, so it was analysed locally."); return; }
        if (!settings.externalForAll && item.risk == Risk.LOW) { item.setNotice("Local risk is Low, so the input was not sent to " + name + " (see Settings)."); return; }
        try {
            String answer = withRetry(settings, () -> limited(settings, () -> api ? lookupLinks(item, cfg, settings) : ai.explain(item, cfg, settings.timeoutMs)));
            if (isCancelled(item)) return; // a late answer must never be attached to a cancelled input
            // setEnrichment is a no-op once the item is cancelled/finished: a late API or AI answer is simply discarded.
            item.setEnrichment(api ? answer : null, api ? null : answer, "Rule-Based + " + name);
        } catch (ExternalServiceException e) {
            if (isCancelled(item)) return;
            item.setNotice(e.getMessage() + " The local analysis result is still valid.");
        } catch (RuntimeException e) { // a bug in the optional layer must never destroy the local result
            item.setNotice("The optional service failed unexpectedly. The local analysis result is still valid.");
        }
    }

    private static boolean isCancelled(AnalysisItem item) { return item.status == Status.CANCELLED || Thread.currentThread().isInterrupted(); }

    /** At most this many links of one message are looked up: free VirusTotal keys allow only a few requests per minute. */
    static final int MAX_LINK_LOOKUPS = 3;

    /** A URL is looked up directly; for a message, the links found inside it (never the message text) are looked up. */
    private String lookupLinks(AnalysisItem item, ApiConfig.Snapshot cfg, Settings settings) throws ExternalServiceException, InterruptedException {
        if (item.type == Type.URL) return intel.lookup(item.content, cfg, settings.timeoutMs);
        StringBuilder out = new StringBuilder();
        for (String link : item.links.subList(0, Math.min(MAX_LINK_LOOKUPS, item.links.size()))) {
            String line;
            try { line = intel.lookup(link, cfg, settings.timeoutMs); }
            catch (ExternalServiceException e) { if (out.length() == 0) throw e; line = e.getMessage(); }
            if (out.length() > 0) out.append('\n');
            out.append(link.length() > 50 ? link.substring(0, 49) + "…" : link).append(" → ").append(line);
        }
        if (item.links.size() > MAX_LINK_LOOKUPS) out.append("\n(only the first ").append(MAX_LINK_LOOKUPS).append(" links were checked)");
        return out.toString();
    }

    /** Semaphore: wait for one of the limited call permits, run the call, always give the permit back. */
    private String limited(Settings settings, Call call) throws ExternalServiceException, InterruptedException {
        if (!callPermits.tryAcquire(Math.max(settings.timeoutMs, 100), TimeUnit.MILLISECONDS))
            throw new ExternalServiceException("The service is busy (too many simultaneous requests).", false);
        try { return call.run(); } finally { callPermits.release(); }
    }

    private String withRetry(Settings settings, Call call) throws ExternalServiceException, InterruptedException {
        try { return call.run(); }
        catch (ExternalServiceException e) {
            if (!settings.retry || !e.retryable) throw e;
            Thread.sleep(300);
            return call.run();
        }
    }
}
