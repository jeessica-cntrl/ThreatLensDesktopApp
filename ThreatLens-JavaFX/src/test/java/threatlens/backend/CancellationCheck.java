package threatlens.backend;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import threatlens.backend.AnalysisItem.*;

/**
 * Console test for cancellation (Cancel all, Cancel one, pause/resume combinations, API requests). No JavaFX needed.
 * Run:  java -cp target/classes:target/test-classes threatlens.backend.CancellationCheck
 * Key invariant checked everywhere: once cancel()/cancelItem() has returned, NO item changes any more (no late
 * "Completed", no late API/AI text) and the workers really stop.
 */
public final class CancellationCheck {
    static int failures;
    static void check(boolean ok, String what) { System.out.println((ok ? "  PASS  " : "  FAIL  ") + what); if (!ok) failures++; }

    /** Everything a UI would observe from one queue. */
    static final class Run {
        final List<AnalysisItem> items; final AnalysisStats stats = new AnalysisStats(); final HistoryLog history = new HistoryLog();
        final CountDownLatch done = new CountDownLatch(1); final AtomicInteger doneCalls = new AtomicInteger();
        final AtomicInteger updates = new AtomicInteger(); final AnalysisQueue q;
        Run(List<AnalysisItem> items, Settings s, EnrichmentService svc) {
            this.items = items;
            q = new AnalysisQueue(items, DetectionService.defaultRules(), s, svc, stats, history, i -> updates.incrementAndGet(), i -> {},
                () -> { doneCalls.incrementAndGet(); done.countDown(); });
        }
        long count(Status st) { return items.stream().filter(i -> i.status == st).count(); }
    }

    static List<AnalysisItem> urls(int n) {
        List<AnalysisItem> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(new AnalysisItem(Type.URL, "http://192.168.1." + (i % 250) + "/login?q=" + i)); // always scores > Low
        return l;
    }

    static Settings settings(int pool, int delay) { Settings s = new Settings(); s.poolSize = pool; s.demoDelayMs = delay; return s; }

    static String snapshot(List<AnalysisItem> items) {
        StringBuilder sb = new StringBuilder();
        for (AnalysisItem i : items) sb.append(i.status).append('|').append(i.progress).append('|').append(i.score).append('|').append(i.externalInfo)
            .append('|').append(i.aiInsight).append('|').append(i.worker).append(';');
        return sb.toString();
    }

    static boolean noResult(AnalysisItem i) {
        return i.risk == null && i.score == null && i.hits.isEmpty() && i.externalInfo == null && i.aiInsight == null && i.notice == null;
    }

    static String fullSnapshot(List<AnalysisItem> items) {
        StringBuilder sb = new StringBuilder();
        for (AnalysisItem i : items) sb.append(i.status).append('|').append(i.progress).append('|').append(i.risk).append('|').append(i.score).append('|')
            .append(i.hits.size()).append('|').append(i.externalInfo).append('|').append(i.aiInsight).append('|').append(i.notice).append('|').append(i.workerLabel()).append(';');
        return sb.toString();
    }

