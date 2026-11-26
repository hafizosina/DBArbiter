package com.dbadmin.service;

import com.dbadmin.model.DbType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lays out SQL for reading: each clause (SELECT, FROM, WHERE, JOIN, GROUP BY, …) on its own line, the items of a
 * SELECT / SET / multi-row VALUES list one per line, AND / OR of WHERE, HAVING and ON conditions on their own lines,
 * subqueries indented between their brackets, long CASE expressions over several lines and the columns of
 * CREATE TABLE one per line. Keywords are written in upper case.
 *
 * <p>Only whitespace and the case of keywords change: quoted text and identifiers, comments and dollar-quoted
 * bodies are kept as they are, and a word next to a '.' (a qualified name) keeps its case. The result never has a
 * blank line inside a statement, so {@link SqlSplitter} still sees one statement.
 */
public final class SqlFormatter {

    private static final String INDENT = "    ";

    /** Written in upper case (the dot rule aside); reserved words, or ones that are rarely names. */
    private static final Set<String> KEYWORDS = Set.of(
            "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "NULL", "IS", "IN", "AS", "ON", "JOIN", "LEFT", "RIGHT",
            "INNER", "OUTER", "FULL", "CROSS", "NATURAL", "GROUP", "BY", "ORDER", "HAVING", "LIMIT", "OFFSET",
            "UNION", "ALL", "DISTINCT", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CASE", "WHEN", "THEN",
            "ELSE", "END", "ASC", "DESC", "BETWEEN", "LIKE", "ILIKE", "EXISTS", "WITH", "RECURSIVE", "RETURNING",
            "TRUE", "FALSE", "CREATE", "TABLE", "ALTER", "DROP", "ADD", "PRIMARY", "FOREIGN", "KEY", "REFERENCES",
            "DEFAULT", "CONSTRAINT", "UNIQUE", "CHECK", "INTERSECT", "EXCEPT", "USING", "LATERAL", "OVER",
            "PARTITION", "WINDOW", "FETCH", "NULLS", "CONFLICT", "DO", "NOTHING", "DUPLICATE", "TRUNCATE", "CASCADE",
            "RESTRICT", "FOR", "ANY", "SOME", "SIMILAR", "ESCAPE", "WITHIN", "FILTER", "IGNORE", "STRAIGHT_JOIN");

    /** Words that end a SELECT / SET / VALUES list, for the look-ahead that decides whether it is broken up. */
    private static final Set<String> LIST_END = Set.of(
            "FROM", "INTO", "WHERE", "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET", "FETCH", "UNION", "INTERSECT",
            "EXCEPT", "RETURNING", "WINDOW", "SELECT", "VALUES", "SET", "ON");

    /** Clause keywords that start their own line and take the rest of it. */
    private static final Set<String> LINE_CLAUSES = Set.of(
            "WHERE", "HAVING", "LIMIT", "OFFSET", "RETURNING", "WINDOW");

    /**
     * Keywords that always get a space before a '('. After any other word the space is kept as it was typed: MySQL
     * reads {@code COUNT (*)} or {@code LEFT (…)} differently from {@code COUNT(*)}.
     */
    private static final Set<String> SPACE_BEFORE_BRACKET = Set.of(
            "IN", "AS", "ON", "EXISTS", "AND", "OR", "NOT", "FROM", "JOIN", "USING", "WHEN", "THEN", "ELSE", "SELECT",
            "WHERE", "BY", "KEY", "REFERENCES", "UNIQUE", "CHECK", "OVER", "FILTER", "WITHIN", "INTO", "ANY", "SOME",
            "ALL", "LATERAL", "UNION", "INTERSECT", "EXCEPT", "CONFLICT", "HAVING", "DISTINCT");

    /** A CASE whose one-line form is longer than this is written over several lines. */
    private static final int CASE_WIDTH = 60;

    private SqlFormatter() {
    }

    /** {@code sql} laid out as described above; for the dialect of {@code type} (null: plain SQL). */
    public static String format(String sql, DbType type) {
        List<Tok> toks = tokens(sql, type);
        if (toks.isEmpty()) return sql.strip();
        return new Writer(toks).write();
    }

    // ---------------------------------------------------------------- tokens

    enum T { WORD, NUMBER, STRING, LINE_COMMENT, BLOCK_COMMENT, OPEN, CLOSE, OPEN_BRACKET, CLOSE_BRACKET, COMMA, SEMI, DOT, OP }

