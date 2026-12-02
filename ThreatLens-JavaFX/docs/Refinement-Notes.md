# Refinement notes (history/batches, URLs in messages, progress = score, API/AI)

## Modified classes
`backend`: `AnalysisItem` (+`batchId`, `links`, `scorePercent()`), `DetectionService` (links in messages, `scoreUrl`), `UrlExtractor` (stray `%`), `EnrichmentService` (links lookup, safety net), `ThreatIntelClient` (request building inside try), `AiClient` (`max_tokens` 1024, 404 model message, key redaction), `ApiConfig` (quotes around keys), `ResultStore` (now actually used; it already existed but did not compile and was not connected).
`ui`: `AppState`, `DashboardPage`, `ResultsPage`, `Ui` (Progress column), `SettingsPage` (privacy sentence only).
New: `src/test/java/threatlens/backend/RefinementCheck.java`, this file. Updated: `README.md`, `threatlens.properties.example`.

## Root causes
1. **Batches mixed**: one list (`AppState.results`) served as history *and* as "current results"; Dashboard and Results both counted all of it, and nothing identified which analysis a result belonged to. A half-finished fix (`ResultStore`) was in the supplied source but referenced a missing `AnalysisItem.batchId` (compile error) and was not used anywhere.
2. **URLs in messages**: messages were only checked with the text rules (plus one IP-link regex); the URL rules never ran on links inside a message. `UrlExtractor` existed but was not called.
3. **Progress**: the column displayed `item.progress`, which `complete()` sets to 100.
4. **Smaller defects found in the API layer**: a malformed VirusTotal URL/key threw outside the try block and turned the whole item into an error instead of keeping the local result; `max_tokens` 300 can be used up by Haiku 5.5's adaptive thinking before any text is produced; an unknown model gave a raw HTTP 404.

## Fixes
1. `ResultStore` (history, thread-safe) + `batchId` on every item. `AppState.start()` calls `beginBatch()`; Dashboard shows `currentBatch()`, Results shows `history()`. Nothing is deleted or cleared.
2. `DetectionService.evaluateLocal` extracts links from MESSAGE items, scores each with the same URL rules (`scoreUrl`), lists them as "Link …: rule" and sets score = max(text score, worst link score). No links → identical to before.
3. `Ui` Progress column uses `AnalysisItem.scorePercent()`.
4. See classes above.
