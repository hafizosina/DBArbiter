package com.dbadmin.service;

import com.dbadmin.model.DbType;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The word a PostgreSQL error position points at, in the statement as the user wrote it. */
class SqlErrorSpotTest {

    /** The marked text for an error at the 1-based {@code position} of what the server got. */
    private static String word(String sql, int position) {
        SqlErrorSpot s = SqlErrorSpot.at(position, sql, NamedParams.parse(sql, DbType.POSTGRESQL));
        return s == null ? null : sql.substring(s.start(), s.end());
    }

    @Test
    void marksTheWholeNameNumberOrQuotedText() {
        assertEquals("i.ready", word("select i.ready, 1", 8));
        assertEquals("\"My Col\"", word("select \"My Col\" from t", 8));
        assertEquals("'abc'", word("select 'abc'::int", 8));
        assertEquals(")", word("select )", 8));
    }

    @Test
    void endOfInputMarksTheLastCharacter() {
        assertEquals("(", word("select (", 9));
        assertNull(word("select 1", 50));
        assertNull(word("select 1", 0));
    }

    @Test
    void parametersAreLongerThanWhatTheServerGot() {
        String sql = "select :first_name, :b, nope from t";
        String sent = "select $1, $2, nope from t";
        assertEquals("nope", word(sql, sent.indexOf("nope") + 1));
        assertEquals(":b", word(sql, sent.indexOf("$2") + 1));
        assertEquals("select", word(sql, 1));
    }

    @Test
    void positionsCountCodePoints() {
        String sql = "select '😀😀', nope";
        assertEquals("nope", word(sql, sql.codePointCount(0, sql.indexOf("nope")) + 1));
    }

    @Test
    void readsThePositionOfADriverError() {
        String sql = "select nope";
        PSQLException e = new PSQLException(new ServerErrorMessage("SERROR\0Mcolumn \"nope\" does not exist\0P8\0"));
        var parsed = NamedParams.parse(sql, DbType.POSTGRESQL);
        assertEquals(new SqlErrorSpot(7, 11), SqlErrorSpot.find(new RuntimeException(e), sql, parsed));
        assertEquals("ERROR: column \"nope\" does not exist", SqlErrorSpot.messageWithoutPosition(e));
        assertNull(SqlErrorSpot.find(new SQLException("no such column: nope"), sql, parsed));
    }
}
