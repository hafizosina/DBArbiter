package com.dbadmin.ui;

import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.DbType;
import com.dbadmin.service.CompletionContext;
import com.dbadmin.service.DatabaseSession;
import com.dbadmin.service.SqlFormatter;
import com.dbadmin.service.SqlErrorSpot;
import com.dbadmin.service.SqlSplitter;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.LineNumberFactory;
import org.fxmisc.richtext.model.StyleSpans;
import org.fxmisc.richtext.model.StyleSpansBuilder;
import org.fxmisc.richtext.model.TwoDimensional;
import org.reactfx.EventStreams;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The SQL editor used by script tabs and by the query box of a table: syntax colors, line numbers,
 * autocomplete (typing / Ctrl+Space), find and replace (Ctrl+F / Ctrl+R / F3), Ctrl+Enter to run, a bracket
 * or quote typed over selected text wraps it, Ctrl+Shift+Q turns a pasted list of values into 'a', 'b', …, and
 * Ctrl+Shift+F formats the statement at the caret or the selection.
 */
class SqlEditor extends VBox {

    private final CodeArea area = new CodeArea();
    private final VirtualizedScrollPane<CodeArea> scroll;
    private final FindBar findBar;
    private final CompletionPopup popup = new CompletionPopup();
    private final SqlCompleter completer;
    private final SessionProvider sessions;
    private final Supplier<ConnectionConfig> connection;
    private int completionRequest;
    /** The error marked by {@link #showError}, [start, end); start is -1 when there is none. */
    private int errorStart = -1;
    private int errorEnd;
    private boolean errorLineShown;
    private boolean sameTextShown;
    /** Connections that failed to open while typing; only Ctrl+Space retries them. */
    private final Set<String> autoConnectFailed = new HashSet<>();

