package com.dbadmin.ui;

import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Tab indents the selected lines, Shift+Tab outdents them (or the caret's line). */
class SqlEditorIndentTest {

    private static SqlEditor editor(String text) {
        SqlEditor e = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
        e.setText(text);
        return e;
    }

    private static void tab(CodeArea area, boolean shift) {
        area.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.TAB, shift, false, false, false));
    }

    @Test
    void tabIndentsEverySelectedLineAndKeepsThemSelected() throws Exception {
        Fx.run(() -> {
            String sql = "select a,\n  b\n\nfrom t\nwhere x";
            CodeArea area = editor(sql).area();
            area.selectRange(0, sql.indexOf("where")); // ends at the start of the last line: not included
            tab(area, false);
            assertEquals("    select a,\n      b\n\n    from t\nwhere x", area.getText());
            assertEquals("    select a,\n      b\n\n    from t\n", area.getSelectedText());
            area.undo();
            assertEquals(sql, area.getText());
        });
    }

    @Test
    void shiftTabOutdentsBySpacesOrATab() throws Exception {
        Fx.run(() -> {
            String sql = "        select a,\n  b\n\tfrom t\nc";
            CodeArea area = editor(sql).area();
            area.selectRange(sql.length(), 3); // backwards, from the end to inside the first line's indent
            tab(area, true);
            assertEquals("    select a,\nb\nfrom t\nc", area.getText());
            assertEquals(0, area.getCaretPosition());
            assertEquals(area.getLength(), area.getAnchor());
        });
    }

    @Test
    void shiftTabWithoutSelectionOutdentsTheCaretLine() throws Exception {
        Fx.run(() -> {
            CodeArea area = editor("x\n      where y").area();
            area.moveTo(area.getText().indexOf("where") + 2);
            tab(area, true);
            assertEquals("x\n  where y", area.getText());
            assertEquals(area.getText().indexOf("where") + 2, area.getCaretPosition());
        });
    }

    @Test
    void selectionInsideOneLineIndentsThatLine() {
        String sql = "a\nselect b\nc";
        SqlEditor.LineShift s = SqlEditor.shiftLines(sql, 4, 8, false);
        assertEquals("    select b", s.text());
        assertEquals(8, s.anchor());
        assertEquals(12, s.caret());
        assertNull(SqlEditor.shiftLines("abc", 1, 1, true)); // nothing to outdent
    }
}
