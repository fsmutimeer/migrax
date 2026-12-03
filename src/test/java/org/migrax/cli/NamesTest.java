package org.migrax.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.migrax.dialect.Dialects;
import org.migrax.model.SchemaModel;
import org.migrax.ops.DropColumn;
import org.migrax.ops.Operation;

class NamesTest {
  private static final String ESC = String.valueOf((char) 27);

  private static SchemaModel table(String table, String column) {
    return new SchemaModel(List.of(new SchemaModel.Table(table,
        List.of(new SchemaModel.Column(column, "VARCHAR", true, 10, null, null, null, false)),
        null, List.of(), List.of())));
  }

  @Test
  void namesWithLineBreaksOrControlCharactersAreRefused() {
    Names.check(table("orders", "note ü"), "the entities");
    UsageException error = assertThrows(UsageException.class,
        () -> Names.check(table("orders", "a\nDROP TABLE victim;--"), "db/schema.sql"));
    assertEquals(ErrorCode.CONTROL_CHARACTER_IN_NAME, error.code);
    assertEquals("MXE118", error.code.code);
    assertTrue(error.getMessage().contains("a\\nDROP TABLE victim;--"), error.getMessage());
    assertTrue(error.getMessage().startsWith("A column of table orders in db/schema.sql has"),
        error.getMessage());
    assertEquals("Rename it in db/schema.sql: SQL comments and messages can't show it safely.",
        error.hint);
    assertFalse(error.getMessage().contains("\n"), "the message stays on one line");

    assertThrows(UsageException.class,
        () -> Names.check(table("x" + ESC + "[2Jy", "id"), "the entities"));
    assertThrows(UsageException.class,
        () -> Names.check(table("orders", "a b"), "the entities"));
  }

  private static SchemaModel indexed(String where, String method, String keyOption) {
    SchemaModel.Index index = new SchemaModel.Index("ix", List.of("status"), false, where,
        new SchemaModel.IndexDetails(method, List.of(keyOption), List.of(), false, false));
    return new SchemaModel(List.of(new SchemaModel.Table("orders",
        List.of(new SchemaModel.Column("status", "VARCHAR", true, 10, null, null, null, false)),
        null, List.of(index), List.of())));
  }

  private static SchemaModel withKey(String onDelete) {
    SchemaModel.ForeignKey key = new SchemaModel.ForeignKey("fk", List.of("customer_id"),
        "customers", List.of("id"), onDelete, null);
    return new SchemaModel(List.of(new SchemaModel.Table("orders", List.of(
        new SchemaModel.Column("customer_id", "BIGINT", true, null, null, null, null, false)),
        null, List.of(), List.of(key))));
  }

  private static SchemaModel generated(String expression) {
    return new SchemaModel(List.of(new SchemaModel.Table("person", List.of(
        new SchemaModel.Column("full_name", "varchar", true, null, null, null, null, false,
            false, null, "varchar", null, new SchemaModel.Generated(expression, true))),
        null, List.of(), List.of())));
  }

  // A generated column's expression goes into a migration as it is (DHIS2's
  // organisationunit.path, ou_path_join(patharray)).
  @Test
  void generatedExpressionsThatCouldEndTheStatementAreRefused() {
    Names.check(generated("((first_name)::text || ' '::text) || (surname)::text"),
        "the database");
    Names.check(generated("concat(first_name, ';--')"), "the database");
    UsageException error = assertThrows(UsageException.class, () -> Names.check(
        generated("1); DROP TABLE person; --"), ".migrax/snapshot.json"));
    assertTrue(error.getMessage().contains("generated expression"), error.getMessage());
  }

