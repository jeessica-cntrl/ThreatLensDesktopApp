package threatlens.backend;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import threatlens.backend.AnalysisItem.*;

/**
 * Console test and benchmark for the multithreading and the optional services. No JavaFX needed.
 * Run:  java -cp target/classes:target/test-classes threatlens.backend.ConcurrencyCheck
 * The "demo delay" only simulates a slower workload so that the effect of the pool size can be measured.
 */
public final class ConcurrencyCheck {
    static int failures;
    static void check(boolean ok, String what) { System.out.println((ok ? "  PASS  " : "  FAIL  ") + what); if (!ok) failures++; }

    record Outcome(List<AnalysisItem> items, AnalysisStats stats, HistoryLog history, int doneCalls, long ms) {}

    static List<AnalysisItem> dataset(int n) {
        String[] urls = {"http://192.168.1.15/login-paypal", "https://secure-bank.verify-account.xyz", "https://www.wikipedia.org", "https://github.com", "not-a-url",
            "http://user:token@secure-portal.net/auth"};
        String[] msgs = {"URGENT: Your account is suspended, confirm your password now", "Your appointment is confirmed for tomorrow at 2 PM.", "You won the lottery. Claim your prize now!"};
        List<AnalysisItem> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(i % 3 == 2 ? new AnalysisItem(Type.MESSAGE, msgs[(i / 3) % 3] + " #" + i) : new AnalysisItem(Type.URL, urls[i % 6] + (i % 6 == 4 ? "" : "?q=" + i)));
        return l;
    }

    static Settings settings(int pool, int delay) { Settings s = new Settings(); s.poolSize = pool; s.demoDelayMs = delay; return s; }

    /** Runs a queue and waits for onDone. The optional hook runs right after start(). */
    static Outcome run(List<AnalysisItem> items, Settings s, EnrichmentService svc, java.util.function.Consumer<AnalysisQueue> hook) throws Exception {
        AnalysisStats stats = new AnalysisStats(); HistoryLog history = new HistoryLog();
        CountDownLatch done = new CountDownLatch(1); AtomicInteger doneCalls = new AtomicInteger();
        AnalysisQueue q = new AnalysisQueue(items, DetectionService.defaultRules(), s, svc, stats, history, i -> {}, i -> {}, () -> { doneCalls.incrementAndGet(); done.countDown(); });
        long t0 = System.nanoTime();
        q.start();
        if (hook != null) hook.accept(q);
        boolean ok = done.await(60, TimeUnit.SECONDS);
        if (!ok) throw new IllegalStateException("onDone was never called (batch hung)");
        Thread.sleep(50); // would reveal a second onDone call
        return new Outcome(items, stats, history, doneCalls.get(), (System.nanoTime() - t0) / 1_000_000);
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("threatlens.config", "/nonexistent/threatlens.properties");
        EnrichmentService noServices = new EnrichmentService();

        System.out.println("\n[1] Pool-size benchmark: 120 inputs, 10 ms per rule check (simulated workload)");
        Map<Integer, List<String>> scoresByPool = new LinkedHashMap<>();
        long base = 0;
        System.out.printf("  %-6s %-10s %-9s %-12s %-10s%n", "pool", "time(ms)", "speedup", "peak workers", "done/total");
        for (int pool : new int[] {1, 2, 4, 8, 16}) {
            Outcome o = run(dataset(120), settings(pool, 10), noServices, null);
            if (pool == 1) base = o.ms();
            System.out.printf("  %-6d %-10d %-9.2f %-12d %d/%d%n", pool, o.ms(), (double) base / o.ms(), o.stats().peakWorkers(), o.stats().processed(), o.stats().total());
            check(o.items().stream().allMatch(i -> i.status.isFinal()), "pool " + pool + ": every input reached a final state");
            check(o.stats().processed() == 120 && o.doneCalls() == 1, "pool " + pool + ": counters add up to 120 and onDone ran exactly once");
            check(o.stats().peakWorkers() <= pool, "pool " + pool + ": never more than " + pool + " workers at once (peak " + o.stats().peakWorkers() + ")");
            check(o.history().size() == 120, "pool " + pool + ": shared history has 120 entries (no lost writes)");
            scoresByPool.put(pool, o.items().stream().map(i -> i.status + ":" + i.score + ":" + i.risk).toList());
        }
        check(scoresByPool.values().stream().distinct().count() == 1, "results are identical for every pool size (parallel == sequential)");

        System.out.println("\n[2] Cancel all while running");
        Outcome c = run(dataset(60), settings(4, 20), noServices, q -> { sleep(150); q.cancel(); });
        check(c.items().stream().allMatch(i -> i.status.isFinal()), "no input left Pending/Analyzing");
        check(c.stats().cancelled() > 0 && c.stats().processed() == 60 && c.doneCalls() == 1, "cancelled=" + c.stats().cancelled() + ", processed=60, onDone once");

        System.out.println("\n[3] Cancel single inputs (queued and running)");
        List<AnalysisItem> ds = dataset(40);
        Outcome sc = run(ds, settings(2, 30), noServices, q -> { sleep(100); q.cancelItem(ds.get(0)); q.cancelItem(ds.get(1)); q.cancelItem(ds.get(39)); q.cancelItem(ds.get(38)); });
        check(ds.get(39).status == Status.CANCELLED && ds.get(38).status == Status.CANCELLED, "queued inputs cancelled before starting");
        check(sc.items().stream().filter(i -> i.status == Status.CANCELLED).count() >= 4, "cancelled count >= 4 (" + sc.stats().cancelled() + ")");
        check(sc.items().stream().filter(i -> i.status == Status.COMPLETED).count() >= 30, "other inputs still completed (" + sc.stats().completed() + ")");
        check(sc.stats().processed() == 40 && sc.doneCalls() == 1, "batch finished normally after single cancels");

        System.out.println("\n[4] Pause / resume");
        List<AnalysisItem> pr = dataset(30); int[] snapshot = new int[1];
        Outcome p = run(pr, settings(3, 20), noServices, q -> { sleep(120); q.pause(); sleep(150); snapshot[0] = (int) pr.stream().filter(i -> i.status == Status.COMPLETED).count();
            sleep(300); int now = (int) pr.stream().filter(i -> i.status == Status.COMPLETED).count(); check(now == snapshot[0], "no input completes while paused (" + snapshot[0] + " -> " + now + ")"); q.resume(); });
        check(p.stats().processed() == 30, "after resume all 30 inputs finished");

        System.out.println("\n[5] Shared-state stress (HistoryLog ReadWriteLock + atomic stats)");
        HistoryLog h = new HistoryLog(); AnalysisItem sample = new AnalysisItem(Type.URL, "https://x.y"); sample.status = Status.COMPLETED;
        ExecutorService ex = Executors.newFixedThreadPool(8); List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) fs.add(ex.submit(() -> { for (int i = 0; i < 500; i++) { h.add("t", sample, 1); h.recent(5); } }));
        for (Future<?> f : fs) f.get(); ex.shutdown();
        check(h.size() == 1000, "8 threads x 500 writes: log capped at 1000, no exception/corruption (" + h.size() + ")");

