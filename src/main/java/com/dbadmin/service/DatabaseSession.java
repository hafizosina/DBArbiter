package com.dbadmin.service;

import com.dbadmin.model.BlobValue;
import com.dbadmin.model.ColumnInfo;
import com.dbadmin.model.ColumnType;
import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.DbType;
import com.dbadmin.model.Namespace;
import com.dbadmin.model.StatementResult;
import com.dbadmin.model.TableData;
import com.dbadmin.model.TableRef;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * One open JDBC connection, read-only unless the connection is configured otherwise. JDBC connections are not thread-safe,
 * so all work for a session runs on its own single worker thread.
 */
public class DatabaseSession implements AutoCloseable {

    private static final Logger LOG = AppLog.get(DatabaseSession.class);

    /** A connection idle longer than this is checked (and reopened if dead) before it is used. */
    private static final long IDLE_CHECK_NANOS = 30_000_000_000L;

    private final ConnectionConfig config;
    /** Replaced when a dead connection is reopened; only used on the worker thread (and by close). */
    private volatile Connection connection;
    private final ExecutorService worker;
    /** Reads the structure (schemas, tables, columns, keys, views, DDL, …) through this session's connection. */
    private final Metadata metadata;
    private volatile Statement running;
    private volatile Consumer<String> onReconnect;
    // worker-thread state
    private long lastUsedNanos = System.nanoTime();
    /** Set when the current task sent a user statement, which must not be retried automatically. */
    private boolean statementSent;

