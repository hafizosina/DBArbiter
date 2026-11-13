package com.dbadmin.ui;

import javafx.collections.ListChangeListener;
import javafx.scene.control.TableColumn;
import javafx.scene.layout.BorderPane;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;

import java.util.ArrayList;
import java.util.List;

/**
 * The rows of a {@link DataGrid} as plain text, as DBeaver's text mode: a fixed-width table of the grid's shown
 * columns and rows, in the grid's order (sorting and hidden columns included), to read, select and copy. Read-only;
 * Ctrl+F finds in it. It follows the grid while shown (see {@link #setShowing}).
 */
class TextView extends BorderPane {

    /** A column wider than this is cut (with "…"); the value panel and the grid have the whole value. */
    static final int MAX_WIDTH = 80;

    private final DataGrid grid;
    private final CodeArea area = new CodeArea();
    private boolean showing;
    /** The grid changed while hidden: built again when shown. */
    private boolean stale = true;
    private final ListChangeListener<Object> onChange = c -> changed();

    TextView(DataGrid grid) {
        this.grid = grid;
        area.setEditable(false);
        area.getStyleClass().add("inspector-text"); // monospace, themed like the value panel
        setCenter(FindBar.over(area, new VirtualizedScrollPane<>(area)));

        grid.getVisibleLeafColumns().addListener((ListChangeListener<TableColumn<List<Object>, ?>>) c -> changed());
        grid.getItems().addListener(onChange);
        grid.itemsProperty().addListener((o, a, b) -> {
            if (a != null) a.removeListener(onChange);
            if (b != null) b.addListener(onChange);
            area.moveTo(0); // new rows: from the top
            changed();
        });
    }

    CodeArea area() {
        return area;
    }

    /** Shown or hidden; the text is built only while shown. */
    void setShowing(boolean on) {
        showing = on;
        if (on && stale) refresh();
    }

    /** Builds the text again (e.g. after edits in the value panel). */
    void refresh() {
        if (!showing) {
            stale = true;
            return;
        }
        stale = false;
        // more rows fetched or a value edited: the caret keeps its place (new rows: see itemsProperty)
        int caret = area.getCaretPosition();
        area.replaceText(format(grid));
        area.moveTo(Math.min(caret, area.getLength()));
        area.requestFollowCaret();
    }

    private void changed() {
        stale = true;
        if (showing) refresh();
    }

    /** The grid's shown columns and rows as a table, like psql: names, a rule, then a line per row. */
    static String format(DataGrid grid) {
        List<Integer> columns = new ArrayList<>();
        grid.getVisibleLeafColumns().forEach(col -> {
            if (col.getUserData() instanceof Integer i) columns.add(i);
        });
        List<String> names = grid.columnNames();
        List<List<Object>> rows = grid.getItems();
        if (columns.isEmpty()) return "";

        int n = columns.size();
        String[] header = new String[n];
        int[] width = new int[n];
        boolean[] right = new boolean[n];
        for (int c = 0; c < n; c++) {
            header[c] = cut(names.get(columns.get(c)));
            width[c] = header[c].length();
            right[c] = !rows.isEmpty();
        }
        String[][] cells = new String[rows.size()][n];
        for (int r = 0; r < rows.size(); r++) {
            List<Object> row = rows.get(r);
            for (int c = 0; c < n; c++) {
                Object value = columns.get(c) < row.size() ? row.get(columns.get(c)) : null;
                cells[r][c] = cut(text(value));
                width[c] = Math.max(width[c], cells[r][c].length());
                // numbers line up on the right; a column of numbers (and NULLs) only
                if (value != null && !(value instanceof Number)) right[c] = false;
            }
        }

        StringBuilder out = new StringBuilder();
        line(out, header, width, new boolean[n]);
        for (int c = 0; c < n; c++) {
            if (c > 0) out.append("-+-");
            out.append("-".repeat(width[c]));
        }
        out.append('\n');
        for (String[] row : cells) line(out, row, width, right);
        out.append('(').append(rows.size()).append(rows.size() == 1 ? " row)" : " rows)");
        return out.toString();
    }

    private static void line(StringBuilder out, String[] cells, int[] width, boolean[] right) {
        int start = out.length();
        for (int c = 0; c < cells.length; c++) {
            if (c > 0) out.append(" | ");
            String pad = " ".repeat(width[c] - cells[c].length());
            out.append(right[c] ? pad + cells[c] : cells[c] + pad);
        }
        // no trailing blanks after the last column
        int end = out.length();
        while (end > start && out.charAt(end - 1) == ' ') end--;
        out.setLength(end);
        out.append('\n');
    }

    private static String text(Object value) {
        if (value == PendingEdits.Default.VALUE) return "[DEFAULT]";
        return DataGrid.oneLine(value);
    }

    private static String cut(String s) {
        return s.length() <= MAX_WIDTH ? s : s.substring(0, MAX_WIDTH - 1) + "…";
    }
}
