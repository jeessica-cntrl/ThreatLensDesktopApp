package threatlens.backend;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import threatlens.backend.AnalysisItem.*;

/**
 * Console tests for the refinement task (tests A-H). No JavaFX, no JUnit, no real network: HTTP services are mocked
 * with the JDK's built-in HttpServer, so no real API quota is used.
 *
 * Run:  java -cp target/classes:target/test-classes threatlens.backend.RefinementCheck
 *
 * The UI cannot run without JavaFX, so {@link Session} reproduces what AppState.start() does (new batch id, queue,
 * callbacks hopping to a single "UI" thread that adds finished items to the ResultStore).
 */
public final class RefinementCheck {
    static int failures, checks;
    static void check(boolean ok, String what) { checks++; System.out.println((ok ? "  PASS  " : "  FAIL  ") + what); if (!ok) failures++; }

    /** Same wiring as AppState: one ResultStore for the whole session, one new batch per start(). */
    static final class Session {
        final ResultStore store = new ResultStore();
        final HistoryLog log = new HistoryLog();
        final Settings settings;
        final EnrichmentService services;
        final ExecutorService ui = Executors.newSingleThreadExecutor(r -> new Thread(r, "fake-javafx-thread"));
        final AtomicReference<String> wrongThread = new AtomicReference<>();
        int batchId;
        Session(Settings s, EnrichmentService svc) { settings = s; services = svc; }

        List<AnalysisItem> run(List<AnalysisItem> items) throws Exception {
            batchId = store.beginBatch(items);
            for (AnalysisItem i : items) if (i.status == Status.ERROR) store.add(i);
            CountDownLatch done = new CountDownLatch(1);
            AnalysisQueue q = new AnalysisQueue(items, DetectionService.defaultRules(), settings, services, new AnalysisStats(), log,
                i -> ui.execute(() -> { if (!Thread.currentThread().getName().equals("fake-javafx-thread")) wrongThread.set("bad"); if (i.status.isFinal()) store.add(i); }),
                i -> {}, () -> ui.execute(done::countDown));
            q.start();
            if (!done.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("batch hung");
            return items;
        }
    }

    static Settings settings(int pool) { Settings s = new Settings(); s.poolSize = pool; return s; }

    static List<AnalysisItem> csv(String... lines) throws Exception {
        return CsvParserService.parse("type,content\n" + String.join("\n", lines) + "\n");
    }

    static AnalysisItem local(Type t, String content) {
        AnalysisItem i = new AnalysisItem(t, content);
        DetectionService.evaluate(i, DetectionService.defaultRules(), new Settings());
        return i;
    }

    static String sig(AnalysisItem i) { return i.score + "|" + i.risk + "|" + i.status; }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("env-probe")) { var c = new ApiConfig().get(); System.out.println(c.vtKey() + "," + c.aiKey() + "," + c.aiModel() + "," + c.vtBaseUrl() + "," + c.aiEndpoint()); return; }
        System.setProperty("threatlens.config", "/nonexistent/threatlens.properties");
        EnrichmentService none = new EnrichmentService();

        System.out.println("\n[A] Independent CSV batches (5 URLs, then 3 different URLs)");
        Session s = new Session(settings(4), none);
        List<AnalysisItem> b1 = s.run(csv("URL,http://192.168.1.15/login", "URL,https://secure-bank.verify-account.xyz", "URL,https://www.wikipedia.org", "URL,https://github.com", "URL,http://user:t@portal.net/a"));
        int id1 = s.batchId;
        List<AnalysisItem> b2 = s.run(csv("URL,https://example.org/a", "URL,http://example.net/b", "URL,http://10.0.0.1/x"));
        int id2 = s.batchId;
        check(id1 != id2, "the two analyses have different batch ids (" + id1 + ", " + id2 + ")");
        check(s.store.forBatch(id2).size() == 3, "second batch contains exactly 3 results (" + s.store.forBatch(id2).size() + ")");
        check(s.store.forBatch(id2).stream().allMatch(i -> b2.contains(i)), "second batch contains only items of the second CSV");
        check(s.store.forBatch(id1).size() == 5 && s.store.forBatch(id1).stream().allMatch(b1::contains), "first batch still has its own 5 results");
        check(s.store.all().size() == 8, "history holds both batches (8 results)");
        long highBatch2 = s.store.forBatch(id2).stream().filter(i -> i.risk == Risk.HIGH).count();
        long highHistory = s.store.all().stream().filter(i -> i.risk == Risk.HIGH).count();
        check(highBatch2 == 1 && highHistory > highBatch2, "dashboard counts (current batch) differ from history counts: High " + highBatch2 + " vs " + highHistory);
        check(s.wrongThread.get() == null, "all result callbacks ran on the single UI thread");

