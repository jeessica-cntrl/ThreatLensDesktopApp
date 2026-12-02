# ThreatLens Sprint N°02 — Multithreading guide

Written so you can explain every part to your professor. File names are in `src/main/java/threatlens/…`.

## 1. Requirement checklist (Sprint 2 PDF)

| # | Requirement | Status | Where |
|---|---|---|---|
| 1 | Use `ExecutorService` / `ThreadPoolExecutor` to manage multiple threads | Done | `backend/AnalysisQueue.java` (`ThreadPoolExecutor`, fixed pool of N workers, `LinkedBlockingQueue`) |
| 2 | Thread safety and shared resources (history logs, atomic counters) | Done | `AnalysisStats` (atomics), `HistoryLog` (`ReentrantReadWriteLock`), `AnalysisItem` (`synchronized` state changes), `EnrichmentService` (`Semaphore`) |
| 3 | Test with different numbers of inputs and pool configurations | Done | `src/test/java/threatlens/backend/ConcurrencyCheck.java` + pool-size spinner in the UI |
| 4 | Debug concurrency and performance issues | Done, see section 6 | race-condition demo in `ConcurrencyCheck`, hazards list below |
| 5 | UI: real-time progress per URL/message, non-blocking cancellation, still user-friendly | Done | Batch page (per-row progress, worker name, per-row Cancel), Dashboard (one row per worker), Analyze page (Cancel) |
| 6 | Project report | **You must write it** (the report-guidelines file was not provided). Sections 2–7 below are written to be reused. |

Extra items from your brief: Sprint 1 architecture/look preserved; local rule-based detection unchanged and still the default (works offline); optional external API and optional AI, clearly separated from the rules, never hardcoded keys, no crash when unavailable.

## 2. The big picture

```
JavaFX Application Thread          Thread pool (Worker-1 … Worker-N)           Shared, thread-safe state
 ─────────────────────────         ──────────────────────────────────          ─────────────────────────
 draws the UI only            ──►  producer: submit one task per input         AnalysisStats  (atomics)
 Start / Cancel / Pause            LinkedBlockingQueue holds waiting tasks     HistoryLog     (ReadWriteLock)
        ▲                          each worker: take task → run rules          AnalysisItem   (synchronized)
        │ Platform.runLater        → optional API/AI (Semaphore)               pause flag     (wait/notifyAll)
        └──────────────────────────  → report back
```

- **Producer / consumer.** `AnalysisQueue.start()` is the producer: it submits one task per input. The pool's `LinkedBlockingQueue` is the buffer. The N worker threads are the consumers: each takes the next task when it is free. That is why 100 inputs with 4 workers means 4 run at once and 96 wait their turn.
- **Independent tasks.** Analysing one URL never needs the result of another, so tasks can run in parallel safely. Results are identical for every pool size (tested).
- **The UI thread never analyses.** It only starts the queue and draws. Workers never touch JavaFX controls.

## 3. Concept → where it is used → why

| Concept (course) | Where | Why it is needed here |
|---|---|---|
| `Thread` / `Runnable` | `AnalysisQueue.start()` thread factory creates named daemon threads `Worker-N`; each task is a `Runnable` (`process(item)`) | Named threads let the UI show which worker handles which input |
| `ExecutorService` / `ThreadPoolExecutor` | `AnalysisQueue` | Reuses N threads instead of creating a thread per input; pool size is a setting |
| `BlockingQueue` | `LinkedBlockingQueue` passed to the executor | Waiting tasks queue up; idle workers block until a task arrives |
| `Future.cancel(true)` + interrupt | `AnalysisQueue.cancelItem` | Cancel one input: removes it from the queue, or interrupts the worker running it |
| `synchronized` | `AnalysisItem.begin/complete/cancel/setLocalResult/markNotVerified` | The UI thread (cancel) and a worker (complete) can finish the same item at the same moment; exactly one wins and a cancelled item can never turn back into "Completed" |
| `wait()` / `notifyAll()` | `AnalysisQueue.awaitResume()` / `resume()` | Pause: workers sleep on `pauseLock.wait()` without burning CPU; Resume wakes them all |
| Atomic variables | `AnalysisStats` (`AtomicInteger`, `LongAdder`, `accumulateAndGet(Math::max)` for the peak) | Many workers update counters at once; `count++` on a plain int loses updates (demo in section 6) |
| `ReentrantReadWriteLock` | `HistoryLog` | Workers write history entries (exclusive), the UI reads them (shared). Readers don't block each other |
| `Semaphore` | `EnrichmentService.callPermits` (2 permits) | Free API plans are rate-limited: with 16 workers, still only 2 calls in flight; the rest wait or skip politely |
| `ConcurrentHashMap` | `AnalysisQueue.futures`, `counted` | Workers and UI both look items up |
| `volatile` | `Settings`, `AnalysisItem` fields, `cancelled`/`paused` flags | UI writes, workers read (and vice versa): changes must be visible across threads |
| `Platform.runLater` | `AppState.start`, `progressTick` | The only way worker threads influence the UI. Progress events are coalesced to about one UI refresh per 150 ms so the UI never floods |

