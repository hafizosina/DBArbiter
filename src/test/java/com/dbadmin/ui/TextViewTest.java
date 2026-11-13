package com.dbadmin.ui;

import com.dbadmin.model.TableData;
import javafx.scene.control.SplitPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.HBox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text mode: the grid's rows as a plain-text table, and Grid | Record and Text on its own in the bottom bar. */
class TextViewTest {

    private static TableData data() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(new ArrayList<>(Arrays.asList(1, "apple", null)));
        rows.add(new ArrayList<>(Arrays.asList(20, "a\nb", true)));
        return new TableData(List.of("id", "name", "ok"), rows);
    }

    @AfterEach
    void backToGrid() throws Exception {
        Fx.run(() -> DataView.setModes(false, false)); // the mode is shared by every view
    }

    @Test
    void formatsTheShownColumnsAndRows() throws Exception {
        Fx.run(() -> {
            DataGrid grid = new DataGrid();
            grid.show(data());
            assertEquals("""
                    id | name  | ok
                    ---+-------+-------
                     1 | apple | [NULL]
                    20 | a↵b   | true
                    (2 rows)""", TextView.format(grid));
            // a hidden column is left out, a sorted grid gives its order
            grid.column(2).setVisible(false);
            grid.getItems().sort((a, b) -> Integer.compare((Integer) b.get(0), (Integer) a.get(0)));
            assertEquals("""
                    id | name
                    ---+------
                    20 | a↵b
                     1 | apple
                    (2 rows)""", TextView.format(grid));
        });
    }

    @Test
    void cutsLongValues() throws Exception {
        Fx.run(() -> {
            DataGrid grid = new DataGrid();
            List<List<Object>> rows = new ArrayList<>();
            rows.add(new ArrayList<>(List.of("x".repeat(200))));
            grid.show(new TableData(List.of("v"), rows));
            String line = TextView.format(grid).split("\n")[2];
            assertEquals(TextView.MAX_WIDTH, line.length());
            assertTrue(line.endsWith("…"));
        });
    }

    @Test
    void gridOrRecordAndTextOnItsOwn() throws Exception {
        Fx.run(() -> {
            DataView view = new DataView();
            view.offerViewModes();
            view.grid().show(data());
            SplitPane split = (SplitPane) view.getCenter();
            HBox bottom = (HBox) view.getBottom();
            HBox modes = (HBox) bottom.getChildren().get(0);
            assertTrue(bottom.isVisible());
            ToggleButton grid = (ToggleButton) modes.getChildren().get(0);
            ToggleButton record = (ToggleButton) modes.getChildren().get(1);
            ToggleButton text = (ToggleButton) modes.getChildren().get(2);
            assertEquals(List.of("Grid", "Record", "Text"), List.of(grid.getText(), record.getText(), text.getText()));
            assertTrue(grid.isSelected());
            assertSame(view.grid(), split.getItems().get(0));

            // Text over the grid
            text.fire();
            assertTrue(DataView.textMode());
            assertTrue(grid.isSelected(), "Grid stays on");
            assertSame(view.textView(), split.getItems().get(0));
            assertTrue(view.textView().area().getText().startsWith("id | name"));
            // rows shown later reach the text too
            List<List<Object>> rows = new ArrayList<>();
            rows.add(new ArrayList<>(List.of(7, "pear", false)));
            rows.add(new ArrayList<>(Arrays.asList(8, "plum\nred", null)));
            view.grid().show(new TableData(List.of("id", "name", "ok"), rows));
            assertTrue(view.textView().area().getText().contains("7 | pear"), view.textView().area().getText());

            // Record with Text: the row as "name : value" lines; Grid / Record are one of two
            record.fire();
            assertTrue(DataView.recordMode() && DataView.textMode());
            assertFalse(grid.isSelected());
            assertTrue(text.isSelected());
            RecordView rv = view.recordView();
            assertSame(rv, split.getItems().get(0));
            assertEquals("id   : 7\nname : pear\nok   : false\n", rv.textArea().getText());
            rv.show(1);
            assertEquals("id   : 8\nname : plum\n       red\nok   : [NULL]\n", rv.textArea().getText());

            // a click on the one already on keeps it
            record.fire();
            assertTrue(record.isSelected());

            // Text off: the record's list; Grid: the grid
            text.fire();
            assertFalse(DataView.textMode());
            assertTrue(rv.getCenter() instanceof javafx.scene.control.TableView);
            grid.fire();
            assertSame(view.grid(), split.getItems().get(0));

            // another view follows the same modes
            DataView.setModes(true, true);
            DataView other = new DataView();
            other.offerViewModes();
            assertTrue(((SplitPane) other.getCenter()).getItems().get(0) instanceof RecordView);
            assertFalse(((RecordView) ((SplitPane) other.getCenter()).getItems().get(0)).getCenter() instanceof javafx.scene.control.TableView);
        });
    }
}