    /**
     * @param connection the connection the SQL is for (may return null), used for dialect and metadata
     * @param onRun      called for Ctrl+Enter (see {@link #statementToRun()})
     */
    SqlEditor(SqlCompleter completer, SessionProvider sessions, Supplier<ConnectionConfig> connection, Runnable onRun) {
        this.completer = completer;
        this.sessions = sessions;
        this.connection = connection;
        this.findBar = new FindBar(area, this::rehighlight);

        area.getStyleClass().add("sql-editor");
        area.setParagraphGraphicFactory(LineNumberFactory.get(area));
        // re-highlight once typing pauses, not on every keystroke
        area.multiPlainChanges()
                .successionEnds(Duration.ofMillis(150))
                .subscribe(ignore -> rehighlight());
        // the other places with the selected text, once the selection settles (not at every step of a drag)
        EventStreams.changesOf(area.selectionProperty())
                .successionEnds(Duration.ofMillis(100))
                .subscribe(ignore -> {
                    if (sameTextShown || !sameAsSelection().isEmpty()) rehighlight();
                });
        area.addEventFilter(KeyEvent.KEY_PRESSED, this::completionKeys);
        area.plainTextChanges().subscribe(change -> {
            errorStart = -1; // the text is no longer what failed; unmarked by the re-highlight above
            String inserted = change.getInserted();
            if (inserted.length() == 1 && change.getRemoved().isEmpty() && isCompletionTrigger(inserted.charAt(0))) {
                Platform.runLater(() -> requestCompletion(false));
            } else if (inserted.isEmpty() && popup.isShowing()) {
                Platform.runLater(() -> requestCompletion(false)); // backspace: refilter
            } else {
                popup.hide();
            }
        });
        area.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> popup.hide());
        area.addEventFilter(KeyEvent.KEY_TYPED, e -> {
            if (wrapSelection(e.getCharacter())) e.consume();
        });
        // a filter, so the text area never sees Ctrl+Enter and inserts a newline
        area.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ENTER && e.isShortcutDown()) {
                e.consume();
                onRun.run();
            }
        });
        // after completionKeys, so Enter and Tab still accept a shown suggestion
        area.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() != KeyCode.ENTER || e.isConsumed() || e.isShortcutDown() || e.isAltDown()) return;
            e.consume();
            newLine();
        });
        area.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() != KeyCode.TAB || e.isConsumed() || popup.isShowing()
                    || e.isShortcutDown() || e.isAltDown()) return;
            if (e.isShiftDown()) {
                e.consume();
                shiftLines(true);
            } else {
                e.consume();
                if (area.getSelection().getLength() > 0) shiftLines(false);
                else area.insertText(area.getCaretPosition(), INDENT); // spaces, as wide everywhere the script is opened
            }
        });
        addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.isShortcutDown() && (e.getCode() == KeyCode.SLASH || e.getCode() == KeyCode.DIVIDE)) {
                e.consume();
                toggleLineComment();
                return;
            }
            if (e.isShortcutDown() && e.isShiftDown() && e.getCode() == KeyCode.Q) {
                e.consume();
                quoteAsList();
                return;
            }
            if (e.isShortcutDown() && e.isShiftDown() && e.getCode() == KeyCode.F) {
                e.consume();
                formatSql();
                return;
            }
            if (handleFindKeys(e)) e.consume();
        });

        scroll = new VirtualizedScrollPane<>(area);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().addAll(findBar, scroll);
    }

    CodeArea area() {
        return area;
    }

    /**
     * Starts the text area {@code lines} lines high (the find bar adds to that when open); it can then be
     * resized down to one line or up to any height. Long lines wrap, so a horizontal scroll bar never hides
     * one of them. {@code onSized} runs once the height is known.
     */
    void setInitialLines(int lines, Runnable onSized) {
        area.setWrapText(true);
        scroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        boolean[] applied = {false};
        scroll.setPrefHeight(lines * 18.0); // a close guess for the first frame, measured below
        // the line height is known once the first paragraph has been laid out
        area.totalHeightEstimateProperty().addListener((o, before, total) -> {
            if (applied[0] || total == null || total <= 0) return;
            double lineHeight = area.getParagraphBoundsOnScreen(0)
                    .map(javafx.geometry.Bounds::getHeight)
                    .orElse(total / area.getParagraphs().size());
            if (lineHeight <= 0) return;
            applied[0] = true;
            double height = Math.ceil(lines * lineHeight);
            scroll.setMinHeight(Math.ceil(lineHeight));
            scroll.setPrefHeight(height);
            onSized.run();
        });
    }

    /** Enter: a new line, in place of any selected text, that starts with the spaces and tabs the line before it does. */
    private void newLine() {
        int at = area.getSelection().getStart();
        String text = area.getText();
        int lineStart = text.lastIndexOf('\n', at - 1) + 1;
        int end = lineStart;
        while (end < at && (text.charAt(end) == ' ' || text.charAt(end) == '\t')) end++;
        area.replaceSelection("\n" + text.substring(lineStart, end));
        area.requestFollowCaret();
    }

    /** Opening brackets and quotes, and what closes them, for {@link #wrapSelection}. */
    private static final Map<String, String> WRAPS = Map.of("(", ")", "[", "]", "{", "}", "'", "'", "\"", "\"", "`", "`");

    /**
     * Typing an opening bracket or a quote over selected text puts the text inside them instead of replacing it;
     * the text stays selected, so it can be wrapped again. One undo step. False when nothing was wrapped.
     */
    boolean wrapSelection(String typed) {
        String close = WRAPS.get(typed);
        String selected = area.getSelectedText();
        if (close == null || selected.isEmpty()) return false;
        int start = area.getSelection().getStart();
        area.replaceSelection(typed + selected + close);
        area.selectRange(start + typed.length(), start + typed.length() + selected.length());
        return true;
    }

    /** Replaces the text as a fresh start: not undoable. */
    void setText(String text) {
        area.replaceText(text);
        area.getUndoManager().forgetHistory();
        rehighlight();
    }

    /** For Ctrl+Enter: the selected text, or the statement at the caret ("" if there is none), and where it is. */
    SqlSplitter.Statement statementToRun() {
        if (!area.getSelectedText().isBlank()) return selectedPart();
        ConnectionConfig c = connection.get();
        SqlSplitter.Statement s = SqlSplitter.statementAt(area.getText(), area.getCaretPosition(), c == null ? null : c.getType());
        return s == null ? new SqlSplitter.Statement(0, 0, "") : s;
    }

    /** The selected text, or all of it when nothing is selected, and where it is. */
    SqlSplitter.Statement sqlToRun() {
        return area.getSelectedText().isBlank()
                ? new SqlSplitter.Statement(0, area.getLength(), area.getText()) : selectedPart();
    }

    private SqlSplitter.Statement selectedPart() {
        return new SqlSplitter.Statement(area.getSelection().getStart(), area.getSelection().getEnd(), area.getSelectedText());
    }

    // ---- the last run's error --------------------------------------------

    /**
     * Marks where a statement failed, the word and its line, and scrolls there; the caret and the selection stay.
     * The mark goes with the next edit or run. Returns " (line 25, column 11)", or "" when there is nothing to
     * mark: no spot, or the text was changed while the statement ran.
     *
     * @param offset where the text that was run starts in the editor
     */
    String showError(int offset, SqlSplitter.Statement statement, SqlErrorSpot spot) {
        clearError();
        int at = offset + statement.start();
        if (spot == null || !area.getText().startsWith(statement.sql(), at)) return "";
        errorStart = at + spot.start();
        errorEnd = at + spot.end();
        rehighlight();
        TwoDimensional.Position p = area.offsetToPosition(errorStart, TwoDimensional.Bias.Forward);
        int line = p.getMajor();
        boolean visible = area.getScene() != null && area.getVisibleParagraphs().size() > 0
                && line > area.firstVisibleParToAllParIndex() && line < area.lastVisibleParToAllParIndex();
        if (!visible) area.showParagraphAtTop(Math.max(0, line - 3));
        return " (line " + (line + 1) + ", column " + (p.getMinor() + 1) + ")";
    }

    /** Removes the mark of {@link #showError}. */
    void clearError() {
        if (errorStart < 0) return;
        errorStart = -1;
        rehighlight();
    }

    /** Tints the line of the error, and no other. */
    private void markErrorLine() {
        int line = errorStart < 0 ? -1 : area.offsetToPosition(errorStart, TwoDimensional.Bias.Forward).getMajor();
        if (line < 0 && !errorLineShown) return;
        for (int i = 0; i < area.getParagraphs().size(); i++) {
            Collection<String> style = i == line ? List.of("error-line") : List.of();
            if (!area.getParagraph(i).getParagraphStyle().equals(style)) area.setParagraphStyle(i, style);
        }
        errorLineShown = line >= 0;
    }

    /** Focuses the text; for a tab just opened, waits until the editor is actually in the window. */
    void focusEditor() {
        if (area.getScene() != null) {
            area.requestFocus();
            return;
        }
        area.sceneProperty().addListener(new javafx.beans.value.ChangeListener<>() {
            @Override
            public void changed(javafx.beans.value.ObservableValue<? extends javafx.scene.Scene> o,
                                javafx.scene.Scene before, javafx.scene.Scene scene) {
                if (scene == null) return;
                area.sceneProperty().removeListener(this);
                Platform.runLater(area::requestFocus);
            }
        });
    }

    /** The connection changed: re-color for its dialect and drop suggestions for the old one. */
    void connectionChanged() {
        rehighlight();
        popup.hide();
    }

    void hidePopup() {
        popup.hide();
    }

    /**
     * Ctrl+/: comments out the current line, or every line of the selection, with "-- " at their
     * common indentation; if all of them are already commented, uncomments them. One undo step.
     */
    void toggleLineComment() {
        String text = area.getText();
        int selStart = area.getSelection().getStart();
        int selEnd = area.getSelection().getEnd();
        // a selection ending at the very start of a line does not include that line
        if (selEnd > selStart && text.charAt(selEnd - 1) == '\n') selEnd--;
        int from = text.lastIndexOf('\n', selStart - 1) + 1;
        int to = text.indexOf('\n', selEnd);
        if (to < 0) to = text.length();

        String[] lines = text.substring(from, to).split("\n", -1);
        boolean allCommented = true;
        int indent = Integer.MAX_VALUE;
        for (String line : lines) {
            if (line.isBlank()) continue;
            int lead = line.length() - line.stripLeading().length();
            indent = Math.min(indent, lead);
            if (!line.stripLeading().startsWith("--")) allCommented = false;
        }
        if (indent == Integer.MAX_VALUE) {
            // only blank lines: start a comment on the current one
            allCommented = false;
            indent = 0;
        }

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) out.append('\n');
            if (line.isBlank() && lines.length > 1) {
                out.append(line);
            } else if (allCommented) {
                int at = line.indexOf("--");
                int cut = line.startsWith("-- ", at) ? 3 : 2;
                out.append(line, 0, at).append(line.substring(at + cut));
            } else {
                int at = Math.min(indent, line.length());
                out.append(line, 0, at).append("-- ").append(line.substring(at));
            }
        }
        boolean hadSelection = area.getSelection().getLength() > 0;
        int caret = area.getCaretPosition();
        area.replaceText(from, to, out.toString());
        if (hadSelection || lines.length > 1) {
            area.selectRange(from, from + out.length()); // keep the lines selected for a second toggle
        } else {
            area.moveTo(Math.max(from, Math.min(from + out.length(), caret + out.length() - (to - from))));
        }
    }

    /** The text {@link #shiftLines(String, int, int, boolean)} puts in place of {@code from..to}, and the new selection. */
    record LineShift(int from, int to, String text, int anchor, int caret) { }

    /**
     * Tab with a selection indents every selected line by four spaces (the formatter's indent); Shift+Tab
     * outdents them, or the caret's line, by up to four spaces or one tab. The selection follows the text.
     * One undo step.
     */
    void shiftLines(boolean outdent) {
        LineShift s = shiftLines(area.getText(), area.getAnchor(), area.getCaretPosition(), outdent);
        if (s == null) return;
        area.replaceText(s.from(), s.to(), s.text());
        area.selectRange(s.anchor(), s.caret());
    }

    /** See {@link #shiftLines(boolean)}; null when nothing changes. */
    static LineShift shiftLines(String text, int anchor, int caret, boolean outdent) {
        int selStart = Math.min(anchor, caret);
        int selEnd = Math.max(anchor, caret);
        int end = selEnd;
        // a selection ending at the very start of a line does not include that line
        if (end > selStart && text.charAt(end - 1) == '\n') end--;
        int from = text.lastIndexOf('\n', selStart - 1) + 1;
        int to = text.indexOf('\n', end);
        if (to < 0) to = text.length();

        String[] lines = text.substring(from, to).split("\n", -1);
        int[] oldStarts = new int[lines.length];
        int[] newStarts = new int[lines.length];
        int[] change = new int[lines.length];
        StringBuilder out = new StringBuilder();
        int pos = from;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) out.append('\n');
            oldStarts[i] = pos;
            newStarts[i] = from + out.length();
            pos += line.length() + 1;
            if (outdent) {
                int cut = 0;
                if (line.startsWith("\t")) cut = 1;
                else while (cut < INDENT.length() && cut < line.length() && line.charAt(cut) == ' ') cut++;
                change[i] = -cut;
                out.append(line, cut, line.length());
            } else if (line.isBlank() && lines.length > 1) {
                out.append(line); // blank lines between selected ones stay empty
            } else {
                change[i] = INDENT.length();
                out.append(INDENT).append(line);
            }
        }
        String replaced = out.toString();
        if (replaced.equals(text.substring(from, to))) return null;
        int total = replaced.length() - (to - from);
        int toFinal = to;
        java.util.function.IntUnaryOperator map = p -> {
            if (p > toFinal) return p + total;
            int i = lines.length - 1;
            while (i > 0 && oldStarts[i] > p) i--;
            int col = p - oldStarts[i];
            // a position at the start of a line stays there, so the new indent is part of the selection
            int moved = change[i] > 0 ? (col == 0 ? 0 : col + change[i]) : Math.max(0, col + change[i]);
            return newStarts[i] + moved;
        };
        return new LineShift(from, to, replaced, map.applyAsInt(anchor), map.applyAsInt(caret));
    }

    private static final String INDENT = "    ";

    /**
     * Ctrl+Shift+Q: the selection, or with nothing selected the inside of the brackets around the caret
     * ({@code in ( ... )}), is read as a list of values, one per line or separated by commas, and each becomes a
     * quoted SQL string: {@code 'a',\n'b'}. Values already quoted are not quoted twice; a quote inside a value is
     * doubled. The whitespace around the list is kept and the result stays selected. One undo step. False when
     * there was nothing to quote.
     */
    boolean quoteAsList() {
        int from = area.getSelection().getStart();
        int to = area.getSelection().getEnd();
        if (from == to) {
            int[] inside = insideBrackets(area.getText(), area.getCaretPosition());
            if (inside == null) return false;
            from = inside[0];
            to = inside[1];
        }
        String text = area.getText(from, to);
        String body = text.strip();
        if (body.isEmpty()) return false;
        int lead = text.indexOf(body);
        String quoted = quoteList(body);
        area.replaceText(from + lead, from + lead + body.length(), quoted);
        area.selectRange(from + lead, from + lead + quoted.length());
        return true;
    }

    /** The values of {@code text}, one per line or comma-separated, as quoted SQL strings (see {@link #quoteAsList}). */
    static String quoteList(String text) {
        List<String> values = new ArrayList<>();
        for (String part : text.split("[,\\t\\r\\n]+")) {
            String v = part.strip();
            if (v.length() >= 2 && (v.startsWith("'") && v.endsWith("'") || v.startsWith("\"") && v.endsWith("\""))) {
                v = v.substring(1, v.length() - 1);
                if (v.contains("''")) v = v.replace("''", "'"); // already escaped
            }
            if (!v.isEmpty()) values.add("'" + v.replace("'", "''") + "'");
        }
        return String.join(text.contains("\n") ? ",\n" : ", ", values);
    }

    /**
     * The range between the brackets around {@code caret} (after '(' and before its ')'), or null when the caret
     * is not inside a pair. Brackets inside quotes are not counted.
     */
    static int[] insideBrackets(String text, int caret) {
        int depth = 0;
        int open = -1;
        for (int i = caret - 1; i >= 0 && open < 0; i--) {
            char c = text.charAt(i);
            if (c == ')') depth++;
            else if (c == '(' && depth-- == 0) open = i;
        }
        if (open < 0) return null;
        depth = 0;
        boolean quoted = false;
        for (int i = open + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'') quoted = !quoted;
            else if (quoted) continue;
            else if (c == '(') depth++;
            else if (c == ')' && depth-- == 0) return i >= caret ? new int[]{open + 1, i} : null;
        }
        return null;
    }

    /**
     * Ctrl+Shift+F: lays out the selection, or with nothing selected the statement at the caret (the one Ctrl+Enter
     * runs), with {@link SqlFormatter}: each statement of it on its own, the text between them kept. A selection
     * stays selected; otherwise the caret stays at the same code. One undo step. False when nothing changed.
     */
    boolean formatSql() {
        String text = area.getText();
        ConnectionConfig c = connection.get();
        DbType type = c == null ? null : c.getType();
        int from = area.getSelection().getStart();
        int to = area.getSelection().getEnd();
        boolean selection = from < to && !area.getSelectedText().isBlank();
        if (!selection) {
            SqlSplitter.Statement s = SqlSplitter.statementAt(text, area.getCaretPosition(), type);
            if (s == null) return false;
            from = s.start();
            to = s.end();
        }
        String before = text.substring(from, to);
        String after = formatStatements(before, type);
        if (after.equals(before)) return false;
        int caret = area.getCaretPosition();
        area.replaceText(from, to, after);
        if (selection) {
            area.selectRange(from, from + after.length());
        } else if (caret >= from && caret <= to) {
            area.moveTo(from + samePlace(before, caret - from, after));
        } else {
            area.moveTo(caret <= from ? caret : caret + after.length() - before.length());
        }
        return true;
    }

    /** Each statement of {@code text} formatted; what lies between them (';', blank lines) is kept. */
    static String formatStatements(String text, DbType type) {
        StringBuilder out = new StringBuilder();
        int at = 0;
        for (SqlSplitter.Statement s : SqlSplitter.statements(text, type)) {
            out.append(text, at, s.start()).append(SqlFormatter.format(s.sql(), type));
            at = s.end();
        }
        return out.append(text.substring(at)).toString();
    }

    /**
     * Where offset {@code offset} of {@code before} is in {@code after}, the same text with other whitespace: after
     * the same number of other characters.
     */
    static int samePlace(String before, int offset, String after) {
        int code = 0;
        for (int i = 0; i < offset && i < before.length(); i++) {
            if (!Character.isWhitespace(before.charAt(i))) code++;
        }
        int i = 0;
        while (i < after.length() && code > 0) {
            if (!Character.isWhitespace(after.charAt(i))) code--;
            i++;
        }
        // right before code it stays right before that code, not at the end of the line above
        if (offset < before.length() && !Character.isWhitespace(before.charAt(offset))) {
            while (i < after.length() && Character.isWhitespace(after.charAt(i))) i++;
        }
        return i;
    }

    /** Ctrl+F, Ctrl+R and (Shift+)F3; true if the key was one of them. */
    boolean handleFindKeys(KeyEvent e) {
        if (e.isShortcutDown() && !e.isShiftDown() && e.getCode() == KeyCode.F) findBar.open(false);
        else if (e.isShortcutDown() && !e.isShiftDown() && e.getCode() == KeyCode.R) findBar.open(true);
        else if (e.getCode() == KeyCode.F3) findBar.move(!e.isShiftDown());
        else return false;
        return true;
    }

    // ---- highlighting ----------------------------------------------------

    void rehighlight() {
        ConnectionConfig c = connection.get();
        StyleSpans<Collection<String>> spans = SqlHighlighter.highlight(area.getText(), c == null ? null : c.getType());
        // each on top of the syntax colors
        List<int[]> same = sameAsSelection();
        if (!same.isEmpty()) spans = spans.overlay(marks(same, "same-text"), SqlEditor::both);
        sameTextShown = !same.isEmpty();
        List<int[]> found = findBar.matchRanges();
        if (!found.isEmpty()) spans = spans.overlay(marks(found, "search-match"), SqlEditor::both);
        if (errorStart >= 0) {
            spans = spans.overlay(marks(List.of(new int[] {errorStart, errorEnd}), "error-mark"), SqlEditor::both);
        }
        area.setStyleSpans(0, spans);
        markErrorLine();
    }

    /** {@code style} on the ranges ([start, end), in order), nothing elsewhere. */
    private StyleSpans<Collection<String>> marks(List<int[]> ranges, String style) {
        StyleSpansBuilder<Collection<String>> marks = new StyleSpansBuilder<>();
        int last = 0;
        for (int[] r : ranges) {
            marks.add(List.of(), r[0] - last);
            marks.add(List.of(style), r[1] - r[0]);
            last = r[1];
        }
        return marks.add(List.of(), area.getLength() - last).create();
    }

    private List<int[]> sameAsSelection() {
        return sameText(area.getText(), area.getSelection().getStart(), area.getSelection().getEnd());
    }

    /**
     * The other places, [start, end), with the text selected at {@code from..to}, upper or lower case. A selected
     * whole word is only found as a whole word (the alias "a" not inside "name"); part of a word is found anywhere,
     * from two characters on. Nothing for a selection over several lines or without a letter or digit.
     */
    static List<int[]> sameText(String text, int from, int to) {
        int length = to - from;
        if (length <= 0 || length > 200) return List.of();
        String selected = text.substring(from, to);
        if (selected.indexOf('\n') >= 0 || selected.chars().noneMatch(Character::isLetterOrDigit)) return List.of();
        boolean whole = wholeWords(text, from, to);
        if (!whole && length < 2) return List.of();
        List<int[]> same = new ArrayList<>();
        for (int i = 0; i + length <= text.length(); ) {
            if (text.regionMatches(true, i, selected, 0, length) && (!whole || wholeWords(text, i, i + length))) {
                if (i + length <= from || i >= to) same.add(new int[] {i, i + length});
                i += length;
            } else {
                i++;
            }
        }
        return same;
    }

    /** True if {@code from..to} does not begin or end in the middle of a word. */
    private static boolean wholeWords(String text, int from, int to) {
        return !(from > 0 && isWordPart(text.charAt(from - 1)) && isWordPart(text.charAt(from)))
                && !(to < text.length() && isWordPart(text.charAt(to - 1)) && isWordPart(text.charAt(to)));
    }

    private static boolean isWordPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static Collection<String> both(Collection<String> styles, Collection<String> mark) {
        if (mark.isEmpty()) return styles;
        List<String> both = new ArrayList<>(styles);
        both.addAll(mark);
        return both;
    }

    // ---- autocomplete ----------------------------------------------------

    private static boolean isCompletionTrigger(char c) {
        return c == '.' || c == '_' || Character.isLetterOrDigit(c);
    }

    private void completionKeys(KeyEvent e) {
        if (e.getCode() == KeyCode.SPACE && e.isShortcutDown()) {
            e.consume();
            requestCompletion(true);
            return;
        }
        if (!popup.isShowing()) return;
        switch (e.getCode()) {
            case UP -> popup.move(-1);
            case DOWN -> popup.move(1);
            case PAGE_UP -> popup.move(-8);
            case PAGE_DOWN -> popup.move(8);
            case ENTER, TAB -> {
                if (e.isShortcutDown()) return; // Ctrl+Enter still runs
                popup.acceptSelected();
            }
            case ESCAPE -> popup.hide();
            default -> {
                if (e.getCode().isNavigationKey()) popup.hide();
                return;
            }
        }
        e.consume();
    }

    /**
     * Shows suggestions for the word at the caret. Typing triggers it after two characters or a '.';
     * Ctrl+Space ("explicit") always shows it. Both open the connection if needed, except that a
     * connection which failed while typing is only retried by Ctrl+Space.
     */
    private void requestCompletion(boolean explicit) {
        int request = ++completionRequest;
        ConnectionConfig config = connection.get();
        DbType type = config == null ? null : config.getType();
        CompletionContext ctx = CompletionContext.analyze(area.getText(), area.getCaretPosition(), type);
        if (ctx == null || !explicit && ctx.qualifier() == null && ctx.prefix().length() < 2) {
            popup.hide();
            return;
        }
        Consumer<DatabaseSession> complete = session -> completer.complete(ctx, session, items -> {
            if (request == completionRequest) showCompletions(ctx, type, items, explicit);
        });
        if (config == null) {
            complete.accept(null);
        } else if (explicit || !autoConnectFailed.contains(config.getId())) {
            sessions.withSession(config, session -> {
                autoConnectFailed.remove(config.getId());
                complete.accept(session);
            }, ex -> {
                autoConnectFailed.add(config.getId());
                complete.accept(null);
            });
        } else {
            complete.accept(sessions.openSession(config).orElse(null));
        }
    }

    private void showCompletions(CompletionContext ctx, DbType type, List<SqlCompleter.Suggestion> items, boolean explicit) {
        boolean alreadyComplete = items.size() == 1 && items.get(0).text().equalsIgnoreCase(ctx.prefix());
        Bounds caret = area.getCaretBounds().orElse(null);
        if (items.isEmpty() || !explicit && alreadyComplete || caret == null || !area.isFocused()) {
            popup.hide();
            return;
        }
        popup.show(area, caret.getMinX(), caret.getMaxY() + 2, items, s -> accept(s, type));
    }

    /**
     * A table picked after FROM or JOIN gets an alias ("m_product_variant mpv"), unless something other
     * than a separator already follows it on the line (e.g. the user is renaming an existing table).
     */
    private boolean wantsAlias(SqlCompleter.Suggestion s, CompletionContext ctx, int caret) {
        boolean table = s.kind() == SqlCompleter.Kind.TABLE || s.kind() == SqlCompleter.Kind.VIEW;
        if (!table || !ctx.aliasAllowed()) return false;
        String text = area.getText();
        int end = caret;
        while (end < text.length() && (Character.isLetterOrDigit(text.charAt(end)) || text.charAt(end) == '_')) end++;
        if (end != caret) return false; // in the middle of a word: the alias would be glued to the rest
        int lineEnd = text.indexOf('\n', end);
        String rest = text.substring(end, lineEnd < 0 ? text.length() : lineEnd).strip();
        return rest.isEmpty() || rest.startsWith(",") || rest.startsWith(";") || rest.startsWith(")");
    }

    private void accept(SqlCompleter.Suggestion s, DbType type) {
        // re-read the word at the caret: the text may have changed since the list was built
        int caret = area.getCaretPosition();
        CompletionContext now = CompletionContext.analyze(area.getText(), caret, type);
        if (now == null) return;
        String text = SqlCompleter.insertText(s, now.prefix(), type);
        if (wantsAlias(s, now, caret)) {
            Set<String> taken = new HashSet<>();
            for (CompletionContext.TableMention m : now.mentions()) {
                if (m.alias() != null) taken.add(m.alias());
            }
            text += " " + SqlCompleter.aliasFor(s.text(), taken);
        }
        area.replaceText(now.start(), caret, text);
    }
}
