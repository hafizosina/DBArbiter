package com.dbadmin.ui;

import com.dbadmin.model.DbType;
import com.dbadmin.model.TableRef;
import com.dbadmin.service.ColumnSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Properties → Columns → Generate DDL (ADD COLUMN): the statements of the picked columns. */
class ColumnDdlTest {

    private static final TableRef MY = new TableRef("shop", null, "orders", "TABLE");
    private static final List<ColumnSpec> SPECS = List.of(
            new ColumnSpec("id", "int", false, null, "", "auto_increment", "", false),
            ColumnSpec.of("code", "varchar(20)", false, "'x'"),
            new ColumnSpec("total", "decimal(10,2)", true, null, "", "STORED GENERATED", "", true));

    @Test
    void writesThePickedColumnsInOrder() {
        assertEquals("""
                ALTER TABLE `shop`.`orders` ADD COLUMN `code` varchar(20) NOT NULL DEFAULT 'x';
                ALTER TABLE `shop`.`orders` ADD COLUMN `id` int NOT NULL auto_increment PRIMARY KEY;
                """, TableTab.columnDdl(DbType.MYSQL, MY, SPECS, List.of("id"), List.of("code", "id")));
    }

    @Test
    void notesWhatItCannotWrite() {
        assertEquals("""
                -- id is auto_increment: MySQL adds it only as a key (add PRIMARY KEY or a KEY on it)
                ALTER TABLE `shop`.`orders` ADD COLUMN `id` int NOT NULL auto_increment;
                -- total is a generated column: add its GENERATED ALWAYS AS (…) expression
                ALTER TABLE `shop`.`orders` ADD COLUMN `total` decimal(10,2) NULL;
                -- gone: not in the table any more (Refresh)
                """, TableTab.columnDdl(DbType.MYSQL, MY, SPECS, List.of("id", "code"), List.of("id", "total", "gone")));
    }
}
