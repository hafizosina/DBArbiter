package com.dbadmin.ui;

import org.fxmisc.richtext.CodeArea;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Selecting text marks the other places with the same text. */
class SqlEditorSameTextTest {

    private static final String SQL = "select mpo.id, MPO.x, mpo_2.y\nfrom tmpo mpo";

    private static List<Integer> starts(String text, int from, int to) {
        return SqlEditor.sameText(text, from, to).stream().map(r -> r[0]).toList();
    }

    @Test
    void aWholeWordIsFoundAsAWholeWordInAnyCase() {
        assertEquals(List.of(15, SQL.length() - 3), starts(SQL, 7, 10));
        assertEquals(List.of(17), starts("select a.name, a2, a", 7, 8).stream().map(i -> i - 2).toList());
        assertEquals(List.of(13), starts("select a.id, a.id, a.id2", 7, 11));
    }

    @Test
    void partOfAWordIsFoundAnywhere() {
        assertEquals(List.of(15, 22, 36, 40), starts(SQL, 7, 9).stream().sorted().toList());
        assertEquals(List.of(), starts("aaa bab", 0, 1)); // one letter of a word: too little
    }

    @Test
    void nothingForLinesPunctuationOrNoSelection() {
        assertEquals(List.of(), starts("a\na\na", 0, 3));
        assertEquals(List.of(), starts("(a), (b), (c)", 3, 5));
        assertEquals(List.of(), starts("a a", 1, 1));
    }

    @Test
    void marksFollowTheSelection() throws Exception {
        CodeArea area = Fx.call(() -> {
            SqlEditor editor = new SqlEditor(new SqlCompleter(), null, () -> null, () -> { });
            editor.setText(SQL);
            editor.area().selectRange(7, 10);
            return editor.area();
        });
        Thread.sleep(400); // the marks come once the selection settles
        Fx.run(() -> {
            assertTrue(area.getStyleOfChar(15).contains("same-text"));
            assertFalse(area.getStyleOfChar(8).contains("same-text")); // the selection itself
            assertFalse(area.getStyleOfChar(22).contains("same-text"));
            assertEquals("mpo", area.getSelectedText());
            area.moveTo(0);
        });
        Thread.sleep(400);
        Fx.run(() -> assertFalse(area.getStyleOfChar(15).contains("same-text")));
    }
}
