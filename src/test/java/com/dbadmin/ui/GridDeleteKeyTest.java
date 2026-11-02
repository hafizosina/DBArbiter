package com.dbadmin.ui;

import com.dbadmin.model.TableData;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Delete key in a grid: Delete Row(s) where rows are edited, nothing on read-only rows or with a modifier. */
class GridDeleteKeyTest {

    /** Records deleteRows; rows marked deleted report DELETED. */
    private static final class Recorder implements DataGrid.Editor {
        final List<List<List<Object>>> calls = new ArrayList<>();
        final Set<List<Object>> deleted = new HashSet<>();

        public void edited(List<Object> row, int column, Object value) { }
        public boolean isEdited(List<Object> row, int column) { return false; }
        public void revert(List<Object> row, int column) { }
        public void editMultiLine() { }
        public DataGrid.RowState state(List<Object> row) {
            return deleted.contains(row) ? DataGrid.RowState.DELETED : DataGrid.RowState.SHOWN;
        }
        public void addRow(List<Object> after, List<Object> copyOf) { }
        public void deleteRows(List<List<Object>> rows) { calls.add(List.copyOf(rows)); deleted.addAll(rows); }
        public void restoreRows(List<List<Object>> rows) { }
    }

    private static DataGrid grid() {
        DataGrid grid = new DataGrid();
        List<List<Object>> rows = new ArrayList<>();
        rows.add(new ArrayList<>(List.of(1, "a")));
        rows.add(new ArrayList<>(List.of(2, "b")));
        rows.add(new ArrayList<>(List.of(3, "c")));
        grid.show(new TableData(List.of("id", "name"), rows));
        return grid;
    }

    private static void press(DataGrid grid, KeyCode code, boolean shift, boolean ctrl) {
        grid.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, ctrl, false, false));
    }

    @Test
    void deleteMarksTheSelectedRowsWhereRowsAreEdited() throws Exception {
        Fx.run(() -> {
            DataGrid grid = grid();
            Recorder editor = new Recorder();
            grid.setEditing(Set.of(1), Set.of(0, 1), editor);
            grid.getSelectionModel().select(0);
            grid.getSelectionModel().select(2);
            press(grid, KeyCode.DELETE, false, false);
            assertEquals(1, editor.calls.size());
            assertEquals(2, editor.calls.get(0).size(), "both selected rows");

            press(grid, KeyCode.DELETE, false, false);
            assertEquals(1, editor.calls.size(), "rows already marked: nothing more");

            grid.getSelectionModel().clearAndSelect(1);
            press(grid, KeyCode.DELETE, true, false);
            press(grid, KeyCode.DELETE, false, true);
            assertEquals(1, editor.calls.size(), "Shift+Delete / Ctrl+Delete do nothing");
        });
    }

    @Test
    void deleteDoesNothingOnReadOnlyRows() throws Exception {
        Fx.run(() -> {
            DataGrid grid = grid();
            int before = grid.getItems().size();
            grid.getSelectionModel().select(0);
            KeyEvent e = new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DELETE, false, false, false, false);
            grid.fireEvent(e);
            assertEquals(before, grid.getItems().size());
            assertTrue(grid.editor() == null);
        });
    }
}
