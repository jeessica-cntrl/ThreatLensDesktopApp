package threatlens.backend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Keeps two things apart that used to be one list:
 *  - HISTORY: every finished item of every analysis, in the order it finished (never cleared by a new analysis);
 *  - CURRENT BATCH: the items that belong to the most recently started analysis (an id stored on each item).
 * A new analysis (CSV import, single URL, message) calls beginBatch(), which gives its items a fresh batch id. Nothing is
 * deleted: "current batch" is simply a filter on that id, so the history and the batch can never get out of sync.
 * All methods are synchronized, so it is safe even if a caller is not on the JavaFX thread.
 */
public final class ResultStore {
    private final List<AnalysisItem> history = new ArrayList<>();
    private final Set<AnalysisItem> known = Collections.newSetFromMap(new IdentityHashMap<>());
    private int lastBatch;

    /** Starts a new, independent batch: tags the items with a new id and returns it. An item can belong to one batch only. */
    public synchronized int beginBatch(List<AnalysisItem> items) {
        int id = ++lastBatch;
        for (AnalysisItem i : items) if (i.batchId == 0) i.batchId = id;
        return id;
    }

    /**
     * Adds a finished item to the history exactly once (a second call for the same item is ignored). Cancelled items are
     * NEVER stored: the history holds analysis results only, so a cancelled input can't show up as a result, in the risk
     * counts or in the analysed totals. (The Activity log / worker history still records that it was cancelled.)
     */
    public synchronized boolean add(AnalysisItem item) {
        if (item.status == AnalysisItem.Status.CANCELLED) return false;
        if (!known.add(item)) return false;
        history.add(item);
        return true;
    }

    public synchronized boolean contains(AnalysisItem item) { return known.contains(item); }
    public synchronized int currentBatchId() { return lastBatch; }

    /** Snapshot of the whole history. */
    public synchronized List<AnalysisItem> all() { return List.copyOf(history); }

    /** Snapshot of the results of the current (most recently started) batch only. */
    public synchronized List<AnalysisItem> currentBatch() { return forBatch(lastBatch); }

    public synchronized List<AnalysisItem> forBatch(int batchId) {
        List<AnalysisItem> out = new ArrayList<>();
        for (AnalysisItem i : history) if (i.batchId == batchId) out.add(i);
        return out;
    }

    public synchronized int size() { return history.size(); }
}