        System.out.println("\n[B] Same CSV imported twice");
        Session s2 = new Session(settings(4), none);
        String[] rows = {"URL,http://192.168.1.15/login", "URL,https://github.com", "Message,\"URGENT: your account is suspended, confirm your password now\""};
        List<AnalysisItem> r1 = s2.run(csv(rows)); int i1 = s2.batchId;
        List<AnalysisItem> r2 = s2.run(csv(rows)); int i2 = s2.batchId;
        check(s2.store.forBatch(i1).size() == 3 && s2.store.forBatch(i2).size() == 3, "each import is its own batch of 3 (no duplicates inside a batch)");
        check(new HashSet<>(r1).stream().noneMatch(r2::contains), "no item object is shared between the two imports");
        check(s2.store.all().size() == 6 && new HashSet<>(s2.store.all()).size() == 6, "history has 6 distinct entries, both imports accessible");
        check(s2.store.add(r1.get(0)) == false && s2.store.all().size() == 6, "adding an item twice is ignored (no duplicate)");
        check(sig(r1.get(0)).equals(sig(r2.get(0))) && sig(r1.get(2)).equals(sig(r2.get(2))), "same input gives same score/risk in both imports");

        System.out.println("\n[C] Single URL after a CSV");
        Session s3 = new Session(settings(4), none);
        s3.run(csv("URL,https://a.example.org", "URL,http://b.example.org")); int c1 = s3.batchId;
        AnalysisItem single = new AnalysisItem(Type.URL, "http://c.example.org/login");
        s3.run(List.of(single)); int c2 = s3.batchId;
        check(c2 != c1 && s3.store.forBatch(c2).size() == 1 && s3.store.forBatch(c2).get(0) == single, "single URL is a new analysis with exactly 1 result");
        check(s3.store.forBatch(c1).size() == 2 && s3.store.all().size() == 3, "CSV results remain in history (3 total)");
        AnalysisItem msg = new AnalysisItem(Type.MESSAGE, "Your appointment is confirmed for tomorrow at 2 PM.");
        s3.run(List.of(msg));
        check(s3.store.currentBatchId() == s3.batchId && s3.store.currentBatch().size() == 1 && s3.store.all().size() == 4, "a text message after that is again its own batch (history 4)");
        check(s3.store.forBatch(c2).size() == 1, "an older batch is never extended by later analyses");

        System.out.println("\n[D] URLs inside messages: extraction");
        ex("Hello, please visit https://example.com/login to verify your account.", "https://example.com/login");
        ex("Check this website: https://example.com/login.", "https://example.com/login");
        ex("Open http://example.com/page now", "http://example.com/page");
        ex("Visit https://example.com and https://another-example.com", "https://example.com", "https://another-example.com");
        ex("Go to www.example.com/start, then reply.", "https://www.example.com/start");
        ex("Is it (https://example.com/a?id=5&ref=mail)? Yes.", "https://example.com/a?id=5&ref=mail");
        ex("See https://example.com/wiki/Foo_(bar).", "https://example.com/wiki/Foo_(bar)");
        ex("Query: https://shop.example.com/path/to/item?color=red&size=10#top!", "https://shop.example.com/path/to/item?color=red&size=10#top");
        ex("HTTP://EXAMPLE.COM/X and again http://example.com/x", "HTTP://EXAMPLE.COM/X");
        ex("Sale 50%off at https://example.com/50%off today", "https://example.com/50%25off");
        ex("No links here, e.g. file.txt or version 2.0, mail me at a@b.com.");
        ex("Ordinary words. Another sentence... Dots.everywhere");
        ex("email me at user@www.example.com please");
        check(UrlExtractor.extract("x " + "http://a.com/1 ".repeat(30)).size() == 1, "duplicates collapse to one link");
        StringBuilder many = new StringBuilder(); for (int k = 0; k < 25; k++) many.append("http://h").append(k).append(".com ");
        check(UrlExtractor.extract(many.toString()).size() == UrlExtractor.MAX_URLS, "at most " + UrlExtractor.MAX_URLS + " links per message");

