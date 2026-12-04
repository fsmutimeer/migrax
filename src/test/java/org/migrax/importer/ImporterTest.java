package org.migrax.importer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which tables a Flyway file creates, so the import knows whether they built the schema. */
class ImporterTest {
  @TempDir
  Path folder;

  private boolean creates(String sql, String table) throws Exception {
    Path file = folder.resolve("V1__test.sql");
    Files.writeString(file, sql);
    List<Pattern> created = Importer.createdTables(List.of(file));
    return created.stream().anyMatch(p -> p.matcher(table).matches());
  }

  @Test
  void findsTablesCreatedOrRenamedInEachForm() throws Exception {
    assertEquals(true, creates("CREATE TABLE IF NOT EXISTS shop.orders (id INT);", "orders"));
    assertEquals(true, creates("create unlogged table events (id int);", "events"));
    assertEquals(true, creates("CREATE TABLE `order items` (id INT);", "order items"));
    assertEquals(true, creates("CREATE TABLE [dbo].[Line Items] (id INT);", "line items"));
    assertEquals(true, creates("CREATE TABLE ${schema}.users_${suffix} (id INT);", "users_x"));
    assertEquals(true, creates("ALTER TABLE old RENAME TO renamed;", "renamed"));
    assertEquals(true, creates("RENAME TABLE a TO b;", "b"));
    assertEquals(true, creates("EXEC sp_rename 'dbo.a', 'b';", "b"));
    // Renaming a column makes no table.
    assertEquals(false, creates("EXEC sp_rename 'dbo.a.col', 'c', 'COLUMN';", "c"));
    assertEquals(false, creates("ALTER TABLE a ADD COLUMN b INT;", "a"));
    assertEquals(true, creates("CREATE OR REPLACE TABLE logs (id INT);", "logs"));
    assertEquals(true, creates("CREATE CACHED TABLE people (id INT);", "people"));
    assertEquals(true, creates("RENAME old_items TO items;", "items"));
    assertEquals(true, creates("CREATE TABLE a (id INT);\nRENAME a TO b;", "b"));
    // A column rename on its own line is not a table.
    assertEquals(false, creates("ALTER TABLE t\n  RENAME a TO b;", "b"));
  }

  @Test
  void namesAtMostThreeObjectsOfEachKind() {
    String rest = ". The baseline has the tables and the functions their defaults, generated "
        + "columns and checks call: a new database built from it would be without the others. "
        + "Put what it needs in a migration of its own ('migrax new <name>').";
    assertEquals("The database also has 1 trigger (audit)" + rest,
        Importer.describe(Map.of("trigger", List.of("audit"))));

    Map<String, List<String>> objects = new LinkedHashMap<>();
    objects.put("function", List.of("a", "b", "c", "d"));
    objects.put("view", List.of("v1", "v2"));
    objects.put("trigger", List.of("t"));
    assertEquals("The database also has 4 functions (a, b, c, ...), 2 views (v1, v2) and "
        + "1 trigger (t)" + rest, Importer.describe(objects));
  }
}
