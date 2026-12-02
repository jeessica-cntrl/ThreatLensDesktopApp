# ThreatLens — Threat Detection Desktop App

Sprint N°02 · Java 21 + JavaFX

## Requirements
- Windows 10/11 (for the installer)
- JDK 21 (includes `java` and `jpackage`)
- Apache Maven 3.9+
- WiX Toolset 3.14.1 (only for building the Windows EXE installer)

## Run from source
1. Install JDK 21 and Maven; make sure `java` and `mvn` work in a new terminal.
2. Open this folder in PowerShell or CMD.
3. Run: `mvn clean javafx:run`

The app is a native JavaFX desktop application; it does not run in a browser.

## Build the Windows installer
1. On Windows, install WiX Toolset 3.14.1 and add its `bin` directory to PATH (the `candle.exe` and `light.exe` commands must work).
2. Open a new terminal in this project folder.
3. Run: `build-installer.bat`
4. Find the installer at: `installer\ThreatLens-Setup.exe`.

`jpackage` bundles a Java runtime with the application. The target Windows computer does not need a separate Java installation.

## Processing design (Sprint N°02: multi-threaded)
- `AnalysisQueue` uses a `ThreadPoolExecutor` with a fixed number of worker threads (`Worker-1` … `Worker-N`, default 4, chosen in **Batch CSV** or **Settings**, 1–16). Every URL or message is an independent task in the pool's `LinkedBlockingQueue`; idle workers take the next one, so up to N inputs are analysed at the same time.
- The JavaFX Application Thread only draws the interface. Workers never touch JavaFX controls: every callback goes through `Platform.runLater`, and progress updates are coalesced (about one refresh per 150 ms).
- Real-time progress: each row has its own progress bar and the name of the worker handling it; the Dashboard shows one row per worker.
- Non-blocking cancellation: **Cancel** on a row cancels that input only; **Cancel all** cancels everything. Pause/Resume (`wait()` / `notifyAll()`) is still available. The UI thread only sets a flag and interrupts the worker, it never waits.
- Shared resources are thread-safe: `AnalysisStats` (atomic counters), `HistoryLog` (`ReentrantReadWriteLock`), `AnalysisItem` state changes (`synchronized`), and a `Semaphore` limiting simultaneous API calls.
- Per-item progress is updated after each real rule check, not simulated. The optional **Test delay** setting (Settings → Concurrency, default 0) slows each check so the parallelism is easy to watch and measure.
- Full explanation, test results and a checklist: `docs/Sprint2-Multithreading-Guide.md`.

## Optional API and AI (Sprint N°02)

ThreatLens has **three detection modes**, chosen on the **Settings** page (click one of the three cards):

| Mode | What it does | Needs |
|---|---|---|
| **Rule-Based** (default) | Local rules and scoring, fully offline. Sends nothing anywhere. | nothing |
| **Online API** | Local rules first, then asks **VirusTotal** about the URL (or the links found in a message) and shows its engine statistics as "External threat intelligence". | VirusTotal API key |
| **AI Assist** | Local rules first, then asks **Anthropic (Claude)** for a short explanation, shown in a separate purple box labelled "AI suggestion (not a detection result)". | Anthropic API key |

The local rules are always the only source of the **score and risk level**. VirusTotal and the AI only *add* information; they can never change the score or the risk level.

### Step 1: get a key (both are optional)
- **VirusTotal**: create a free account at https://www.virustotal.com, open your profile and copy the **API key**. The free key is limited (about 4 requests per minute and 500 per day, for non-commercial use), so ThreatLens checks at most 3 links per message and runs at most 2 lookups at the same time.
- **Anthropic**: create an account at https://console.anthropic.com, add credit (the API is pay-as-you-go and is **not** included in a Claude.ai subscription) and create an **API key**. Each explanation is one short request; with the default small model it costs a fraction of a cent. Check the current prices on the Anthropic pricing page.

### Step 2: put the keys in `threatlens.properties`
1. Copy `threatlens.properties.example` and rename the copy to `threatlens.properties`.
2. Open it in a text editor and fill in the keys you have (no quotes needed, no spaces around `=`):
   ```
   virustotal.api.key=YOUR_VIRUSTOTAL_KEY
   ai.api.key=YOUR_ANTHROPIC_KEY
   ```
3. Save the file in the folder you start ThreatLens from, **or** in `<your home folder>/.threatlens/threatlens.properties` (on Windows: `C:\Users\<you>\.threatlens\threatlens.properties`; this is the best place if you use the installed `.exe`).
4. Start ThreatLens, open **Settings**, click **Reload configuration** and check the "Optional services" panel: each service shows **Configured** or **Not set**, and "Configuration read from" shows which file was used. If you edit the file later, just click **Reload configuration** again; no restart is needed.
5. Click the **Online API** or **AI Assist** card to select the mode.

Other settings in the same file (all optional):

| Property | Default | Meaning |
|---|---|---|
| `ai.model` | `claude-haiku-5-5` | Anthropic model ID (the current small, fast model). Any other valid model ID from the Anthropic documentation can be used. |
| `ai.endpoint` | `https://api.anthropic.com/v1/messages` | Anthropic Messages API URL |
| `virustotal.base.url` | `https://www.virustotal.com/api/v3` | VirusTotal API URL |

