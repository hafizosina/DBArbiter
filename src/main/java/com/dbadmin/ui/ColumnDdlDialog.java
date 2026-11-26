package com.dbadmin.ui;

import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.TableRef;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.stage.Window;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;

import java.util.function.Consumer;

/** Generate DDL of columns: the SQL, colored, read-only; Copy, Open in Script, Close. Nothing is run. */
final class ColumnDdlDialog {

    static final ButtonType COPY = new ButtonType("Copy", ButtonBar.ButtonData.OTHER);
    static final ButtonType OPEN = new ButtonType("Open in Script", ButtonBar.ButtonData.OK_DONE);

    private ColumnDdlDialog() {
    }

    /** The dialog, not shown yet (see {@link #show}). */
    static Dialog<ButtonType> create(Window owner, ConnectionConfig connection, String what, TableRef table, String sql,
                                     Consumer<String> openScript) {
        return create(owner, connection, "Generate DDL", what + " of " + table.displayName() + " as ALTER TABLE … ADD COLUMN (nothing is run)",
                sql, openScript);
    }

    /** The same dialog for any SQL to read: {@code title} and {@code header} say what it is. */
    static Dialog<ButtonType> create(Window owner, ConnectionConfig connection, String title, String header, String sql,
                                     Consumer<String> openScript) {
        Dialog<ButtonType> dialog = new Dialog<>();
        if (owner != null) dialog.initOwner(owner);
        dialog.setTitle(title);
        dialog.setHeaderText(header);
        CodeArea area = new CodeArea(sql);
        area.setEditable(false);
        area.getStyleClass().add("sql-editor");
        area.setStyleSpans(0, SqlHighlighter.highlight(sql, connection.getType()));
        VirtualizedScrollPane<CodeArea> scroll = new VirtualizedScrollPane<>(area);
        scroll.setPrefSize(760, Math.min(480, 60 + 18 * sql.split("\n").length));
        dialog.getDialogPane().setContent(FindBar.over(area, scroll));
        dialog.getDialogPane().getButtonTypes().addAll(COPY, OPEN, ButtonType.CLOSE);
        // Copy keeps the dialog open
        dialog.getDialogPane().lookupButton(COPY).addEventFilter(javafx.event.ActionEvent.ACTION, e -> {
            CopyText.toClipboard(sql);
            e.consume();
        });
        dialog.setResultConverter(b -> {
            if (b == OPEN) openScript.accept(sql);
            return b;
        });
        dialog.setResizable(true);
        return dialog;
    }

    static void show(Window owner, ConnectionConfig connection, String what, TableRef table, String sql, Consumer<String> openScript) {
        InAppDialogs.show(create(owner, connection, what, table, sql, openScript));
    }
}
