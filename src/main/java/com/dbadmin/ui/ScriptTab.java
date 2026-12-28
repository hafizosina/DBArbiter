package com.dbadmin.ui;

import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.StatementResult;
import com.dbadmin.service.AppLog;
import com.dbadmin.service.AutoSaves;
import com.dbadmin.service.DatabaseSession;
import com.dbadmin.service.ScriptBindings;
import com.dbadmin.service.ScriptFolder;
import com.dbadmin.service.SqlErrorSpot;
import com.dbadmin.service.SqlSplitter;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Orientation;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Separator;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToolBar;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.stage.Window;
import javafx.util.Duration;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * A SQL editor bound to a connection, with results and messages below. A new script saves itself ({@link AutoSaves})
 * a moment after each change, until the user saves it under a name; from then on it is only saved when asked.
 */
class ScriptTab extends Tab implements UnsavedWork {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ScriptBindings bindings;
    /** Id of the connection this script was saved for; null for a script never saved from here. */
    private String boundId;
    private final Label bindingWarning = new Label();
    private final ComboBox<ConnectionConfig> connection = new ComboBox<>();
    private Timeline flash;
    /** The same editor and runner as a table's query box; this tab adds saving and results tabs. */
    private final SqlEditor editor;
    private final ScriptRunner runner;
    private final CodeArea messages = new CodeArea();
    private final TabPane results = new TabPane();
    private final Tab messagesTab = new Tab("Messages", new VirtualizedScrollPane<>(messages));
    private final Button runButton = new Button("▶ Run");
    private final Button runAllButton = new Button("▶▶ Run All");
    private final Button stopButton = new Button("■ Stop");
    private final Button formatButton = new Button("Format");

    private final String untitledName;
    /** Null for a new script with nothing in it yet; in the auto-save folder until saved under a name. */
    private Path file;
    private final AutoSaves autoSaves;
    private final PauseTransition autoSaveSoon = new PauseTransition(Duration.seconds(1));
    private boolean autoSaveFailed;
    private boolean dirty;