        System.out.println("\n[6] Optional services (mock HTTP server, no real credentials)");
        externalServices();

        System.out.println("\n[7] Why shared counters need thread safety (race condition demo)");
        raceDemo();

        System.out.println(failures == 0 ? "\nALL CHECKS PASSED" : "\n" + failures + " CHECK(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static int unsafeCounter;

    /** 8 threads x 200,000 increments. A plain int loses updates; AtomicInteger never does. */
    static void raceDemo() throws Exception {
        AtomicInteger safe = new AtomicInteger(); unsafeCounter = 0;
        Thread[] ts = new Thread[8];
        for (int t = 0; t < ts.length; t++) { ts[t] = new Thread(() -> { for (int i = 0; i < 200_000; i++) { unsafeCounter++; safe.incrementAndGet(); } }); ts[t].start(); }
        for (Thread t : ts) t.join();
        System.out.println("  plain int:     " + unsafeCounter + " of 1600000  (lost " + (1_600_000 - unsafeCounter) + " updates: data race)");
        System.out.println("  AtomicInteger: " + safe.get() + " of 1600000");
        check(safe.get() == 1_600_000, "AtomicInteger counted every update (what AnalysisStats uses)");
    }

    static void externalServices() throws Exception {
        AtomicInteger inFlight = new AtomicInteger(), maxInFlight = new AtomicInteger(), vtHits = new AtomicInteger();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.setExecutor(Executors.newFixedThreadPool(16));
        srv.createContext("/vt/urls/", ex -> {
            vtHits.incrementAndGet();
            int n = inFlight.incrementAndGet(); maxInFlight.accumulateAndGet(n, Math::max); sleep(80);
            boolean good = "goodkey".equals(ex.getRequestHeaders().getFirst("x-apikey"));
            byte[] body = good ? "{\"data\":{\"attributes\":{\"last_analysis_stats\":{\"malicious\":3,\"suspicious\":1,\"harmless\":60,\"undetected\":9}}}}".getBytes(StandardCharsets.UTF_8) : "{}".getBytes();
            ex.sendResponseHeaders(good ? 200 : 401, body.length); ex.getResponseBody().write(body); ex.close(); inFlight.decrementAndGet();
        });
        srv.createContext("/ai", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean ok = "aikey".equals(ex.getRequestHeaders().getFirst("x-api-key")) && req.contains("\"messages\"") && req.contains("INPUT>>>");
            byte[] body = (ok ? "{\"content\":[{\"type\":\"text\",\"text\":\"Looks like phishing: \\\"urgent\\\" wording.\\nDo not click.\"}]}" : "{\"error\":{\"message\":\"bad\"}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(ok ? 200 : 401, body.length); ex.getResponseBody().write(body); ex.close();
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Path cfg = Files.createTempFile("tl", ".properties");
        System.setProperty("threatlens.config", cfg.toString());
        EnrichmentService svc = new EnrichmentService();
        try {
            // a) no key -> works, notice
            Files.writeString(cfg, ""); svc.config().reload();
            Settings s = settings(4, 0); s.mode = Settings.Mode.ONLINE_API; s.externalForAll = true;
            List<AnalysisItem> l = dataset(6); run(l, s, svc, null);
            check(l.stream().allMatch(i -> i.status.isFinal() && i.status != Status.CANCELLED), "no key: all inputs still analysed locally");
            check(l.stream().filter(i -> i.status == Status.COMPLETED).allMatch(i -> i.notice != null && i.notice.contains("not configured") && i.externalInfo == null), "no key: clear 'not configured' notice, no fake API data");
            // b) good key, many workers -> semaphore limits concurrent calls
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            List<AnalysisItem> urls = new ArrayList<>(); for (int i = 0; i < 16; i++) urls.add(new AnalysisItem(Type.URL, "http://192.168.0." + i + "/login"));
            s = settings(8, 0); s.mode = Settings.Mode.ONLINE_API; Outcome o = run(urls, s, svc, null);
            check(urls.stream().allMatch(i -> i.externalInfo != null && i.externalInfo.contains("3 malicious") && i.source.contains("Online API")), "good key: API info attached to every URL");
            check(urls.stream().allMatch(i -> i.risk == Risk.MEDIUM || i.risk == Risk.HIGH), "API info does not change local score/risk");
            check(maxInFlight.get() <= EnrichmentService.MAX_CONCURRENT_CALLS && vtHits.get() >= 16, "Semaphore: 8 workers but max " + maxInFlight.get() + " simultaneous API calls (limit 2)");
            // c) bad key -> notice, local still valid
            Files.writeString(cfg, "virustotal.api.key=wrong\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            AnalysisItem bad = new AnalysisItem(Type.URL, "http://192.168.0.1/login"); run(List.of(bad), s, svc, null);
            check(bad.status == Status.COMPLETED && bad.score != null && bad.notice != null && bad.notice.contains("rejected"), "bad key: Completed with local score + clear notice (" + bad.notice + ")");
            // d) server unreachable -> no crash
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=http://127.0.0.1:1/vt\n"); svc.config().reload();
            AnalysisItem down = new AnalysisItem(Type.URL, "http://192.168.0.2/login"); long t0 = System.currentTimeMillis(); run(List.of(down), s, svc, null);
            check(down.status == Status.COMPLETED && down.notice != null && down.notice.contains("could not be reached"), "service down: Completed locally + notice (" + (System.currentTimeMillis() - t0) + " ms)");
            // e) low-risk URL is not sent by default
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            int before = vtHits.get(); AnalysisItem clean = new AnalysisItem(Type.URL, "https://www.wikipedia.org"); run(List.of(clean), s, svc, null);
            check(vtHits.get() == before && clean.externalInfo == null, "Low-risk URL is not sent externally by default");
            // f) AI
            Files.writeString(cfg, "ai.api.key=aikey\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            Settings ai = settings(2, 0); ai.mode = Settings.Mode.AI_ASSIST;
            AnalysisItem msg = new AnalysisItem(Type.MESSAGE, "URGENT: Your account is suspended, confirm your password now"); run(List.of(msg), ai, svc, null);
            check(msg.aiInsight != null && msg.aiInsight.contains("\"urgent\"") && msg.aiInsight.contains("\n") && msg.score >= 60, "AI insight parsed (quotes/newline unescaped), kept separate from score " + msg.score);
            Files.writeString(cfg, "ai.api.key=nope\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            AnalysisItem msg2 = new AnalysisItem(Type.MESSAGE, "URGENT: confirm your password now"); run(List.of(msg2), ai, svc, null);
            check(msg2.status == Status.COMPLETED && msg2.aiInsight == null && msg2.notice != null, "AI failure: local result kept + notice (" + msg2.notice + ")");
        } finally { srv.stop(0); Files.deleteIfExists(cfg); }
    }

    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
}
