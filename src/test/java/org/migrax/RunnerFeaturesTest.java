package org.migrax;

import org.migrax.api.JavaMigration;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationRunner;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunnerFeaturesTest {
  private static int counter;

  private static Connection database() throws SQLException {
    return DriverManager.getConnection("jdbc:h2:mem:runner_features_" + (++counter)
        + ";DB_CLOSE_DELAY=-1");
  }

  private static long count(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    }
  }

  private static List<String> history(Connection connection) throws SQLException {
    return new MigrationRunner().applied(connection).stream()
        .map(MigrationRunner.AppliedMigration::version).toList();
  }

  private static Migration sql(String name, String sql) {
    return Migration.ofSql(name, sql);
  }

  private static int migrate(Connection connection, List<Migration> migrations)
      throws Exception {
    return new MigrationRunner().migrateAll(connection, migrations,
        MigrationRunner.Options.defaults());
  }

  @Test
  void ordersDottedVersionsNumerically() {
    List<String> names = new ArrayList<>(List.of("V1.10__c.sql", "V1.2__b.sql", "V1__a.sql",
        "0003_x.sql", "V2__d.sql"));
    names.sort(MigrationRunner::compareMigrationFilenames);
    assertEquals(List.of("V1__a.sql", "V1.2__b.sql", "V1.10__c.sql", "V2__d.sql", "0003_x.sql"),
        names);
  }

  @Test
  void repeatableMigrationsRunAgainWhenTheyChange() throws Exception {
    try (Connection connection = database()) {
      Migration table = sql("0001_t.sql", "CREATE TABLE t (id INT);");
      migrate(connection, List.of(table, sql("R__view.sql", "CREATE OR REPLACE VIEW v AS SELECT id FROM t;")));
      assertEquals(0, migrate(connection, List.of(table,
          sql("R__view.sql", "CREATE OR REPLACE VIEW v AS SELECT id FROM t;"))));
      assertEquals(1, migrate(connection, List.of(table,
          sql("R__view.sql", "CREATE OR REPLACE VIEW v AS SELECT id, id * 2 AS twice FROM t;"))));
      assertEquals(0, count(connection, "SELECT COUNT(twice) FROM v"));
      var status = new MigrationRunner().statusOf(connection, List.of(table,
          sql("R__view.sql", "CREATE OR REPLACE VIEW v AS SELECT 1 AS one;")));
      assertEquals(MigrationRunner.State.OUTDATED, status.get(1).state());
    }
  }

  @Test
  void callbacksAndPlaceholdersRun() throws Exception {
    try (Connection connection = database()) {
      List<Migration> migrations = List.of(
          sql("beforeMigrate.sql", "CREATE TABLE IF NOT EXISTS audit (event VARCHAR(50));"),
          sql("afterEachMigrate.sql", "INSERT INTO audit VALUES ('each');"),
          sql("0001_t.sql", "CREATE TABLE ${table} (id INT);"),
          sql("0002_u.sql", "INSERT INTO ${table} VALUES (1);"));
      new MigrationRunner().migrateAll(connection, migrations,
          new MigrationRunner.Options(false, Map.of("table", "widgets")));
      assertEquals(1, count(connection, "SELECT COUNT(*) FROM widgets"));
      assertEquals(2, count(connection, "SELECT COUNT(*) FROM audit"));
      assertEquals(List.of("0001_t.sql", "0002_u.sql"), history(connection));
    }
  }

  /** A Java migration for the test. */
  public static final class V0002__InsertRow implements JavaMigration {
    @Override
    public void migrate(Connection connection) throws Exception {
      try (var statement = connection.createStatement()) {
        statement.executeUpdate("INSERT INTO t VALUES (42)");
      }
    }

    @Override
    public void rollback(Connection connection) throws Exception {
      try (var statement = connection.createStatement()) {
        statement.executeUpdate("DELETE FROM t WHERE id = 42");
      }
    }
  }

  @Test
  void javaMigrationsRunInVersionOrderAndRollBack() throws Exception {
    try (Connection connection = database()) {
      Migration java = Migration.ofJava(new V0002__InsertRow());
      migrate(connection, List.of(java, sql("0001_t.sql", "CREATE TABLE t (id INT);")));
      assertEquals(1, count(connection, "SELECT COUNT(*) FROM t WHERE id = 42"));
      assertEquals(List.of("0001_t.sql", "V0002__InsertRow"), history(connection));

      new MigrationRunner().rollback(connection, "V0002__InsertRow", java,
          MigrationRunner.Options.defaults());
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM t"));
      assertEquals(List.of("0001_t.sql"), history(connection));
    }
  }

  @Test
  void rollbackScriptsRevertAndUnrecord() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(sql("0001_t.sql", "CREATE TABLE t (id INT);")));
      new MigrationRunner().rollback(connection, "0001_t.sql", sql("0001_t.sql", "DROP TABLE t;"),
          MigrationRunner.Options.defaults());
      assertTrue(history(connection).isEmpty());
      assertThrows(SQLException.class, () -> count(connection, "SELECT COUNT(*) FROM t"));
      assertThrows(IllegalStateException.class, () -> new MigrationRunner().rollback(connection,
          "0001_t.sql", sql("0001_t.sql", "DROP TABLE t;"), MigrationRunner.Options.defaults()));
    }
  }

  private static final Migration A = sql("0001_a.sql", "CREATE TABLE a (id INT);");
  private static final Migration B = sql("0002_b.sql", "CREATE TABLE b (id INT);");
  private static final Migration SQUASH = sql("0002_squashed_0001_0002.sql",
      "-- migrax:replaces 0001_a.sql,0002_b.sql\nCREATE TABLE a (id INT);\nCREATE TABLE b (id INT);");

  private static final Migration V1 = sql("V1__a.sql", "CREATE TABLE a (id INT);");
  private static final Migration V2 = sql("V2__b.sql", "CREATE TABLE b (id INT);");
  private static final Migration B2 = sql("B2__all.sql",
      "CREATE TABLE a (id INT);\nCREATE TABLE b (id INT);");
  private static final Migration V3 = sql("V3__c.sql", "CREATE TABLE c (id INT);");

  @Test
  void baselineMigrationsOrderByVersion() {
    assertTrue(MigrationRunner.compareMigrationFilenames("B1_20_0__all.sql",
        "V1_20_1__more.sql") < 0);
    assertTrue(MigrationRunner.compareMigrationFilenames("B10__all.sql", "V9__more.sql") > 0);
    assertTrue(MigrationRunner.compareMigrationFilenames("B2__all.sql", "V2__b.sql") < 0);
  }

  @Test
  void aBaselineMigrationRunsInsteadOfTheOlderFilesOnAFreshDatabase() throws Exception {
    try (Connection connection = database()) {
      assertEquals(2, migrate(connection, List.of(V1, V2, B2, V3)));
      assertEquals(List.of("B2__all.sql", "V1__a.sql", "V2__b.sql", "V3__c.sql"),
          history(connection).stream().sorted().toList());
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM c"));
      // The older files are deleted later: nothing is missing.
      assertEquals(0, migrate(connection, List.of(B2, V3)));
    }
  }

  @Test
  void aMigrationForAnotherEnvironmentDoesNotStopABaseline() throws Exception {
    Migration devOnly = sql("V2__b.sql", "-- migrax:env dev\nCREATE TABLE b (id INT);");
    try (Connection connection = database()) {
      migrate(connection, List.of(V1, devOnly));
      assertEquals(List.of("V1__a.sql"), history(connection));
      // V2 never runs outside dev, so B2 is recorded here instead of stopping as if V2's file
      // were gone.
      assertEquals(MigrationRunner.State.PENDING, new MigrationRunner()
          .statusOf(connection, List.of(V1, devOnly, B2, V3)).stream()
          .filter(s -> s.version().equals("B2__all.sql")).findFirst().orElseThrow().state());
      assertEquals(1, migrate(connection, List.of(V1, devOnly, B2, V3)));
      assertEquals(List.of("B2__all.sql", "V1__a.sql", "V3__c.sql"),
          history(connection).stream().sorted().toList());
      assertThrows(SQLException.class, () -> count(connection, "SELECT COUNT(*) FROM b"));
    }
  }

  @Test
  void onAnEmptyDatabaseABaselineWithOnlyOtherEnvironmentFilesRuns() throws Exception {
    Migration devOnly = sql("V1__a.sql", "-- migrax:env dev\nCREATE TABLE a (id INT);");
    Migration b1 = sql("B1__all.sql", "CREATE TABLE a (id INT);");
    try (Connection connection = database()) {
      MigrationRunner.MigrationStatus row = new MigrationRunner()
          .statusOf(connection, List.of(devOnly, b1)).stream()
          .filter(s -> s.version().equals("B1__all.sql")).findFirst().orElseThrow();
      assertEquals(MigrationRunner.State.PENDING, row.state());
      assertFalse(row.detail().contains("recorded"), row.detail());
      assertEquals(1, migrate(connection, List.of(devOnly, b1)));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM a"));
    }
  }

  @Test
  void aBaselineMigrationIsOnlyRecordedWhereTheOlderFilesRan() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(V1, V2));
      assertEquals(1, migrate(connection, List.of(V1, V2, B2, V3)));
      assertTrue(history(connection).contains("B2__all.sql"));
      // Once the older files are deleted, their history rows are not missing files.
      assertEquals(0, migrate(connection, List.of(B2, V3)));
      assertTrue(new MigrationRunner().statusOf(connection, List.of(B2, V3)).stream()
          .noneMatch(s -> s.state() == MigrationRunner.State.MISSING));
    }
  }

  @Test
  void onlyTheNewestBaselineMigrationRuns() throws Exception {
    Migration b3 = sql("B3__all.sql",
        "CREATE TABLE a (id INT);\nCREATE TABLE b (id INT);\nCREATE TABLE c (id INT);");
    try (Connection connection = database()) {
      assertEquals(1, migrate(connection, List.of(V1, V2, B2, V3, b3)));
      assertEquals(5, history(connection).size());
    }
  }

  @Test
  void aBaselineMigrationAddedAfterTheOlderFilesWereDeletedIsOnlyRecorded() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(V1, V2));
      assertEquals(1, migrate(connection, List.of(B2, V3)));
      assertTrue(history(connection).contains("B2__all.sql"));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM c"));
    }
  }

  @Test
  void aBaselineMigrationIsNotRecordedWhenTheFilesThisDatabaseLacksWereDeleted() throws Exception {
    Migration b5 = sql("B5__all.sql", "CREATE TABLE a (id INT);\nCREATE TABLE b (id INT);\n"
        + "CREATE TABLE c (id INT);\nCREATE TABLE d (id INT);\nCREATE TABLE e (id INT);");
    try (Connection connection = database()) {
      migrate(connection, List.of(V1, V2));
      // V3 to V5 were deleted before this database ran them: recording B5 would leave c to e out.
      IllegalStateException error = assertThrows(IllegalStateException.class,
          () -> migrate(connection, List.of(b5)));
      assertTrue(error.getMessage().contains("reaches only 'V2__b.sql'"), error.getMessage());
      assertEquals(List.of("V1__a.sql", "V2__b.sql"), history(connection));
      assertTrue(new MigrationRunner().statusOf(connection, List.of(b5)).stream()
          .anyMatch(s -> s.version().equals("B5__all.sql")
              && s.detail().contains("reaches only V2__b.sql")));
      // A newer file after the baseline doesn't count as reaching it, and doesn't run.
      Migration v6 = sql("V6__f.sql", "CREATE TABLE f (id INT);");
      assertThrows(IllegalStateException.class,
          () -> migrate(connection, List.of(V1, V2, b5, v6)));
      assertEquals(List.of("V1__a.sql", "V2__b.sql"), history(connection));
      // With the files back, they run and B5 is recorded.
      Migration v4 = sql("V4__d.sql", "CREATE TABLE d (id INT);");
      Migration v5 = sql("V5__e.sql", "CREATE TABLE e (id INT);");
      assertEquals(3, migrate(connection, List.of(V1, V2, V3, v4, b5, v5)));
      assertTrue(history(connection).contains("B5__all.sql"));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM e"));
    }
  }

  @Test
  void aTargetBeforeTheBaselineMigrationRunsTheOlderFiles() throws Exception {
    try (Connection connection = database()) {
      new MigrationRunner().migrateAll(connection, List.of(V1, V2, B2, V3),
          new MigrationRunner.Options(false, Map.of(), "V1__a.sql"));
      assertEquals(List.of("V1__a.sql"), history(connection));
      assertThrows(SQLException.class, () -> count(connection, "SELECT COUNT(*) FROM b"));
    }
  }

  @Test
  void aBaselineMigrationAndASquashTogether() throws Exception {
    Migration squash = sql("V5__squashed.sql",
        "-- migrax:replaces V4__d.sql\nCREATE TABLE d (id INT);");
    Migration v4 = sql("V4__d.sql", "CREATE TABLE d (id INT);");
    try (Connection connection = database()) {
      assertEquals(3, migrate(connection, List.of(V1, V2, B2, V3, v4, squash)));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM d"));
      assertEquals(6, history(connection).size());
    }
  }

  @Test
  void squashRunsOnFreshDatabasesAndRecordsTheOriginals() throws Exception {
    try (Connection connection = database()) {
      assertEquals(1, migrate(connection, List.of(A, B, SQUASH)));
      assertEquals(List.of("0001_a.sql", "0002_b.sql", "0002_squashed_0001_0002.sql"),
          history(connection));
      // Later the originals are deleted: nothing is missing.
      assertEquals(0, migrate(connection, List.of(SQUASH)));
    }
  }

  @Test
  void squashIsOnlyRecordedWhereTheOriginalsWereApplied() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(A, B));
      assertEquals(0, migrate(connection, List.of(A, B, SQUASH)));
      assertTrue(history(connection).contains("0002_squashed_0001_0002.sql"));
      assertEquals(0, migrate(connection, List.of(SQUASH)));
    }
  }

  @Test
  void partlyAppliedSquashKeepsUsingTheOriginals() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(A));
      assertEquals(1, migrate(connection, List.of(A, B, SQUASH)));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM b"));
      assertTrue(history(connection).contains("0002_squashed_0001_0002.sql"));
    }
  }

  @Test
  void partlyAppliedSquashWithoutTheOriginalsFails() throws Exception {
    try (Connection connection = database()) {
      migrate(connection, List.of(A));
      assertThrows(IllegalStateException.class, () -> migrate(connection, List.of(A, SQUASH)));
    }
  }

  @Test
  void markAppliedRecordsWithoutRunning() throws Exception {
    try (Connection connection = database()) {
      assertEquals(1, new MigrationRunner().markApplied(connection,
          List.of(sql("V1__init.sql", "CREATE TABLE never_run (id INT);"))));
      assertEquals(List.of("V1__init.sql"), history(connection));
      assertThrows(SQLException.class, () -> count(connection, "SELECT COUNT(*) FROM never_run"));
    }
  }

  @Test
  void targetStopsAfterTheGivenMigrationAndSkipsRepeatables() throws Exception {
    try (Connection connection = database()) {
      List<Migration> all = List.of(sql("0001_a.sql", "CREATE TABLE a (id INT);"),
          sql("0002_b.sql", "CREATE TABLE b (id INT);"),
          sql("0003_c.sql", "CREATE TABLE c (id INT);"),
          sql("R__view.sql", "CREATE OR REPLACE VIEW v AS SELECT id FROM c;"));
      MigrationRunner runner = new MigrationRunner();
      assertEquals(2, runner.migrateAll(connection, all,
          MigrationRunner.Options.defaults().withTarget("0002_b.sql")));
      assertEquals(List.of("0001_a.sql", "0002_b.sql"), history(connection));
      assertThrows(SQLException.class, () -> count(connection, "SELECT COUNT(*) FROM c"));
      assertEquals(2, migrate(connection, all));
      assertEquals(List.of("0001_a.sql", "0002_b.sql", "0003_c.sql", "R__view.sql"),
          history(connection));
    }
  }

  @Test
  void classpathMigrationsComeFromSeveralLocations() throws Exception {
    java.nio.file.Path root = java.nio.file.Files.createTempDirectory("migrax-locations");
    java.nio.file.Files.createDirectories(root.resolve("db/migration"));
    java.nio.file.Files.createDirectories(root.resolve("db/seed"));
    java.nio.file.Files.writeString(root.resolve("db/migration/0001_a.sql"), "CREATE TABLE a;");
    java.nio.file.Files.writeString(root.resolve("db/seed/0002_b.sql"), "INSERT INTO a;");
    try (var loader = new java.net.URLClassLoader(new java.net.URL[] {root.toUri().toURL()},
        null)) {
      List<String> names = org.migrax.runner.ClasspathMigrations.load(loader,
          List.of("db/migration", " classpath:db/seed")).stream().map(Migration::version).toList();
      assertEquals(List.of("0001_a.sql", "0002_b.sql"), names);
      java.nio.file.Files.writeString(root.resolve("db/seed/0001_a.sql"), "CREATE TABLE a;");
      assertThrows(IllegalStateException.class, () -> org.migrax.runner.ClasspathMigrations.load(
          loader, List.of("db/migration", "db/seed")));
    }
  }

  @Test
  void theSqlScriptDoesWhatMigrateWouldDo() throws Exception {
    try (Connection connection = database()) {
      Migration a = sql("0001_a.sql", "CREATE TABLE a (id INT);\nINSERT INTO a VALUES (1);");
      Migration b = sql("0002_b.sql", "-- migrax:no-transaction\nCREATE TABLE b (id INT);");
      Migration view = sql("R__v.sql", "CREATE OR REPLACE VIEW v AS SELECT id FROM a;");
      Migration each = sql("afterEachMigrate.sql", "INSERT INTO a VALUES (2);");
      List<Migration> all = List.of(a, b, view, each);
      MigrationRunner runner = new MigrationRunner();
      String script = runner.script(connection, all, MigrationRunner.Options.defaults());
      assertTrue(script.contains("-- 0002_b.sql (runs without a transaction)"), script);
      org.h2.tools.RunScript.execute(connection, new java.io.StringReader(script));
      assertEquals(List.of("0001_a.sql", "0002_b.sql", "R__v.sql"), history(connection));
      assertEquals(4, count(connection, "SELECT COUNT(*) FROM a"));
      assertTrue(runner.statusOf(connection, all).stream()
          .allMatch(row -> row.state() == MigrationRunner.State.APPLIED));
      assertEquals(0, migrate(connection, all));
      assertEquals("-- Nothing to migrate: every migration is applied.\n",
          runner.script(connection, all, MigrationRunner.Options.defaults()));

      Migration changed = sql("R__v.sql",
          "CREATE OR REPLACE VIEW v AS SELECT id, 1 AS one FROM a;");
      String again = runner.script(connection, List.of(a, b, changed, each),
          MigrationRunner.Options.defaults());
      assertTrue(again.contains("DELETE FROM migrax_history WHERE version='R__v.sql';"), again);
      org.h2.tools.RunScript.execute(connection, new java.io.StringReader(again));
      assertEquals(0, migrate(connection, List.of(a, b, changed, each)));
    }
  }

  @Test
  void aBuildTimeIndexReplacesScanningTheClasspath() throws Exception {
    java.nio.file.Path root = java.nio.file.Files.createTempDirectory("migrax-index");
    java.nio.file.Path folder = java.nio.file.Files.createDirectories(root.resolve("db/migration"));
    java.nio.file.Files.writeString(folder.resolve("0001_listed.sql"), "CREATE TABLE a (id INT);");
    java.nio.file.Files.writeString(folder.resolve("0002_unlisted.sql"), "CREATE TABLE b (id INT);");
    org.migrax.runner.MigrationIndex index = new org.migrax.runner.MigrationIndex(
        List.of("db/migration"), List.of("db/migration/0001_listed.sql"),
        List.of(V0002__InsertRow.class.getName()));
    // A folder the list wasn't made for is scanned as before.
    java.nio.file.Files.createDirectories(root.resolve("db/later"));
    java.nio.file.Files.writeString(root.resolve("db/later/0003_later.sql"), "SELECT 1;");
    java.nio.file.Path resource = root.resolve(org.migrax.runner.MigrationIndex.RESOURCE);
    java.nio.file.Files.createDirectories(resource.getParent());
    java.nio.file.Files.writeString(resource, index.format());
    try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
        new java.net.URL[] {root.toUri().toURL()}, getClass().getClassLoader())) {
      assertEquals(index, org.migrax.runner.MigrationIndex.read(loader));
      assertEquals(List.of("0001_listed.sql"), org.migrax.runner.ClasspathMigrations
          .load(loader, "db/migration").stream().map(Migration::version).toList());
      assertEquals(List.of("V0002__InsertRow"), org.migrax.runner.MigrationLoader
          .javaMigrations(loader, "org.migrax").stream().map(Migration::version).toList());
      assertEquals(List.of(), org.migrax.runner.MigrationLoader.javaMigrations(loader, "db"));
      assertEquals(List.of("0003_later.sql"), org.migrax.runner.ClasspathMigrations
          .load(loader, "db/later").stream().map(Migration::version).toList());
    }
  }

  @Test
  void theSqlScriptStopsBeforeAJavaMigration() throws Exception {
    try (Connection connection = database()) {
      Migration first = sql("0001_t.sql", "CREATE TABLE t (id INT);");
      Migration java = Migration.ofJava(new V0002__InsertRow());
      Migration last = sql("0003_u.sql", "CREATE TABLE u (id INT);");
      List<Migration> all = List.of(first, java, last);
      MigrationRunner runner = new MigrationRunner();
      String script = runner.script(connection, all, MigrationRunner.Options.defaults());
      assertTrue(script.contains("-- Stopped before V0002__InsertRow: a Java migration can't be "
          + "written as SQL.\n-- After this script, run it with 'migrax migrate --to "
          + "V0002__InsertRow',"), script);
      assertFalse(script.contains("CREATE TABLE u"), script);

      // The DBA runs the script, Migrax runs the Java migration, the next script does the rest.
      org.h2.tools.RunScript.execute(connection, new java.io.StringReader(script));
      runner.migrateAll(connection, all,
          MigrationRunner.Options.defaults().withTarget("V0002__InsertRow"));
      assertEquals(1, count(connection, "SELECT COUNT(*) FROM t WHERE id = 42"));
      String rest = runner.script(connection, all, MigrationRunner.Options.defaults());
      assertTrue(rest.contains("CREATE TABLE u") && !rest.contains("Stopped before"), rest);
      org.h2.tools.RunScript.execute(connection, new java.io.StringReader(rest));
      assertEquals(List.of("0001_t.sql", "V0002__InsertRow", "0003_u.sql"), history(connection));
    }
  }

  @Test
  void theSqlScriptCoversSeveralSchemas() throws Exception {
    try (Connection connection = database()) {
      try (var statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA tenant_a");
        statement.execute("CREATE SCHEMA tenant_b");
      }
      List<Migration> all = List.of(sql("0001_t.sql", "CREATE TABLE t (id INT);"));
      MigrationRunner runner = new MigrationRunner();
      // tenant_a is already migrated; tenant_b is not.
      connection.setSchema("TENANT_A");
      migrate(connection, all);
      String script = runner.script(connection, all, MigrationRunner.Options.defaults(),
          List.of("TENANT_A", "TENANT_B"), Connection::setSchema);
      assertTrue(script.startsWith("-- Migration script written by Migrax: 1 migration(s) to "
          + "apply in 2 schemas.\n"), script);
      assertTrue(script.contains("-- Schema TENANT_A\nSET SCHEMA TENANT_A;\n\n"
          + "-- Nothing to migrate in this schema.\n"), script);
      assertTrue(script.contains("-- Schema TENANT_B\nSET SCHEMA TENANT_B;\n"), script);

      connection.setSchema("PUBLIC");
      org.h2.tools.RunScript.execute(connection, new java.io.StringReader(script));
      connection.setSchema("TENANT_B");
      assertEquals(List.of("0001_t.sql"), history(connection));
      assertEquals(0, count(connection, "SELECT COUNT(*) FROM t"));
    }
  }
}
