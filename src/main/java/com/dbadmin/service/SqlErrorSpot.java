package com.dbadmin.service;

import com.dbadmin.service.NamedParams.ParsedSql;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * Where in a statement the database found an error: the word there, [start, end) in the statement as written.
 * Only PostgreSQL reports a position; MySQL and SQLite errors have none.
 */
public record SqlErrorSpot(int start, int end) {

    /** The spot {@code error} points at, or null if it has none. {@code parsed} is what {@code sql} was run as. */
    public static SqlErrorSpot find(Throwable error, String sql, ParsedSql parsed) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof PSQLException e) {
                ServerErrorMessage m = e.getServerErrorMessage();
                return m == null ? null : at(m.getPosition(), sql, parsed);
            }
        }
        return null;
    }

    /** The error's message without the "Position: 497" line, for when the spot itself is shown. */
    public static String messageWithoutPosition(Throwable error) {
        return String.valueOf(error.getMessage()).replaceFirst("\\R\\s*Position: \\d+", "");
    }

    /**
     * @param position the server's position: characters (code points) from 1, in the text it was sent, where
     *                 the driver has made each parameter "$1", "$2", ...
     */
    static SqlErrorSpot at(int position, String sql, ParsedSql parsed) {
        if (position < 1 || sql.isBlank()) return null;
        int left = position - 1; // code points still to go
        int from = 0;
        for (int i = 0; i < parsed.names().size(); i++) {
            int param = parsed.starts().get(i);
            int before = sql.codePointCount(from, param);
            if (left < before) break;
            left -= before;
            int sent = ("$" + (i + 1)).length();
            int end = param + 1 + parsed.names().get(i).length();
            if (left < sent) return new SqlErrorSpot(param, end);
            left -= sent;
            from = end;
        }
        if (left > sql.codePointCount(from, sql.length())) return null;
        return wordAt(sql, sql.offsetByCodePoints(from, left));
    }

    /** The (qualified) name, number or quoted text starting at {@code start}, else the one character there. */
    private static SqlErrorSpot wordAt(String sql, int start) {
        // "syntax error at end of input" points past the text: show its last character
        while (start > 0 && (start >= sql.length() || Character.isWhitespace(sql.charAt(start)))) start--;
        char first = sql.charAt(start);
        int end = start + 1;
        if (first == '\'' || first == '"') {
            int close = sql.indexOf(first, end);
            if (close >= 0) end = close + 1;
        } else if (isWord(first)) {
            while (end < sql.length() && (isWord(sql.charAt(end))
                    || sql.charAt(end) == '.' && end + 1 < sql.length() && isWord(sql.charAt(end + 1)))) end++;
        } else if (Character.isHighSurrogate(first) && end < sql.length()) {
            end++;
        }
        return new SqlErrorSpot(start, end);
    }

    private static boolean isWord(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