    /**
     * One token. {@code space}: whitespace stood before it in the text; {@code newline}: that whitespace had a
     * line break. {@code kw}: the upper-case keyword it is, or null.
     */
    record Tok(T type, String text, boolean space, boolean newline, String kw) {
        boolean is(String keyword) {
            return keyword.equals(kw);
        }
    }

    static List<Tok> tokens(String sql, DbType type) {
        List<Tok> out = new ArrayList<>();
        int[] wsStart = {0};
        for (SqlLexer.Token t : SqlLexer.tokens(sql, type)) {
            switch (t.kind()) {
                case LINE_COMMENT -> add(out, sql, wsStart, t.start(), t.end(), T.LINE_COMMENT);
                case BLOCK_COMMENT -> add(out, sql, wsStart, t.start(), t.end(), T.BLOCK_COMMENT);
                case QUOTED, DOLLAR_QUOTED -> add(out, sql, wsStart, t.start(), t.end(), T.STRING);
                case CODE -> code(out, sql, wsStart, t.start(), t.end());
            }
        }
        // keywords: not next to a '.', where they are part of a qualified name
        for (int i = 0; i < out.size(); i++) {
            Tok t = out.get(i);
            if (t.type() != T.WORD) continue;
            String upper = t.text().toUpperCase(Locale.ROOT);
            boolean dotted = i > 0 && out.get(i - 1).type() == T.DOT
                    || i + 1 < out.size() && out.get(i + 1).type() == T.DOT;
            if (KEYWORDS.contains(upper) && !dotted) out.set(i, new Tok(T.WORD, upper, t.space(), t.newline(), upper));
        }
        return out;
    }

    private static void add(List<Tok> out, String sql, int[] wsStart, int start, int end, T type) {
        String ws = sql.substring(wsStart[0], start);
        out.add(new Tok(type, sql.substring(start, end), !ws.isEmpty(), ws.indexOf('\n') >= 0, null));
        wsStart[0] = end;
    }

    /** Operators of more than one character kept together; anything else is one character at a time. */
    private static final List<String> OPERATORS = List.of(
            "#>>", "->>", "!~~*", "!~*", "~~*", "!~~", "::", ":=", "<>", "!=", "<=", ">=", "=>", "||", "&&", "->",
            "#>", "@>", "<@", "?|", "?&", "<<", ">>", "!~", "~*", "~~", "<=>", "@@", "|/", "||/", "-|-", "&<", "&>");

    private static void code(List<Tok> out, String sql, int[] wsStart, int from, int to) {
        int i = from;
        while (i < to) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            int end;
            T type;
            char next = i + 1 < to ? sql.charAt(i + 1) : '\0';
            if (Character.isLetter(c) || c == '_'
                    || c == '@' && (Character.isLetter(next) || next == '@' || next == '_')
                    || c == ':' && (Character.isLetter(next) || next == '_') && (i == 0 || sql.charAt(i - 1) != ':')
                    || c == '$' && Character.isDigit(next)) {
                // a word, a MySQL @variable / @@setting, a :named parameter or a $1 parameter
                end = i + 1;
                while (end < to && sql.charAt(end) == '@') end++;
                while (end < to && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_' || sql.charAt(end) == '$')) end++;
                type = T.WORD;
            } else if (Character.isDigit(c) || c == '.' && Character.isDigit(next)) {
                end = i + 1;
                while (end < to) {
                    char d = sql.charAt(end);
                    if (Character.isLetterOrDigit(d) || d == '.' || d == '_') end++;
                    else if ((d == '+' || d == '-') && (sql.charAt(end - 1) == 'e' || sql.charAt(end - 1) == 'E')) end++;
                    else break;
                }
                type = T.NUMBER;
            } else if (c == '(' || c == ')' || c == '[' || c == ']' || c == ',' || c == ';' || c == '.') {
                end = i + 1;
                type = switch (c) {
                    case '(' -> T.OPEN;
                    case ')' -> T.CLOSE;
                    case '[' -> T.OPEN_BRACKET;
                    case ']' -> T.CLOSE_BRACKET;
                    case ',' -> T.COMMA;
                    case ';' -> T.SEMI;
                    default -> T.DOT;
                };
            } else {
                end = i + 1;
                for (String op : OPERATORS) {
                    if (op.length() > end - i && sql.startsWith(op, i) && i + op.length() <= to) end = i + op.length();
                }
                type = T.OP;
            }
            add(out, sql, wsStart, i, end, type);
            i = end;
        }
    }

