package threatlens.ui;

import java.io.File;
import java.util.function.Consumer;
import java.util.function.Function;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import threatlens.backend.AnalysisItem;
import threatlens.backend.AnalysisItem.*;

/** Small factory helpers so the pages stay short and look consistent. */
final class Ui {
    private Ui() {}

    static Label label(String text, String... styles) {
        Label l = new Label(text);
        l.getStyleClass().addAll(styles);
        return l;
    }

    /** Label that wraps long text (used for notes, API answers and AI suggestions). */
    static Label note(String text, String... styles) {
        Label l = label(text, styles);
        l.setWrapText(true);
        return l;
    }

    static VBox heading(String title, String subtitle) {
        return new VBox(6, label(title, "h1"), label(subtitle, "muted"));
    }

    static Label badge(Risk risk) {
        if (risk == null) return label("—", "muted");
        return label((risk == Risk.NOT_VERIFIED ? "? " : "● ") + risk.label, "risk-badge", "risk-" + risk.name());
    }

    static ProgressBar meter(double percent) {
        ProgressBar bar = new ProgressBar(percent / 100.0);
        bar.getStyleClass().add("meter");
        bar.setMaxWidth(Double.MAX_VALUE);
        return bar;
    }

    static Button button(String text, String style, Runnable action) {
        Button b = new Button(text);
        b.getStyleClass().add(style);
        b.setOnAction(e -> action.run());
        return b;
    }

    static VBox panel(Node... children) {
        VBox box = new VBox(12, children);
        box.getStyleClass().add("panel");
        return box;
    }

