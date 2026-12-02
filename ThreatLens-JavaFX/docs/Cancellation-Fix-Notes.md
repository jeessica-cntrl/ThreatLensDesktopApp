# Cancellation fix (Cancel all + row Cancel buttons)

Modified: `AnalysisQueue`, `EnrichmentService` (backend); `Ui`, `AppState`, `BatchPage` (UI). New test: `CancellationCheck`.

- **Row Cancel buttons**: `TableView.refresh()` recreates every cell, so the Cancel button was replaced several times per second and
  clicks (press + release) were lost. The table now redraws its cells in place (`Ui.redraw`); each Action cell keeps ONE button and
  cancels `getItem()` of its own row. The button stays visible on every row; it is disabled once the row is Completed / Cancelled /
  Not Verified. A row can also be cancelled before the analysis starts (it is then skipped).
- **Cancel all**: a cancelled batch is reported as cancelled (Batch page text, Activity log), is never "Paused", cannot be resumed.
  Completed results are kept. `AnalysisQueue` refuses items of another batch and never completes an item after Cancel all was requested;
  late API/AI answers are no longer attached to cancelled items.

Run the backend tests (no JavaFX needed):
    javac -d target/check $(find src/main/java/threatlens/backend src/test -name '*.java')
    java -cp target/check threatlens.backend.CancellationCheck

## Round 2: worker display, terminal cancellation, history

- **Worker column** reads `AnalysisItem.workerLabel()`: the worker that handled the row (`handledBy`, kept after completion / cancellation),
  `Queued` while waiting in the pool, `—` if it never reached a worker. (`worker` is reset to 0 when a row finishes, which is why finished rows
  used to show nothing.)
- **Cancellation is terminal**: `cancel()` drops any partial result; `setLocalResult / complete / setProgress / setEnrichment / setNotice /
  markNotVerified` are synchronized and refuse to run on a finished or cancelled item. Late worker, API or AI results are ignored.
- **History**: `ResultStore.add` refuses Cancelled items, so Results, the risk chart and the "analyzed" count only contain real results.
  Cancellations remain visible in the Batch table, the Activity log and the worker history ("Cancelled", no risk).
