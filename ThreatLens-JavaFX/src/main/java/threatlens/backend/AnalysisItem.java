package threatlens.backend;

import java.util.List;
import java.util.UUID;

/** One URL or message to analyse. Fields are volatile: they are written by a worker thread and read by the UI. */
public class AnalysisItem {
    public enum Type { URL("URL"), MESSAGE("Message"); public final String label; Type(String l) { label = l; } }
    public enum Status {
        PENDING("Pending"), ANALYZING("Analyzing"), COMPLETED("Completed"),
        NOT_VERIFIED("Not Verified"), ERROR("Error"), CANCELLED("Cancelled");
        public final String label; Status(String l) { label = l; }
        public boolean isFinal() { return this == COMPLETED || this == NOT_VERIFIED || this == ERROR || this == CANCELLED; }
    }
    /** There is deliberately no "Safe" level: unverified inputs are never reported as safe. */
    public enum Risk { LOW("Low"), MEDIUM("Medium"), HIGH("High"), NOT_VERIFIED("Not Verified"); public final String label; Risk(String l) { label = l; } }
    public record Hit(String name, int weight) {}

    public final String id = UUID.randomUUID().toString();
    public final Type type;
    public final String content;
    public volatile Status status = Status.PENDING;
    public volatile int progress;
    public volatile Risk risk;
    public volatile Integer score;
    public volatile List<Hit> hits = List.of();
    public volatile String error, timestamp, source = "Rule-Based";
    public volatile long durationMs;
    public volatile int worker;
    /** Name of the worker thread that analysed the item (kept after it finishes, unlike {@code worker}). */
    public volatile String handledBy;
    /** Optional extras (Sprint 2). They never change score or risk: those always come from the local rules. */
    public volatile String externalInfo;   // answer of the external threat-intelligence API
    public volatile String aiInsight;      // AI-generated explanation, shown as "AI suggestion"
    public volatile String notice;         // why an optional service was skipped or failed (local result still valid)
    /** Id of the analysis (batch) this item belongs to. 0 = not started yet; set once by ResultStore.beginBatch. */
    public volatile int batchId;
    /** Links found inside a MESSAGE by UrlExtractor (empty for URLs and for messages without links). */
    public volatile List<String> links = List.of();

    public AnalysisItem(Type type, String content) {
        this.type = type;
        this.content = content == null ? "" : content.trim();
    }

    /** Risk score as a 0-100 percentage for the Progress column of the results table (0 while there is no score yet). */
    public int scorePercent() {
        Integer s = score; // read once: a worker may set it at any moment
        return s == null ? 0 : Math.max(0, Math.min(100, s));
    }

    /*
     * Thread safety: an item can be finished by a worker (complete) and cancelled by the UI thread (cancel) at almost the
     * same moment. These state transitions are synchronized on the item so that exactly one of them wins and a cancelled
     * item can never be turned back into "Completed".
     */

    /** Worker is about to analyse the item. Returns false when the item was cancelled while it waited in the queue. */
    public synchronized boolean begin(int workerNumber) {
        if (status != Status.PENDING) return false;
        status = Status.ANALYZING; progress = 0; worker = workerNumber; handledBy = "Worker-" + workerNumber;
        return true;
    }

    /** Local analysis finished: stores score, risk and hits atomically. Ignored if the item was already finished or cancelled. */
    public synchronized boolean setLocalResult(List<Hit> hits, int score, Risk risk) {
        if (status.isFinal()) return false;
        this.hits = hits; this.score = score; this.risk = risk; this.error = null;
        return true;
    }

    /** Marks the item completed. Returns false if it was cancelled (or otherwise finished) in the meantime. */
    public synchronized boolean complete() {
        if (status.isFinal()) return false;
        status = Status.COMPLETED; progress = 100; worker = 0;
        return true;
    }

    /**
     * Cancels the item unless it is already finished. Safe to call from any thread.
     * Cancellation is TERMINAL: every state change below is synchronized on the item and refuses to run once the item is final,
     * so exactly one of "cancel" and "complete" wins. A cancelled item also drops any partial result (score, risk, hits, API/AI
     * text) that a worker may have stored a moment earlier, so it can never be shown or counted as an analysed result.
     * {@code handledBy} / {@code durationMs} are kept: they say which worker was handling it.
     */
    public synchronized boolean cancel() {
        if (status.isFinal()) return false;
        status = Status.CANCELLED; progress = 0; worker = 0;
        risk = null; score = null; hits = List.of(); error = null;
        externalInfo = null; aiInsight = null; notice = null; source = "Rule-Based";
        return true;
    }

    /** Execution progress of a running item. Ignored (false) once the item is finished or cancelled. */
    public synchronized boolean setProgress(int value) {
        if (status.isFinal()) return false;
        progress = value;
        return true;
    }

    /** Stores the optional API / AI answer. Ignored (false) once the item is finished or cancelled, so a late response is discarded. */
    public synchronized boolean setEnrichment(String externalInfo, String aiInsight, String source) {
        if (status.isFinal()) return false;
        if (externalInfo != null) this.externalInfo = externalInfo;
        if (aiInsight != null) this.aiInsight = aiInsight;
        if (source != null) this.source = source;
        return true;
    }

    /** Stores why an optional service was skipped. Ignored (false) once the item is finished or cancelled. */
    public synchronized boolean setNotice(String notice) {
        if (status.isFinal()) return false;
        this.notice = notice;
        return true;
    }

    /**
     * Text of the Worker column: the worker that is handling / handled the item ("Worker-3"), "Queued" while it waits for a
     * free worker, "—" when it never reached a worker (e.g. cancelled while queued, or not started yet).
     */
    public String workerLabel() {
        String w = handledBy;
        if (w != null) return w;
        return status == Status.PENDING && batchId != 0 ? "Queued" : "—";
    }

    /** Marks the item as not verified (never safe) with the given reason. */
    public synchronized void markNotVerified(Status status, String reason) {
        if (this.status.isFinal()) return; // a finished or cancelled item is never overwritten
        this.status = status; risk = Risk.NOT_VERIFIED; score = null; hits = List.of();
        error = reason; progress = 100; worker = 0; timestamp = java.time.Instant.now().toString();
    }
}