    ScriptTab(String untitledName, Path file, String content,
              ObservableList<ConnectionConfig> connections, ConnectionConfig initial,
              SessionProvider sessions, SqlCompleter completer, ScriptBindings bindings,
              AutoSaves autoSaves) {
        this.untitledName = untitledName;
        this.file = file;
        this.autoSaves = autoSaves;
        setGraphic(TabBadge.of(TabBadge.Kind.SCRIPT));
        this.editor = new SqlEditor(completer, sessions, connection::getValue, this::runStatement);
        this.runner = new ScriptRunner(sessions, completer);
        runner.describedAs(() -> "Script " + displayName() + (connection.getValue() == null ? "" : " · " + connection.getValue().getName()));
        this.bindings = bindings;
        this.boundId = isAutoSaved() ? null : bindings.connectionFor(file);

        connection.setItems(connections);
        connection.setValue(initial);
        connection.setPromptText("Select connection");
        connection.setCellFactory(lv -> new ConnectionCell());
        connection.setButtonCell(new ConnectionCell());
        // keep the selection pointing at the current object when a connection is edited or deleted
        connections.addListener((ListChangeListener<ConnectionConfig>) change -> {
            ConnectionConfig current = connection.getValue();
            if (current == null) return;
            connection.setValue(connections.stream()
                    .filter(c -> c.getId().equals(current.getId())).findFirst().orElse(null));
            updateBindingWarning(); // a rename changes the text
            updateTitle();
        });

        runButton.setTooltip(new Tooltip("Run the statement at the cursor, or the selection (Ctrl+Enter)"));
        runButton.setOnAction(e -> runStatement());
        runButton.disableProperty().bind(runner.runningProperty());
        runAllButton.setTooltip(new Tooltip("Run the whole script, or the selection"));
        runAllButton.setOnAction(e -> run());
        runAllButton.disableProperty().bind(runner.runningProperty());
        formatButton.setTooltip(new Tooltip("Lay out the statement at the cursor, or the selection (Ctrl+Shift+F)"));
        formatButton.setOnAction(e -> {
            editor.formatSql();
            editor.focusEditor();
        });
        stopButton.setOnAction(e -> stop());
        stopButton.disableProperty().bind(runner.runningProperty().not());
        Label mode = new Label();
        connection.valueProperty().addListener((o, a, c) -> {
            showMode(mode, c);
            if (isAutoSaved() && file != null && c != null) autoSaves.bind(file, c.getId()); // goes with its connection
            updateBindingWarning();
            updateTitle();
            editor.connectionChanged();
        });
        showMode(mode, initial);
        ToolBar bar = new ToolBar(runButton, runAllButton, stopButton, new Separator(Orientation.VERTICAL),
                formatButton, new Separator(Orientation.VERTICAL),
                new Label("Connection:"), connection, mode, bindingWarning,
                new Separator(Orientation.VERTICAL), DataView.valuePanelToggle());
        bindingWarning.getStyleClass().add("binding-warning");
        updateBindingWarning();

        editor.setText(content);
        editor.area().textProperty().addListener((o, a, b) -> {
            setDirty(true);
            if (isAutoSaved()) autoSaveSoon.playFromStart();
        });
        autoSaveSoon.setOnFinished(e -> autoSave());
        if (file == null && !content.isBlank()) { // e.g. a generated script
            dirty = true;
            autoSaveSoon.play();
        }
        setOnSelectionChanged(e -> editor.hidePopup());

        messages.setEditable(false);
        messages.getStyleClass().addAll("sql-editor", "sql-messages");
        MenuItem copy = new MenuItem("Copy");
        copy.setOnAction(e -> messages.copy());
        MenuItem selectAll = new MenuItem("Select All");
        selectAll.setOnAction(e -> messages.selectAll());
        messages.setContextMenu(new ContextMenu(copy, selectAll));
        messagesTab.setClosable(false);
        results.getTabs().add(messagesTab);
        results.getStyleClass().add("sub-tabs");

        SplitPane split = new SplitPane(editor, results);
        split.setOrientation(Orientation.VERTICAL);
        split.setDividerPositions(0.55);

        BorderPane pane = new BorderPane(split);
        pane.setTop(bar);
        // find/replace also from the results area (a value panel or diff has its own)
        pane.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (!FindBar.isInOwnFind(e) && editor.handleFindKeys(e)) e.consume();
        });
        setContent(pane);

        setOnCloseRequest(e -> {
            if (!confirmClose()) e.consume();
        });
        setOnClosed(e -> {
            stop();
            autoSaveSoon.stop();
            // while open it was kept even over the limit
            if (isAutoSaved()) autoSaves.prune(connectionId());
        });
        updateTitle();
    }

    // ---- connection binding ----------------------------------------------

    private boolean isOnOtherConnection() {
        ConnectionConfig c = connection.getValue();
        return boundId != null && (c == null || !boundId.equals(c.getId()));
    }

    private String boundName() {
        return connection.getItems().stream()
                .filter(c -> c.getId().equals(boundId))
                .map(c -> "\"" + c.getName() + "\"")
                .findFirst().orElse("a deleted connection");
    }

    private void updateBindingWarning() {
        bindingWarning.setText(isOnOtherConnection() ? "⚠ saved for " + boundName() : "");
    }

    /** Asks before running a script on a connection other than the one it was saved for. Cancel is the default. */
    private boolean confirmOtherConnection(ConnectionConfig target) {
        ButtonType runAnyway = new ButtonType("Run on \"" + target.getName() + "\"", ButtonBar.ButtonData.OK_DONE);
        Alert alert = new Alert(Alert.AlertType.WARNING,
                "This script was saved for " + boundName() + ".\n\nRun it on \"" + target.getName() + "\" ("
                        + (target.isReadOnly() ? "read-only" : "read-write") + ") instead?",
                runAnyway, ButtonType.CANCEL);
        alert.initOwner(window());
        alert.setHeaderText("Different connection");
        ((Button) alert.getDialogPane().lookupButton(runAnyway)).setDefaultButton(false);
        ((Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return InAppDialogs.showAndWait(alert).orElse(ButtonType.CANCEL) == runAnyway;
    }

    /** Blinks the connection box a few times to point at it (run without a connection). */
    private void flashConnection() {
        if (flash != null) flash.stop();
        connection.getStyleClass().remove("attention");
        flash = new Timeline();
        for (int i = 0; i < 6; i++) {
            boolean on = i % 2 == 0;
            flash.getKeyFrames().add(new KeyFrame(Duration.millis(i * 250), e -> {
                if (on) connection.getStyleClass().add("attention");
                else connection.getStyleClass().remove("attention");
            }));
        }
        flash.setOnFinished(e -> connection.getStyleClass().remove("attention"));
        flash.play();
    }

    private static void showMode(Label mode, ConnectionConfig c) {
        mode.setText(c == null ? "" : c.isReadOnly() ? "read-only" : "read-write");
        mode.getStyleClass().setAll("label", c != null && !c.isReadOnly() ? "mode-write" : "hint-small");
    }

    ReadOnlyBooleanProperty runningProperty() {
        return runner.runningProperty();
    }

    /** The file this script was opened from, saved to or auto-saved to; null for a new one still empty. */
    Path file() {
        return file;
    }

    boolean isDirty() {
        return dirty;
    }

    /** The script's text now. */
    String text() {
        return editor.area().getText();
    }

    /** The connection picked for the script, or null. */
    ConnectionConfig connection() {
        return connection.getValue();
    }

    /** Picks the connection, when the script has none yet (a tab opened again at startup). */
    void useConnection(ConnectionConfig c) {
        if (connection.getValue() == null && c != null) connection.setValue(c);
    }

    /** Marks the text as not saved (a closed script opened again with the changes it had). */
    void markUnsaved() {
        setDirty(true);
    }

    /** "Auto-3" for a script not saved under a name. */
    String untitledName() {
        return untitledName;
    }

    void focusEditor() {
        editor.focusEditor();
    }

    // ---- running ---------------------------------------------------------

    /** ▶ Run: the selection, or the whole script. */
    void run() {
        run(editor.sqlToRun());
    }

    /** Ctrl+Enter: the selection, or only the statement at the cursor. */
    void runStatement() {
        run(editor.statementToRun());
    }

    /** Asks before unsaved edits in result grids are dropped (re-running or closing). */
    private boolean confirmDiscardResultEdits() {
        for (Tab t : results.getTabs()) {
            if (t.getContent() instanceof DataView view && view.hasEdits()) {
                results.getSelectionModel().select(t);
                if (!view.confirmDiscard()) return false;
            }
        }
        return true;
    }

    private void run(SqlSplitter.Statement text) {
        if (!confirmDiscardResultEdits()) return;
        ConnectionConfig config = connection.getValue();
        if (config == null) {
            results.getSelectionModel().select(messagesTab);
            log("Please select a connection first.");
            flashConnection();
            return;
        }
        if (runner.runningProperty().get()) return;
        if (isAutoSaved()) autoSave();
        if (boundId != null && !boundId.equals(config.getId()) && !confirmOtherConnection(config)) return;
        if (runner.run(text.sql(), config, window(), new Results(text.start())) == ScriptRunner.Outcome.NOTHING_TO_RUN) {
            log("Nothing to run.");
        }
    }

    /** Shows a run as a log in Messages plus one tab per result set. */
    private class Results implements ScriptRunner.Listener {
        /** Where the text that runs starts in the editor. */
        private final int offset;

        Results(int offset) {
            this.offset = offset;
        }

        @Override
        public void started(ConnectionConfig config, int statements, Map<String, String> values) {
            editor.clearError();
            results.getTabs().retainAll(messagesTab);
            messages.clear();
            results.getSelectionModel().select(messagesTab);
            log("Running " + statements + " statement(s) on " + config.getName() + "…");
            values.forEach((name, value) -> log("  :" + name + " = " + (value == null ? "NULL" : "'" + value + "'")));
        }

        @Override
        public void result(int number, StatementResult r, DatabaseSession session) {
            showResult(number, r, session);
        }

        @Override
        public void failed(int number, SqlSplitter.Statement statement, SqlErrorSpot spot, Throwable error) {
            String where = editor.showError(offset, statement, spot);
            String message = where.isEmpty() ? error.getMessage() : SqlErrorSpot.messageWithoutPosition(error);
            logError("Statement " + number + " failed" + where + ": " + message);
            messages.appendText("    " + abbreviate(statement.sql()) + "\n");
            results.getSelectionModel().select(messagesTab);
        }

        @Override
        public void finished(String summary) {
            if (summary.startsWith("Could not connect")) logError(summary);
            else log(summary);
        }
    }

    private void showResult(int number, StatementResult r, DatabaseSession session) {
        r.messages().forEach(m -> log("    " + m)); // RAISE NOTICE and other server messages
        if (r.data() == null) {
            String what = r.updateCount() >= 0 ? r.updateCount() + " row(s) affected" : "OK";
            log("Statement " + number + ": " + what + " (" + r.millis() + " ms)");
            return;
        }
        int rows = r.data().rows().size();
        log("Statement " + number + ": " + rows + " row(s) fetched" +
                (r.truncated() ? " (first " + ScriptRunner.FETCH_SIZE + "; more below the grid)" : "")
                + " (" + r.millis() + " ms)");
        DataView view = new DataView();
        view.offerViewModes();
        view.showResult(r, session);
        TableEditing.forQuery(session, r.sql(), t -> view.enableEditing(t, () -> { }, false), view::showNotEditable);
        Tab tab = new Tab("Result " + number, view);
        tab.setTooltip(new Tooltip(abbreviate(r.sql())));
        results.getTabs().add(tab);
        results.getSelectionModel().select(tab);
    }

    void stop() {
        runner.stop();
    }

    /** Called when a session is closed (disconnect), so a script running on it does not hang. */
    /**
     * Before the connection {@code c} closes: unsaved cell edits in this script's result grids (saved through that
     * connection) are asked about, showing this tab first. False if the user kept them.
     */
    boolean confirmConnectionClose(ConnectionConfig c) {
        boolean ours = connection.getValue() != null && connection.getValue().getId().equals(c.getId());
        boolean edited = results.getTabs().stream().anyMatch(t -> t.getContent() instanceof DataView view && view.hasEdits());
        if (!ours || !edited) return true;
        if (getTabPane() != null) getTabPane().getSelectionModel().select(this);
        return confirmDiscardResultEdits();
    }

    void sessionClosed(DatabaseSession session) {
        runner.sessionClosed(session);
    }

    private void log(String line) {
        messages.appendText("[" + LocalTime.now().format(TIME) + "] " + line + "\n");
        messages.moveTo(messages.getLength());
        messages.requestFollowCaret();
    }

    /** A line of Messages in red. */
    private void logError(String line) {
        int start = messages.getLength();
        log(line);
        messages.setStyle(start, messages.getLength(), List.of("log-error"));
    }

    private static String abbreviate(String sql) {
        String oneLine = sql.replaceAll("\\s+", " ");
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "…" : oneLine;
    }

    // ---- files -----------------------------------------------------------

    static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    /** True until the script is saved under a name. */
    private boolean isAutoSaved() {
        return file == null || autoSaves.contains(file);
    }

    private String connectionId() {
        return connection.getValue() == null ? null : connection.getValue().getId();
    }

    /** Writes the auto-save file if something changed; an empty script gets none. False if it could not be written. */
    private boolean autoSave() {
        autoSaveSoon.stop();
        if (!isAutoSaved() || text().isBlank()) return true;
        if (!dirty && file != null && Files.exists(file)) return true;
        try {
            file = autoSaves.save(file, untitledName, text(), connectionId());
            autoSaveFailed = false;
            dirty = false;
            updateTitle();
            return true;
        } catch (IOException | UncheckedIOException e) {
            if (!autoSaveFailed) {
                log("Could not auto-save the script: " + e);
                AppLog.get(ScriptTab.class).warning("Could not auto-save " + displayName() + ": " + e);
            }
            autoSaveFailed = true;
            dirty = true;
            updateTitle();
            return false;
        }
    }

    /** Saves to the current file; a script not saved under a name yet asks for one. Returns false if not saved. */
    boolean save() {
        return isAutoSaved() ? saveAs() : writeTo(file);
    }

    boolean saveAs() {
        Path home;
        try {
            home = ScriptFolder.defaultDir();
        } catch (UncheckedIOException e) {
            home = Path.of(System.getProperty("user.home"));
        }
        Path start = !isAutoSaved() && file.getParent() != null ? file.getParent() : home;
        SaveScriptDialog dialog = new SaveScriptDialog(window(), home, start, autoSaves, connection.getItems(), bindings.all(),
                connection.getValue(), isAutoSaved() ? null : file.getFileName().toString(), this::defaultFileName);
        SaveScriptDialog.Target target = InAppDialogs.showAndWait(dialog).orElse(null);
        return target != null && saveTo(target);
    }

    /** Saves under the chosen name; an auto-saved script moves there and is saved only when asked from now on. */
    boolean saveTo(SaveScriptDialog.Target target) {
        // the script now belongs to the connection chosen in the dialog
        if (connection.getValue() != target.connection()) connection.setValue(target.connection());
        if (!writeTo(target.file())) return false;
        Path autoSaved = isAutoSaved() ? file : null;
        file = target.file();
        autoSaveSoon.stop();
        if (autoSaved != null) autoSaves.delete(autoSaved);
        updateTitle();
        return true;
    }

    /** "Script-&lt;connection&gt;-&lt;n&gt;.sql": the tab's name if it still fits the connection, else the next free one. */
    private String defaultFileName(ConnectionConfig c, Path dir) {
        String connName = c == null ? null : c.getName();
        String prefix = connName == null ? "Script-" : "Script-" + ScriptFolder.safe(connName) + "-";
        if (untitledName.startsWith(prefix) && !Files.exists(dir.resolve(untitledName + ".sql"))) {
            return untitledName + ".sql";
        }
        List<String> others = getTabPane().getTabs().stream()
                .filter(t -> t instanceof ScriptTab && t != this)
                .map(t -> ((ScriptTab) t).displayName())
                .toList();
        return ScriptFolder.nextName(dir, connName, others) + ".sql";
    }

    private boolean writeTo(Path path) {
        try {
            Files.writeString(path, editor.area().getText(), StandardCharsets.UTF_8);
            setDirty(false);
            ConnectionConfig c = connection.getValue();
            if (c != null) {
                try {
                    bindings.bind(path, c.getId());
                    boundId = c.getId();
                } catch (UncheckedIOException e) {
                    log("Saved, but could not record the script's connection: " + e.getMessage());
                }
                updateBindingWarning();
            }
            return true;
        } catch (IOException e) {
            Alert alert = new Alert(Alert.AlertType.ERROR, e.getMessage(), ButtonType.OK);
            alert.initOwner(window());
            alert.setHeaderText("Could not save " + path);
            InAppDialogs.showAndWait(alert);
            return false;
        }
    }

    /**
     * The part of closing that needs no question about the script: asks about cell edits in the results, and writes
     * an auto-saved script. False if the user cancelled; {@link #isDirty} then says whether the script is still unsaved.
     */
    boolean prepareClose() {
        if (!confirmDiscardResultEdits()) return false;
        if (isAutoSaved()) {
            if (text().isBlank()) { // nothing to keep
                autoSaveSoon.stop();
                if (file != null) autoSaves.delete(file);
                file = null;
                dirty = false;
            } else {
                autoSave();
            }
        }
        return true;
    }

    /** Asks about unsaved changes. Returns false if the user cancelled. */
    @Override
    public boolean confirmClose() {
        if (!prepareClose()) return false;
        if (!dirty) return true;
        getTabPane().getSelectionModel().select(this);
        ButtonType save = new ButtonType("Save", ButtonBar.ButtonData.YES);
        ButtonType discard = new ButtonType("Don't Save", ButtonBar.ButtonData.NO);
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                "\"" + displayName() + "\" has unsaved changes.", save, discard, ButtonType.CANCEL);
        alert.initOwner(window());
        alert.setHeaderText("Save changes?");
        ButtonType answer = InAppDialogs.showAndWait(alert).orElse(ButtonType.CANCEL);
        if (answer == save) return save();
        return answer == discard;
    }

    private void setDirty(boolean dirty) {
        if (this.dirty == dirty) return;
        this.dirty = dirty;
        updateTitle();
    }

    String displayName() {
        if (file == null) return untitledName;
        String name = file.getFileName().toString();
        return isAutoSaved() ? name.replaceFirst("\\.sql$", "") : name;
    }

    /** "*name · conn": the first 4 characters of the connection, so the tab says where it runs and stays short (the tooltip has it all). */
    private void updateTitle() {
        ConnectionConfig c = connection.getValue();
        String on = c == null ? "" : " · " + shortName(c.getName());
        // an auto-saved script is saved a moment later anyway
        setText((dirty && (!isAutoSaved() || autoSaveFailed) ? "*" : "") + displayName() + on);
        setTooltip(new Tooltip((file == null ? "New script" : isAutoSaved() ? "Auto-saved: " + file + "\nSave (Ctrl+S) keeps it under a name" : file.toString()) + (c == null ? "" : "\nConnection: " + c.getName())));
    }

    /** The first 4 characters (leading spaces dropped). */
    static String shortName(String name) {
        String n = name.strip();
        return n.length() <= 4 ? n : n.substring(0, 4);
    }

    private Window window() {
        return getTabPane().getScene().getWindow();
    }

    private static class ConnectionCell extends ListCell<ConnectionConfig> {
        @Override
        protected void updateItem(ConnectionConfig c, boolean empty) {
            super.updateItem(c, empty);
            setText(empty || c == null ? null : c.getName());
            setGraphic(empty || c == null ? null : DbIcons.connection(c.getType(), false));
        }
    }
}