    static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    static HBox row(Node... children) {
        HBox h = new HBox(10, children);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    static File openCsv(Node owner) {
        FileChooser fc = new FileChooser();
        fc.setTitle("Select a CSV file");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV files", "*.csv"));
        return fc.showOpenDialog(owner.getScene().getWindow());
    }

    static File saveCsv(Node owner, String name) {
        FileChooser fc = new FileChooser();
        fc.setInitialFileName(name);
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV files", "*.csv"));
        return fc.showSaveDialog(owner.getScene().getWindow());
    }

    /** Key under which every table keeps its "redraw" counter (see redraw). */
    private static final String REDRAW = "threatlens.redraw";

    /** The counter that tells the cells of one table to redraw themselves (stored in the table's own properties). */
    private static IntegerProperty redrawProperty(TableView<?> t) {
        return (IntegerProperty) t.getProperties().computeIfAbsent(REDRAW, k -> new SimpleIntegerProperty());
    }

    /**
     * Redraws the content of the existing cells WITHOUT recreating them. TableView.refresh() throws all cells away and builds
     * new ones; a Cancel button that is replaced between mouse-press and mouse-release never receives the click, and the
     * table is refreshed several times per second while workers run. Here the cells (and their buttons) stay the same.
     */
    static void redraw(TableView<?> t) {
        IntegerProperty p = redrawProperty(t);
        p.set(p.get() + 1);
    }

    private static TableColumn<AnalysisItem, AnalysisItem> col(TableView<AnalysisItem> table, String title, double width, Function<AnalysisItem, Node> cell) {
        TableColumn<AnalysisItem, AnalysisItem> c = new TableColumn<>(title);
        c.setPrefWidth(width);
        c.setSortable(false);
        c.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
        c.setCellFactory(x -> new TableCell<>() {
            private final InvalidationListener redrawListener = o -> render();
            { redrawProperty(table).addListener(new WeakInvalidationListener(redrawListener)); } // weak: recreated cells never leak
            private void render() {
                AnalysisItem item = getItem();
                setText(null);
                setGraphic(isEmpty() || item == null ? null : cell.apply(item));
            }
            @Override protected void updateItem(AnalysisItem item, boolean empty) {
                super.updateItem(item, empty);
                render();
            }
        });
        return c;
    }

    /** Table of inputs. {@code batch} adds the row number and progress columns. Call refresh() on it after item changes. */
    static TableView<AnalysisItem> table(boolean batch, Consumer<AnalysisItem> open) { return table(batch, open, null); }

    /** With {@code cancel} != null (batch table) every row gets its own Cancel button; it is enabled while the row is unfinished. */
    static TableView<AnalysisItem> table(boolean batch, Consumer<AnalysisItem> open, Consumer<AnalysisItem> cancel) {
        TableView<AnalysisItem> t = new TableView<>();
        t.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
        t.setPlaceholder(label("Nothing to display yet.", "muted"));
        t.setFixedCellSize(46);
        t.setMinHeight(300);
        if (batch) t.getColumns().add(col(t, "#", 40, i -> label(String.valueOf(t.getItems().indexOf(i) + 1), "muted")));
        t.getColumns().add(col(t, "TYPE", 90, i -> label(i.type.label, "type-chip")));
        t.getColumns().add(col(t, "INPUT", 320, i -> {
            VBox v = new VBox(2, label(i.content.isEmpty() ? "(empty)" : i.content));
            if (i.status == Status.ERROR) v.getChildren().add(label(i.error, "text-high", "small"));
            return v;
        }));
        t.getColumns().add(col(t, "STATUS", 100, i -> label(i.status.label)));
        if (batch) t.getColumns().add(col(t, "WORKER", 80, i -> {
            String w = i.workerLabel();   // real worker name (kept after the task finishes), "Queued", or "—"
            return w.startsWith("Worker-") ? label(w, "worker-chip") : label(w, "muted", "small");
        }));
        if (batch) t.getColumns().add(col(t, "PROGRESS", 130, i -> {
            int pct = i.scorePercent();   // the risk SCORE (0-100), not how far the analysis has run; Status still says Completed
            ProgressBar b = meter(pct);
            b.setPrefWidth(80);
            return row(b, label(pct + "%", "muted", "small"));
        }));
        t.getColumns().add(col(t, "RISK LEVEL", 120, i -> badge(i.risk)));
        t.getColumns().add(col(t, "SCORE", 70, i -> label(i.score == null ? "—" : String.valueOf(i.score))));
        if (cancel != null) {
            TableColumn<AnalysisItem, AnalysisItem> action = new TableColumn<>("ACTION");
            action.setPrefWidth(100);
            action.setSortable(false);
            action.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
            action.setCellFactory(x -> new TableCell<>() {
                // ONE Button per cell, created once and never replaced. The cell asks the table's current item (getItem) when it is
                // clicked, so the button always cancels exactly the task of its own row, whatever the table has refreshed since.
                private final Button cancelButton = button("Cancel", "btn-outline", () -> {});
                private final InvalidationListener redrawListener = o -> render();
                {
                    redrawProperty(t).addListener(new WeakInvalidationListener(redrawListener));
                    cancelButton.addEventFilter(MouseEvent.MOUSE_CLICKED, MouseEvent::consume); // do not also open the details drawer
                    cancelButton.setOnAction(e -> { AnalysisItem it = getItem(); if (it != null && !it.status.isFinal()) cancel.accept(it); });
                }
                private void render() {
                    AnalysisItem item = getItem();
                    setText(null);
                    if (isEmpty() || item == null) { setGraphic(null); return; }
                    boolean cancellable = !item.status.isFinal();       // Pending or Analyzing (also while the batch is paused)
                    cancelButton.setText(item.status == Status.CANCELLED ? "Cancelled" : "Cancel");
                    cancelButton.setDisable(!cancellable);              // Completed / Cancelled / Not Verified rows: visible but not clickable
                    setGraphic(cancelButton);
                }
                @Override protected void updateItem(AnalysisItem item, boolean empty) {
                    super.updateItem(item, empty);
                    render();
                }
            });
            t.getColumns().add(action);
        }
        t.setRowFactory(tv -> {
            TableRow<AnalysisItem> r = new TableRow<>();
            r.setOnMouseClicked(e -> { if (!r.isEmpty()) open.accept(r.getItem()); });
            return r;
        });
        return t;
    }

    /** Content of the right-hand "Analysis details" drawer. */
    static Node detail(AnalysisItem it, Runnable close) {
        VBox v = new VBox(14);
        v.setPadding(new Insets(24));
        v.getChildren().add(row(label("Analysis details", "h2"), spacer(), button("✕", "btn-ghost", close)));
        v.getChildren().addAll(badge(it.risk),
            row(label(it.score == null ? "—" : String.valueOf(it.score), "score-big"), label("/ 100", "muted")),
            label(it.status.label + " · " + it.type.label, "muted"),
            label("Original input", "form-label"), label(it.content.isEmpty() ? "(empty input)" : it.content, "input-box"));
        if (it.risk == Risk.NOT_VERIFIED)
            v.getChildren().add(label("Could not be verified. This item is NOT considered safe.\n" + (it.error == null ? "" : it.error), "warn-box"));
        v.getChildren().add(label("Triggered rules", "h3"));
        if (it.hits.isEmpty())
            v.getChildren().add(label(it.status == Status.COMPLETED ? "No configured risk indicators detected." : "No rule evidence available.", "muted", "small"));
        for (Hit h : it.hits) v.getChildren().add(row(label(h.name()), spacer(), label("+" + h.weight(), "text-medium")));
        if (it.externalInfo != null)
            v.getChildren().addAll(label("External threat intelligence (optional)", "h3"), label(it.externalInfo, "ext-box"));
        if (it.aiInsight != null)
            v.getChildren().addAll(label("AI suggestion (not a detection result)", "h3"), label(it.aiInsight, "ai-box"),
                label("Written by an AI service. It does not change the score or risk level above, which come from the local rules.", "muted", "small"));
        if (it.notice != null) v.getChildren().add(label(it.notice, "muted", "small"));
        v.getChildren().addAll(label("Detection source: " + it.source, "muted", "small"),
            label("Processed by: " + (it.handledBy == null ? "—" : it.handledBy + " (thread pool)"), "muted", "small"),
            label("Timestamp: " + (it.timestamp == null ? "—" : it.timestamp), "muted", "small"),
            label("Duration: " + (it.handledBy == null ? "—" : it.durationMs + " ms"), "muted", "small"));
        for (Node n : v.getChildren()) if (n instanceof Label l) { l.setWrapText(true); l.setMaxWidth(380); }
        ScrollPane sp = new ScrollPane(v);
        sp.setFitToWidth(true);
        return sp;
    }
}
