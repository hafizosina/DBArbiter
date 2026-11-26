package com.dbadmin.service;

import com.dbadmin.model.DbType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlFormatterTest {

    private static String pg(String sql) {
        return SqlFormatter.format(sql, DbType.POSTGRESQL);
    }

    private static String my(String sql) {
        return SqlFormatter.format(sql, DbType.MYSQL);
    }

    @Test
    void clausesOnTheirOwnLinesAndListsOnePerLine() {
        assertEquals("""
                SELECT
                    a.id,
                    a.name,
                    count(*) AS n
                FROM accounts a
                LEFT JOIN orders o ON o.account_id = a.id
                    AND o.status <> 'x'
                WHERE a.created_at BETWEEN '2020-01-01' AND '2021-01-01'
                    AND (a.kind = 1 OR a.kind = 2)
                GROUP BY a.id, a.name
                HAVING count(*) > 1
                ORDER BY n DESC
                LIMIT 10""", pg("select a.id, a.name, count(*) as n from accounts a left join orders o "
                + "on o.account_id = a.id and o.status <> 'x' where a.created_at between '2020-01-01' and '2021-01-01' "
                + "and (a.kind = 1 or a.kind = 2) group by a.id, a.name having count(*) > 1 order by n desc limit 10"));
        assertEquals("SELECT *\nFROM t", pg("select   *\n\n  from t"));
    }

    @Test
    void subqueriesAreIndentedAndCommentsStayOnTheirLine() {
        assertEquals("""
                SELECT *
                FROM t
                WHERE id IN (
                    SELECT account_id
                    FROM orders
                    WHERE total > -5
                ) -- trailing
                    AND x::int = 1""", pg("select * from t where id in (select account_id from orders where total>-5) -- trailing\n and x::int = 1"));
        assertEquals("""
                SELECT
                    a, -- first
                    b -- second
                FROM t""", pg("select\n  a, -- first\n  b -- second\nfrom t"));
    }

    @Test
    void insertUpdateDeleteAndWith() {
        assertEquals("""
                INSERT INTO t (a, b)
                VALUES
                    (1, 'x'),
                    (2, 'z')
                ON CONFLICT (a) DO UPDATE
                SET b = excluded.b
                RETURNING id""", pg("insert into t (a, b) values (1, 'x'), (2, 'z') on conflict (a) do update set b = excluded.b returning id"));
        assertEquals("""
                UPDATE t
                SET
                    a = 1,
                    b = CASE
                        WHEN x > 10 THEN 'big value here'
                        WHEN x > 5 THEN 'medium value'
                        ELSE 'small'
                    END
                WHERE id = :id""", pg("update t set a = 1, b = case when x > 10 then 'big value here' when x > 5 "
                + "then 'medium value' else 'small' end where id = :id"));
        assertEquals("DELETE FROM t\nWHERE a IS DISTINCT FROM b", pg("delete from t where a is distinct from b"));
        assertEquals("""
                WITH x AS (
                    SELECT 1 AS a
                ),
                y AS (
                    SELECT 2
                )
                SELECT *
                FROM x, y""", pg("with x as (select 1 as a), y as (select 2) select * from x, y"));
    }

    @Test
    void createTableColumnsOnePerLine() {
        assertEquals("""
                CREATE TABLE t (
                    id serial PRIMARY KEY,
                    name varchar(20) NOT NULL,
                    CONSTRAINT fk FOREIGN KEY (id) REFERENCES u(id) ON DELETE CASCADE
                )""", pg("create table t (id serial primary key, name varchar(20) not null, "
                + "constraint fk foreign key (id) references u(id) on delete cascade)"));
    }

    @Test
    void shortCaseAndWindowsStayOnOneLine() {
        assertEquals("SELECT sum(CASE WHEN a THEN 1 ELSE 0 END) OVER (PARTITION BY b ORDER BY c)\nFROM t",
                pg("select sum(case when a then 1 else 0 end) over (partition by b order by c) from t"));
    }

    @Test
    void mysql() {
        assertEquals("""
                SELECT
                    `a`,
                    @x := @x + 1,
                    COUNT(*),
                    LEFT(name, 3)
                FROM `t` # c
                WHERE a = -1
                    AND b LIKE 'x%'
                FOR UPDATE""", my("select `a`, @x:=@x+1, COUNT(*), left(name,3) from `t` # c\nwhere a=-1 and b like 'x%' for update"));
        assertEquals("""
                INSERT INTO t (a, b)
                VALUES (1, 'a\\'b')
                ON DUPLICATE KEY UPDATE b = VALUES(b), a = a + 1""",
                my("insert into t (a,b) values (1,'a\\'b') on duplicate key update b=values(b), a=a+1"));
        // MySQL reads "count (*)" differently: the space after a function name is kept as typed
        assertEquals("SELECT count (*)\nFROM t", my("select count (*) from t"));
    }

    @Test
    void onlyWhitespaceAndKeywordCaseChange() {
        for (String sql : List.of(
                "select data->>'k', data #> '{a}', arr[1], E'x\\'y', 'a''b' from t where data ? 'k' and data @> '{}'::jsonb",
                "create or replace function f() returns int as $$ select   1 $$ language sql",
                "select t.select, t.from, \"Order\".\"Where\" from \"Order\" t",
                "select x from t where a = ? and b = $1 fetch first 5 rows only")) {
            String formatted = pg(sql);
            assertEquals(sql.replaceAll("\\s+", "").toLowerCase(), formatted.replaceAll("\\s+", "").toLowerCase(), sql);
            assertEquals(formatted, pg(formatted), "formatting again changes nothing");
        }
        // keywords next to a '.' are names: their case is kept
        assertEquals("SELECT\n    t.select,\n    t.from\nFROM t", pg("select t.select, t.from from t"));
        // text in quotes and dollar quotes is kept as it is
        assertEquals("SELECT 'select  a   from'", pg("select 'select  a   from'"));
        assertEquals("CREATE OR replace function f() returns int AS $$ select   1 $$ language sql",
                pg("create or replace function f() returns int as $$ select   1 $$ language sql"));
    }

    @Test
    void noBlankLineInsideAStatement() {
        String formatted = pg("select a, (select b from c where d = 1) as e from f where g in (select h from i) union select 1, 2");
        assertEquals(1, SqlSplitter.split(formatted, DbType.POSTGRESQL).size());
    }
}
