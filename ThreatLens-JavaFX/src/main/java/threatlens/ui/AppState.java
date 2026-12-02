package threatlens.ui;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.util.Duration;
import threatlens.backend.*;
import threatlens.backend.AnalysisItem.*;

/** Shared UI state. All methods must be called on the JavaFX thread; background callbacks are marshalled with Platform.runLater. */
public final class AppState {
    public record Log(String level, String title, String detail, String time) {}

    public final List<Rule> rules = DetectionService.defaultRules();
    public final Settings settings = new Settings();
    /**
     * HISTORY (every finished item of every analysis, never cleared) lives in {@code store}. Each item carries the id of the
     * analysis (batch) it belongs to, so the CURRENT BATCH is just a filter on that id: the two can never get mixed up.
     * Analysis state (running / paused / stats / active workers) is separate again and is reset for every new analysis.
     */
    public final ResultStore store = new ResultStore();
    public final ObservableList<Log> logs = FXCollections.observableArrayList();
    /** Item currently analysed by each worker thread (key = worker number). Only touched on the JavaFX thread. */
    public final Map<Integer, AnalysisItem> active = new HashMap<>();
    /** Optional API/AI layer, history shared with the workers (thread-safe), and counters of the current/last run. */
    public final EnrichmentService services = new EnrichmentService();
    public final HistoryLog history = new HistoryLog();
    public AnalysisStats stats = new AnalysisStats();
    /** Number of worker threads of the current/last run. */
    public int poolInUse;
    private final Set<String> noticesLogged = new HashSet<>();
    private final AtomicBoolean progressTickPending = new AtomicBoolean();
    public final BooleanProperty running = new SimpleBooleanProperty(), paused = new SimpleBooleanProperty();
    /** Incremented on every change so the visible page can redraw. */
    public final IntegerProperty tick = new SimpleIntegerProperty();
    public String lastRun = "—";
    public Consumer<AnalysisItem> showDetail = i -> {};
    public Consumer<String> navigate = s -> {};
    private AnalysisQueue queue;
    /** Id of the analysis that is running or ran last. */
    private int batchId;
    /** True when the running / last analysis was stopped with "Cancel all" (a cancelled batch is never reported as finished). */
    private boolean cancelRequested;

    /** Everything analysed so far, oldest first (Results page). */
    public List<AnalysisItem> history() { return store.all(); }

    /** Only the results of the current (most recently started) analysis (Dashboard). */
    public List<AnalysisItem> currentBatch() { return store.forBatch(batchId); }

    public void start(List<AnalysisItem> items) {
        if (running.get()) return;
        final int thisBatch = store.beginBatch(items);   // a brand-new, independent analysis: fresh batch id for its items
        batchId = thisBatch;
        cancelRequested = false;
        items.stream().filter(i -> i.status == Status.ERROR).forEach(store::add); // invalid rows are final from the start (rows cancelled before the start are never stored)
        stats = new AnalysisStats();
        noticesLogged.clear();
        // Worker threads call these callbacks, so every one of them hops to the JavaFX thread with Platform.runLater.
        queue = new AnalysisQueue(items, rules, settings, services, stats, history,
            i -> Platform.runLater(() -> onUpdate(i)), i -> progressTick(), () -> Platform.runLater(() -> { if (thisBatch == batchId) onDone(); }));
        poolInUse = queue.poolSize();
        log("INFO", "Analysis started", items.size() + " inputs · " + poolInUse + " worker threads in parallel · mode " + settings.mode.label);
        running.set(true);
        queue.start();
    }

    public void pause() { if (running.get()) { queue.pause(); paused.set(true); log("INFO", "Analysis paused", "Processing holds after the current step"); } }

    public void resume() { if (paused.get()) { queue.resume(); paused.set(false); log("INFO", "Analysis resumed", ""); } }

    /** Cancel all: permanently cancels the current batch. Finished results are kept; everything else becomes Cancelled. */
    public void cancel() {
        if (!running.get() || queue == null) return;
        cancelRequested = true;
        paused.set(false); // a cancelled batch is not "paused": it can never be resumed
        log("WARN", "Analysis cancelled", "Pending inputs were not analysed; finished results are kept");
        queue.cancel();
    }

    /**
     * Cancels a single input. Non-blocking: it only flags the item and interrupts its worker, the UI never waits.
     * While an analysis runs (or is paused) the queue cancels the task; before the analysis starts the row is simply marked
     * Cancelled so that it is skipped when the batch is started. Finished or already cancelled rows are ignored.
     */
    public void cancelItem(AnalysisItem item) {
        if (item.status.isFinal()) return;
        if (running.get() && queue != null) {
            if (!queue.cancelItem(item)) return; // not part of the running batch, or it finished a moment ago
        } else if (running.get() || !item.cancel()) {
            return;
        } else {
            tick.set(tick.get() + 1); // nothing is running, so no worker callback will refresh the table
        }
        log("WARN", "Input cancelled", item.content);
    }

    public void log(String level, String title, String detail) {
        logs.add(0, new Log(level, title, detail, LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))));
        tick.set(tick.get() + 1);
    }

    private void onUpdate(AnalysisItem i) {
        if (i.status == Status.ANALYZING) active.put(i.worker, i);
        else active.values().removeIf(x -> x == i);
        if (i.status.isFinal() && store.add(i)) { // add() ignores an item that is already in the history
            if (i.notice != null && noticesLogged.add(i.notice.split("\\. ")[0])) log("WARN", "Optional service not used", i.notice);
            if (i.risk == Risk.HIGH) log("WARN", "High-risk input detected", i.content);
            else if (i.risk == Risk.NOT_VERIFIED) log("WARN", "Marked Not Verified", i.error == null ? i.content : i.error);
        }
        tick.set(tick.get() + 1);
    }

    /**
     * Progress changes arrive from several workers many times per second. They are coalesced here: at most one pending
     * refresh, executed on the JavaFX thread about every 150 ms, so the interface stays smooth and clickable.
     */
    private void progressTick() {
        if (!progressTickPending.compareAndSet(false, true)) return;
        Platform.runLater(() -> {
            PauseTransition wait = new PauseTransition(Duration.millis(150));
            wait.setOnFinished(e -> { progressTickPending.set(false); tick.set(tick.get() + 1); });
            wait.play();
        });
    }

    private void onDone() {
        running.set(false); paused.set(false); active.clear();
        lastRun = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        if (cancelRequested) {
            log("WARN", "Batch cancelled", stats.completed() + " completed (kept) · " + stats.cancelled() + " cancelled · " + stats.notVerified()
                + " not verified · stopped after " + stats.elapsedMs() + " ms");
            return;
        }
        log("INFO", "Analysis finished", stats.completed() + " completed · " + stats.notVerified() + " not verified · " + stats.cancelled()
            + " cancelled · " + stats.elapsedMs() + " ms with " + poolInUse + " workers");
    }
}
