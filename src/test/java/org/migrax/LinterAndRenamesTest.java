package org.migrax;

import org.migrax.dialect.MySqlDialect;
import org.migrax.dialect.PostgresDialect;
import org.migrax.dialect.SqlServerDialect;
import org.migrax.diff.Renames;
import org.migrax.lint.SqlLinter;
import org.migrax.model.SchemaModel;
import org.migrax.ops.Operation;
import org.migrax.ops.RenameColumn;
import org.migrax.ops.RenameTable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinterAndRenamesTest {

  private static Set<String> codes(String sql, String dialect) {
    return SqlLinter.lint("test.sql", sql, dialect).stream().map(SqlLinter.Finding::code)
        .collect(Collectors.toSet());
  }

  @Test
  void flagsColumnTypesTheDatabaseDoesNotHave() {
    // An entity's columnDefinition written for MySQL, on PostgreSQL.
    String create = "CREATE TABLE build_config (id bigint NOT NULL, docker_flags longtext, "
        + "note varchar(20) DEFAULT 'a longtext value', PRIMARY KEY (id));";
    assertEquals(Set.of("MX022"), codes(create, "postgresql"));
    assertEquals(Set.of("MX022"), codes(create, "yugabytedb"));
    assertEquals("Use text instead, here and in the entity's columnDefinition.",
        SqlLinter.lint("test.sql", create, "postgresql").get(0).fix());
    assertEquals(Set.of("MX003", "MX022"), codes(
        "ALTER TABLE build_config ALTER COLUMN note TYPE datetime;", "postgresql"));
    // Names, quoted text and databases that have the type are fine.
    assertEquals(Set.of(), codes("CREATE TABLE logs (datetime timestamp, \"tinyint\" "
        + "integer, note varchar(9) DEFAULT 'blob');", "postgresql"));
    assertEquals(Set.of(), codes(create, "mysql"));
    assertEquals(Set.of(), codes("CREATE TABLE files (data blob);", "cockroachdb"));
    assertEquals(Set.of("MX022"), codes("CREATE TABLE files (data blob);", "postgresql"));
    // ThingsBoard: columnDefinition = "BINARY" written for H2.
    assertEquals(Set.of("MX022"), codes("CREATE TABLE ota (data BINARY);", "postgresql"));
    assertEquals(Set.of("MX022"), codes("CREATE TABLE ota (data varbinary(16));", "postgresql"));
  }

  @Test
  void flagsPostgresLockingStatementsOnExistingTables() {
    assertEquals(Set.of("MX001"), codes("CREATE INDEX i ON orders (customer_id);", "postgresql"));
    assertEquals(Set.of("MX005"), codes(
        "ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES customer (id);",
        "postgresql"));
    assertEquals(Set.of("MX004"), codes(
        "ALTER TABLE orders ALTER COLUMN total SET NOT NULL;", "postgresql"));
    assertEquals(Set.of("MX006"), codes(
        "ALTER TABLE orders ADD CONSTRAINT uk UNIQUE (code);", "postgresql"));
    assertTrue(codes("ALTER TABLE orders ADD COLUMN created_at timestamp DEFAULT now();",
        "postgresql").contains("MX011"));
  }

  private static SqlLinter.Finding only(String sql) {
    List<SqlLinter.Finding> findings = SqlLinter.lint("test.sql", sql, "postgresql");
    assertEquals(1, findings.size(), findings.toString());
    return findings.get(0);
  }

  @Test
  void writesTheSafeSqlWithTheStatementsOwnNames() {
    assertEquals("-- migrax:no-transaction\n"
        + "CREATE INDEX CONCURRENTLY orders_customer ON shop.orders (customer_id);",
        only("CREATE INDEX orders_customer ON shop.orders (customer_id);").safeSql());
    assertEquals("""
        ALTER TABLE orders ADD CONSTRAINT orders_total_not_null CHECK (total IS NOT NULL) NOT VALID;
        -- In a later migration:
        ALTER TABLE orders VALIDATE CONSTRAINT orders_total_not_null;
        -- migrax:lint-ignore MX004
        ALTER TABLE orders ALTER COLUMN total SET NOT NULL;
        ALTER TABLE orders DROP CONSTRAINT orders_total_not_null;""",
        only("ALTER TABLE orders ALTER COLUMN total SET NOT NULL;").safeSql());
    assertEquals("""
        ALTER TABLE orders ADD CONSTRAINT fk_customer FOREIGN KEY (customer_id) REFERENCES \
        customer (id) NOT VALID;
        -- In a later migration:
        ALTER TABLE orders VALIDATE CONSTRAINT fk_customer;""",
        only("ALTER TABLE orders ADD CONSTRAINT fk_customer FOREIGN KEY (customer_id)\n"
            + "  REFERENCES customer (id);").safeSql());
    assertEquals("""
        ALTER TABLE orders ADD CONSTRAINT positive CHECK (total > 0) NOT VALID;
        -- In a later migration:
        ALTER TABLE orders VALIDATE CONSTRAINT positive;""",
        only("ALTER TABLE orders ADD CONSTRAINT positive CHECK (total > 0);").safeSql());
    assertEquals("""
        -- migrax:no-transaction
        CREATE UNIQUE INDEX CONCURRENTLY uk_code ON orders (code, region);
        -- In the next migration, without no-transaction:
        ALTER TABLE orders ADD CONSTRAINT uk_code UNIQUE USING INDEX uk_code;""",
        only("ALTER TABLE orders ADD CONSTRAINT uk_code UNIQUE (code, region);").safeSql());
    assertEquals("""
        -- migrax:no-transaction
        CREATE UNIQUE INDEX CONCURRENTLY orders_pkey ON orders (id);
        -- In the next migration, without no-transaction:
        ALTER TABLE orders ADD CONSTRAINT orders_pkey PRIMARY KEY USING INDEX orders_pkey;""",
        only("ALTER TABLE orders ADD PRIMARY KEY (id);").safeSql());
    // Spaces inside a string would be collapsed: no safe SQL then.
    assertEquals(null, only("ALTER TABLE orders ADD CONSTRAINT c CHECK (code <> 'a  b');")
        .safeSql());
    assertEquals(null, only("ALTER TABLE orders ADD CONSTRAINT c CHECK (\"q  y\" > 0);")
        .safeSql());
    // Two actions in one statement: the author splits them.
    assertEquals(null, SqlLinter.lint("test.sql", "ALTER TABLE orders ADD CONSTRAINT positive "
        + "CHECK (total > 0), ADD COLUMN note text;", "postgresql").get(0).safeSql());
  }

  @Test
  void theSafeSqlIsLintCleanOnceSplitIntoItsMigrations() {
    for (String sql : List.of("CREATE INDEX i ON orders (customer_id);",
        "ALTER TABLE orders ALTER COLUMN total SET NOT NULL;",
        "ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES customer (id);",
        "ALTER TABLE orders ADD CONSTRAINT positive CHECK (total > 0);",
        "ALTER TABLE orders ADD CONSTRAINT uk UNIQUE (code);",
        "ALTER TABLE orders ADD PRIMARY KEY (id);",
        "REINDEX TABLE orders;", "DROP INDEX orders_customer;",
        "ALTER TABLE events DETACH PARTITION events_2020;")) {
      String safe = only(sql).safeSql();
      for (String migration : safe.split("-- In (a later|the next) migration[^\n]*\n")) {
        assertEquals(List.of(), SqlLinter.lint("safe.sql", migration, "postgresql"),
            sql + "\n" + migration);
      }
    }
  }

  @Test
  void findingsKnowTheLineTheirStatementStartsOn() {
    List<SqlLinter.Finding> findings = SqlLinter.lint("test.sql", """
        -- Generated by Migrax
        CREATE TABLE fresh (id INT);

        -- An index
        CREATE INDEX i ON orders (customer_id);
        UPDATE orders
          SET total = 0;
        """, "postgresql");
    assertEquals(List.of(5, 6), findings.stream().map(SqlLinter.Finding::line).toList());
  }

  @Test
  void flagsPostgresStatementsWithANonBlockingFormOrThatRewriteTheTable() {
    assertEquals(Set.of("MX020"), codes("REINDEX INDEX orders_customer;", "postgresql"));
    assertEquals(Set.of(), codes("-- migrax:no-transaction\nREINDEX INDEX CONCURRENTLY i;",
        "postgresql"));
    assertEquals(Set.of("MX020"), codes("DROP INDEX orders_customer;", "postgresql"));
    assertEquals(Set.of("MX020"), codes("REFRESH MATERIALIZED VIEW totals;", "postgresql"));
    assertEquals(Set.of(), codes("REFRESH MATERIALIZED VIEW CONCURRENTLY totals;", "postgresql"));
    assertEquals(Set.of("MX020"), codes("ALTER TABLE events DETACH PARTITION events_2020;",
        "postgresql"));
    assertEquals(Set.of("MX012"), codes(
        "ALTER TABLE events DETACH PARTITION events_2020 CONCURRENTLY;", "postgresql"));
    assertEquals("-- migrax:no-transaction\nDROP INDEX CONCURRENTLY orders_customer;",
        only("DROP INDEX orders_customer;").safeSql());
    assertEquals("REFRESH MATERIALIZED VIEW CONCURRENTLY totals;",
        only("REFRESH MATERIALIZED VIEW totals;").safeSql());
    assertEquals(Set.of(), codes("REFRESH MATERIALIZED VIEW totals WITH NO DATA;", "postgresql"));
    // CONCURRENTLY takes one index and no CASCADE: no safe SQL for these.
    assertEquals(null, only("DROP INDEX a, b;").safeSql());
    assertEquals(null, only("DROP INDEX a CASCADE;").safeSql());
    for (String sql : List.of("CLUSTER orders USING orders_pkey;",
        "ALTER TABLE orders SET TABLESPACE fast;", "ALTER TABLE orders SET LOGGED;",
        "ALTER TABLE orders SET UNLOGGED;")) {
      assertEquals(Set.of("MX021"), codes(sql, "postgresql"), sql);
    }
    assertEquals(Set.of("MX012", "MX021"), codes("VACUUM FULL orders;", "postgresql"));
    assertEquals(Set.of("MX012"), codes("VACUUM orders;", "postgresql"));
    // Other databases: none of these.
    assertEquals(Set.of(), codes("DROP INDEX orders_customer;", "mysql"));
    for (String sql : List.of("ALTER VIEW totals RENAME TO sums;",
        "ALTER SEQUENCE order_seq RENAME TO orders_seq;", "ALTER SCHEMA shop RENAME TO store;",
        "ALTER MATERIALIZED VIEW totals RENAME TO sums;")) {
      assertEquals(Set.of("MX008"), codes(sql, "postgresql"), sql);
    }
  }

  @Test
  void suggestsOnlineIndexBuildsOnExistingTablesOnSqlServerAndOracle() {
    for (String dialect : List.of("sqlserver", "oracle")) {
      assertEquals(Set.of("MX015"), codes("CREATE INDEX i ON orders (customer_id);", dialect));
      assertEquals(Set.of("MX015"),
          codes("CREATE UNIQUE INDEX i ON orders (customer_id, code);", dialect));
      assertEquals(Set.of(), codes("CREATE INDEX i ON orders (customer_id) ONLINE;", dialect));
      assertEquals(Set.of(), codes(
          "CREATE TABLE orders (id INT);\nCREATE INDEX i ON orders (id);", dialect));
    }
    assertEquals(Set.of(), codes(
        "CREATE INDEX i ON orders (customer_id) WITH (ONLINE = ON);", "sqlserver"));
    assertEquals(Set.of("MX015"), codes(
        "CREATE INDEX i ON orders (customer_id) WITH (ONLINE = OFF);", "sqlserver"));
    assertEquals(Set.of("MX015"), codes("CREATE INDEX ix_online ON online_orders (id);", "oracle"));
    assertEquals(Set.of("MX001"), codes("CREATE INDEX i ON orders (customer_id);", "postgresql"));
  }

  @Test
  void lockChecksStayOnPostgresqlAndUnknownIdsGetTheCommonChecks() {
    String sql = "CREATE INDEX i ON orders (customer_id);\nDELETE FROM orders;";
    assertEquals(Set.of("MX001", "MX009"), codes(sql, "postgresql"));
    assertEquals(Set.of("MX009"), codes(sql, "cockroachdb"));
    assertEquals(Set.of("MX009"), codes(sql, "yugabytedb"));
    assertEquals(Set.of("MX009"), codes(sql, "no-such-database"));
    assertEquals(Set.of("MX009"), codes(sql, "postgres"));
    // SQL Server names the new type right after ALTER COLUMN; elsewhere that isn't a change.
    String alter = "ALTER TABLE orders ALTER COLUMN total bigint;";
    assertEquals(Set.of("MX003"), codes(alter, "sqlserver"));
    assertEquals(Set.of(), codes(alter, "h2"));
    // Oracle moves a smaller NUMBER through a new column: one MX003, no MX007 or MX008.
    String move = """
        ALTER TABLE book ADD (migrax_tmp_1a NUMBER(5));
        UPDATE book SET migrax_tmp_1a = price;
        ALTER TABLE book DROP COLUMN price;
        ALTER TABLE book RENAME COLUMN migrax_tmp_1a TO price;
        """;
    assertEquals(Set.of("MX003"), codes(move, "oracle"));
    assertEquals(Set.of("MX003", "MX007", "MX008"), codes(move, "h2"));
    // A backslash escapes a quote only in the MySQL family.
    String quote = "INSERT INTO orders (note) VALUES ('it\\'s; here');";
    assertEquals(Set.of(), codes(quote, "mysql"));
    assertEquals(Set.of("MX000"), codes(quote, "postgresql"));
  }

  @Test
  void warnsAboutTablesWithoutTheirSchemaInASqlServerProjectWithSchemas() {
    java.util.function.Function<String, Set<String>> tenants = sql ->
        SqlLinter.lint("test.sql", sql, "sqlserver", true).stream()
            .map(SqlLinter.Finding::code).collect(Collectors.toSet());
    assertEquals(Set.of("MX017"), tenants.apply("CREATE TABLE book (id INT PRIMARY KEY);"));
    assertEquals(Set.of("MX017"), tenants.apply("INSERT INTO book (id) VALUES (1);"));
    assertEquals(Set.of("MX017"), tenants.apply("CREATE TABLE ${migrax.schema}.book "
        + "(id INT, author_id INT REFERENCES author (id));"));
    assertEquals(Set.of(), tenants.apply("""
        CREATE TABLE ${migrax.schema}.book (id INT PRIMARY KEY,
          author_id INT REFERENCES ${migrax.schema}.author (id));
        CREATE INDEX ix_book ON ${migrax.schema}.book (author_id);
        INSERT INTO [${migrax.schema}].book (id) VALUES (1);
        CREATE TABLE #scratch (id INT);
        """));
    assertEquals(Set.of(),
        tenants.apply("-- migrax:lint-ignore MX017\nCREATE TABLE book (id INT);"));
    // Only SQL Server projects that set migrax.schemas need it.
    assertEquals(Set.of(), codes("CREATE TABLE book (id INT PRIMARY KEY);", "sqlserver"));
    assertEquals(Set.of(), SqlLinter.lint("test.sql", "CREATE TABLE book (id INT);",
        "postgresql", true).stream().map(SqlLinter.Finding::code).collect(Collectors.toSet()));
  }

  @Test
  void warnsWhenARoutineBodyTakesInTheStatementsAfterIt() {
    // A BEGIN without its END: the CREATE TABLE ends up inside the procedure.
    assertEquals(Set.of("MX016"), codes("""
        CREATE PROCEDURE p()
        BEGIN
          INSERT INTO t VALUES (1);
        CREATE TABLE u (id INT);
        """, "mysql"));
    // Closed bodies, one-statement triggers and PostgreSQL's quoted bodies are fine.
    assertEquals(Set.of(), codes("""
        CREATE PROCEDURE p()
        BEGIN
        INSERT INTO t VALUES (1);
        END;
        CREATE TRIGGER g BEFORE INSERT ON t FOR EACH ROW SET NEW.id = 1;
        """, "mysql"));
    assertEquals(Set.of(), codes("""
        CREATE FUNCTION f() RETURNS void AS $$
        BEGIN
          INSERT INTO t VALUES (1);
        END;
        $$ LANGUAGE plpgsql;
        """, "postgresql"));
  }

  @Test
  void warnsAboutTransactionsWrittenInAMigration() {
    // A COMMIT halfway: a failure after it leaves the first INSERT applied, nothing recorded.
    List<SqlLinter.Finding> found = SqlLinter.lint("test.sql", """
        BEGIN;
        INSERT INTO t VALUES (1);
        COMMIT;
        INSERT INTO t VALUES (2);
        """, "postgresql");
    assertEquals(List.of("MX018", "MX018"),
        found.stream().map(SqlLinter.Finding::code).toList());
    assertEquals(List.of(1, 3), found.stream().map(SqlLinter.Finding::statement).toList());
    for (String statement : List.of("BEGIN TRANSACTION;", "BEGIN TRAN t1;", "BEGIN WORK;",
        "BEGIN ISOLATION LEVEL SERIALIZABLE;", "BEGIN IMMEDIATE;", "START TRANSACTION;",
        "start transaction read only;", "COMMIT;", "COMMIT WORK;", "commit transaction;",
        "ROLLBACK;", "ROLLBACK WORK;", "COMMIT AND CHAIN;", "ROLLBACK TRAN AND CHAIN;")) {
      assertEquals(Set.of("MX018"), codes(statement, "postgresql"), statement);
    }
    assertEquals(Set.of("MX018"), codes("BEGIN TRAN;\nUPDATE t SET a = 1 WHERE id = 2;\n"
        + "COMMIT TRAN;", "sqlserver"));
    assertEquals(Set.of("MX018"), codes("START TRANSACTION;\nINSERT INTO t VALUES (1);",
        "mysql"));
    assertEquals(Set.of("MX018"), codes("COMMIT;", "oracle"));
    assertEquals(Set.of("MX018"), codes("COMMIT;", "h2"));
    assertEquals(Set.of("MX018"), codes("BEGIN EXCLUSIVE;", "sqlite"));
    // PostgreSQL's and SQLite's END after their BEGIN is a COMMIT.
    assertEquals(List.of(1, 3), statements("BEGIN DEFERRED;\nINSERT INTO t VALUES (1);\n"
        + "END TRANSACTION;", "sqlite"));
    assertEquals(List.of(1, 3), statements("BEGIN;\nINSERT INTO t VALUES (1);\nEND;",
        "postgresql"));
  }

  private static List<Integer> statements(String sql, String dialect) {
    return SqlLinter.lint("test.sql", sql, dialect).stream()
        .map(SqlLinter.Finding::statement).toList();
  }

  @Test
  void transactionsInBlocksAndRoutinesAreFine() {
    // A block's BEGIN, a savepoint, and a COMMIT inside a procedure body are not the migration's.
    assertEquals(Set.of(), codes("BEGIN\n  INSERT INTO t VALUES (1);\nEND;", "oracle"));
    assertEquals(Set.of(), codes("ROLLBACK TO SAVEPOINT s;", "postgresql"));
    assertEquals(Set.of(), codes("ROLLBACK TO s;", "postgresql"));
    assertEquals(Set.of(), codes("ROLLBACK WORK TO SAVEPOINT s;", "postgresql"));
    assertEquals(Set.of(), codes("""
        CREATE PROCEDURE p()
        BEGIN
          INSERT INTO t VALUES (1);
          COMMIT;
        END;
        """, "mysql"));
    assertEquals(Set.of(), codes("""
        CREATE PROCEDURE p() LANGUAGE plpgsql AS $$
        BEGIN
          COMMIT;
        END;
        $$;
        """, "postgresql"));
    // Savepoints stay inside Migrax's transaction, SQL Server's too.
    assertEquals(Set.of(), codes("SAVEPOINT s;\nRELEASE SAVEPOINT s;", "postgresql"));
    assertEquals(Set.of(), codes("SAVE TRAN sp1;\nINSERT INTO t VALUES (1);\n"
        + "ROLLBACK TRAN sp1;", "sqlserver"));
    // A lone END without a BEGIN of a transaction is a cut block, which is not a COMMIT.
    assertEquals(Set.of(), codes("IF 1=1\nBEGIN\n  SELECT 1;\nEND", "sqlserver"));
    // Names that only start like one.
    assertEquals(Set.of(), codes("INSERT INTO commit_log VALUES (1);", "postgresql"));
    assertEquals(Set.of(), codes("CREATE TABLE ending (id int);", "postgresql"));
  }

  @Test
  void transactionsAreTheMigrationsOwnWithoutMigraxsTransaction() {
    assertEquals(Set.of(), codes("-- migrax:no-transaction\nBEGIN;\nINSERT INTO t VALUES (1);\n"
        + "COMMIT;", "postgresql"));
    assertEquals(Set.of(), codes("-- migrax:lint-ignore MX018\nCOMMIT;", "postgresql"));
    assertEquals(Set.of(), codes("-- migrax:lint-ignore-file MX018\nBEGIN;\n"
        + "INSERT INTO t VALUES (1);\nCOMMIT;", "postgresql"));
  }

  @Test
  void acceptsTheSafeForms() {
    assertEquals(Set.of(), codes("-- migrax:no-transaction\n"
        + "CREATE INDEX CONCURRENTLY i ON orders (customer_id);", "postgresql"));
    assertEquals(Set.of(), codes("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (c) "
        + "REFERENCES customer (id) NOT VALID;", "postgresql"));
    assertEquals(Set.of("MX012"), codes("CREATE INDEX CONCURRENTLY i ON orders (c);",
        "postgresql"));
  }

  @Test
  void aSqliteTableRebuildIsNotADropOrRename() {
    assertEquals(Set.of(), codes("CREATE TABLE migrax_new_orders (id int, c int NOT NULL);\n"
        + "INSERT INTO migrax_new_orders (id, c) SELECT id, c FROM orders;\n"
        + "DROP TABLE orders;\n"
        + "ALTER TABLE migrax_new_orders RENAME TO orders;", "sqlite"));
    assertEquals(Set.of("MX007"), codes("DROP TABLE orders;", "sqlite"));
  }

  @Test
  void ignoresTablesCreatedInTheSameMigration() {
    assertEquals(Set.of(), codes("CREATE TABLE orders (id int, c int NOT NULL);\n"
        + "CREATE INDEX i ON orders (c);\n"
        + "ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES customer (id);",
        "postgresql"));
  }

  @Test
  void flagsDataLossAndBreakingChangesOnEveryDatabase() {
    assertEquals(Set.of("MX002"), codes("ALTER TABLE t ADD COLUMN c varchar(10) NOT NULL;",
        "mysql"));
    assertEquals(Set.of("MX007"), codes("ALTER TABLE t DROP COLUMN c;", "mysql"));
    assertEquals(Set.of("MX007"), codes("DROP TABLE t;", "sqlserver"));
    assertEquals(Set.of("MX008"), codes("ALTER TABLE t RENAME COLUMN a TO b;", "oracle"));
    assertEquals(Set.of("MX008"), codes("EXEC sp_rename 't.a', 'b', 'COLUMN';", "sqlserver"));
    assertEquals(Set.of("MX009"), codes("DELETE FROM t;", "h2"));
    assertEquals(Set.of(), codes("DELETE FROM t WHERE id = 1;", "h2"));
    assertEquals(Set.of("MX003"), codes("ALTER TABLE t MODIFY COLUMN c varchar(5);", "mysql"));
    assertFalse(codes("ALTER TABLE t DROP CONSTRAINT fk_x;", "postgresql").contains("MX007"));
    assertFalse(codes("ALTER TABLE t DROP FOREIGN KEY fk_x;", "mysql").contains("MX007"));
  }

  @Test
  void honoursIgnoreComments() {
    assertEquals(Set.of(), codes("-- migrax:lint-ignore MX007\nDROP TABLE t;", "h2"));
    assertEquals(Set.of(), codes("-- migrax:lint-ignore-file MX007, MX009\n"
        + "DROP TABLE t;\nDELETE FROM u;", "h2"));
  }

  private static SchemaModel.Column column(String name, String type) {
    return new SchemaModel.Column(name, type, true, null, null, null, null, false, false, null,
        type);
  }

  private static SchemaModel model(SchemaModel.Table... tables) {
    return new SchemaModel(List.of(tables));
  }

  private static SchemaModel.Table table(String name, SchemaModel.Column... columns) {
    return new SchemaModel.Table(name, List.of(columns),
        new SchemaModel.PrimaryKey(List.of("id"), name + "_pkey"), List.of(), List.of());
  }

  @Test
  void proposesColumnAndTableRenames() {
    SchemaModel before = model(table("customer", column("id", "bigint"),
        column("email", "varchar")));
    SchemaModel after = model(table("customer", column("id", "bigint"),
        column("contact_email", "varchar")));
    assertEquals(List.of(new Renames.ColumnRename("customer", "email", "contact_email")),
        Renames.columnCandidates(before, after));
    // A different type is not a rename.
    assertTrue(Renames.columnCandidates(before, model(table("customer", column("id", "bigint"),
        column("contact_email", "integer")))).isEmpty());

    SchemaModel renamedTable = model(table("client", column("id", "bigint"),
        column("email", "varchar")));
    assertEquals(List.of(new Renames.TableRename("customer", "client")),
        Renames.tableCandidates(before, renamedTable));
  }

  @Test
  void proposesCaseStyleRenamesFirstEvenWhenTheTypeChanged() {
    // A database created with snake_case columns, entities now using camelCase names.
    SchemaModel before = model(table("audit", column("id", "bigint"),
        column("created_at", "timestamp"), column("event_type", "varchar"),
        column("stream_id", "varchar")));
    SchemaModel after = model(table("audit", column("id", "bigint"),
        column("streamId", "varchar"), column("eventType", "varchar"),
        column("createdAt", "timestamptz")));
    assertEquals(Set.of(new Renames.ColumnRename("audit", "created_at", "createdAt"),
            new Renames.ColumnRename("audit", "event_type", "eventType"),
            new Renames.ColumnRename("audit", "stream_id", "streamId")),
        Set.copyOf(Renames.columnCandidates(before, after)));
  }

  @Test
  void proposesTheMostSimilarNewColumnFirstAndKeepsTheOthersAsChoices() {
    // name -> fullName while a country column is added: country comes first in the table.
    SchemaModel before = model(table("customers", column("id", "bigint"),
        sized("name", 100)));
    SchemaModel after = model(table("customers", column("id", "bigint"),
        sized("country", 2), sized("full_name", 100)));
    assertEquals(List.of(new Renames.ColumnRename("customers", "name", "full_name")),
        Renames.columnCandidates(before, after));
    assertEquals(List.of(List.of(new Renames.ColumnRename("customers", "name", "full_name"),
            new Renames.ColumnRename("customers", "name", "country"))),
        Renames.columnChoices(before, after));

    // Shared words count too (phone_number -> mobileNumber), and so does the same size.
    SchemaModel words = model(table("customers", column("id", "bigint"),
        sized("note", 30), sized("mobileNumber", 30)));
    assertEquals(List.of(new Renames.ColumnRename("customers", "phone_number", "mobileNumber")),
        Renames.columnCandidates(model(table("customers", column("id", "bigint"),
            sized("phone_number", 30))), words));
    SchemaModel sizes = model(table("customers", column("id", "bigint"),
        sized("label", 20), sized("title", 100)));
    assertEquals(List.of(new Renames.ColumnRename("customers", "name", "title")),
        Renames.columnCandidates(before, sizes));
  }

  @Test
  void twoDroppedColumnsNeverGetTheSameCandidate() {
    SchemaModel before = model(table("customers", column("id", "bigint"),
        column("first", "varchar"), column("second", "varchar")));
    SchemaModel after = model(table("customers", column("id", "bigint"),
        column("one", "varchar"), column("two", "varchar")));
    assertEquals(List.of(new Renames.ColumnRename("customers", "first", "one"),
            new Renames.ColumnRename("customers", "second", "two")),
        Renames.columnCandidates(before, after));
  }

  private static SchemaModel.Column sized(String name, int length) {
    return new SchemaModel.Column(name, "varchar", true, length, null, null, null, false, false,
        null, "varchar");
  }

  @Test
  void renamesBecomeRenameOperationsAndReverseCleanly() {
    SchemaModel before = model(table("customer", column("id", "bigint"),
        column("email", "varchar")));
    SchemaModel after = model(new SchemaModel.Table("client",
        List.of(column("id", "bigint"), column("contact_email", "varchar")),
        new SchemaModel.PrimaryKey(List.of("id"), "customer_pkey"), List.of(), List.of()));
    List<Renames.TableRename> tables = Renames.parseTables("customer=client");
    List<Renames.ColumnRename> columns = Renames.parseColumns("client.email=contact_email");

    List<Operation> forward = Renames.diff(before, after, tables, columns);
    assertEquals(List.of(new RenameTable("customer", "client"),
        new RenameColumn("client", "email", "contact_email")), forward);
    List<Operation> reverse = Renames.reverse(before, after, tables, columns);
    assertEquals(List.of(new RenameColumn("client", "contact_email", "email"),
        new RenameTable("client", "customer")), reverse);

    assertEquals("ALTER TABLE customer RENAME TO client",
        new PostgresDialect().render(forward.get(0)));
    assertEquals("RENAME TABLE customer TO client", new MySqlDialect().render(forward.get(0)));
    assertEquals("EXEC sp_rename 'customer', 'client'",
        new SqlServerDialect().render(forward.get(0)));
  }
}
