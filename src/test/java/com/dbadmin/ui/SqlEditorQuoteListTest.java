package com.dbadmin.ui;

import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Ctrl+Shift+Q turns a pasted list of values into quoted SQL strings. */
class SqlEditorQuoteListTest {

    private static SqlEditor editor(String text) {
        SqlEditor e = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
        e.setText(text);
        return e;
    }

    private static void ctrlShiftQ(CodeArea area) {
        area.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.Q, true, true, false, true));
    }

    @Test
    void quotesEachValue() {
        assertEquals("'a',\n'b',\n'c'", SqlEditor.quoteList("a\nb\n\n  c  \n"));
        assertEquals("'a', 'b', 'c'", SqlEditor.quoteList("a, b,c"));
        assertEquals("'a',\n'b'", SqlEditor.quoteList("a,\r\nb,"));
        // already quoted values are kept, a quote inside a value is doubled once
        assertEquals("'a', 'b', 'O''Brien', 'O''Neil'", SqlEditor.quoteList("'a', \"b\", O'Brien, 'O''Neil'"));
    }

    @Test
    void insideBracketsFindsThePairAroundTheCaret() {
        String sql = "select * from t where x in (f(1), ')' ) and y";
        int caret = sql.indexOf("f(1)");
        int[] r = SqlEditor.insideBrackets(sql, caret);
        assertEquals("f(1), ')' ", sql.substring(r[0], r[1]));
        assertNull(SqlEditor.insideBrackets(sql, sql.indexOf("and")));
    }

    @Test
    void ctrlShiftQInsideInBracketsQuotesTheList() throws Exception {
        Fx.run(() -> {
            String sql = "select * from t\nwhere ref in (\n2026070REFLM004114\n2026070REFLM004115\n2026070REFLM004118\n)";
            SqlEditor e = editor(sql);
            CodeArea area = e.area();
            area.moveTo(sql.indexOf("004115"));
            ctrlShiftQ(area);
            assertEquals("select * from t\nwhere ref in (\n'2026070REFLM004114',\n'2026070REFLM004115',\n'2026070REFLM004118'\n)",
                    area.getText());
            assertEquals("'2026070REFLM004114',\n'2026070REFLM004115',\n'2026070REFLM004118'", area.getSelectedText());
            area.undo();
            assertEquals(sql, area.getText());
        });
    }

    @Test
    void ctrlShiftQQuotesTheSelection() throws Exception {
        Fx.run(() -> {
            SqlEditor e = editor("x\ny\nz");
            CodeArea area = e.area();
            area.selectRange(2, 5); // y\nz
            ctrlShiftQ(area);
            assertEquals("x\n'y',\n'z'", area.getText());
        });
    }

    @Test
    void outsideBracketsWithoutASelectionNothingChanges() throws Exception {
        Fx.run(() -> {
            SqlEditor e = editor("select 1");
            assertFalse(e.quoteAsList());
            assertEquals("select 1", e.area().getText());
        });
    }
}
