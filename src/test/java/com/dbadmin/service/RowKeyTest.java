package com.dbadmin.service;

import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.DbType;
import com.dbadmin.service.DatabaseSession.RowChanges;
import com.dbadmin.service.DatabaseSession.RowKey;
import com.dbadmin.service.DatabaseSession.RowUpdate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Which key finds a row again for editing: the primary key, else a unique index of NOT NULL columns (SQLite). */
class RowKeyTest {

    @TempDir
    Path tmp;

    private DatabaseSession session;

    @BeforeEach
    void open() throws Exception {
        Path file = tmp.resolve("keys.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var st = c.createStatement()) {
            st.execute("create table with_pk (id integer primary key, code text not null unique)");
            st.execute("create table users (email text not null, name text, nick text)");
            st.execute("create unique index uq_users_nick on users (nick)"); // nullable: not usable
            st.execute("create unique index uq_users_email on users (email)");
            st.execute("create table lines (order_no int not null, line_no int not null, item text not null, note text)");
            st.execute("create unique index uq_lines_item on lines (order_no, line_no, item)");
            st.execute("create unique index uq_lines on lines (order_no, line_no)");
            st.execute("create table nullable_only (a text, b text)");
            st.execute("create unique index uq_a on nullable_only (a)");
            st.execute("create table expr (a text not null)");
            st.execute("create unique index uq_lower on expr (lower(a))");
            st.execute("create table plain (a text not null)");
            st.execute("insert into users (email, name) values ('a@x', 'Ann'), ('b@x', 'Bob'), ('c@x', 'Cid')");
        }
        ConnectionConfig c = new ConnectionConfig();
        c.setName("keys");
        c.setType(DbType.SQLITE);
        c.setDatabase(file.toString());
        c.setReadOnly(false);
        session = DatabaseSession.open(c);
    }

    @AfterEach
    void close() {
        session.close();
    }

    private RowKey key(String table) throws Exception {
        return session.rowKey(session.resolveTable(null, table));
    }

    @Test
    void primaryKeyFirst() throws Exception {
        RowKey k = key("with_pk");
        assertEquals(List.of("id"), k.columns());
        assertNull(k.uniqueIndex());
        assertEquals("primary key (id)", k.describe());
    }

    @Test
    void elseTheNarrowestUniqueKeyOfNotNullColumns() throws Exception {
        assertEquals(new RowKey(List.of("email"), "uq_users_email"), key("users"), "the nullable unique nick is skipped");
        assertEquals(new RowKey(List.of("order_no", "line_no"), "uq_lines"), key("lines"), "fewest columns, in index order");
        assertEquals("unique key uq_lines (order_no, line_no)", key("lines").describe());
    }

    @Test
    void noneWithoutAUsableKey() throws Exception {
        assertNull(key("nullable_only"), "NULLs need not be unique");
        assertNull(key("expr"), "an expression index names no column");
        assertNull(key("plain"));
    }

    @Test
    void updatesAndDeletesByTheUniqueKey() throws Exception {
        var users = session.resolveTable(null, "users");
        RowChanges changes = new RowChanges(List.of(Map.of("email", "a@x")),
                List.of(new RowUpdate(Map.of("email", "b@x"), Map.of("name", "Bobby"))), List.of());
        assertEquals(List.of("DELETE FROM \"users\" WHERE \"email\" = 'a@x'",
                "UPDATE \"users\" SET \"name\" = 'Bobby' WHERE \"email\" = 'b@x'"), session.describeChanges(users, changes));
        assertEquals(2, session.applyChanges(users, changes));
        assertEquals(List.of(List.of("b@x", "Bobby"), List.of("c@x", "Cid")),
                session.execute("select email, name from users order by email", 10).data().rows());
    }
}