        System.out.println("\n[D2] URLs inside messages: analysis");
        AnalysisItem harmlessText = local(Type.MESSAGE, "Lunch at noon? Details: http://login.paypal.secure-bank.xyz/verify");
        check(harmlessText.risk == Risk.HIGH && harmlessText.score == 85, "harmless text + suspicious URL is High, score " + harmlessText.score + " (not rated safe because of the nice text)");
        check(harmlessText.hits.stream().anyMatch(h -> h.name().startsWith("Link ") && h.name().contains("Unencrypted connection")), "URL evidence is listed (" + harmlessText.hits.size() + " hits)");
        AnalysisItem plain = local(Type.MESSAGE, "Your appointment is confirmed for tomorrow at 2 PM.");
        check(plain.score == 0 && plain.risk == Risk.LOW && plain.links.isEmpty(), "message without URL: Sprint 1 behaviour unchanged (score 0, Low, no links)");
        AnalysisItem sprint1 = local(Type.MESSAGE, "Notice: Account verification required within 24 hours. Visit http://192.168.1.50/verify to prevent suspension.");
        check(sprint1.risk == Risk.HIGH && sprint1.score == 75, "teacher dataset row 7 still scores 75 / High (" + sprint1.score + ")");
        AnalysisItem two = local(Type.MESSAGE, "Visit https://example.com and http://192.168.5.5/admin");
        check(two.links.size() == 2 && two.score == 70 && two.hits.stream().anyMatch(h -> h.name().contains("192.168.5.5")), "two links analysed independently; worst link decides (score " + two.score + ")");
        AnalysisItem safeLink = local(Type.MESSAGE, "Check this website: https://example.com/login.");
        check(safeLink.score == 0 && safeLink.risk == Risk.LOW && safeLink.links.equals(List.of("https://example.com/login")), "clean https link: Low, trailing period not part of URL");
        AnalysisItem www = local(Type.MESSAGE, "go to www.example.xyz/win");
        check(www.links.equals(List.of("https://www.example.xyz/win")) && www.score == 20, "www. link is normalised to https and gets the .xyz rule (" + www.score + ")");

        System.out.println("\n[E] Same URL: direct vs message vs CSV");
        for (String u : new String[] {"http://192.168.1.50/portal/update", "http://brand.account-security.example-portal.net/login", "http://user:token@secure-portal.net/auth", "https://www.example.edu/courses/cs302", "http://www.example-news-blog.org/articles/guide.html?x=1&y=2", "https://secure-bank.verify-account.xyz/a"}) {
            AnalysisItem direct = local(Type.URL, u);
            AnalysisItem inMsg = local(Type.MESSAGE, "Please see " + u + ".");
            Session se = new Session(settings(2), none);
            List<AnalysisItem> viaCsv = se.run(csv("URL," + u, "Message,\"Please see " + u + ".\""));
            boolean same = direct.score.equals(inMsg.score) && direct.risk == inMsg.risk && direct.score.equals(viaCsv.get(0).score) && direct.risk == viaCsv.get(0).risk
                && viaCsv.get(1).score.equals(direct.score);
            check(same, u + " -> direct " + direct.score + "/" + direct.risk.label + ", message " + inMsg.score + "/" + inMsg.risk.label + ", csv " + viaCsv.get(0).score + "/" + viaCsv.get(0).risk.label);
        }
        AnalysisItem viaFn = new AnalysisItem(Type.URL, "http://192.168.1.50/portal/update");
        check(DetectionService.scoreUrl(viaFn.content, DetectionService.defaultRules()).score() == local(Type.URL, viaFn.content).score, "DetectionService.scoreUrl equals the URL engine score");

