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
    void tabWithoutSelectionTypesFourSpaces() throws Exception {
        Fx.run(() -> {
            CodeArea area = editor("select a").area();
            area.moveTo(7);
            tab(area, false);
            assertEquals("select     a", area.getText());
            assertEquals(11, area.getCaretPosition());
            area.undo();
            assertEquals("select a", area.getText());
        });
    }

    /** Presses Enter with the caret or selection given; the text after it, "|" at the caret. */
    private static String enter(String text, int from, int to) {
        CodeArea area = editor(text).area();
        area.selectRange(from, to);
        area.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
        String after = area.getText();
        int caret = area.getCaretPosition();
        area.undo();
        assertEquals(text, area.getText(), "one undo step");
        return after.substring(0, caret) + "|" + after.substring(caret);
    }

    @Test
    void enterKeepsTheIndentOfTheLine() throws Exception {
        Fx.run(() -> {
            assertEquals("a\n    b,\n    |", enter("a\n    b,", 8, 8));
            assertEquals("\t  b\n\t  |c", enter("\t  bc", 4, 4)); // tabs too, in the middle of a line
            assertEquals("a\n|", enter("a", 1, 1));
            assertEquals("\n|    a", enter("    a", 0, 0)); // before the indent: nothing is added to it
            assertEquals("  a\n  |d", enter("  a b\n c d", 3, 9)); // a selection is replaced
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
