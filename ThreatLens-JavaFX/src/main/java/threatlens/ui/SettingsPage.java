package threatlens.ui;

import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import threatlens.backend.ApiConfig;
import threatlens.backend.EnrichmentService;
import threatlens.backend.Settings;
import threatlens.backend.Settings.Mode;

final class SettingsPage implements Page {
    private final AppState st;
    private final VBox root = new VBox(18);

    SettingsPage(AppState st) { this.st = st; refresh(); }

    @Override public Node view() { return root; }

    @Override public void refresh() {
        root.getChildren().clear();
        root.getChildren().addAll(Ui.heading("Settings", "Manage the detection engine."), Ui.label("Detection mode", "h2"), modes());
        Mode mode = st.settings.mode;
        if (mode != Mode.RULE_BASED) {
            boolean ready = st.services.isReady(mode);
            root.getChildren().add(Ui.note(ready
                ? mode.label + " is configured. The local rules always run first and give the risk level; " + (mode == Mode.ONLINE_API
                    ? "the URL (or the links found in a message) is also sent to VirusTotal, a third-party service, which adds extra information." : "the input text is also sent to the AI service (Anthropic), a third party, which adds a clearly labelled explanation.")
                    + " Only Medium and High results are sent unless \"Send every input\" is on. Choose Rule-Based for confidential data."
                : mode.label + " is not configured (no API key). Inputs are still analysed with the local rules; nothing is sent anywhere. See the README to add a key.", "warn-box"));
        }
        root.getChildren().addAll(concurrency(), processing(), services());
    }

    private Node modes() {
        HBox box = new HBox(12);
        String[] info = {"Local indicators and transparent scoring", "External security intelligence (optional)", "Optional AI explanation"};
        for (Mode m : Mode.values()) {
            boolean ready = st.services.isReady(m);
            String state = m == Mode.RULE_BASED ? "Available · works offline" : ready ? "Configured" : "Not configured";
            VBox card = new VBox(8, Ui.label(m.label + " Detection", "h3"), Ui.label(info[m.ordinal()], "muted", "small"), Ui.label(state, ready ? "text-safe" : "muted", "small"));
            card.getStyleClass().addAll("panel", "mode-option");
            if (st.settings.mode == m) card.getStyleClass().add("mode-selected");
            card.setOnMouseClicked(e -> {
                if (st.running.get()) return;
                st.settings.mode = m; st.log("INFO", "Detection mode changed", m.label); refresh();
            });
            HBox.setHgrow(card, Priority.ALWAYS); card.setMaxWidth(Double.MAX_VALUE);
            box.getChildren().add(card);
        }
        return box;
    }

    /** Thread pool settings: used when the next analysis starts. */
    private Node concurrency() {
        Spinner<Integer> pool = new Spinner<>(1, Settings.MAX_POOL_SIZE, st.settings.poolSize);
        pool.setEditable(true);
        pool.setDisable(st.running.get());
        pool.valueProperty().addListener((o, a, b) -> { if (b != null) st.settings.poolSize = b; });
        Spinner<Integer> delay = new Spinner<>(0, 2000, st.settings.demoDelayMs, 50);
        delay.setEditable(true);
        delay.setDisable(st.running.get());
        delay.valueProperty().addListener((o, a, b) -> { if (b != null) st.settings.demoDelayMs = b; });
        return Ui.panel(Ui.label("Concurrency", "h2"),
            Ui.row(new VBox(2, Ui.label("Worker threads (thread pool size)"), Ui.label("Inputs are analysed in parallel by this many threads · applies to the next analysis", "muted", "small")), Ui.spacer(), pool),
            Ui.row(new VBox(2, Ui.label("Test delay per rule check (ms)"), Ui.label("Testing aid only: slows every rule check so progress and parallelism are easy to watch. Keep 0 for normal use.", "muted", "small")), Ui.spacer(), delay));
    }

    private Node processing() {
        Spinner<Integer> timeout = new Spinner<>(100, 30000, st.settings.timeoutMs, 100);
        timeout.setEditable(true);
        timeout.valueProperty().addListener((o, a, b) -> { if (b != null) st.settings.timeoutMs = b; });
        CheckBox retry = new CheckBox();
        retry.setSelected(st.settings.retry);
        retry.setOnAction(e -> st.settings.retry = retry.isSelected());
        CheckBox everything = new CheckBox();
        everything.setSelected(st.settings.externalForAll);
        everything.setOnAction(e -> st.settings.externalForAll = everything.isSelected());
        return Ui.panel(Ui.label("Processing preferences", "h2"),
            Ui.row(Ui.label("Verification timeout (ms)"), Ui.spacer(), timeout),
            Ui.row(new VBox(2, Ui.label("Retry unavailable requests"), Ui.label("Retries a failed Online API / AI call once", "muted", "small")), Ui.spacer(), retry),
            Ui.row(new VBox(2, Ui.label("Send every input to Online API / AI"), Ui.label("Off (default): only Medium and High results are sent, which saves quota and limits what leaves your computer", "muted", "small")), Ui.spacer(), everything),
            Ui.row(Ui.label("Appearance"), Ui.spacer(), Ui.label("Dark · Desktop", "muted")));
    }

    /** Shows WHERE the optional services are configured (never the keys themselves) and lets the user re-read the configuration. */
    private Node services() {
        ApiConfig.Snapshot c = st.services.config().get();
        Button reload = Ui.button("Reload configuration", "btn-outline", () -> { st.services.config().reload(); st.log("INFO", "Configuration reloaded", "Optional services re-checked"); refresh(); });
        return Ui.panel(Ui.label("Optional services (API and AI)", "h2"),
            Ui.note("Both are optional. ThreatLens works fully offline with the local rules. Keys are never stored in the code: put them in environment variables or in threatlens.properties (see README).", "muted", "small"),
            Ui.row(Ui.label("VirusTotal API key (Online API)"), Ui.spacer(), Ui.label(c.threatIntelConfigured() ? "Configured" : "Not set", c.threatIntelConfigured() ? "text-safe" : "muted")),
            Ui.row(Ui.label("AI API key"), Ui.spacer(), Ui.label(c.aiConfigured() ? "Configured" : "Not set", c.aiConfigured() ? "text-safe" : "muted")),
            Ui.row(Ui.label("AI model"), Ui.spacer(), Ui.label(c.aiModel(), "muted")),
            Ui.row(Ui.label("Configuration read from"), Ui.spacer(), Ui.note(c.loadedFrom(), "muted", "small")),
            Ui.row(Ui.label("Simultaneous external calls (Semaphore)"), Ui.spacer(), Ui.label("max " + EnrichmentService.MAX_CONCURRENT_CALLS, "muted")),
            Ui.row(reload));
    }
}