    // ---------------------------------------------------------------- layout

    private enum Kind { TOP, SUBQUERY, INLINE, BLOCK }

    /** One bracket level (or the statement itself): where its clauses start and how its commas break. */
    private static final class Level {
        final Kind kind;
        final int base;       // indent of this level's clauses
        final int openIndent; // indent of the line its '(' is on, for the ')'
        String first;         // its first keyword: SELECT, INSERT, UPDATE, CREATE, …
        String clause;        // the clause being written
        int commaIndent = -1; // a comma here starts a new line at this indent; -1: it does not
        boolean pendingBreak; // the next token starts a new line at base + 1 (a list after its keyword)
        boolean distinctOn;   // SELECT DISTINCT ON ( … ) comes before that break
        boolean between;      // a BETWEEN waits for its AND
        boolean tableParen;   // CREATE TABLE: the column list is still to come

        Level(Kind kind, int base, int openIndent) {
            this.kind = kind;
            this.base = base;
            this.openIndent = openIndent;
        }

        boolean clauses() {
            return kind == Kind.TOP || kind == Kind.SUBQUERY;
        }
    }

    private static final class Writer {
        private final List<Tok> toks;
        private final StringBuilder out = new StringBuilder();
        private final Deque<Level> levels = new ArrayDeque<>();
        /** Open CASEs: the indent of the line each is on, or -1 for one kept on one line. */
        private final Deque<Integer> cases = new ArrayDeque<>();
        private int lineIndent;
        private boolean lineStart = true;
        private boolean pendingNewline;
        private Tok prev;
        private Tok prevPrev;

        Writer(List<Tok> toks) {
            this.toks = toks;
            levels.push(new Level(Kind.TOP, 0, 0));
        }

        String write() {
            for (int i = 0; i < toks.size(); i++) i = token(i);
            return out.toString().strip();
        }

        /** Writes the token at {@code i} (and any it takes with it); the index of the last one written. */
        private int token(int i) {
            Tok t = toks.get(i);
            Level lvl = levels.peek();

            if (t.type() == T.LINE_COMMENT || t.type() == T.BLOCK_COMMENT) return comment(i, t);

            if (lvl.pendingBreak && !(lvl.distinctOn && (t.is("ON") || t.type() == T.OPEN))) {
                lvl.pendingBreak = false;
                newline(lvl.base + 1);
            }
            if (pendingNewline) {
                pendingNewline = false;
                if (!lineStart) newline(lineIndent);
            }

            switch (t.type()) {
                case SEMI -> {
                    put(t);
                    levels.clear();
                    levels.push(new Level(Kind.TOP, 0, 0));
                    cases.clear();
                    if (next(i) >= 0) {
                        out.append("\n\n");
                        newline(0);
                    }
                    return i;
                }
                case OPEN -> {
                    open(i, t, lvl);
                    return i;
                }
                case CLOSE -> {
                    if (levels.size() > 1) {
                        Level closed = levels.pop();
                        if (closed.kind == Kind.SUBQUERY || closed.kind == Kind.BLOCK) newline(closed.openIndent);
                        levels.peek().distinctOn = false;
                    }
                    put(t);
                    return i;
                }
                case COMMA -> {
                    put(t);
                    if (lvl.commaIndent >= 0) newline(lvl.commaIndent);
                    return i;
                }
                default -> {
                }
            }

            if (t.kw() != null) {
                if (lvl.first == null) lvl.first = t.kw();
                if (lvl.clauses()) {
                    int done = clause(i, t, lvl);
                    if (done >= 0) return done;
                }
                if (lvl.clauses() && (t.is("AND") || t.is("OR")) && breaksConditions(lvl.clause)) {
                    if (t.is("AND") && lvl.between) {
                        lvl.between = false;
                    } else {
                        newline(lvl.base + 1);
                    }
                    put(t);
                    return i;
                }
                if (t.is("BETWEEN")) lvl.between = true;
                if (t.is("CASE")) return caseStart(i, t);
                if (!cases.isEmpty() && (t.is("WHEN") || t.is("ELSE"))) {
                    if (cases.peek() >= 0) newline(cases.peek() + 1);
                    put(t);
                    return i;
                }
                if (!cases.isEmpty() && t.is("END")) {
                    int at = cases.pop();
                    if (at >= 0) newline(at);
                    put(t);
                    return i;
                }
                if (lvl.tableParen && t.is("AS")) lvl.tableParen = false; // CREATE TABLE … AS SELECT
                if (lvl.distinctOn && t.is("ON")) {
                    put(t);
                    return i;
                }
            } else if (t.type() == T.WORD && lvl.first == null) {
                lvl.first = t.text().toUpperCase(Locale.ROOT);
            }
            put(t);
            return i;
        }