    private DatabaseSession(ConnectionConfig config, Connection connection) {
        this.config = config;
        this.connection = connection;
        this.metadata = new Metadata(this); // after config: it reads the database type from the session
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "db-" + config.getName());
            t.setDaemon(true);
            return t;
        });
    }

    public static DatabaseSession open(ConnectionConfig config) throws SQLException {
        DatabaseSession session = new DatabaseSession(config, openConnection(config));
        LOG.info("Connected to \"" + config.getName() + "\" (" + config.getType() + (config.isReadOnly() ? ", read-only)" : ", read-write)"));
        return session;
    }

    /** Opens and closes a connection, throwing if anything is wrong. */
    public static String test(ConnectionConfig config) throws SQLException {
        try (Connection c = openConnection(config)) {
            DatabaseMetaData md = c.getMetaData();
            return md.getDatabaseProductName() + " " + md.getDatabaseProductVersion();
        }
    }

    private static Connection openConnection(ConnectionConfig config) throws SQLException {
        Properties props = new Properties();
        boolean readOnly = config.isReadOnly();
        if (config.getType() == DbType.SQLITE) {
            // SQLITE_OPEN_READONLY or SQLITE_OPEN_READWRITE, never CREATE: a wrong path must not
            // silently create an empty database file
            props.setProperty("open_mode", readOnly ? "1" : "2");
        } else {
            if (readOnly && config.getType() == DbType.POSTGRESQL) {
                // the default ("transaction") only enforces read-only when autocommit is off
                props.setProperty("readOnlyMode", "always");
            }
            if (config.getType() == DbType.POSTGRESQL) {
                // send string parameters untyped, so ":id" = '5' works against a bigint column
                props.setProperty("stringtype", "unspecified");
            }
            if (config.getUsername() != null) props.setProperty("user", config.getUsername());
            if (config.getPassword() != null) props.setProperty("password", config.getPassword());
        }
        DriverManager.setLoginTimeout(10);
        Connection c = DriverManager.getConnection(config.jdbcUrl(), props);
        if (readOnly && config.getType() != DbType.SQLITE) {
            c.setReadOnly(true);
        }
        return c;
    }

    /** The current connection (it changes when the session reconnects). */
    Connection connection() {
        return connection;
    }

    public ConnectionConfig getConfig() {
        return config;
    }

    /** Called (on the worker thread) with the connection name after a dead connection was reopened. */
    public void setOnReconnect(Consumer<String> listener) {
        this.onReconnect = listener;
    }

    /**
     * Runs a task on this session's worker thread. A dead connection is reopened first, or when the
     * task fails because the connection died. Then the task is retried once, unless it had sent a
     * user statement (script, query box): that might already have run, so it is reported instead.
     * Only if reconnecting fails does the caller see an error.
     */
    public <T> Future<T> submit(Callable<T> task) {
        return worker.submit(() -> {
            statementSent = false;
            try {
                if (connection.isClosed() || System.nanoTime() - lastUsedNanos > IDLE_CHECK_NANOS && !isAlive()) {
                    reopen();
                }
                try {
                    return task.call();
                } catch (Exception e) {
                    if (isAlive()) throw e; // an ordinary error, e.g. bad SQL
                    reopen();
                    if (statementSent) {
                        throw new SQLException("The connection was lost and has been re-opened. "
                                + "The statement may not have run; run it again.", e);
                    }
                    return task.call();
                }
            } finally {
                lastUsedNanos = System.nanoTime();
            }
        });
    }

    private boolean isAlive() {
        try {
            return !connection.isClosed() && connection.isValid(5);
        } catch (SQLException e) {
            return false;
        }
    }

    private void reopen() throws SQLException {
        LOG.warning("Connection to \"" + config.getName() + "\" was lost; reopening it");
        try {
            connection.close();
        } catch (SQLException ignored) {
            // already broken
        }
        try {
            connection = openConnection(config);
        } catch (SQLException e) {
            throw new SQLException("Lost the connection to \"" + config.getName() + "\" and could not reconnect: "
                    + e.getMessage(), e.getSQLState(), e);
        }
        Consumer<String> listener = onReconnect;
        if (listener != null) listener.accept(config.getName());
    }

    // ---- structure: read by Metadata ------------------------------------

    /** A column as compared between databases. {@code digits} is the scale of numeric types, or null. */
    public record ColumnDef(String name, String type, int size, Integer digits, boolean nullable, String defaultValue) {
    }

    public List<Namespace> listNamespaces() throws SQLException {
        return metadata.listNamespaces();
    }

    public List<TableRef> listTables(Namespace ns) throws SQLException {
        return metadata.listTables(ns);
    }

    public String defaultNamespace() throws SQLException {
        return metadata.defaultNamespace();
    }

    public List<ColumnInfo> columnInfo(TableRef t) throws SQLException {
        return metadata.columnInfo(t);
    }

    public TableData listColumns(TableRef t) throws SQLException {
        return metadata.listColumns(t);
    }

    public List<ColumnDef> columnDefs(TableRef t) throws SQLException {
        return metadata.columnDefs(t);
    }

    public Set<String> generatedColumns(TableRef t) throws SQLException {
        return metadata.generatedColumns(t);
    }

    public List<com.dbadmin.model.CatalogColumn> namespaceColumns(Namespace ns) throws SQLException {
        return metadata.namespaceColumns(ns);
    }

    /** Each table's row count as the catalog estimates it, by name; tables without an estimate are left out. */
    public Map<String, Long> estimatedRows(Namespace ns) throws SQLException {
        return metadata.estimatedRows(ns);
    }

    /**
     * Runs a query that returns one row of numbers (e.g. counts), with text parameters, stopped after
     * {@code timeoutSeconds} (0: no limit). Cancellable with {@link #cancelRunning()}. Nulls read as 0.
     */
    public List<Long> countRow(String sql, List<String> params, int timeoutSeconds) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            running = ps;
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            if (timeoutSeconds > 0) ps.setQueryTimeout(timeoutSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                List<Long> row = new ArrayList<>();
                if (rs.next()) {
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getLong(i));
                }
                return row;
            }
        } finally {
            running = null;
        }
    }

    /** The columns exactly as defined, for editing them (see {@link ColumnSpec}). */
    public List<ColumnSpec> columnSpecs(TableRef t) throws SQLException {
        return metadata.columnSpecs(t);
    }

    public List<String> primaryKey(TableRef t) throws SQLException {
        return metadata.primaryKey(t);
    }

    /**
     * The columns that find one row again: the primary key ({@code uniqueIndex} null) or a unique index of NOT NULL
     * columns (its name).
     */
    public record RowKey(List<String> columns, String uniqueIndex) {
        /** "primary key (id)" or "unique key uq_email (email)". */
        public String describe() {
            return (uniqueIndex == null ? "primary key" : "unique key " + uniqueIndex) + " (" + String.join(", ", columns) + ")";
        }
    }

    /** The primary key, else a unique index of NOT NULL columns; null if the table has neither. */
    public RowKey rowKey(TableRef t) throws SQLException {
        return metadata.rowKey(t);
    }

    /** One edited row: its key (primary or unique) (column -> original value) and the new values (column -> value or null). */
    public record RowUpdate(Map<String, Object> key, Map<String, Object> values) {
    }

    /**
     * Unsaved changes to one table's rows: rows to delete (by their key), updates, and new rows
     * (column -> value; columns left out get their default).
     */
    public record RowChanges(List<Map<String, Object>> deletes, List<RowUpdate> updates, List<Map<String, Object>> inserts) {
        public int size() {
            return deletes.size() + updates.size() + inserts.size();
        }
    }

    /** The statements for the changes, in the order they run, for showing; the real statements bind the values. */
    public List<String> describeChanges(TableRef t, RowChanges changes) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        List<String> sql = new ArrayList<>();
        for (Map<String, Object> key : changes.deletes()) {
            sql.add("DELETE FROM " + qualifiedName(t) + " WHERE " + assignments(key, q, " AND ", true));
        }
        for (RowUpdate u : changes.updates()) {
            sql.add("UPDATE " + qualifiedName(t) + " SET " + assignments(u.values(), q, ", ", true)
                    + " WHERE " + assignments(u.key(), q, " AND ", true));
        }
        for (Map<String, Object> row : changes.inserts()) sql.add(insertSql(t, row, q, true));
        return sql;
    }

    /** "a = 1, b = 'x'" with the values written out, or "a = ?, b = ?". */
    private static String assignments(Map<String, Object> values, String q, String separator, boolean literals) {
        List<String> parts = new ArrayList<>();
        values.forEach((c, v) -> parts.add(quote(c, q) + " = " + (literals ? literal(v) : "?")));
        return String.join(separator, parts);
    }

    private String insertSql(TableRef t, Map<String, Object> row, String q, boolean literals) throws SQLException {
        if (row.isEmpty()) {
            // every column left to its default
            return "INSERT INTO " + qualifiedName(t) + (config.getType() == DbType.MYSQL ? " () VALUES ()" : " DEFAULT VALUES");
        }
        return "INSERT INTO " + qualifiedName(t) + " (" + String.join(", ", row.keySet().stream().map(c -> quote(c, q)).toList())
                + ") VALUES (" + String.join(", ", row.values().stream().map(v -> literals ? literal(v) : "?").toList()) + ")";
    }

    private static String literal(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        if (v instanceof BlobValue b) return "<" + b.length() + " bytes>";
        return "'" + v.toString().replace("'", "''") + "'";
    }

    /**
     * Applies the changes in one transaction: deletes, updates, then inserts. Each delete and update must hit
     * exactly one row (found by its primary or unique key); otherwise everything is rolled back and an exception says
     * which row. Values are sent as text (the database converts them), booleans as booleans, binary values as
     * bytes; key values with their original types. Returns the number of rows written.
     */
    public int applyChanges(TableRef t, RowChanges changes) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        boolean autoCommit = connection.getAutoCommit();
        statementSent = true;
        connection.setAutoCommit(false);
        try {
            int done = 0;
            for (Map<String, Object> key : changes.deletes()) {
                String sql = "DELETE FROM " + qualifiedName(t) + " WHERE " + assignments(key, q, " AND ", false);
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    int i = 1;
                    for (Object k : key.values()) ps.setObject(i++, k);
                    expectOne(ps.executeUpdate(), key);
                }
                done++;
            }
            for (RowUpdate u : changes.updates()) {
                String sql = "UPDATE " + qualifiedName(t) + " SET " + assignments(u.values(), q, ", ", false)
                        + " WHERE " + assignments(u.key(), q, " AND ", false);
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    int i = 1;
                    for (Object v : u.values().values()) bindValue(ps, i++, v);
                    for (Object k : u.key().values()) ps.setObject(i++, k);
                    expectOne(ps.executeUpdate(), u.key());
                }
                done++;
            }
            for (Map<String, Object> row : changes.inserts()) {
                try (PreparedStatement ps = connection.prepareStatement(insertSql(t, row, q, false))) {
                    int i = 1;
                    for (Object v : row.values()) bindValue(ps, i++, v);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    throw new SQLException("New row " + row + ": " + e.getMessage() + " Nothing was saved.", e);
                }
                done++;
            }
            connection.commit();
            return done;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private static void expectOne(int count, Map<String, Object> key) throws SQLException {
        if (count != 1) {
            throw new SQLException("The row with " + key + " " + (count == 0
                    ? "no longer exists (changed or deleted meanwhile)" : "is not unique (" + count + " rows)")
                    + ". Nothing was saved.");
        }
    }

    private static void bindValue(PreparedStatement ps, int i, Object v) throws SQLException {
        if (v == null) ps.setNull(i, java.sql.Types.VARCHAR);
        else if (v instanceof Boolean b) ps.setBoolean(i, b); // e.g. MySQL reads 'true' as 0
        else if (v instanceof BlobValue b) {
            if (b.isTruncated()) throw new SQLException("A binary value of " + b.length() + " bytes is too large to copy here.");
            ps.setBytes(i, b.head());
        } else ps.setString(i, v.toString());
    }

    /**
     * Runs schema changes (see {@link SchemaChange}) in order. PostgreSQL and SQLite run them in one transaction, so a
     * failure changes nothing; MySQL commits each one at once, so the message says which ones were already made.
     */
    public void applySchemaChange(List<String> statements) throws SQLException {
        boolean transactional = config.getType() != DbType.MYSQL;
        boolean autoCommit = connection.getAutoCommit();
        statementSent = true;
        if (transactional) connection.setAutoCommit(false);
        try {
            for (int i = 0; i < statements.size(); i++) {
                try (Statement st = connection.createStatement()) {
                    running = st;
                    st.execute(statements.get(i));
                } catch (SQLException e) {
                    String done = transactional || i == 0 ? " Nothing was changed."
                            : " MySQL makes each schema change at once: the " + i + " statement(s) before it were made.";
                    throw new SQLException((statements.size() > 1 ? "Statement " + (i + 1) + " of " + statements.size() + ": " : "")
                            + e.getMessage() + done, e);
                } finally {
                    running = null;
                }
            }
            if (transactional) connection.commit();
        } catch (SQLException | RuntimeException e) {
            if (transactional) connection.rollback();
            throw e;
        } finally {
            if (transactional) connection.setAutoCommit(autoCommit);
        }
    }

    public String viewDefinition(TableRef t) throws SQLException {
        return metadata.viewDefinition(t);
    }

    public String ddl(TableRef t) throws SQLException {
        return metadata.ddl(t);
    }

    public TableRef resolveTable(String qualifier, String name) throws SQLException {
        return metadata.resolveTable(qualifier, name);
    }

    /** See {@link PostgresDialect#serialType}. */
    static String serialType(String type, String defaultExpr, String ownedSequence) {
        return PostgresDialect.serialType(type, defaultExpr, ownedSequence);
    }

    /**
     * Rows of a table matching {@code where} (SQL condition, or null for all), ordered by {@code orderBy},
     * at most {@code maxRows} (truncated tells if more exist). Used to compare data between databases.
     * The caller makes sure {@code where} is a plain condition (see SqlSplitter.isReadOnlyQuery).
     */
    public StatementResult fetchOrdered(TableRef t, List<String> orderBy, String where, int maxRows) throws SQLException {
        return execute(orderedSql(t, orderBy, where), List.of(), maxRows);
    }

    /** The query {@link #fetchOrdered} runs: the table's rows, filtered, in the given order. */
    public String orderedSql(TableRef t, List<String> orderBy, String where) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(qualifiedName(t));
        if (where != null && !where.isBlank()) sql.append(" WHERE (").append(where).append(")");
        for (int i = 0; i < orderBy.size(); i++) {
            sql.append(i == 0 ? " ORDER BY " : ", ").append(quote(orderBy.get(i), q));
        }
        return sql.toString();
    }

    public TableData listIndexes(TableRef t) throws SQLException {
        return metadata.listIndexes(t);
    }

    public TableData listConstraints(TableRef t) throws SQLException {
        return metadata.listConstraints(t);
    }

    public TableData listForeignKeys(TableRef t) throws SQLException {
        return metadata.listForeignKeys(t);
    }

    /** A foreign key of a table: its columns point to {@code targetColumns} of {@code target}. */
    public record ForeignKey(List<String> columns, TableRef target, List<String> targetColumns) {
    }

    /** The table's foreign keys (none for a view), each with its columns in order. */
    public List<ForeignKey> foreignKeys(TableRef t) throws SQLException {
        List<ForeignKey> keys = new ArrayList<>();
        if (t.isView()) return keys;
        try (ResultSet rs = connection.getMetaData().getImportedKeys(t.catalog(), t.schema(), t.name())) {
            List<String> from = new ArrayList<>();
            List<String> to = new ArrayList<>();
            TableRef target = null;
            while (rs.next()) {
                if (rs.getShort("KEY_SEQ") == 1 && !from.isEmpty()) {
                    keys.add(new ForeignKey(from, target, to));
                    from = new ArrayList<>();
                    to = new ArrayList<>();
                }
                target = new TableRef(rs.getString("PKTABLE_CAT"), rs.getString("PKTABLE_SCHEM"), rs.getString("PKTABLE_NAME"), "TABLE");
                from.add(rs.getString("FKCOLUMN_NAME"));
                to.add(rs.getString("PKCOLUMN_NAME"));
            }
            if (!from.isEmpty()) keys.add(new ForeignKey(from, target, to));
        }
        return keys;
    }

    /** The row of {@code fk}'s table that the values point to (the first, if several), or no rows. */
    public TableData referencedRow(ForeignKey fk, List<Object> values) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        List<String> where = fk.targetColumns().stream().map(c -> quote(c, q) + " = ?").toList();
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM " + qualifiedName(fk.target())
                + " WHERE " + String.join(" AND ", where))) {
            ps.setMaxRows(1);
            for (int i = 0; i < values.size(); i++) ps.setObject(i + 1, values.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                List<String> columns = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) columns.add(md.getColumnLabel(i));
                List<List<Object>> rows = new ArrayList<>();
                if (rs.next()) {
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= columns.size(); i++) row.add(rs.getObject(i));
                    rows.add(row);
                }
                return new TableData(columns, rows);
            }
        }
    }

    /**
     * The namespace's sequences (MySQL: AUTO_INCREMENT counters, SQLite: sqlite_sequence), or only those of
     * {@code table}: (Sequence, Last value, Increment, Start, Table, Column).
     */
    public TableData listSequences(Namespace ns, String table) throws SQLException {
        return metadata.listSequences(ns, table);
    }

    /** One more than the column's highest value (1 for an empty table): where a sequence should go on from. */
    public long nextFree(TableRef t, String column) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(" + quote(column, q) + "), 0) + 1 FROM " + qualifiedName(t))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** The statement that makes a sequence give {@code next} next (not run). */
    public String restartSequenceSql(Namespace ns, String sequence, String table, long next) throws SQLException {
        return metadata.restartSequence(ns, sequence, table, next);
    }

    /** The namespace's functions and procedures: rows of (name, kind, arguments, returns, id). */
    public TableData listFunctions(Namespace ns) throws SQLException {
        return metadata.listFunctions(ns);
    }

    /** The CREATE statement of a function, {@code row} being one of {@link #listFunctions}. */
    public String functionDefinition(Namespace ns, List<Object> row) throws SQLException {
        return metadata.functionDefinition(ns, row);
    }

    public TableData listTriggers(TableRef t) throws SQLException {
        return metadata.listTriggers(t);
    }

    // ---- data ------------------------------------------------------------

    public long countRows(TableRef t) throws SQLException {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualifiedName(t))) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    public TableData fetchRows(TableRef t, int limit, long offset) throws SQLException {
        String sql = "SELECT * FROM " + qualifiedName(t) + " LIMIT ? OFFSET ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, limit);
            ps.setLong(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                return readRows(rs, Integer.MAX_VALUE);
            }
        }
    }

    // ---- scripts ---------------------------------------------------------

    /** Executes one statement, fetching at most {@code maxRows} rows if it returns a result set. */
    public StatementResult execute(String sql, int maxRows) throws SQLException {
        return execute(sql, List.of(), maxRows);
    }

    /**
     * Executes one statement with values for its '?' placeholders (a null entry binds SQL NULL).
     * Values are sent as untyped text so the database converts them to the column's type.
     */
    public StatementResult execute(String sql, List<String> params, int maxRows) throws SQLException {
        return execute(sql, params, maxRows, 0);
    }

    /**
     * Like {@link #execute(String, List, int)}, but skips the first {@code skip} rows: re-runs a
     * read-only query to fetch its next chunk. The server is asked for no more than it takes.
     */
    public StatementResult execute(String sql, List<String> params, int maxRows, int skip) throws SQLException {
        long start = System.nanoTime();
        statementSent = true;
        try (Statement st = params.isEmpty() ? connection.createStatement() : connection.prepareStatement(sql)) {
            running = st;
            st.setMaxRows(skip + maxRows + 1);
            boolean hasResultSet;
            if (st instanceof PreparedStatement ps) {
                for (int i = 0; i < params.size(); i++) {
                    if (params.get(i) == null) ps.setNull(i + 1, java.sql.Types.VARCHAR);
                    else ps.setString(i + 1, params.get(i));
                }
                hasResultSet = ps.execute();
            } else {
                hasResultSet = st.execute(sql);
            }
            if (hasResultSet) {
                try (ResultSet rs = st.getResultSet()) {
                    for (int i = 0; i < skip && rs.next(); i++) {
                        // rows of earlier chunks
                    }
                    TableData data = readRows(rs, maxRows);
                    boolean truncated = rs.next();
                    return new StatementResult(sql, params, data, -1, elapsedMillis(start), truncated, messages(st));
                }
            }
            return new StatementResult(sql, params, null, st.getUpdateCount(), elapsedMillis(start), false, messages(st));
        } finally {
            running = null;
        }
    }

    /** The server's messages for a statement: PostgreSQL notices (RAISE NOTICE) and warnings, in order. */
    private static List<String> messages(Statement st) {
        List<String> messages = new ArrayList<>();
        try {
            for (java.sql.SQLWarning w = st.getWarnings(); w != null && messages.size() < 1000; w = w.getNextWarning()) {
                if (w.getMessage() != null) messages.add(w.getMessage());
            }
        } catch (SQLException ignored) {
            // the statement ran; its messages are only extra
        }
        return messages;
    }

    /**
     * Runs a query and hands every row to {@code sink} as it is read, without keeping the rows (for exports of
     * any size). Values are whole (binary data as byte[], long text in full). Returns the number of rows.
     */
    public long streamRows(String sql, com.dbadmin.service.transfer.RowSink sink, java.util.function.LongConsumer progress)
            throws SQLException, java.io.IOException {
        statementSent = true;
        boolean autoCommit = connection.getAutoCommit();
        // PostgreSQL only fetches in chunks (instead of all rows at once) inside a transaction
        boolean postgres = config.getType().streamsInTransactionOnly();
        if (postgres && autoCommit) connection.setAutoCommit(false);
        try (Statement st = connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            running = st;
            st.setFetchSize(config.getType().streamingFetchSize(1000));
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                List<String> columns = new ArrayList<>(n);
                List<String> types = new ArrayList<>(n);
                for (int i = 1; i <= n; i++) {
                    columns.add(md.getColumnLabel(i));
                    types.add(md.getColumnTypeName(i));
                }
                sink.begin(columns, types);
                long rows = 0;
                while (rs.next()) {
                    List<Object> row = new ArrayList<>(n);
                    for (int i = 1; i <= n; i++) row.add(wholeValue(rs.getObject(i)));
                    sink.row(row);
                    if (++rows % 1000 == 0) progress.accept(rows);
                }
                sink.end();
                progress.accept(rows);
                return rows;
            }
        } finally {
            running = null;
            if (postgres && autoCommit) {
                connection.rollback(); // only read
                connection.setAutoCommit(true);
            }
        }
    }

    /** A value as exported: binary and long text in full (not cut like {@link #displayValue}). */
    private static Object wholeValue(Object v) throws SQLException {
        if (v instanceof java.sql.SQLXML xml) return xml.getString();
        if (v instanceof java.sql.Clob clob) return clob.getSubString(1, (int) clob.length());
        if (v instanceof java.sql.Blob blob) return blob.getBytes(1, (int) blob.length());
        return v;
    }

    /** The values of {@code columns} in every row, each row's values joined (see {@link #keyText}). */
    public java.util.Set<String> keyValues(TableRef t, List<String> columns) throws SQLException, java.io.IOException {
        String q = identifierQuote();
        String sql = "SELECT " + String.join(", ", columns.stream().map(c -> quote(c, q)).toList()) + " FROM " + qualifiedName(t);
        java.util.Set<String> keys = new java.util.HashSet<>();
        streamRows(sql, new com.dbadmin.service.transfer.RowSink() {
            @Override
            public void begin(List<String> c, List<String> types) {
            }

            @Override
            public void row(List<Object> values) {
                keys.add(keyText(values));
            }

            @Override
            public void end() {
            }
        }, n -> { });
        return keys;
    }

    /** A key as text, comparable between database values and imported text: 1.50 = 1.5, NULL apart from ''. */
    public static String keyText(List<?> values) {
        StringBuilder sb = new StringBuilder();
        for (Object v : values) {
            if (v == null) {
                sb.append("\u0000NULL");
            } else {
                String s = v.toString();
                try {
                    s = new java.math.BigDecimal(s.strip()).stripTrailingZeros().toPlainString();
                } catch (NumberFormatException ignored) {
                    // not a number: compared as written
                }
                sb.append(s);
            }
            sb.append('\u0001');
        }
        return sb.toString();
    }

    /**
     * Inserts rows of text values (null for NULL) into {@code columns}, in one transaction: all rows or none.
     * Each value is converted to its column's type by the database. Returns the number of rows inserted.
     */
    public int insertRows(TableRef t, List<String> columns, List<List<String>> rows, java.util.function.IntConsumer progress)
            throws SQLException {
        String q = identifierQuote();
        Map<String, String> types = new HashMap<>();
        for (ColumnDef c : columnDefs(t)) types.put(c.name(), c.type() == null ? "" : c.type().toLowerCase(Locale.ROOT));
        List<String> placeholders = new ArrayList<>();
        for (String c : columns) placeholders.add(config.getType() == DbType.POSTGRESQL ? "CAST(? AS " + postgresCastType(types.get(c)) + ")" : "?");
        String sql = "INSERT INTO " + qualifiedName(t) + " (" + String.join(", ", columns.stream().map(c -> quote(c, q)).toList())
                + ") VALUES (" + String.join(", ", placeholders) + ")";
        boolean autoCommit = connection.getAutoCommit();
        statementSent = true;
        connection.setAutoCommit(false);
        int done = 0;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            running = ps;
            int batchStart = 0;
            for (List<String> row : rows) {
                for (int i = 0; i < columns.size(); i++) {
                    String v = row.get(i);
                    String type = types.getOrDefault(columns.get(i), "");
                    // "true"/"false" into a MySQL tinyint(1) / bit or a SQLite boolean would not become 1 / 0
                    if (v != null && config.getType() != DbType.POSTGRESQL && (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false"))
                            && (type.contains("bool") || type.contains("bit") || type.contains("tinyint"))) {
                        v = v.equalsIgnoreCase("true") ? "1" : "0";
                    }
                    if (v == null) ps.setNull(i + 1, java.sql.Types.VARCHAR);
                    else ps.setString(i + 1, v);
                }
                ps.addBatch();
                done++;
                if (done % 500 == 0 || done == rows.size()) {
                    try {
                        ps.executeBatch();
                    } catch (SQLException e) {
                        SQLException cause = e.getNextException() != null ? e.getNextException() : e;
                        throw new SQLException("Rows " + (batchStart + 1) + "–" + done + ": " + cause.getMessage()
                                + "\nNothing was imported.", cause);
                    }
                    batchStart = done;
                    progress.accept(done);
                }
            }
            connection.commit();
            return done;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            running = null;
            connection.setAutoCommit(autoCommit);
        }
    }

    /** A PostgreSQL column type as written in CAST: serial types are their integers, "_int4" is int4[]. */
    public static String postgresCastType(String type) {
        if (type == null || type.isEmpty()) return "text";
        String t = switch (type) {
            case "serial", "serial4" -> "int4";
            case "bigserial", "serial8" -> "int8";
            case "smallserial", "serial2" -> "int2";
            default -> type;
        };
        boolean array = t.startsWith("_");
        if (array) t = t.substring(1);
        if (!t.matches("[a-z_][a-z0-9_]*")) t = "\"" + t.replace("\"", "\"\"") + "\"";
        return array ? t + "[]" : t;
    }

    /** Asks the database to abort the statement currently executing, if any. Safe from any thread. */
    public void cancelRunning() {
        Statement st = running;
        if (st != null) {
            try {
                st.cancel();
            } catch (SQLException ignored) {
            }
        }
    }

    /**
     * Runs a query once and keeps it open, to read its rows in chunks ({@link RowCursor#next}); the first
     * {@code skip} rows are passed over. Use a session of its own: PostgreSQL only streams rows inside a
     * transaction (autocommit off here), and MySQL's streaming blocks the connection until the rows are read,
     * so other work on the session would wait or run inside that transaction. Closing the session ends it all.
     */
    public RowCursor openCursor(String sql, List<String> params, int skip) throws SQLException {
        if (config.getType().streamsInTransactionOnly()) connection.setAutoCommit(false); // else every row is read at once
        Statement st = params.isEmpty() ? connection.createStatement() : connection.prepareStatement(sql);
        st.setFetchSize(config.getType().streamingFetchSize(500));
        running = st;
        try {
            ResultSet rs;
            if (st instanceof PreparedStatement ps) {
                for (int i = 0; i < params.size(); i++) {
                    if (params.get(i) == null) ps.setNull(i + 1, java.sql.Types.VARCHAR);
                    else ps.setString(i + 1, params.get(i));
                }
                rs = ps.executeQuery();
            } else {
                rs = st.executeQuery(sql);
            }
            RowCursor cursor = new RowCursor(st, rs);
            for (int i = 0; i < skip && cursor.advance(); i++) {
                // rows already shown
            }
            return cursor;
        } catch (SQLException | RuntimeException e) {
            st.close();
            throw e;
        } finally {
            running = null;
        }
    }

    /** An open query's rows, read in chunks; see {@link #openCursor}. Use on its session's worker thread. */
    public final class RowCursor {
        private final Statement statement;
        private final ResultSet rs;
        private final List<String> columns = new ArrayList<>();
        private final List<ColumnType> types = new ArrayList<>();
        /** The row read ahead (to know whether more are left), or null. */
        private List<Object> ahead;
        private boolean done;

        private RowCursor(Statement statement, ResultSet rs) throws SQLException {
            this.statement = statement;
            this.rs = rs;
            ResultSetMetaData rsmd = rs.getMetaData();
            for (int i = 1; i <= rsmd.getColumnCount(); i++) {
                columns.add(rsmd.getColumnLabel(i));
                types.add(new ColumnType(rsmd.getColumnTypeName(i), rsmd.getColumnType(i), rsmd.getColumnDisplaySize(i)));
            }
            ahead = readRow();
        }

        /** Moves past one row; false at the end. */
        private boolean advance() throws SQLException {
            if (ahead == null) return false;
            ahead = readRow();
            return true;
        }

        private List<Object> readRow() throws SQLException {
            if (done || !rs.next()) {
                done = true;
                return null;
            }
            List<Object> row = new ArrayList<>(columns.size());
            for (int i = 1; i <= columns.size(); i++) row.add(displayValue(rs.getObject(i)));
            return row;
        }

        /** The next rows, at most {@code maxRows}. */
        public TableData next(int maxRows) throws SQLException {
            running = statement;
            try {
                List<List<Object>> rows = new ArrayList<>();
                while (rows.size() < maxRows && ahead != null) {
                    rows.add(ahead);
                    ahead = readRow();
                }
                return new TableData(columns, types, rows);
            } finally {
                running = null;
            }
        }

        /** Rows are left to read. */
        public boolean hasMore() {
            return ahead != null;
        }
    }

    private static TableData readRows(ResultSet rs, int maxRows) throws SQLException {
        ResultSetMetaData rsmd = rs.getMetaData();
        int n = rsmd.getColumnCount();
        List<String> columns = new ArrayList<>(n);
        List<ColumnType> types = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            columns.add(rsmd.getColumnLabel(i));
            types.add(new ColumnType(rsmd.getColumnTypeName(i), rsmd.getColumnType(i), rsmd.getColumnDisplaySize(i)));
        }
        List<List<Object>> rows = new ArrayList<>();
        while (rows.size() < maxRows && rs.next()) {
            List<Object> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) row.add(displayValue(rs.getObject(i)));
            rows.add(row);
        }
        return new TableData(columns, types, rows);
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** How the database quotes names: " on PostgreSQL and SQLite, ` on MySQL. */
    public String identifierQuote() throws SQLException {
        return connection.getMetaData().getIdentifierQuoteString().trim();
    }

    /** The table's quoted name with its schema (PostgreSQL) or database (MySQL), as used in SQL. */
    public String qualifiedName(TableRef t) throws SQLException {
        String q = connection.getMetaData().getIdentifierQuoteString().trim();
        StringBuilder sb = new StringBuilder();
        // MySQL addresses tables as db.table, PostgreSQL as schema.table
        String prefix = config.getType().qualifiesByCatalog() ? t.catalog() : t.schema();
        if (prefix != null) sb.append(quote(prefix, q)).append('.');
        return sb.append(quote(t.name(), q)).toString();
    }

    private static String quote(String identifier, String q) {
        return q + identifier.replace(q, q + q) + q;
    }

    /** Converts driver objects that are only readable while the row is current (XML, CLOB, BLOB). */
    private static Object displayValue(Object v) throws SQLException {
        if (v instanceof byte[] bytes) return BlobValue.of(bytes);
        if (v instanceof java.sql.SQLXML xml) return xml.getString();
        if (v instanceof java.sql.Clob clob) return clob.getSubString(1, (int) Math.min(clob.length(), BlobValue.MAX_KEPT));
        if (v instanceof java.sql.Blob blob) {
            return new BlobValue(blob.getBytes(1, (int) Math.min(blob.length(), BlobValue.MAX_KEPT)), blob.length());
        }
        return v;
    }


    @Override
    public void close() {
        LOG.info("Disconnected from \"" + config.getName() + "\"");
        worker.shutdownNow();
        try {
            connection.close();
        } catch (SQLException ignored) {
        }
    }
}
