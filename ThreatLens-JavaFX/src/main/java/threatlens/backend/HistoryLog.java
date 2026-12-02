package threatlens.backend;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Shared history of finished inputs. Worker threads WRITE to it (several at once) and the UI thread READS it.
 * A ReadWriteLock fits this exactly: any number of readers may read together, but a writer needs exclusive access.
 * (An ArrayList is not thread-safe, so without the lock concurrent add() calls could corrupt it.)
 */
public final class HistoryLog {
    public record Entry(String time, String worker, String type, String input, String outcome, long ms) {}

    private static final int MAX = 1000;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final List<Entry> entries = new ArrayList<>();

    /** Called by worker threads. */
    public void add(String worker, AnalysisItem item, long ms) {
        String risk = item.risk == null ? "" : " · " + item.risk.label;
        Entry e = new Entry(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS")), worker, item.type.label, item.content,
            item.status.label + risk, ms);
        lock.writeLock().lock();
        try {
            entries.add(e);
            if (entries.size() > MAX) entries.remove(0);
        } finally { lock.writeLock().unlock(); }
    }

    /** Newest first. Called by the UI thread; returns a copy so the caller never touches the shared list. */
    public List<Entry> recent(int n) {
        lock.readLock().lock();
        try {
            List<Entry> out = new ArrayList<>();
            for (int i = entries.size() - 1; i >= 0 && out.size() < n; i--) out.add(entries.get(i));
            return out;
        } finally { lock.readLock().unlock(); }
    }

    public int size() {
        lock.readLock().lock();
        try { return entries.size(); } finally { lock.readLock().unlock(); }
    }

    public void clear() {
        lock.writeLock().lock();
        try { entries.clear(); } finally { lock.writeLock().unlock(); }
    }
}
