package threatlens.backend;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters shared by all worker threads. Every field is an atomic type (AtomicInteger / LongAdder), so many workers can
 * update them at the same time without a lock and without losing updates (a plain "count++" on an int would lose some).
 * The UI thread only reads them.
 */
public final class AnalysisStats {
    private final AtomicInteger total = new AtomicInteger(), completed = new AtomicInteger(), notVerified = new AtomicInteger(),
        cancelled = new AtomicInteger(), active = new AtomicInteger(), peakActive = new AtomicInteger();
    private final LongAdder totalMs = new LongAdder();
    private final AtomicInteger timed = new AtomicInteger();
    private volatile long startNanos, endNanos;

    void begin(int items) { total.set(items); startNanos = System.nanoTime(); endNanos = 0; }
    void end() { endNanos = System.nanoTime(); }

    void workerStarted() { peakActive.accumulateAndGet(active.incrementAndGet(), Math::max); }
    void workerStopped() { active.decrementAndGet(); }

    void itemFinished(AnalysisItem.Status status, long ms) {
        switch (status) {
            case COMPLETED -> completed.incrementAndGet();
            case CANCELLED -> cancelled.incrementAndGet();
            default -> notVerified.incrementAndGet();
        }
        if (status != AnalysisItem.Status.CANCELLED) { totalMs.add(ms); timed.incrementAndGet(); }
    }

    public int total() { return total.get(); }
    public int completed() { return completed.get(); }
    public int notVerified() { return notVerified.get(); }
    public int cancelled() { return cancelled.get(); }
    public int processed() { return completed.get() + notVerified.get() + cancelled.get(); }
    public int activeWorkers() { return active.get(); }
    public int peakWorkers() { return peakActive.get(); }
    public double avgMs() { int n = timed.get(); return n == 0 ? 0 : (double) totalMs.sum() / n; }
    public long elapsedMs() {
        if (startNanos == 0) return 0;
        long end = endNanos == 0 ? System.nanoTime() : endNanos;
        return (end - startNanos) / 1_000_000;
    }
    public double throughputPerSec() { long ms = elapsedMs(); return ms == 0 ? 0 : processed() * 1000.0 / ms; }
}
