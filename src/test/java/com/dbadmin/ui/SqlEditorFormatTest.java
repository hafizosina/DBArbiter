package com.dbadmin.ui;

import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Ctrl+Shift+F formats the statement at the caret, or the selection. */
class SqlEditorFormatTest {

    private static SqlEditor editor(String text) {
        SqlEditor e = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
        e.setText(text);
        return e;
    }

    private static void ctrlShiftF(CodeArea area) {
        area.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, true, true, false, true));
    }

    @Test
    void formatsOnlyTheStatementAtTheCaret() throws Exception {
        Fx.run(() -> {
            String sql = "select 1;\n\nselect a, b from t where x = 1 and y = 2;\n\nselect 3";
            SqlEditor e = editor(sql);
            CodeArea area = e.area();
            area.moveTo(sql.indexOf("from"));
            ctrlShiftF(area);
            assertEquals("select 1;\n\nSELECT\n    a,\n    b\nFROM t\nWHERE x = 1\n    AND y = 2;\n\nselect 3", area.getText());
            assertEquals(area.getText().indexOf("FROM"), area.getCaretPosition(), "the caret stays at the same code");
            area.undo();
            assertEquals(sql, area.getText());
        });
    }

    @Test
    void formatsEachStatementOfTheSelection() throws Exception {
        Fx.run(() -> {
            SqlEditor e = editor("select 1 from a;\nselect 2 from b;\n\n-- end");
            CodeArea area = e.area();
            area.selectAll();
            ctrlShiftF(area);
            assertEquals("SELECT 1\nFROM a;\nSELECT 2\nFROM b;\n\n-- end", area.getText());
            assertEquals(area.getText(), area.getSelectedText(), "the selection stays");
        });
    }

    @Test
    void nothingToFormat() throws Exception {
        Fx.run(() -> {
            assertFalse(editor("").formatSql());
            assertFalse(editor("SELECT *\nFROM t").formatSql());
        });
    }

    @Test
    void samePlaceCountsCodeCharacters() {
        assertEquals(9, SqlEditor.samePlace("select  a from t", 10, "SELECT a\nFROM t")); // before FROM
        assertEquals(8, SqlEditor.samePlace("select  a from t", 9, "SELECT a\nFROM t")); // after a
    }
}