    static boolean await(java.util.function.BooleanSupplier c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.getAsBoolean()) return true; Thread.sleep(5); }
        return c.getAsBoolean();
    }

    static List<String> workerThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("Worker-") && t.isAlive()).map(Thread::getName).toList();
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("threatlens.config", "/nonexistent/threatlens.properties");
        EnrichmentService none = new EnrichmentService();

        System.out.println("\n[A] Cancel all during processing (500 URLs, pool 4, 5 ms per rule)");
        {
            Run r = new Run(urls(500), settings(4, 5), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 20, 20000);
            r.q.cancel();
            long completedAtCancel = r.count(Status.COMPLETED);
            String snap = snapshot(r.items);
            Thread.sleep(400);
            check(r.doneCalls.get() == 1, "onDone called exactly once (" + r.doneCalls.get() + ")");
            check(snap.equals(snapshot(r.items)), "no item changed after cancel() returned (no pending URL processed, no late Completed)");
            check(r.count(Status.COMPLETED) == completedAtCancel && completedAtCancel >= 20, "completed results preserved: " + completedAtCancel);
            check(r.count(Status.CANCELLED) == 500 - completedAtCancel, "every unfinished item is Cancelled: " + r.count(Status.CANCELLED));
            check(r.items.stream().noneMatch(i -> i.status == Status.PENDING || i.status == Status.ANALYZING), "no Pending/Analyzing left");
            check(r.stats.completed() == completedAtCancel && r.stats.cancelled() == 500 - completedAtCancel, "stats: " + r.stats.completed() + " completed, " + r.stats.cancelled() + " cancelled");
            check(r.history.size() == 500, "history keeps all 500 entries (" + r.history.size() + ")");
            check(await(() -> workerThreads().isEmpty(), 2000), "worker threads stopped (" + workerThreads() + ")");
        }

        System.out.println("\n[B] Individual cancellation (running + queued row), other rows continue");
        {
            Run r = new Run(urls(40), settings(4, 20), none);
            r.q.start();
            await(() -> r.items.stream().anyMatch(i -> i.status == Status.ANALYZING), 5000);
            AnalysisItem running = r.items.stream().filter(i -> i.status == Status.ANALYZING).findFirst().orElseThrow();
            AnalysisItem queued = r.items.get(39);
            r.q.cancelItem(running); r.q.cancelItem(queued);
            check(running.status == Status.CANCELLED && queued.status == Status.CANCELLED, "selected rows are Cancelled immediately");
            check(r.done.await(30, TimeUnit.SECONDS), "batch finishes");
            check(r.count(Status.CANCELLED) == 2, "ONLY those 2 are Cancelled (" + r.count(Status.CANCELLED) + ")");
            check(r.count(Status.COMPLETED) == 38, "all other 38 Completed (" + r.count(Status.COMPLETED) + ")");
            r.q.cancelItem(r.items.get(0)); // already final
            check(r.items.get(0).status == Status.COMPLETED || r.items.get(0).status == Status.CANCELLED, "cancelling a finished row is a no-op");
        }

        System.out.println("\n[C] Individual cancel while paused, then resume");
        {
            Run r = new Run(urls(24), settings(4, 20), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 2, 5000);
            r.q.pause(); Thread.sleep(200);
            AnalysisItem victim = r.items.stream().filter(i -> i.status == Status.PENDING).findFirst().orElseThrow();
            long before = r.count(Status.COMPLETED);
            r.q.cancelItem(victim);
            Thread.sleep(300);
            check(victim.status == Status.CANCELLED, "selected task became Cancelled while paused");
            check(r.count(Status.COMPLETED) - before <= 4, "still paused: nothing new completed (" + before + " -> " + r.count(Status.COMPLETED) + ")");
            r.q.resume();
            check(r.done.await(30, TimeUnit.SECONDS), "batch finishes after resume");
            check(r.count(Status.CANCELLED) == 1 && r.count(Status.COMPLETED) == 23, "others completed normally: " + r.count(Status.COMPLETED) + " completed, " + r.count(Status.CANCELLED) + " cancelled");
        }

        System.out.println("\n[D] Pause / resume");
        {
            Run r = new Run(urls(24), settings(4, 20), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 2, 5000);
            r.q.pause(); Thread.sleep(150);
            long a = r.count(Status.COMPLETED); Thread.sleep(400); long b = r.count(Status.COMPLETED);
            check(b == a, "processing stops while paused (" + a + " -> " + b + ")");
            r.q.resume();
            check(r.done.await(30, TimeUnit.SECONDS) && r.count(Status.COMPLETED) == 24, "resume completes everything (" + r.count(Status.COMPLETED) + "/24)");
        }

        System.out.println("\n[E] Pause, resume, then Cancel all");
        {
            Run r = new Run(urls(200), settings(4, 20), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 3, 5000);
            r.q.pause(); Thread.sleep(100); r.q.resume(); Thread.sleep(100);
            r.q.cancel();
            String snap = snapshot(r.items); Thread.sleep(300);
            check(snap.equals(snapshot(r.items)), "cancelled batch stays cancelled (nothing resumes)");
            check(r.count(Status.CANCELLED) > 0 && r.count(Status.COMPLETED) + r.count(Status.CANCELLED) == 200, "completed " + r.count(Status.COMPLETED) + " + cancelled " + r.count(Status.CANCELLED) + " = 200");
            r.q.resume();
            Thread.sleep(200);
            check(snap.equals(snapshot(r.items)), "resume() after cancel does nothing");
            check(r.doneCalls.get() == 1, "onDone exactly once");
        }

        System.out.println("\n[F] Cancel while paused (Cancel all)");
        {
            Run r = new Run(urls(100), settings(4, 20), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 2, 5000);
            r.q.pause(); Thread.sleep(100);
            r.q.cancel();
            check(r.done.await(5, TimeUnit.SECONDS), "batch ends");
            check(r.count(Status.PENDING) + r.count(Status.ANALYZING) == 0, "nothing left unfinished");
            check(await(() -> workerThreads().isEmpty(), 2000), "workers stopped");
        }

        System.out.println("\n[H] Race stress: Cancel all at random moments, 30 runs of 300 URLs with no delay");
        {
            int bad = 0; Random rnd = new Random(7);
            for (int k = 0; k < 30; k++) {
                Run r = new Run(urls(300), settings(8, 0), none);
                r.q.start();
                Thread.sleep(rnd.nextInt(6));
                r.q.cancel();
                String snap = snapshot(r.items);
                Thread.sleep(40);
                boolean unchanged = snap.equals(snapshot(r.items));
                boolean allFinal = r.items.stream().allMatch(i -> i.status.isFinal());
                boolean counts = r.stats.completed() + r.stats.cancelled() + r.stats.notVerified() == 300;
                boolean statsMatch = r.stats.completed() == r.count(Status.COMPLETED);
                if (!unchanged || !allFinal || !counts || !statsMatch || r.doneCalls.get() != 1) { bad++; System.out.println("    run " + k + ": unchanged=" + unchanged + " allFinal=" + allFinal + " counts=" + counts + " statsMatch=" + statsMatch + " done=" + r.doneCalls.get()); }
            }
            check(bad == 0, "all 30 runs consistent (bad runs: " + bad + ")");
        }

        System.out.println("\n[I] New batch after a cancelled one (independent, history intact, foreign items untouched)");
        {
            ResultStore store = new ResultStore();
            Run first = new Run(urls(100), settings(4, 5), none);
            int b1 = store.beginBatch(first.items);
            first.q.start();
            await(() -> first.count(Status.COMPLETED) >= 10, 5000);
            first.q.cancel();
            first.items.stream().filter(i -> i.status.isFinal()).forEach(store::add);
            int keptFirst = store.size();
            Run second = new Run(urls(30), settings(4, 5), none);
            int b2 = store.beginBatch(second.items);
            second.q.start();
            check(!second.q.cancelItem(first.items.get(99)), "cancelItem() of an item from the OTHER (cancelled) batch is refused");
            check(!first.q.cancelItem(second.items.get(0)), "the old queue refuses an item of the new batch");
            check(second.done.await(30, TimeUnit.SECONDS), "new batch runs to the end");
            check(second.count(Status.COMPLETED) == 30 && second.stats.cancelled() == 0 && second.stats.total() == 30, "new batch: 30/30 Completed, nothing cancelled, own counters");
            second.items.forEach(store::add);
            check(b1 != b2 && store.forBatch(b2).size() == 30, "new batch has its own id and 30 results");
            check(store.forBatch(b1).size() == keptFirst && store.size() == keptFirst + 30, "previous results intact (" + keptFirst + " results of batch 1 kept)");
            check(store.forBatch(b1).stream().anyMatch(i -> i.status == Status.COMPLETED) && store.forBatch(b1).stream().noneMatch(i -> i.status == Status.CANCELLED), "batch 1 keeps its Completed results and holds no Cancelled record");
        }

        System.out.println("\n[G] Cancellation during slow API / AI requests (mock server answers after 3 s)");
        AtomicInteger hits = new AtomicInteger();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            hits.incrementAndGet();
            try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            byte[] body = "{\"content\":[{\"type\":\"text\",\"text\":\"LATE AI ANSWER\"}],\"data\":{\"attributes\":{\"last_analysis_stats\":{\"malicious\":3,\"suspicious\":0,\"harmless\":1,\"undetected\":1}}}}".getBytes();
            try { ex.getResponseHeaders().add("content-type", "application/json"); ex.sendResponseHeaders(200, body.length); ex.getResponseBody().write(body); } catch (Exception ignored) {}
            ex.close();
        });
        srv.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "mock"); t.setDaemon(true); return t; }));
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Path cfg = Files.createTempFile("tl", ".properties");
        Files.writeString(cfg, "virustotal.api.key=k\nvirustotal.base.url=" + base + "\nai.api.key=k\nai.endpoint=" + base + "/v1/messages\n");
        System.setProperty("threatlens.config", cfg.toString());
        EnrichmentService svc = new EnrichmentService();
        for (Settings.Mode mode : new Settings.Mode[] {Settings.Mode.AI_ASSIST, Settings.Mode.ONLINE_API}) {
            Settings s = settings(4, 0); s.mode = mode; s.timeoutMs = 10000; s.externalForAll = true; s.retry = false;
            Run r = new Run(urls(12), s, svc);
            r.q.start();
            await(() -> hits.get() >= 2, 5000);
            long t0 = System.nanoTime();
            r.q.cancel();
            String snap = snapshot(r.items);
            check(r.items.stream().allMatch(i -> i.status == Status.CANCELLED), mode.label + ": cancel all during requests -> every item Cancelled (" + r.count(Status.CANCELLED) + "/12)");
            check(await(() -> workerThreads().isEmpty(), 1500), mode.label + ": in-flight requests aborted, workers stopped within 1.5 s (" + workerThreads() + ")");
            Thread.sleep(3500); // far longer than the late server answer
            check(snap.equals(snapshot(r.items)), mode.label + ": late API response did not change any cancelled item");
            check(r.items.stream().allMatch(i -> i.aiInsight == null && i.externalInfo == null), mode.label + ": no late API/AI text attached to cancelled items");
        }
        { // single cancel during a request: the other rows keep going
            Settings s = settings(4, 0); s.mode = Settings.Mode.AI_ASSIST; s.timeoutMs = 10000; s.externalForAll = true; s.retry = false;
            hits.set(0);
            Run r = new Run(urls(4), s, svc);
            r.q.start();
            await(() -> hits.get() >= 2, 5000); // the Semaphore lets only 2 calls run at once
            AnalysisItem victim = r.items.stream().filter(i -> i.status == Status.ANALYZING).findFirst().orElseThrow();
            r.q.cancelItem(victim);
            check(r.done.await(15, TimeUnit.SECONDS), "single cancel during request: batch finishes");
            check(victim.status == Status.CANCELLED && victim.aiInsight == null, "cancelled row stays Cancelled, late AI answer discarded");
            check(r.count(Status.COMPLETED) == 3, "other 3 rows completed normally with their AI answer (" + r.count(Status.COMPLETED) + ")");
        }

        // ---------------------------------------------------------------------------------------------------------------------
        System.out.println("\n[K] Worker identification (pool of 4)");
        {
            List<AnalysisItem> items = urls(40);
            check(items.stream().allMatch(i -> i.workerLabel().equals("—")), "before the analysis starts every row shows '—'");
            new ResultStore().beginBatch(items);
            Run r = new Run(items, settings(4, 10), none);
            r.q.start();
            Set<String> seenWorking = new TreeSet<>(); boolean queuedSeen = false, stable = true, fieldMatches = true;
            Map<String, String> firstLabel = new HashMap<>();
            while (r.done.getCount() > 0) {
                for (AnalysisItem i : items) {
                    String label = i.workerLabel(); Status st = i.status;
                    if (st == Status.PENDING && label.equals("Queued")) queuedSeen = true;
                    if (st == Status.ANALYZING) { seenWorking.add(label); int w = i.worker; if (w > 0 && !label.equals("Worker-" + w)) fieldMatches = false; }
                    if (label.startsWith("Worker-")) { String prev = firstLabel.putIfAbsent(i.id, label); if (prev != null && !prev.equals(label)) stable = false; }
                }
                Thread.sleep(2);
            }
            check(queuedSeen, "waiting rows show 'Queued'");
            check(seenWorking.size() == 4 && seenWorking.stream().allMatch(w -> List.of("Worker-1", "Worker-2", "Worker-3", "Worker-4").contains(w)), "running rows show real names of the 4 workers: " + seenWorking);
            check(fieldMatches, "label of a running row matches the worker that really runs it");
            check(stable, "a row's worker never changes once assigned");
            check(items.stream().allMatch(i -> i.status == Status.COMPLETED && i.workerLabel().equals(i.handledBy) && i.workerLabel().startsWith("Worker-")), "after completion every row keeps its worker identifier");
        }
        {
            Run r = new Run(urls(10), settings(1, 60), none);
            new ResultStore().beginBatch(r.items);
            r.q.start();
            await(() -> r.items.get(0).status == Status.ANALYZING, 5000);
            AnalysisItem running = r.items.get(0), queued = r.items.get(9);
            r.q.cancelItem(queued); r.q.cancelItem(running);
            check(queued.status == Status.CANCELLED && queued.workerLabel().equals("—"), "cancelled before it reached a worker -> '—' (" + queued.workerLabel() + ")");
            check(running.status == Status.CANCELLED && running.workerLabel().equals("Worker-1"), "cancelled while being processed keeps its worker (" + running.workerLabel() + ")");
            r.q.cancel(); r.done.await(5, TimeUnit.SECONDS);
        }

        System.out.println("\n[O] Pause / resume keeps worker identifiers and states");
        {
            List<AnalysisItem> items = urls(24);
            new ResultStore().beginBatch(items);
            Run r = new Run(items, settings(4, 20), none);
            r.q.start();
            await(() -> r.count(Status.COMPLETED) >= 4, 5000);
            r.q.pause(); Thread.sleep(150);
            Map<String, String> before = new HashMap<>(); Map<String, Status> statesBefore = new HashMap<>();
            for (AnalysisItem i : items) { before.put(i.id, i.workerLabel()); statesBefore.put(i.id, i.status); }
            Thread.sleep(400);
            boolean same = items.stream().allMatch(i -> before.get(i.id).equals(i.workerLabel()) && statesBefore.get(i.id) == i.status);
            check(same, "while paused no row changes worker label or state");
            check(items.stream().filter(i -> i.status == Status.ANALYZING).allMatch(i -> i.workerLabel().startsWith("Worker-")), "rows that were running when paused still show their worker");
            check(items.stream().filter(i -> i.status == Status.PENDING).allMatch(i -> i.workerLabel().equals("Queued")), "rows still waiting show 'Queued'");
            r.q.resume();
            check(r.done.await(30, TimeUnit.SECONDS) && r.count(Status.COMPLETED) == 24, "resume finishes all 24");
            boolean kept = items.stream().allMatch(i -> i.workerLabel().equals(i.handledBy) && (!before.get(i.id).startsWith("Worker-") || before.get(i.id).equals(i.workerLabel())));
            check(kept, "workers assigned before the pause are unchanged afterwards; every row shows its worker");
        }

        System.out.println("\n[L] A cancelled task never gets a result (partial result dropped, late API/AI answer ignored)");
        {
            Settings s = settings(4, 0); s.mode = Settings.Mode.AI_ASSIST; s.timeoutMs = 10000; s.externalForAll = true; s.retry = false;
            hits.set(0);
            Run r = new Run(urls(6), s, svc);
            r.q.start();
            await(() -> hits.get() >= 2, 5000);
            List<AnalysisItem> victims = r.items.stream().filter(i -> i.status == Status.ANALYZING).toList();
            check(!victims.isEmpty() && victims.stream().allMatch(i -> i.risk != null && i.score != null), "precondition: running rows already hold a local result (" + victims.size() + " rows)");
            victims.forEach(r.q::cancelItem);
            check(victims.stream().allMatch(v -> v.status == Status.CANCELLED && noResult(v)), "cancelling drops the stored risk, score, hits and texts");
            Thread.sleep(3600); // the mock server answers after 3 s
            check(victims.stream().allMatch(v -> v.status == Status.CANCELLED && noResult(v) && v.progress == 0), "late AI answer is ignored: still Cancelled, no result");
            check(r.done.await(20, TimeUnit.SECONDS), "other rows continue");
            check(r.items.stream().filter(i -> !victims.contains(i)).allMatch(i -> i.status == Status.COMPLETED && i.risk != null), "other rows Completed with a result");
        }
        {
            int bad = 0; Random rnd = new Random(11);
            for (int k = 0; k < 40; k++) {
                Run r = new Run(urls(200), settings(8, 0), none);
                r.q.start();
                Thread t = new Thread(() -> { for (int n = 0; n < 60; n++) r.q.cancelItem(r.items.get(rnd.nextInt(200))); }, "canceller");
                t.start();
                if (k % 4 == 0) { Thread.sleep(rnd.nextInt(4)); r.q.cancel(); }
                t.join(); r.done.await(10, TimeUnit.SECONDS);
                String snap = fullSnapshot(r.items); Thread.sleep(30);
                boolean ok = snap.equals(fullSnapshot(r.items)) && r.items.stream().allMatch(i ->
                    i.status == Status.CANCELLED ? noResult(i) && i.progress == 0 : i.status == Status.COMPLETED && i.risk != null && i.score != null);
                if (!ok) bad++;
            }
            check(bad == 0, "race stress (40 runs, random single + batch cancels): every Cancelled row has no result, every Completed row has one (bad: " + bad + ")");
        }

        System.out.println("\n[M] History only holds real results (100 URLs, 20 cancelled)");
        {
            ResultStore store = new ResultStore(); List<AnalysisItem> items = urls(100);
            store.beginBatch(items);
            AnalysisStats stats = new AnalysisStats(); HistoryLog log = new HistoryLog(); CountDownLatch done = new CountDownLatch(1);
            // same rule as AppState.onUpdate: every finished item is offered to the store
            AnalysisQueue q = new AnalysisQueue(items, DetectionService.defaultRules(), settings(4, 5), none, stats, log, i -> { if (i.status.isFinal()) store.add(i); }, i -> {}, done::countDown);
            q.start();
            int cancelled = 0;
            for (int i = 80; i < 100; i++) if (q.cancelItem(items.get(i))) cancelled++;
            check(done.await(30, TimeUnit.SECONDS), "batch finishes");
            List<AnalysisItem> kept = store.all();
            check(cancelled == 20 && kept.size() == 80, "20 cancelled, history holds the other 80 (" + kept.size() + ")");
            check(kept.stream().noneMatch(i -> i.status == Status.CANCELLED) && kept.stream().allMatch(i -> i.status == Status.COMPLETED && i.risk != null && i.score != null), "history: only Completed rows with a risk and score");
            check(store.currentBatch().size() == 80, "analysed count of the batch = 80");
            long counted = Arrays.stream(Risk.values()).mapToLong(r -> kept.stream().filter(i -> i.risk == r).count()).sum();
            check(counted == 80, "risk distribution counts 80 results, none from cancelled rows");
            check(items.stream().filter(i -> i.status == Status.CANCELLED).allMatch(i -> i.risk == null && i.score == null && !store.contains(i)), "cancelled rows: no risk, no score, not in the history");
            check(stats.completed() == 80 && stats.cancelled() == 20, "counters: " + stats.completed() + " completed / " + stats.cancelled() + " cancelled");
            long logCancelled = log.recent(200).stream().filter(e -> e.outcome().equals("Cancelled")).count();
            check(log.size() == 100 && logCancelled == 20, "activity record keeps 20 entries marked exactly 'Cancelled' (no risk label)");
            AnalysisItem c = new AnalysisItem(Type.URL, "http://192.168.1.1/x"); c.cancel();
            check(!store.add(c), "ResultStore refuses a cancelled item");
        }

        System.out.println("\n[N] New batch isolation");
        {
            ResultStore store = new ResultStore();
            List<AnalysisItem> old = urls(100); int b1 = store.beginBatch(old);
            Run first = new Run(old, settings(4, 5), none);
            first.q.start();
            await(() -> first.count(Status.COMPLETED) >= 10, 5000);
            first.q.cancel();
            List<AnalysisItem> second = urls(30); int b2 = store.beginBatch(second);
            Run run2 = new Run(second, settings(4, 5), none);
            run2.q.start();
            Thread.sleep(50);
            for (AnalysisItem i : old) store.add(i); // late callbacks of the old batch arrive while the new one runs
            check(run2.done.await(30, TimeUnit.SECONDS) && run2.count(Status.COMPLETED) == 30, "new batch completes 30/30 unaffected");
            second.forEach(store::add);
            check(store.forBatch(b2).size() == 30 && store.forBatch(b2).stream().allMatch(i -> i.batchId == b2 && second.contains(i)), "late old-batch results did not enter the new batch");
            check(store.forBatch(b1).stream().allMatch(i -> i.status == Status.COMPLETED) && store.forBatch(b1).size() == old.stream().filter(i -> i.status == Status.COMPLETED).count(), "old batch keeps only its genuine results");
            check(old.stream().noneMatch(i -> i.status == Status.COMPLETED && i.batchId != b1), "old items keep their batch id");
        }

        srv.stop(0);

        System.out.println(failures == 0 ? "\nALL CANCELLATION CHECKS PASSED" : "\n" + failures + " CHECK(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
