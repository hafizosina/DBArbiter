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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text mode: the grid's rows as a plain-text table, and the Grid / Record / Text switch in the bottom bar. */
class TextViewTest {

    private static TableData data() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(new ArrayList<>(Arrays.asList(1, "apple", null)));
        rows.add(new ArrayList<>(Arrays.asList(20, "a\nb", true)));
        return new TableData(List.of("id", "name", "ok"), rows);
    }

    @AfterEach
    void backToGrid() throws Exception {
        Fx.run(() -> DataView.setViewMode(DataView.ViewMode.GRID)); // the mode is shared by every view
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
    void theBottomSwitchShowsGridRecordOrText() throws Exception {
        Fx.run(() -> {
            DataView view = new DataView();
            view.offerViewModes();
            view.grid().show(data());
            SplitPane split = (SplitPane) view.getCenter();
            HBox bottom = (HBox) view.getBottom();
            HBox modes = (HBox) bottom.getChildren().get(0);
            assertTrue(bottom.isVisible());
            List<String> names = modes.getChildren().stream().map(n -> ((ToggleButton) n).getText()).toList();
            assertEquals(List.of("Grid", "Record", "Text"), names);
            assertTrue(((ToggleButton) modes.getChildren().get(0)).isSelected());
            assertSame(view.grid(), split.getItems().get(0));

            ((ToggleButton) modes.getChildren().get(2)).fire();
            assertEquals(DataView.ViewMode.TEXT, DataView.viewMode());
            assertSame(view.textView(), split.getItems().get(0));
            assertTrue(view.textView().area().getText().startsWith("id | name"));

            // rows shown later reach the text too
            List<List<Object>> rows = new ArrayList<>();
            rows.add(new ArrayList<>(List.of(7, "pear", false)));
            view.grid().show(new TableData(List.of("id", "name", "ok"), rows));
            assertTrue(view.textView().area().getText().contains("7 | pear"), view.textView().area().getText());

            // a click on the button already on keeps it on
            ((ToggleButton) modes.getChildren().get(2)).fire();
            assertTrue(((ToggleButton) modes.getChildren().get(2)).isSelected());

            ((ToggleButton) modes.getChildren().get(1)).fire();
            assertEquals(DataView.ViewMode.RECORD, DataView.viewMode());
            assertTrue(split.getItems().get(0) instanceof RecordView);

            // another view follows the same mode
            DataView other = new DataView();
            other.offerViewModes();
            assertTrue(((SplitPane) other.getCenter()).getItems().get(0) instanceof RecordView);
        });
    }
}
