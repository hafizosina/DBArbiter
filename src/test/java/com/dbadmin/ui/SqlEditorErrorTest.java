package com.dbadmin.ui;

import com.dbadmin.service.SqlErrorSpot;
import com.dbadmin.service.SqlSplitter;
import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mark on the word and line where a statement failed. */
class SqlEditorErrorTest {

    private static final String SQL = "select 1;\n\nselect a,\n  nope + 1\nfrom t";

    private static boolean marked(CodeArea area, int at) {
        return area.getStyleOfChar(at).contains("error-mark");
    }

    @Test
    void marksWordAndLineUntilCleared() throws Exception {
        Fx.run(() -> {
            SqlEditor editor = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
            editor.setText(SQL);
            CodeArea area = editor.area();
            int from = SQL.indexOf("select a");
            area.selectRange(from, SQL.length()); // what runs is the selection
            SqlSplitter.Statement run = editor.statementToRun();
            SqlSplitter.Statement statement = SqlSplitter.statements(run.sql(), null).get(0);
            int nope = statement.sql().indexOf("nope");
            assertEquals(" (line 4, column 3)",
                    editor.showError(run.start(), statement, new SqlErrorSpot(nope, nope + 4)));
            int at = SQL.indexOf("nope");
            assertTrue(marked(area, at) && marked(area, at + 3));
            assertFalse(marked(area, at - 1) || marked(area, at + 4));
            assertEquals(List.of("error-line"), List.copyOf(area.getParagraph(3).getParagraphStyle()));
            assertEquals(SQL.substring(from), area.getSelectedText());

            editor.clearError();
            assertFalse(marked(area, at));
            assertTrue(area.getParagraph(3).getParagraphStyle().isEmpty());
        });
    }

    @Test
    void anEditDropsTheMarkAndChangedTextIsNotMarked() throws Exception {
        Fx.run(() -> {
            SqlEditor editor = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
            editor.setText("select nope");
            SqlSplitter.Statement run = editor.sqlToRun();
            editor.showError(run.start(), run, new SqlErrorSpot(7, 11));
            editor.area().insertText(0, "\n");
            editor.rehighlight(); // what the pause after typing does
            assertFalse(marked(editor.area(), 8));
            assertTrue(editor.area().getParagraphs().stream().allMatch(p -> p.getParagraphStyle().isEmpty()));
            assertEquals("", editor.showError(run.start(), run, new SqlErrorSpot(7, 11)));
            assertEquals("", editor.showError(0, run, null));
        });
    }
}