  @Test
  void sqlPartsOfIndexesAndKeysThatCouldEndTheStatementAreRefused() {
    // Written as they are, these come from the database or the snapshot: what the database
    // writes passes, also a ; or -- inside quotes.
    Names.check(indexed("status = 'a;b--c' AND \"x\"\"y\" IS NULL", "gin", "COLLATE \"C\""),
        "the database");
    Names.check(indexed(null, null, "DESC NULLS LAST"), "the database");
    Names.check(withKey("cascade"), "the database");
    Names.check(withKey("SET NULL"), "the database");
    Names.check(withKey("SET DEFAULT"), "the database");
    // PostgreSQL writes a CASE condition over several lines.
    Names.check(indexed("CASE\n    WHEN status = 'a' THEN true\n    ELSE false\nEND", null,
        ""), "the database");

    String snapshot = ".migrax/snapshot.json";
    for (SchemaModel model : List.of(
        indexed("status = 1; DROP TABLE customers", null, ""),
        indexed("status = 1 -- hidden", null, ""),
        indexed("status = 1 /* hidden */", null, ""),
        indexed("status = 'open", null, ""),
        indexed(null, "btree; DROP TABLE customers", ""),
        indexed(null, null, "DESC); DROP TABLE customers; --"),
        withKey("CASCADE; DROP TABLE customers"))) {
      UsageException error = assertThrows(UsageException.class,
          () -> Names.check(model, snapshot));
      assertEquals("MXE120", error.code.code);
      assertTrue(error.getMessage().contains(snapshot), error.getMessage());
    }
    SchemaModel.ForeignKey onUpdate = new SchemaModel.ForeignKey("fk", List.of("customer_id"),
        "customers", List.of("id"), null, "CASCADE\n; DROP TABLE customers");
    assertEquals("MXE120", assertThrows(UsageException.class, () -> Names.check(
        new SchemaModel(List.of(new SchemaModel.Table("orders", List.of(), null, List.of(),
            List.of(onUpdate)))), snapshot)).code.code);
    // An included column is a name: MXE118.
    SchemaModel.Index included = new SchemaModel.Index("ix", List.of("status"), false, null,
        new SchemaModel.IndexDetails(null, List.of(""), List.of("a\nb"), false, false));
    assertEquals("MXE118", assertThrows(UsageException.class, () -> Names.check(
        new SchemaModel(List.of(new SchemaModel.Table("orders", List.of(), null,
            List.of(included), List.of()))), snapshot)).code.code);
  }

  @Test
  void quotesAreReadAsTheScriptSplitterAndTheDriversReadThem() {
    // What databases write passes: arrays, bracket and backtick names, regular expressions.
    for (String safe : List.of("status = ANY (ARRAY['open'::text, 'held'::text])",
        "[deleted_at] IS NULL", "lower(`name`)", "code ~ '\\d+'", "note <> 'it''s'")) {
      assertFalse(Names.unsafe(safe), safe);
    }
    // Each hides a statement from one reading that another reading runs.
    for (String hidden : List.of(
        "x = E'\\''; DROP TABLE t; --'",          // backslash escapes (E'' strings, MySQL)
        "x = '\\''; DROP TABLE t; --'",
        "x = $$'$$; DROP TABLE t; --'",           // dollar quotes
        "x = `'`; DROP TABLE t; `'`",             // backticks
        "x = [']; DROP TABLE t; [']",             // brackets
        "x = 1\nGO\nDROP TABLE t",                 // batch separator lines
        "x = 1\n/\nDROP TABLE t",
        "x = 1\nDELIMITER //\nDROP TABLE t//",
        "x = \"\\\"\"; DROP TABLE t; \"\\\"\"",       // MySQL backslash in "..."
        "x = 1\n\u2003GO\nDROP TABLE t",             // a Unicode space before GO
        "x = 1) #'\n; DROP TABLE t; #'")) {           // MySQL # comments
      assertTrue(Names.unsafe(hidden), hidden);
    }
    // The price of reading every way: rare conditions a database writes are refused too, a
    // string ending in a backslash, a bracket inside an array element, $word$ in a string.
    for (String refused : List.of("sep = '\\'::text", "x = ANY (ARRAY['a]'::text])",
        "code = '$CA$'")) {
      assertTrue(Names.unsafe(refused), refused);
    }
  }