Not used on purpose: `ReentrantLock` with `Condition` (the pause uses `wait/notify`, which is enough and simpler to explain), and no extra frameworks.

## 4. Life of one input (what to say in the demo)

1. User clicks **Start Analysis**. `AppState.start()` builds an `AnalysisQueue` with the chosen pool size and calls `start()`.
2. `start()` creates the `ThreadPoolExecutor` and submits one task per input; each submit returns a `Future` that is kept for cancellation.
3. A free worker runs `process(item)`: `item.begin()` (synchronized, fails if the item was cancelled while waiting) → the existing rule checks (`DetectionService.evaluateLocal`, same rules as Sprint 1), reporting real progress after each rule → optional API/AI step → `item.complete()`.
4. Every state change calls back into `AppState` via `Platform.runLater`; the table, the dashboard and the stats redraw on the JavaFX thread.
5. In `finally`, `markDone` accounts for the item exactly once (even if both a worker and the UI thread tried): updates `AnalysisStats`, appends to `HistoryLog`, and when the remaining counter reaches 0 the run finishes (`onDone` runs once).

**Cancel one input** (UI thread): `item.cancel()` (synchronized) → `future.cancel(true)` → UI update. It only sets flags and interrupts, so it returns immediately. A sleeping or HTTP-blocked worker gets an `InterruptedException` and stops.

## 5. Optional API and AI

- Local rule-based analysis always runs first and alone decides score and risk. It needs no internet.
- `Online API` (VirusTotal v3 URL lookup) and `AI Assist` (Anthropic Messages API) run after the local rules, on the same worker thread, and only add text: `externalInfo` (teal box) and `aiInsight` (purple box labelled "AI suggestion (not a detection result)").
- Keys come from environment variables or `threatlens.properties` (git-ignored, template provided). `Settings → Reload configuration` re-reads them. Keys are never shown or logged.
- No key / no internet / bad key / timeout / quota: the input is still `Completed` with its local result and a notice such as "VirusTotal could not be reached… The local analysis result is still valid."
- Privacy: only Medium/High inputs are sent unless "Send every input" is enabled; the Settings page says what leaves the computer.
- AI text is shown as plain text; the prompt marks the input as untrusted data so it is not treated as instructions.
- Honest limit: the API and AI code was tested against a **mock HTTP server** (same URL paths, headers, JSON shapes as the real services), not against live VirusTotal or Anthropic, because that needs your keys. Try it once with your own key before the presentation. If the AI model name in `ai.model` is not available to your account, change it in the properties file.

## 6. Testing and debugging (material for report items 3 and 4)

Run `java -cp target/classes:target/test-classes threatlens.backend.ConcurrencyCheck`.

**Pool-size experiment**: 120 mixed inputs, 10 ms simulated delay per rule check (measured on the build machine; yours will differ):

| Pool size | Time (ms) | Speed-up |
|---|---|---|
| 1 (= Sprint 1 behaviour) | 5635 | 1.00× |
| 2 | 2823 | 2.00× |
| 4 | 1445 | 3.90× |
| 8 | 768 | 7.34× |
| 16 | 430 | 13.10× |