        private static boolean breaksConditions(String clause) {
            return "WHERE".equals(clause) || "HAVING".equals(clause) || "JOIN".equals(clause);
        }

        /** A clause keyword at {@code i} starts its line; returns the last token written, or -1 if it is not one. */
        private int clause(int i, Tok t, Level lvl) {
            String kw = t.kw();
            String prevKw = prev == null ? null : prev.kw();
            boolean first = isFirstWord(i) || "WITH".equals(lvl.clause);
            switch (kw) {
                case "SELECT" -> {
                    int last = startClause(i, "SELECT", lvl, 1);
                    int j = last;
                    if (wordAt(j + 1, "DISTINCT") || wordAt(j + 1, "ALL")) {
                        put(toks.get(++j));
                        if (toks.get(j).is("DISTINCT") && wordAt(j + 1, "ON")) lvl.distinctOn = true;
                    }
                    listBreak(lvl, j);
                    return j;
                }
                case "FROM" -> {
                    if ("DELETE".equals(prevKw) || "DISTINCT".equals(prevKw)) return -1;
                    return startClause(i, "FROM", lvl, 1);
                }
                case "WHERE", "HAVING", "LIMIT", "OFFSET", "RETURNING", "WINDOW" -> {
                    return startClause(i, kw, lvl, 1);
                }
                case "FETCH" -> {
                    return wordAt(i + 1, "FIRST") || wordAt(i + 1, "NEXT") || lowerAt(i + 1, "first") || lowerAt(i + 1, "next")
                            ? startClause(i, "FETCH", lvl, 1) : -1;
                }
                case "FOR" -> {
                    return lowerAt(i + 1, "update") || lowerAt(i + 1, "share") || lowerAt(i + 1, "no")
                            ? startClause(i, "FOR", lvl, 1) : -1;
                }
                case "GROUP", "ORDER" -> {
                    return wordAt(i + 1, "BY") ? startClause(i, kw + " BY", lvl, 2) : -1;
                }
                case "UNION", "INTERSECT", "EXCEPT" -> {
                    int n = wordAt(i + 1, "ALL") || wordAt(i + 1, "DISTINCT") ? 2 : 1;
                    return startClause(i, kw, lvl, n);
                }
                case "NATURAL", "LEFT", "RIGHT", "FULL", "INNER", "CROSS", "JOIN", "STRAIGHT_JOIN" -> {
                    int j = i;
                    while (j < toks.size() && toks.get(j).kw() != null && Set.of("NATURAL", "LEFT", "RIGHT", "FULL",
                            "INNER", "CROSS", "OUTER").contains(toks.get(j).kw())) j++;
                    if (j >= toks.size() || !(toks.get(j).is("JOIN") || toks.get(j).is("STRAIGHT_JOIN"))) return -1;
                    return startClause(i, "JOIN", lvl, j - i + 1);
                }
                case "INSERT" -> {
                    if (!first) return -1;
                    return startClause(i, "INSERT", lvl, wordAt(i + 1, "INTO") ? 2 : 1);
                }
                case "DELETE" -> {
                    return first ? startClause(i, "DELETE", lvl, 1) : -1;
                }
                case "UPDATE" -> {
                    return first ? startClause(i, "UPDATE", lvl, 1) : -1;
                }
                case "SET" -> {
                    if (!("UPDATE".equals(lvl.first) || "UPDATE".equals(prevKw))) return -1;
                    int last = startClause(i, "SET", lvl, 1);
                    listBreak(lvl, last);
                    return last;
                }
                case "VALUES" -> {
                    boolean insert = "INSERT".equals(lvl.first) && "INSERT".equals(lvl.clause) || first;
                    if (!insert) return -1;
                    int last = startClause(i, "VALUES", lvl, 1);
                    listBreak(lvl, last);
                    return last;
                }
                case "ON" -> {
                    if (!(wordAt(i + 1, "CONFLICT") || wordAt(i + 1, "DUPLICATE") || lowerAt(i + 1, "duplicate"))) return -1;
                    return startClause(i, "ON", lvl, 1);
                }
                case "WITH" -> {
                    if (!first) return -1;
                    int last = startClause(i, "WITH", lvl, wordAt(i + 1, "RECURSIVE") ? 2 : 1);
                    lvl.commaIndent = lvl.base;
                    return last;
                }
                case "CREATE" -> {
                    if (first) lvl.tableParen = createsTable(i);
                    return -1;
                }
                default -> {
                    return -1;
                }
            }
        }

