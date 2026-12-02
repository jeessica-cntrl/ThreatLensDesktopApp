package threatlens.backend;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import threatlens.backend.AnalysisItem.Status;

/**
 * Parallel analysis (Sprint 2). A fixed-size ThreadPoolExecutor (Worker-1 .. Worker-N) takes tasks from a
 * LinkedBlockingQueue: the submitting side is the producer, the worker threads are the consumers. Each input is an
 * independent task, so up to N inputs are analysed at the same time. The JavaFX thread never does analysis work.
 *
 * Still supported from Sprint 1: pause/resume (wait/notifyAll) and cancel-all. New: cancel ONE input without blocking.
 * Callbacks are invoked on worker threads (or the caller of cancel); the UI must hop back to its own thread.
 */
public final class AnalysisQueue {
    private final List<AnalysisItem> items;
    private final List<Rule> rules;
    private final Settings settings;
    private final EnrichmentService services;
    private final AnalysisStats stats;
    private final HistoryLog history;
    private final Consumer<AnalysisItem> onUpdate, onProgress;
    private final Runnable onDone;
    private final int poolSize;

    private final Object pauseLock = new Object();
    private final AtomicInteger remaining = new AtomicInteger();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final Set<String> counted = ConcurrentHashMap.newKeySet();        // item ids already accounted for (exactly once)
    private final Map<String, Future<?>> futures = new ConcurrentHashMap<>(); // one Future per item, used to cancel it
    private final Set<String> ownedIds = ConcurrentHashMap.newKeySet();       // ids of the items of THIS batch (a foreign item is never touched)
    private volatile boolean paused, cancelled;
    private ThreadPoolExecutor pool;

    /** @param onUpdate item changed state (started, finished, cancelled)  @param onProgress only the progress value changed (high frequency) */
    public AnalysisQueue(List<AnalysisItem> items, List<Rule> rules, Settings settings, EnrichmentService services, AnalysisStats stats,
                         HistoryLog history, Consumer<AnalysisItem> onUpdate, Consumer<AnalysisItem> onProgress, Runnable onDone) {
        this.items = items.stream().filter(i -> i.status == Status.PENDING).toList();
        this.rules = rules; this.settings = settings; this.services = services; this.stats = stats; this.history = history;
        this.onUpdate = onUpdate; this.onProgress = onProgress; this.onDone = onDone;
        for (AnalysisItem i : this.items) ownedIds.add(i.id);
        this.poolSize = Math.max(1, Math.min(Settings.MAX_POOL_SIZE, settings.poolSize));
    }

    public int poolSize() { return poolSize; }

    public void start() {
        remaining.set(items.size());
        stats.begin(items.size());
        if (items.isEmpty()) { finish(); return; }
        AtomicInteger threadNumber = new AtomicInteger(1);
        // core = max = poolSize: exactly poolSize threads; extra tasks wait in the BlockingQueue until a worker is free.
        pool = new ThreadPoolExecutor(poolSize, poolSize, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "Worker-" + threadNumber.getAndIncrement());
            t.setDaemon(true); // never keeps the application alive after the window is closed
            return t;
        });
        for (AnalysisItem item : items) futures.put(item.id, pool.submit(() -> process(item)));
        pool.shutdown(); // accept no more tasks; queued ones still run
    }

    public void pause() { paused = true; }

    public void resume() { synchronized (pauseLock) { paused = false; pauseLock.notifyAll(); } }

    /** Cancels every input that is not finished yet. Does not wait for the workers. */
    public void cancel() {
        cancelled = true;
        resume();
        if (pool != null) pool.shutdownNow(); // interrupts running workers and drops the queued tasks
        for (AnalysisItem item : items) cancelItem(item);
        finish();
    }

    /**
     * Cancels ONE input (queued or running) without blocking the caller: it only sets flags and interrupts the worker.
     * Returns true when this call cancelled the item; false when it is not part of this batch or was already finished.
     */
    public boolean cancelItem(AnalysisItem item) {
        if (!ownedIds.contains(item.id)) return false; // never cancel (or count) an item that belongs to another batch
        int worker = item.worker;
        if (!item.cancel()) return false;          // already finished: nothing to do
        Future<?> f = futures.get(item.id);
        if (f != null) f.cancel(true);             // removes it from the queue, or interrupts the worker running it
        onUpdate.accept(item);
        markDone(item, worker > 0 ? "Worker-" + worker : "queue", 0);
        return true;
    }

    /** True once Cancel all was requested for this batch. A cancelled batch can never be resumed. */
    public boolean isCancelled() { return cancelled; }

    private void process(AnalysisItem item) {
        String threadName = Thread.currentThread().getName();
        boolean started = false;
        long began = System.nanoTime();
        try {
            if (cancelled || !item.begin(workerNumber(threadName))) return; // cancelled while it waited in the queue
            started = true;
            stats.workerStarted();
            onUpdate.accept(item);
            awaitResume();
            boolean hasLocalResult = DetectionService.evaluateLocal(item, rules, settings, progress -> {
                try { awaitResume(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                if (!cancelled && !Thread.currentThread().isInterrupted() && item.setProgress(progress)) onProgress.accept(item);
            });
            if (hasLocalResult && !cancelled && !Thread.currentThread().isInterrupted()) {
                if (settings.mode != Settings.Mode.RULE_BASED) { if (item.setProgress(96)) onProgress.accept(item); services.enrich(item, settings); }
                // Re-check: Cancel all may have arrived while the optional API/AI step was running. Such an item stays Cancelled.
                if (!cancelled && !Thread.currentThread().isInterrupted()) item.complete(); // false if cancelled meanwhile: it stays Cancelled
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // A bug in one task must never kill the worker or leave the batch waiting forever.
            item.markNotVerified(Status.ERROR, "Unexpected error: " + t);
        } finally {
            boolean cancelledHere = item.cancel(); // safeguard: anything still unfinished at this point was interrupted
            long ms = (System.nanoTime() - began) / 1_000_000;
            if (started) { item.durationMs = ms; stats.workerStopped(); }
            if (started || cancelledHere) onUpdate.accept(item); // final state reaches the UI
            markDone(item, threadName, ms);
        }
    }

    private static int workerNumber(String threadName) {
        try { return Integer.parseInt(threadName.substring("Worker-".length())); } catch (RuntimeException e) { return 1; }
    }

    /** Accounts for an item exactly once, whichever thread finishes or cancels it first. */
    private void markDone(AnalysisItem item, String worker, long ms) {
        if (!counted.add(item.id)) return;
        stats.itemFinished(item.status, ms);
        history.add(worker, item, ms);
        if (remaining.decrementAndGet() == 0) finish();
    }

    private void awaitResume() throws InterruptedException {
        synchronized (pauseLock) { while (paused && !cancelled) pauseLock.wait(); }
    }

    private void finish() {
        if (finished.compareAndSet(false, true)) { stats.end(); futures.clear(); onDone.run(); }
    }
}