### Environment variables (instead of the file)
Environment variables win over the file: `THREATLENS_VIRUSTOTAL_API_KEY`, `THREATLENS_AI_API_KEY`, `THREATLENS_AI_MODEL`, `THREATLENS_VIRUSTOTAL_URL`, `THREATLENS_AI_ENDPOINT`. Lookup order for every value: environment variable, then the file (`-Dthreatlens.config=PATH`, then `./threatlens.properties`, then `~/.threatlens/threatlens.properties`), then the built-in default. Set a variable *before* starting ThreatLens; "Reload configuration" re-reads the variables the program was started with.

### Keys and Git
Keys are never in the source code, never shown in the interface and never written to the Activity Log or to error messages. `threatlens.properties` is listed in `.gitignore`, so it is not committed. Never put a real key in `threatlens.properties.example`, and never share the file.

### Privacy: what is sent to third parties
- **Rule-Based mode sends nothing.**
- **Online API mode** sends the URL (for a message: only the links found in it, never the message text) to VirusTotal. VirusTotal may keep and share submitted URLs with its community.
- **AI Assist mode** sends the full input text (URL or message, first 2000 characters) plus the local score, risk level and triggered rules to Anthropic.
- By default only **Medium and High** local results are sent. Low-risk inputs stay on your computer unless you switch on **Settings → "Send every input to Online API / AI"**.
- Do not use these modes with confidential messages or private links. Use Rule-Based mode for those.

### What happens when something is missing or fails
The application never crashes because of an optional service. The input is always analysed with the local rules first, and a short notice (visible in the results and details panel, and once in the Activity Log) explains what was skipped:

| Situation | Result |
|---|---|
| No key configured | "not configured" notice; local result only; nothing is sent |
| Invalid / rejected key | "rejected the API key" notice; local result kept |
| Unknown model ID (AI) | notice naming `ai.model`; local result kept |
| Rate limit / quota (HTTP 429) | "rate limited / quota exceeded" notice; try again later |
| No internet, service down, timeout | "could not be reached" / "did not answer" notice (the timeout is **Settings → Verification timeout**; one retry if "Retry" is on) |
| VirusTotal has no report for a URL | "no report yet (not the same as safe)" |
| Unexpected answer from a service | "unexpected format / response" notice |

## Analyses, history and the dashboard
- Every analysis (a CSV import, a single URL, a message) is a separate **batch** with its own id. Every result remembers the batch it belongs to.
- **Results** page = the **history**: all finished results of all analyses in this session (it is never cleared by a new analysis).
- **Dashboard** (Risk Distribution and the "analyzed" count) = the **current batch only**, i.e. the most recently started analysis.
- The Batch CSV table shows the file you just imported. Importing another file, even the same one, starts a new, independent batch.
- History is kept while the application is open; it is not saved to disk.

## URLs inside messages
When you analyse a message (Analyze page, or a `Message` row in a CSV), ThreatLens finds every link in it (`http://`, `https://` and `www.` links, up to 10 per message), removes sentence punctuation such as a final `.` `,` `?` or `)`, and judges each link with **the same URL rules** as the URL tab. A message is never rated lower than its worst link, so friendly text cannot hide a dangerous link, and the evidence is listed as "Link …: rule". A message without links is analysed exactly as before.

## Progress column
In the Batch CSV table the **Progress** bar and percentage show the row's **risk score (0–100)**, not how far the analysis has run. The **Status** column still says *Completed* when the work is done. Rows that have no score yet (waiting, analysing, Not Verified, Cancelled) show 0%. The live execution progress is still visible on the Dashboard (one bar per worker) and in the overall progress line on the Batch page.

## Run the concurrency tests (no JavaFX needed)
```
mvn -q compile test-compile
java -cp target/classes:target/test-classes threatlens.backend.ConcurrencyCheck
```
(on Windows use `;` instead of `:`). It benchmarks pool sizes 1/2/4/8/16, tests cancel, pause/resume and the shared state, and tests the API/AI code against a local mock server.

A second console test covers the refinements (independent batches, URLs in messages, same URL = same result, progress = score, concurrency, and API/AI configuration and errors against mock servers; no real key or quota is used):
```
java -cp target/classes:target/test-classes threatlens.backend.RefinementCheck
```

## Dataset
The teacher-provided dataset is included at `sample-data/project_test_dataset.csv`. Use **Batch CSV → Browse CSV file** to load it.
Expected columns include `input_type` and `content`; additional columns such as expected risk/category are retained in the CSV but are not required by the parser.

## Project structure
- `threatlens.ui`: JavaFX pages and shared UI state
- `threatlens.backend`: detection rules, CSV parser, analysis model, settings, the thread-pool analysis queue, shared stats/history, and the optional API/AI services
- `src/test/java`: `ConcurrencyCheck`, console tests and benchmark
- `src/main/resources/threatlens.css`: visual styling

## Important limitations
- **By default (Rule-Based mode) ThreatLens makes no network requests.** Its verdict comes from local rules only, so it cannot know whether a destination is currently malicious on the internet. A "Low" result is not a guarantee of safety, and an unverifiable input is shown as *Not Verified*, never as safe.
- **Online API and AI Assist do contact third-party services** (VirusTotal and Anthropic) when you select them *and* configured a key; see "Privacy" above. They add information only; the local score and risk level are never changed by them.
- A VirusTotal result of "no report" or "0 malicious" does not prove a URL is safe, and an AI explanation can be wrong. Treat both as hints.
- Free-tier limits and API costs (above) apply; the live services were not exercised with real keys by the author of this update (see the test notes delivered with it).