  @Test
  void everyKindOfNameIsChecked() {
    String bad = "a\nb";
    SchemaModel.Column ok = new SchemaModel.Column("id", "BIGINT", false, null, null, null,
        null, false);
    SchemaModel.Column withSequence = new SchemaModel.Column("id", "BIGINT", false, null, null,
        null, null, false, false, bad, null, null);
    List<SchemaModel.Table> tables = List.of(
        new SchemaModel.Table("t", List.of(withSequence), null, List.of(), List.of()),
        new SchemaModel.Table("t", List.of(ok), new SchemaModel.PrimaryKey(List.of("id"), bad),
            List.of(), List.of()),
        new SchemaModel.Table("t", List.of(ok), new SchemaModel.PrimaryKey(List.of(bad)),
            List.of(), List.of()),
        new SchemaModel.Table("t", List.of(ok), null,
            List.of(new SchemaModel.Index(bad, List.of("id"), false)), List.of()),
        new SchemaModel.Table("t", List.of(ok), null,
            List.of(new SchemaModel.Index("i", List.of(bad), false)), List.of()),
        new SchemaModel.Table("t", List.of(ok), null, List.of(), List.of(
            new SchemaModel.ForeignKey(bad, List.of("id"), "u", List.of("id")))),
        new SchemaModel.Table("t", List.of(ok), null, List.of(), List.of(
            new SchemaModel.ForeignKey("f", List.of(bad), "u", List.of("id")))),
        new SchemaModel.Table("t", List.of(ok), null, List.of(), List.of(
            new SchemaModel.ForeignKey("f", List.of("id"), bad, List.of("id")))),
        new SchemaModel.Table("t", List.of(ok), null, List.of(), List.of(
            new SchemaModel.ForeignKey("f", List.of("id"), "u", List.of(bad)))),
        new SchemaModel.Table("t", List.of(ok), null, List.of(), List.of(),
            List.of(new SchemaModel.Check(bad, "id > 0")), null));
    for (SchemaModel.Table table : tables) {
      assertThrows(UsageException.class,
          () -> Names.check(new SchemaModel(List.of(table)), "x"), table.toString());
    }
    for (SchemaModel.Sequence sequence : List.of(
        new SchemaModel.Sequence(bad, 1L, 1L),
        new SchemaModel.Sequence("s", 1L, 1L, bad, "n", "v"),
        new SchemaModel.Sequence("s", 1L, 1L, "t", bad, "v"),
        new SchemaModel.Sequence("s", 1L, 1L, "t", "n", bad))) {
      assertThrows(UsageException.class,
          () -> Names.check(new SchemaModel(List.of(), List.of(sequence)), "x"),
          sequence.toString());
    }
    // Comments, check expressions and index expressions are text, not names: line breaks are
    // fine there. An exact name that looks like an expression is still a name.
    Names.check(new SchemaModel(List.of(new SchemaModel.Table("t", List.of(ok), null,
        List.of(new SchemaModel.Index("i", List.of("(CASE\n WHEN id > 0 THEN 1 END)"), false)),
        List.of(), List.of(new SchemaModel.Check("c", "id >\n 0")), "two\nlines"))),
        "x");
    assertThrows(UsageException.class, () -> Names.check(new SchemaModel(List.of(
        new SchemaModel.Table("t", List.of(ok), null,
            List.of(new SchemaModel.Index("i", List.of("\"(a\nb)\""), false)), List.of()))),
        "x"));
  }

  @Test
  void printableKeepsTextOnOneLine() {
    String plain = "orders.note";
    assertSame(plain, Names.printable(plain));
    assertEquals("a\\nb\\r\\tc\\u001b[2J", Names.printable("a\nb\r\tc" + ESC + "[2J"));
  }

  @Test
  void rollbackCommentsStayComments(@TempDir Path migrations) throws Exception {
    // Names.check stops such a name earlier; the rollback header doesn't rely on it.
    List<Operation> forward = List.of(new DropColumn("orders", "a\nDROP TABLE victim;--"));
    MigrationSql.writeRollback(migrations, "0002_drop.sql", Dialects.byName("h2"), List.of(),
        forward, SchemaModel.empty(), SchemaModel.empty());
    String rollback = Files.readString(migrations.resolve("rollback/0002_drop.sql"));
    for (String line : rollback.split("\n")) {
      assertTrue(line.isEmpty() || line.startsWith("--"), "not a comment: " + line);
    }
  }
}