        /** True if the token at {@code i} is the first word of its level (only comments and brackets before it). */
        private boolean isFirstWord(int i) {
            for (int j = i - 1; j >= 0; j--) {
                Tok t = toks.get(j);
                if (t.type() == T.LINE_COMMENT || t.type() == T.BLOCK_COMMENT) continue;
                return t.type() == T.OPEN || t.type() == T.SEMI;
            }
            return true;
        }

        /** CREATE [OR REPLACE] [TEMP …] TABLE: its first bracket holds the columns, one per line. */
        private boolean createsTable(int i) {
            for (int j = i + 1; j < toks.size() && j < i + 6; j++) {
                Tok t = toks.get(j);
                if (t.type() != T.WORD) return false;
                if (t.text().equalsIgnoreCase("TABLE")) return true;
            }
            return false;
        }

        /** Starts a new line at the level's indent with the {@code n} keywords from {@code i}; the last index. */
        private int startClause(int i, String name, Level lvl, int n) {
            if (!(out.isEmpty() && lineStart)) newline(lvl.base);
            for (int k = 0; k < n; k++) put(toks.get(i + k));
            lvl.clause = name;
            lvl.commaIndent = -1;
            lvl.between = false;
            lvl.pendingBreak = false;
            lvl.distinctOn = false;
            return i + n - 1;
        }

        /** After a list keyword at {@code last}: a list of more than one item gets one item per line. */
        private void listBreak(Level lvl, int last) {
            if (!hasTopLevelComma(last + 1)) {
                lvl.distinctOn = false;
                return;
            }
            lvl.pendingBreak = true;
            lvl.commaIndent = lvl.base + 1;
        }

        private boolean hasTopLevelComma(int from) {
            int depth = 0;
            for (int j = from; j < toks.size(); j++) {
                Tok t = toks.get(j);
                switch (t.type()) {
                    case OPEN, OPEN_BRACKET -> depth++;
                    case CLOSE, CLOSE_BRACKET -> {
                        if (--depth < 0) return false;
                    }
                    case SEMI -> {
                        return false;
                    }
                    case COMMA -> {
                        if (depth == 0) return true;
                    }
                    default -> {
                        if (depth == 0 && t.kw() != null && LIST_END.contains(t.kw())
                                && !(t.is("ON") && j > 0 && toks.get(j - 1).is("DISTINCT"))) return false;
                    }
                }
            }
            return false;
        }

        private void open(int i, Tok t, Level lvl) {
            int n = next(i);
            Tok after = n < 0 ? null : toks.get(n);
            if (after != null && (after.is("SELECT") || after.is("WITH") || after.is("VALUES") && levels.size() > 0 && !"INSERT".equals(lvl.clause))) {
                put(t);
                levels.push(new Level(Kind.SUBQUERY, lineIndent + 1, lineIndent));
                newline(lineIndent + 1);
            } else if (lvl.tableParen) {
                lvl.tableParen = false;
                put(t);
                Level block = new Level(Kind.BLOCK, lineIndent + 1, lineIndent);
                block.commaIndent = lineIndent + 1;
                levels.push(block);
                newline(lineIndent + 1);
            } else {
                put(t);
                levels.push(new Level(Kind.INLINE, lvl.base, lineIndent));
            }
        }

        private int caseStart(int i, Tok t) {
            int end = caseEnd(i);
            boolean multiline = end < 0 || width(i, end) > CASE_WIDTH;
            put(t);
            cases.push(multiline ? lineIndent : -1);
            return i;
        }

        /** The index of the END of the CASE at {@code i}, or -1. */
        private int caseEnd(int i) {
            int depth = 0;
            for (int j = i; j < toks.size(); j++) {
                Tok t = toks.get(j);
                if (t.is("CASE")) depth++;
                else if (t.is("END") && --depth == 0) return j;
                else if (t.type() == T.SEMI || t.type() == T.LINE_COMMENT) return -1;
                else if (t.is("SELECT")) return -1; // a subquery inside: always over several lines
            }
            return -1;
        }

