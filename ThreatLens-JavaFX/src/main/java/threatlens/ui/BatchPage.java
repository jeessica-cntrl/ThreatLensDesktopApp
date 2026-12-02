package threatlens.ui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.*;
import threatlens.backend.AnalysisItem;
import threatlens.backend.AnalysisItem.Status;
import threatlens.backend.CsvParserService;
import threatlens.backend.Settings;

final class BatchPage implements Page {
    private final AppState st;
    private final ObservableList<AnalysisItem> rows = FXCollections.observableArrayList();
    private final TableView<AnalysisItem> table;
    private final VBox root = new VBox(18), run = new VBox(12);
    private final Label error = Ui.label("", "text-high"), fileInfo = Ui.label("", "h3"), counts = Ui.label("", "muted", "small"), progressText = Ui.label("");
    private final Button start, pause, cancel, browse;
    private final Spinner<Integer> poolSpinner = new Spinner<>(1, Settings.MAX_POOL_SIZE, 4);
    private final ProgressBar overall = Ui.meter(0);
    private String fileName = "";
    private boolean batchCancelled; // "Cancel all" was used for the rows currently shown

    BatchPage(AppState st) {
        this.st = st;
        start = Ui.button("Start Analysis", "btn-primary", this::startOrResume);
        pause = Ui.button("Pause", "btn-outline", st::pause);
        cancel = Ui.button("Cancel all", "btn-outline", this::cancelAll);
        browse = Ui.button("Browse CSV file", "btn-primary", () -> {});
        table = Ui.table(true, i -> st.showDetail.accept(i), st::cancelItem); // every row has its own Cancel button
        poolSpinner.getValueFactory().setValue(st.settings.poolSize);
        poolSpinner.setEditable(true); poolSpinner.setPrefWidth(80);
        poolSpinner.valueProperty().addListener((o, a, b) -> { if (b != null) st.settings.poolSize = b; });
        table.setItems(rows);

        VBox drop = new VBox(8, Ui.label("⇪", "quick-icon", "text-primary"), Ui.label("Drop your CSV file here", "h3"),
            Ui.label("Columns: type (or input_type), content · URL and Message inputs", "muted"), browse,
            Ui.button("Download sample CSV", "btn-link", this::saveSample));
        drop.getStyleClass().add("drop-zone");
        drop.setAlignment(javafx.geometry.Pos.CENTER);
        browse.setOnAction(e -> { File f = Ui.openCsv(root); if (f != null) load(f); });
        drop.setOnDragOver(e -> { if (e.getDragboard().hasFiles()) e.acceptTransferModes(TransferMode.COPY); e.consume(); });
        drop.setOnDragDropped(e -> {
            if (e.getDragboard().hasFiles()) load(e.getDragboard().getFiles().get(0));
            e.setDropCompleted(true); e.consume();
        });

        run.getChildren().addAll(Ui.row(new VBox(2, fileInfo, counts), Ui.spacer(), Ui.label("Worker threads", "muted", "small"), poolSpinner, start, pause, cancel),
            progressText, overall);
        run.getStyleClass().add("panel");
        run.setVisible(false); run.setManaged(false);
        root.getChildren().addAll(Ui.heading("Batch CSV", "Process multiple inputs in parallel on a pool of worker threads."), Ui.panel(drop, error), run, Ui.panel(table));
        refresh();
    }

    private void load(File f) {
        if (st.running.get()) { error.setText("Finish or cancel the current analysis first."); return; }
        try {
            var parsed = CsvParserService.parseFile(f.toPath());
            rows.setAll(parsed);
            batchCancelled = false; // a newly imported CSV is a new, independent batch
            fileName = f.getName();
            error.setText("");
            long bad = parsed.stream().filter(i -> i.status == Status.ERROR).count();
            st.log("INFO", "CSV imported", fileName + " · " + parsed.size() + " rows");
            if (bad > 0) st.log("ERROR", "Invalid CSV rows", bad + " rows marked Not Verified");
        } catch (IOException e) {
            error.setText(e.getMessage());
            st.log("ERROR", "CSV import failed", e.getMessage());
        }
        refresh();
    }

    private void saveSample() {
        File f = Ui.saveCsv(root, "threatlens-sample.csv");
        if (f == null) return;
        try { Files.writeString(f.toPath(), CsvParserService.SAMPLE); }
        catch (IOException e) { error.setText("Could not save the sample file: " + e.getMessage()); }
    }

    private void startOrResume() {
        if (st.paused.get()) st.resume(); else { batchCancelled = false; st.start(new ArrayList<>(rows)); }
    }

    private void cancelAll() {
        if (!st.running.get()) return;
        batchCancelled = true;
        st.cancel();
    }

    @Override public Node view() { return root; }

    @Override public void refresh() {
        boolean has = !rows.isEmpty(), running = st.running.get(), paused = st.paused.get();
        run.setVisible(has); run.setManaged(has);
        long done = rows.stream().filter(i -> i.status.isFinal()).count(), valid = rows.stream().filter(i -> i.status != Status.ERROR).count();
        int pct = rows.isEmpty() ? 0 : (int) Math.round(done * 100.0 / rows.size());
        fileInfo.setText(fileName.isEmpty() ? "Current analysis" : fileName);
        counts.setText(rows.size() + " rows · " + valid + " valid · " + (rows.size() - valid) + " invalid");
        String eta = "";
        if (running) {
            double avg = st.stats.avgMs();   // measured average time per input, so the estimate is real, not invented
            long ms = (long) ((rows.size() - done) * avg / Math.max(1, st.poolInUse));
            eta = " · " + st.stats.activeWorkers() + "/" + st.poolInUse + " workers busy · ETA: " + (avg == 0 ? "calculating…" : ms < 1000 ? "<1s" : "~" + Math.round(ms / 1000.0) + "s");
        }
        long completed = rows.stream().filter(i -> i.status == Status.COMPLETED).count(), cancelledRows = rows.stream().filter(i -> i.status == Status.CANCELLED).count();
        boolean cancelledBatch = batchCancelled && cancelledRows > 0;
        if (cancelledBatch) {   // never show a cancelled batch as a finished one
            pct = (int) Math.round(completed * 100.0 / rows.size());
            progressText.setText("Batch cancelled · " + completed + " completed (kept) · " + cancelledRows + " cancelled" + (rows.size() - completed - cancelledRows > 0 ? " · " + (rows.size() - completed - cancelledRows) + " not verified" : ""));
        } else progressText.setText(done + " / " + rows.size() + " processed · " + pct + "%" + (paused ? " · Paused" : "") + eta);
        if (poolSpinner.getValue() != st.settings.poolSize) poolSpinner.getValueFactory().setValue(st.settings.poolSize);
        poolSpinner.setDisable(running);
        overall.setProgress(pct / 100.0);
        start.setText(paused ? "Resume" : "Start Analysis");
        start.setDisable((!paused && running) || rows.stream().noneMatch(i -> i.status == Status.PENDING));
        pause.setDisable(!running || paused); cancel.setDisable(!running);
        browse.setDisable(running);
        Ui.redraw(table); // redraws the cells in place (table.refresh() would recreate them, and with them the row Cancel buttons)
    }
}