Speed-up is almost linear because the simulated work is waiting (like network latency), not CPU. The real local rules take microseconds, so with delay 0 the pool gives no visible gain; the gain is real when inputs involve API/AI calls. Say this openly; it is a good point to make in the report (I/O-bound vs CPU-bound, Amdahl's law, diminishing returns beyond the number of CPU cores for CPU-bound work).

**Other checks (all pass, repeated 5 times with no flakiness)**: every input reaches a final state; counters add up and `onDone` runs exactly once; never more workers than the pool size; results identical for every pool size; cancel-all, cancel of queued and of running inputs; pause really stops progress and resume finishes; 8 threads hammering the shared history; Semaphore keeps simultaneous API calls ≤ 2 with 8 workers; API/AI failure modes (no key, wrong key, server down) leave the local result intact.

**Race condition demo** (check 7): 8 threads × 200,000 increments. A plain `int` ended at 1,246,604 instead of 1,600,000 (353,396 lost updates); `AtomicInteger` gave exactly 1,600,000. This is why `AnalysisStats` uses atomics.

**Concurrency hazards found and how each is handled** (document these as the "debugging" part; add anything you observe yourself in the UI):
1. *Cancel vs complete race*: UI cancels an item while a worker completes it → `synchronized` state transitions, "first one wins".
2. *Batch that never finishes*: a cancelled item must still be counted, exactly once, or the remaining counter never reaches 0 → `markDone` with a `counted` set.
3. *Lost wake-up / stuck pause*: cancel while paused → `cancelled` flag + `notifyAll` in `cancel()`, plus the interrupt.
4. *UI flooding*: N workers each reporting progress many times per second could queue thousands of redraws on the JavaFX thread → progress coalescing (about one refresh per 150 ms).
5. *Cancel button missing clicks*: table cells were rebuilt on every refresh → the Cancel button is created once per cell.
6. *Stale interrupts hitting the wrong task*: using `Future.cancel(true)` (not `Thread.interrupt()` on a pooled thread) so an interrupt only reaches the task it was meant for.
7. *A bug inside one task killing a worker*: `catch (Throwable)` marks that input `Error` and the pool carries on.

## 7. Demo script (5 minutes)

1. Settings → Concurrency: set **Test delay** to 200 ms, pool size 1. Batch CSV → load `sample-data/project_test_dataset.csv` → Start. Note the time (sequential, like Sprint 1).
2. Same file, pool size 4 (Spinner on the Batch page) → Start. Show four workers busy on the Dashboard ("Parallel Processing Monitor"), each row with its own progress and the `Worker-N` chip, and the faster total time.
3. Start again and click **Cancel** on a single row, then **Cancel all**: the window stays responsive.
4. Pause / Resume.
5. Open the Dashboard statistics and "Recent worker activity" (the `HistoryLog`).
6. Settings → Online API without a key: analyse something anyway → works, notice explains; then (with your key) show the teal "External threat intelligence" box, and AI Assist's purple "AI suggestion" box.
7. Run `ConcurrencyCheck` in a terminal for the benchmark table and the race demo.

## 8. Questions your professor may ask

- *Why a thread pool and not a new Thread per input?* Thread creation is expensive and unbounded; a pool bounds resources and reuses threads.
- *Why fixed pool size?* Predictable resource use; the user chooses it, 1–16.
- *Where can a deadlock occur?* Locks are never nested: `pauseLock`, item monitors and the history lock are each held briefly and never while acquiring another. The Semaphore permit is always released in `finally`.
- *Why `volatile` and also `synchronized`?* `volatile` gives visibility of single fields; `synchronized` makes multi-field changes (status + progress + worker) atomic.
- *Why is the UI updated with `Platform.runLater`?* JavaFX controls are not thread-safe and may only be touched on the Application Thread.
- *What would not scale?* The unbounded task queue (fine for batch files, but a huge CSV queues every item up front) and the linear `ResultStore.forBatch()` filter on the UI thread (fine for thousands of results).

## 9. Known limits

- The JavaFX interface changes could not be compiled or run in the environment where they were written (no JavaFX there). The backend and all concurrency logic were compiled and tested. Run `mvn clean javafx:run` once and report any compile error; the UI edits stay close to the Sprint 1 style; the only JavaFX classes newly used are `PauseTransition` and `MouseEvent`.
- Live VirusTotal/AI calls are untested (see section 5).