        /** About how wide tokens {@code from}..{@code to} are on one line. */
        private int width(int from, int to) {
            int w = 0;
            for (int j = from; j <= to; j++) w += toks.get(j).text().length() + 1;
            return w;
        }

        private int comment(int i, Tok t) {
            boolean ownLine = t.newline() || i == 0;
            if (!ownLine && lineStart && !out.isEmpty()) {
                // it followed the previous token on its line: keep it there
                int keep = out.length();
                while (keep > 0 && out.charAt(keep - 1) == ' ') keep--;
                if (keep > 0 && out.charAt(keep - 1) == '\n') {
                    int indent = lineIndent;
                    out.setLength(keep - 1);
                    out.append(' ').append(t.text());
                    newline(indent);
                    return i;
                }
            }
            if (ownLine && !lineStart) newline(lineIndent);
            if (!lineStart) out.append(' ');
            out.append(t.text());
            lineStart = false;
            int n = next(i);
            if (t.type() == T.LINE_COMMENT || n >= 0 && toks.get(n).newline()) pendingNewline = true;
            return i;
        }

        /** The index of the next token after {@code i}, or -1. */
        private int next(int i) {
            return i + 1 < toks.size() ? i + 1 : -1;
        }

        private boolean wordAt(int i, String kw) {
            return i < toks.size() && toks.get(i).is(kw);
        }

        private boolean lowerAt(int i, String word) {
            return i < toks.size() && toks.get(i).type() == T.WORD && toks.get(i).text().equalsIgnoreCase(word);
        }

        private void newline(int indent) {
            int end = out.length();
            while (end > 0 && out.charAt(end - 1) == ' ') end--;
            out.setLength(end);
            if (!out.isEmpty() && out.charAt(out.length() - 1) != '\n') out.append('\n');
            if (!out.isEmpty()) out.append(INDENT.repeat(Math.max(0, indent)));
            lineIndent = indent;
            lineStart = true;
        }

        private void put(Tok t) {
            if (!lineStart && spaceBetween(prev, t)) out.append(' ');
            out.append(t.text());
            lineStart = false;
            prevPrev = prev;
            prev = t;
        }

        private boolean spaceBetween(Tok a, Tok b) {
            if (a == null) return false;
            if (a.type() == T.LINE_COMMENT || a.type() == T.BLOCK_COMMENT) return true;
            switch (b.type()) {
                case COMMA, CLOSE, SEMI, DOT, CLOSE_BRACKET -> {
                    return false;
                }
                default -> {
                }
            }
            switch (a.type()) {
                case OPEN, DOT, OPEN_BRACKET -> {
                    return false;
                }
                default -> {
                }
            }
            if (a.text().equals("::") || b.text().equals("::")) return false;
            if (b.type() == T.OPEN_BRACKET) {
                return !(a.type() == T.WORD || a.type() == T.STRING || a.type() == T.CLOSE || a.type() == T.CLOSE_BRACKET) || b.space();
            }
            if (b.type() == T.OPEN) {
                if (a.kw() != null && SPACE_BEFORE_BRACKET.contains(a.kw())) return true;
                if (a.type() == T.WORD || a.type() == T.STRING || a.type() == T.CLOSE_BRACKET) return b.space();
                return true;
            }
            // E'…', N'…', _utf8'…': a prefix glued to its string stays glued
            if (b.type() == T.STRING && a.type() == T.WORD && !b.space()) return false;
            // and a word, number or string right after a string: a quote the lexer read differently (E'\'') stays as typed
            if (a.type() == T.STRING && !b.space() && (b.type() == T.WORD || b.type() == T.NUMBER || b.type() == T.STRING)) {
                return false;
            }
            if (a.type() == T.OP && (a.text().equals("-") || a.text().equals("+") || a.text().equals("~")) && unary()) {
                return false;
            }
            return true;
        }

        /** The last token written (a sign) is unary: nothing, a bracket, comma, operator or keyword before it. */
        private boolean unary() {
            Tok before = prevPrev;
            return before == null || before.type() == T.OPEN || before.type() == T.COMMA || before.type() == T.OP
                    || before.type() == T.OPEN_BRACKET || before.kw() != null && !before.is("END");
        }
    }
}