        System.out.println("\n[F] Progress column = score");
        for (int sc : new int[] {0, 25, 50, 75, 100}) {
            AnalysisItem it = new AnalysisItem(Type.URL, "https://x.example.org");
            it.begin(1); it.setLocalResult(List.of(), sc, Risk.LOW); it.complete();
            check(it.status == Status.COMPLETED && it.scorePercent() == sc && it.progress == 100, "score " + sc + " -> progress " + it.scorePercent() + "%, status " + it.status.label + " (execution progress field still " + it.progress + ")");
        }
        AnalysisItem noScore = new AnalysisItem(Type.URL, "x"); noScore.markNotVerified(Status.NOT_VERIFIED, "bad");
        check(noScore.scorePercent() == 0, "no score (Not Verified) -> 0%");
        AnalysisItem over = new AnalysisItem(Type.URL, "x"); over.score = 250; AnalysisItem neg = new AnalysisItem(Type.URL, "x"); neg.score = -5;
        check(over.scorePercent() == 100 && neg.scorePercent() == 0, "out-of-range scores are clamped to 0..100");
        Session sf = new Session(settings(3), none);
        List<AnalysisItem> mixed = sf.run(csv("URL,https://github.com", "URL,http://192.168.1.15/login", "URL,http://192.168.1.50/portal/update", "Message,\"URGENT: your account is suspended, confirm your password now\""));
        check(mixed.stream().allMatch(i -> i.status == Status.COMPLETED && i.scorePercent() == i.score), "real analysed rows: each row's percentage equals its own score " + mixed.stream().map(i -> i.score + "%").toList());

        System.out.println("\n[G] Multithreading: concurrent analysis, back-to-back runs, independence");
        List<AnalysisItem> sample = ConcurrencyCheck.dataset(150);
        Map<String, String> expected = new HashMap<>();
        for (AnalysisItem i : sample) expected.put(i.content, sig(local(i.type, i.content)));
        Settings gs = settings(8); gs.demoDelayMs = 2;
        Session sg = new Session(gs, none);
        List<List<AnalysisItem>> runs = new ArrayList<>(); List<Integer> ids = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        for (int r = 0; r < 3; r++) { runs.add(sg.run(ConcurrencyCheck.dataset(150))); ids.add(sg.batchId); }
        System.out.println("  3 runs x 150 inputs with 8 workers took " + (System.currentTimeMillis() - t0) + " ms");
        check(runs.stream().allMatch(l -> l.stream().allMatch(i -> i.status.isFinal())), "every input of every run reached a final state (no hang, no freeze)");
        check(ids.stream().distinct().count() == 3 && ids.stream().allMatch(id -> sg.store.forBatch(id).size() == 150), "each run has its own batch of exactly 150 results");
        check(sg.store.all().size() == 450 && new HashSet<>(sg.store.all()).size() == 450, "history = 450 distinct results");
        boolean right = true;
        for (int r = 0; r < 3; r++) for (AnalysisItem i : runs.get(r)) { right &= i.batchId == ids.get(r) && expected.get(i.content).equals(sig(i)); }
        check(right, "every result has the correct batch id and the score computed for ITS OWN input (no mix-ups)");
        check(sg.wrongThread.get() == null, "UI callbacks only ever ran on the UI thread");
        // many threads writing to the store at once
        ResultStore st = new ResultStore(); List<AnalysisItem> pool = new ArrayList<>(); for (int k = 0; k < 4000; k++) pool.add(new AnalysisItem(Type.URL, "http://x" + k + ".com"));
        int bid = st.beginBatch(pool);
        ExecutorService ex = Executors.newFixedThreadPool(8); List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) fs.add(ex.submit(() -> { for (AnalysisItem i : pool) { st.add(i); st.forBatch(bid); } })); // every thread adds every item: duplicates must be rejected
        for (Future<?> f : fs) f.get(); ex.shutdown();
        check(st.size() == 4000 && st.forBatch(bid).size() == 4000, "8 threads adding the same 4000 items concurrently: exactly 4000 stored, no corruption");
        // pause stays working, cancel stays working (existing features)
        List<AnalysisItem> cx = ConcurrencyCheck.dataset(60); Settings cs = settings(4); cs.demoDelayMs = 20;
        CountDownLatch dn = new CountDownLatch(1);
        AnalysisQueue cq = new AnalysisQueue(cx, DetectionService.defaultRules(), cs, none, new AnalysisStats(), new HistoryLog(), i -> {}, i -> {}, dn::countDown);
        cq.start(); Thread.sleep(100); cq.cancel();
        check(dn.await(10, TimeUnit.SECONDS) && cx.stream().allMatch(i -> i.status.isFinal()), "cancel-all still works after the changes");

        System.out.println("\n[H] API and AI configuration (mock HTTP server)");
        apiTests();

        System.out.println("\n" + (failures == 0 ? "ALL " + checks + " CHECKS PASSED" : failures + " OF " + checks + " CHECKS FAILED"));
        System.exit(failures == 0 ? 0 : 1);
    }

    static void ex(String text, String... expected) {
        List<String> got = UrlExtractor.extract(text);
        check(got.equals(List.of(expected)), "\"" + (text.length() > 60 ? text.substring(0, 57) + "..." : text) + "\" -> " + got);
    }

    // ------------------------------------------------------------------------------------------------- H
    static void apiTests() throws Exception {
        AtomicInteger vtHits = new AtomicInteger(), aiHits = new AtomicInteger();
        AtomicReference<String> aiBody = new AtomicReference<>(""), aiVersion = new AtomicReference<>(""), aiPath = new AtomicReference<>(""), vtPath = new AtomicReference<>("");
        List<String> vtPaths = Collections.synchronizedList(new ArrayList<>());
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.setExecutor(Executors.newFixedThreadPool(8));
        srv.createContext("/vt/urls/", ex -> {
            vtHits.incrementAndGet(); vtPaths.add(ex.getRequestURI().getPath());
            String key = ex.getRequestHeaders().getFirst("x-apikey");
            int code = 200; String body = "{\"data\":{\"attributes\":{\"last_analysis_stats\":{\"malicious\":3,\"suspicious\":1,\"harmless\":60,\"undetected\":9}}}}";
            switch (String.valueOf(key)) {
                case "goodkey" -> {}
                case "notfound" -> { code = 404; body = "{\"error\":{\"code\":\"NotFoundError\"}}"; }
                case "ratelimit" -> { code = 429; body = "{\"error\":{\"code\":\"QuotaExceededError\"}}"; }
                case "junk" -> body = "<html>not json</html>";
                case "slow" -> { try { Thread.sleep(1500); } catch (InterruptedException ignored) {} }
                case "boom" -> { code = 503; body = "{}"; }
                default -> { code = 401; body = "{\"error\":{\"code\":\"WrongCredentialsError\"}}"; }
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8); ex.sendResponseHeaders(code, b.length); ex.getResponseBody().write(b); ex.close();
        });
        srv.createContext("/ai", ex -> {
            aiHits.incrementAndGet();
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            aiBody.set(req); aiVersion.set(String.valueOf(ex.getRequestHeaders().getFirst("anthropic-version"))); aiPath.set(ex.getRequestURI().getPath());
            String key = String.valueOf(ex.getRequestHeaders().getFirst("x-api-key"));
            int code = 200; String body;
            String ok = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"abc\"},{\"type\":\"text\",\"text\":\"This link imitates a login page. Do not click it.\\nReport it.\"}],\"stop_reason\":\"end_turn\"}";
            if (req.contains("\"model\":\"does-not-exist\"")) { code = 404; body = "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"model: does-not-exist\"}}"; }
            else if (key.equals("aikey")) body = ok;
            else if (key.equals("ailimit")) { code = 429; body = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}"; }
            else if (key.equals("aijunk")) body = "{\"unexpected\":true}";
            else if (key.equals("aiover")) { code = 529; body = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}"; }
            else if (key.equals("aiecho")) { code = 400; body = "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad key aiecho used\"}}"; }
            else { code = 401; body = "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}"; }
            byte[] b = body.getBytes(StandardCharsets.UTF_8); ex.sendResponseHeaders(code, b.length); ex.getResponseBody().write(b); ex.close();
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Path cfg = Files.createTempFile("tl", ".properties");
        System.setProperty("threatlens.config", cfg.toString());
        EnrichmentService svc = new EnrichmentService();
        String bad = "http://192.168.1.15/login-paypal";
        try {
            // 1 no keys
            Files.writeString(cfg, ""); svc.config().reload();
            Settings s = settings(2); s.mode = Settings.Mode.ONLINE_API; s.externalForAll = true; s.retry = false;
            AnalysisItem it = run1(Type.URL, bad, s, svc);
            check(it.status == Status.COMPLETED && it.score == 70 && it.notice != null && it.notice.contains("not configured") && it.externalInfo == null, "no VT key: local analysis works, notice shown");
            s.mode = Settings.Mode.AI_ASSIST; it = run1(Type.URL, bad, s, svc);
            check(it.status == Status.COMPLETED && it.score == 70 && it.aiInsight == null && it.notice.contains("not configured"), "no AI key: local analysis works, notice shown");
            check(vtHits.get() == 0 && aiHits.get() == 0, "no key -> no request was made at all");
            check(!svc.isReady(Settings.Mode.AI_ASSIST) && !svc.isReady(Settings.Mode.ONLINE_API) && svc.isReady(Settings.Mode.RULE_BASED), "Settings cards: services 'Not configured', Rule-Based always available");

            // 2 valid VT key
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            s.mode = Settings.Mode.ONLINE_API;
            it = run1(Type.URL, bad, s, svc);
            String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bad.getBytes(StandardCharsets.UTF_8));
            check(it.externalInfo != null && it.externalInfo.contains("3 malicious") && it.externalInfo.contains("60 harmless") && it.score == 70 && it.risk == Risk.HIGH, "valid VT key: stats returned, local score/risk unchanged (70/High)");
            check(vtPaths.contains("/vt/urls/" + id), "request uses GET /urls/{url-safe base64 id} (VirusTotal v3 format)");
            check(it.source.contains("Online API"), "source label shows Online API");

            // 3 invalid VT key
            Files.writeString(cfg, "virustotal.api.key=wrong\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            it = run1(Type.URL, bad, s, svc);
            check(it.status == Status.COMPLETED && it.score == 70 && it.notice.contains("rejected the API key") && it.externalInfo == null && !it.notice.contains("wrong"), "invalid VT key: clear notice, local result kept, key not shown");
            // 4 other VT situations
            vt("notfound", s, svc, base, bad, "no report", "VT 404 (no report): explained as 'not the same as safe'");
            vt("ratelimit", s, svc, base, bad, "quota", "VT rate limit (429): clear notice");
            vt("junk", s, svc, base, bad, "unexpected format", "VT unexpected response body: clear notice");
            vt("boom", s, svc, base, bad, "HTTP 503", "VT server error 503: notice");
            s.timeoutMs = 300; vt("slow", s, svc, base, bad, "did not answer within 300 ms", "VT timeout (300 ms limit, server answers after 1500 ms): clear notice, local result kept"); s.timeoutMs = 5000;
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=not a url ::\n"); svc.config().reload();
            it = run1(Type.URL, bad, s, svc);
            check(it.status == Status.COMPLETED && it.score == 70 && it.notice != null && it.notice.contains("invalid"), "malformed VT base URL: local result kept (was: whole item failed)");
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=http://127.0.0.1:1/vt\n"); svc.config().reload();
            it = run1(Type.URL, bad, s, svc);
            check(it.status == Status.COMPLETED && it.notice.contains("could not be reached"), "no internet / service down: local analysis continues");

            // 5 privacy
            Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
            s.externalForAll = false; int before = vtHits.get();
            it = run1(Type.URL, "https://www.wikipedia.org", s, svc);
            check(vtHits.get() == before && it.externalInfo == null && it.notice.contains("not sent"), "default privacy: Low-risk input is NOT sent externally");
            it = run1(Type.URL, "http://example.net/x", s, svc);
            check(vtHits.get() == before + 1 && it.risk == Risk.MEDIUM && it.externalInfo != null, "default privacy: Medium risk input is sent");
            s.externalForAll = true; before = vtHits.get(); it = run1(Type.URL, "https://www.wikipedia.org", s, svc);
            check(vtHits.get() == before + 1 && it.externalInfo != null, "'Send every input' on: Low-risk input is sent");
            s.externalForAll = false;
            s.mode = Settings.Mode.RULE_BASED; Files.writeString(cfg, "virustotal.api.key=goodkey\nvirustotal.base.url=" + base + "/vt\nai.api.key=aikey\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            int v0 = vtHits.get(), a0 = aiHits.get(); run1(Type.URL, bad, s, svc); run1(Type.MESSAGE, "URGENT: confirm your password now http://192.168.1.1/x", s, svc);
            check(vtHits.get() == v0 && aiHits.get() == a0, "Rule-Based mode: zero external requests even though both keys are configured");
            // message with links in Online API mode: links only, never the message text
            s.mode = Settings.Mode.ONLINE_API; s.externalForAll = true;
            v0 = vtHits.get(); vtPaths.clear();
            it = run1(Type.MESSAGE, "Hi! Please verify at http://a.example.com/1 or http://b.example.com/2 or http://c.example.com/3 or http://d.example.com/4", s, svc);
            check(vtHits.get() == v0 + EnrichmentService.MAX_LINK_LOOKUPS && it.externalInfo != null && it.externalInfo.contains("only the first 3"), "message in Online API mode: only the links are looked up, capped at " + EnrichmentService.MAX_LINK_LOOKUPS + " (free-quota protection)");
            check(vtPaths.stream().noneMatch(p -> p.toLowerCase().contains("verify")) && it.externalInfo.contains("a.example.com"), "the message text itself is not sent to VirusTotal");
            it = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(it.status == Status.COMPLETED && it.externalInfo == null && it.notice.contains("contains none"), "message without links in Online API mode: analysed locally, notice");
            s.externalForAll = false;

            // 6 AI
            s.mode = Settings.Mode.AI_ASSIST;
            Files.writeString(cfg, "ai.api.key=aikey\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            check(svc.config().get().aiModel().equals("claude-haiku-5-5"), "missing ai.model: supported default 'claude-haiku-5-5' is used");
            AnalysisItem m = run1(Type.MESSAGE, "URGENT: Your account is suspended, confirm your password now", s, svc);
            int expectedScore = local(Type.MESSAGE, m.content).score;
            check(m.aiInsight != null && m.aiInsight.startsWith("This link imitates") && m.aiInsight.contains("\n"), "valid AI key: explanation returned (thinking block skipped, \\n unescaped)");
            check(m.score == expectedScore && m.risk == local(Type.MESSAGE, m.content).risk && m.source.contains("AI Assist"), "AI never changes score/risk (" + m.score + "/" + m.risk.label + ")");
            String body = aiBody.get();
            check(aiPath.get().equals("/ai") && aiVersion.get().equals("2023-06-01") && body.contains("\"model\":\"claude-haiku-5-5\"") && body.contains("\"max_tokens\":1024") && body.contains("\"messages\":[{\"role\":\"user\""), "request follows the Messages API shape (model, max_tokens, messages, anthropic-version header)");
            check(body.contains("risk score of " + expectedScore) && body.contains("Triggered rules:") && body.contains("INPUT>>>"), "local detection info and the input are sent to the AI");
            check(!body.contains("aikey"), "API key is only in the header, never in the request body");
            Files.writeString(cfg, "ai.api.key=\"aikey\"\nai.model=\"claude-haiku-5-5\"\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.aiInsight != null, "keys pasted with quotes still work");
            Files.writeString(cfg, "ai.api.key=nope\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.aiInsight == null && m.notice.contains("rejected the API key") && !m.notice.contains("nope") && m.score > 0, "invalid AI key: clear notice, local result kept");
            Files.writeString(cfg, "ai.api.key=aikey\nai.model=does-not-exist\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.notice.contains("\"does-not-exist\" was not found") && m.notice.contains("ai.model"), "invalid model id: clear notice naming ai.model");
            Files.writeString(cfg, "ai.api.key=ailimit\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.notice.contains("rate limited"), "AI rate limit (429): clear notice, no crash");
            Files.writeString(cfg, "ai.api.key=aijunk\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.aiInsight == null && m.notice.contains("unexpected response"), "AI unexpected 200 body: notice, local result kept");
            Files.writeString(cfg, "ai.api.key=aiover\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.notice.contains("HTTP 529"), "AI overloaded (529): notice, local result kept");
            Files.writeString(cfg, "ai.api.key=aiecho\nai.endpoint=" + base + "/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.notice != null && !m.notice.contains("aiecho") && m.notice.contains("[hidden]"), "a service message that echoes the key is redacted");
            Files.writeString(cfg, "ai.api.key=aikey\nai.endpoint=http://127.0.0.1:1/ai\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.notice.contains("could not be reached"), "AI: no internet: local analysis continues");
            Files.writeString(cfg, "ai.api.key=aikey\nai.endpoint=:::bad\n"); svc.config().reload();
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.status == Status.COMPLETED && m.notice.contains("invalid"), "AI: malformed endpoint: notice, no crash");

            // 7 reload
            Files.writeString(cfg, ""); svc.config().reload();
            check(!svc.config().get().aiConfigured(), "configuration with no key: AI shown as not configured");
            Files.writeString(cfg, "ai.api.key=aikey\nai.endpoint=" + base + "/ai\n");
            check(!svc.config().get().aiConfigured(), "editing the file does nothing until 'Reload configuration'");
            svc.config().reload();
            check(svc.config().get().aiConfigured() && svc.isReady(Settings.Mode.AI_ASSIST), "after reload (no restart): AI recognised as configured");
            m = run1(Type.MESSAGE, "URGENT: confirm your password now", s, svc);
            check(m.aiInsight != null, "reloaded key is used by the next analysis");
            check(svc.config().get().loadedFrom().equals(cfg.toString()), "Settings can show which file was read");
        } finally { srv.stop(0); Files.deleteIfExists(cfg); }
    }

    static void vt(String key, Settings s, EnrichmentService svc, String base, String url, String expectNotice, String label) throws Exception {
        Path f = Path.of(System.getProperty("threatlens.config"));
        Files.writeString(f, "virustotal.api.key=" + key + "\nvirustotal.base.url=" + base + "/vt\n"); svc.config().reload();
        AnalysisItem it = run1(Type.URL, url, s, svc);
        String text = ((it.notice == null ? "" : it.notice) + " " + (it.externalInfo == null ? "" : it.externalInfo)).toLowerCase();
        check(it.status == Status.COMPLETED && it.score == 70 && text.contains(expectNotice.toLowerCase()), label);
    }

    static AnalysisItem run1(Type t, String content, Settings s, EnrichmentService svc) throws Exception {
        AnalysisItem it = new AnalysisItem(t, content);
        new Session(s, svc).run(List.of(it));
        return it;
    }
}
