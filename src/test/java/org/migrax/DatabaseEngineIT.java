package org.migrax;

import org.migrax.model.SchemaModel;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationRunner;
import org.migrax.runner.DatabaseMigrationLock;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.testcontainers.containers.CockroachContainer;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.OracleContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseEngineIT {
  /**
   * Every engine runs every check, or with {@code -Dmigrax.it.engines=PostgreSQL,Oracle} only
   * the engines whose name contains one of the given words; {@code -Dmigrax.it.skip-engines}
   * leaves out the engines whose name contains one of its words.
   */
  @TestFactory
  Stream<DynamicTest> appliesAndTracksMigrationsOnSupportedEngines() {
    String only = System.getProperty("migrax.it.engines", "");
    String skip = System.getProperty("migrax.it.skip-engines", "");
    List<Engine> selected = ENGINES.stream()
        .filter(engine -> only.isBlank() || namedIn(engine, only))
        .filter(engine -> skip.isBlank() || !namedIn(engine, skip)).toList();
    // A mistyped name must not pass by testing nothing.
    assertFalse(selected.isEmpty(), "No engine matches migrax.it.engines=" + only);
    return selected.stream().map(engine -> DynamicTest.dynamicTest(engine.name(), () -> runChecks(engine)));
  }

  /** Whether the engine's name contains one of the comma-separated words. */
  private static boolean namedIn(Engine engine, String words) {
    String name = engine.name().toLowerCase(java.util.Locale.ROOT);
    return java.util.Arrays.stream(words.split(",")).map(String::trim)
        .filter(word -> !word.isEmpty())
        .anyMatch(word -> name.contains(word.toLowerCase(java.util.Locale.ROOT)));
  }

  /**
   * The contract every database passes, in this order: later checks start from what earlier
   * ones leave behind. A check of one database's own behavior returns at once on the others.
   */
  private static final List<Check> CHECKS = List.of(
      new Check("runner", DatabaseEngineIT::exerciseRunner),
      new Check("generated schema", DatabaseEngineIT::exerciseGeneratedSchema),
      new Check("procedures", DatabaseEngineIT::exerciseProcedures),
      new Check("check and comment changes", DatabaseEngineIT::exerciseCheckAndCommentChanges),
      new Check("unnamed check", DatabaseEngineIT::exerciseUnnamedCheck),
      new Check("CockroachDB type change", DatabaseEngineIT::exerciseCockroachTypeChange),
      new Check("keep data", DatabaseEngineIT::exerciseKeepData),
      new Check("zero downtime", DatabaseEngineIT::exerciseZeroDowntime),
      new Check("renames", DatabaseEngineIT::exerciseRenames),
      new Check("Oracle smaller number", DatabaseEngineIT::exerciseOracleSmallerNumber),
      new Check("script timestamps", DatabaseEngineIT::exerciseScriptTimestamps),
      new Check("schemas", DatabaseEngineIT::exerciseSchemas),
      new Check("clean schema name", DatabaseEngineIT::exerciseCleanSchemaName),
      new Check("extension objects", DatabaseEngineIT::exerciseExtensionObjects),
      new Check("partitioned tables", DatabaseEngineIT::exercisePartitionedTables),
      new Check("quote in an index column", DatabaseEngineIT::exerciseQuoteInIndexColumn),
      new Check("MySQL declared types", DatabaseEngineIT::exerciseMySqlDeclaredTypes),
      new Check("generated columns", DatabaseEngineIT::exerciseGeneratedColumns),
      new Check("standalone sequences", DatabaseEngineIT::exerciseStandaloneSequences),
      new Check("objects besides tables", DatabaseEngineIT::exerciseOtherObjects),
      new Check("names in another case", DatabaseEngineIT::exerciseCaseInsensitiveNames),
      new Check("schema file", DatabaseEngineIT::exerciseSchemaFile),
      new Check("PostgreSQL table lock timeout", DatabaseEngineIT::exerciseTableLockTimeout));

  /**
   * The databases the checks run on. An entry only says how to start the database and prepare
   * it; a new database adds one entry here and runs every check.
   */
  private static final List<Engine> ENGINES = List.of(
      container("MySQL 8", () -> new MySQLContainer<>("mysql:8.4")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test"),
          DatabaseEngineIT::allowMySqlTriggers),
      // How MySQL runs on Windows and macOS: table names are stored in lower case.
      container("MySQL 8 (lower_case_table_names=1)", () -> new MySQLContainer<>("mysql:8.4")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test")
          .withCommand("--lower-case-table-names=1"),
          DatabaseEngineIT::allowMySqlTriggers),
      container("MariaDB 11", () -> new MariaDBContainer<>("mariadb:11.4")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test")),
      container("PostgreSQL 17", () -> new PostgreSQLContainer<>("postgres:17")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test")),
      container("SQL Server 2022", () -> new MSSQLServerContainer<>(
          "mcr.microsoft.com/mssql/server:2022-latest").acceptLicense()),
      container("Oracle XE 21", () -> new OracleContainer("gvenzl/oracle-xe:21-slim-faststart"),
          DatabaseEngineIT::grantOraclePermissions),
      // Oracle 23ai has a boolean type, which Hibernate uses there.
      container("Oracle Free 23ai", () -> new org.testcontainers.oracle.OracleContainer(
          "gvenzl/oracle-free:23-slim-faststart"),
          DatabaseEngineIT::grantOraclePermissions),
      container("CockroachDB 24.3", () -> new CockroachContainer(
          "cockroachdb/cockroach:v24.3.11")),
      // Reached with the PostgreSQL driver, as most applications do.
      container("YugabyteDB 2026.1", () -> new YugabyteWithPostgresDriver(
          "yugabytedb/yugabyte:2026.1.2.0-b137")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test")),
      container("TiDB 8.5", () -> new org.testcontainers.tidb.TiDBContainer(
          "pingcap/tidb:v8.5.3"), DatabaseEngineIT::enableTidbCheckConstraints),
      // The 7.5 long-term line.
      container("TiDB 7.5", () -> new org.testcontainers.tidb.TiDBContainer(
          "pingcap/tidb:v7.5.6"), DatabaseEngineIT::enableTidbCheckConstraints),
      // The 2024.2 long-term line: PostgreSQL 11 based, no advisory locks.
      container("YugabyteDB 2024.2", () -> new YugabyteWithPostgresDriver(
          "yugabytedb/yugabyte:2024.2.11.0-b36")
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test")),
      // Hosted services that speak the PostgreSQL or MySQL protocol, through their own images.
      // Supabase's image creates its roles itself; only their password is set.
      embedded("Supabase Postgres 17", DatabaseEngineIT::startSupabase),
      container("AlloyDB Omni 17", () -> new PostgreSQLContainer<>(
          org.testcontainers.utility.DockerImageName.parse("google/alloydbomni:17.10.0")
              .asCompatibleSubstituteFor("postgres"))
          .withDatabaseName("postgres").withUsername("postgres").withPassword("test")),
      // Vitess is the engine PlanetScale runs: one unsharded keyspace, reached as MySQL.
      embedded("Vitess 24", DatabaseEngineIT::startVitess),
      // PostgreSQL with a popular extension installed in the test database, as applications
      // run it. PostGIS adds the table spatial_ref_sys to the schema Migrax works in.
      container("TimescaleDB 2.32 (PostgreSQL 17)", () -> postgresImage(
          "timescale/timescaledb:2.32.1-pg17"), withExtension("timescaledb")),
      container("PostGIS 3.6 (PostgreSQL 17)", () -> postgresImage("postgis/postgis:17-3.6"),
          withExtension("postgis")),
      container("pgvector 0.8 (PostgreSQL 17)", () -> postgresImage(
          "pgvector/pgvector:0.8.7-pg17"), withExtension("vector")),
      // A MySQL server build with its own patches: the MySQL dialect must treat it as MySQL.
      container("Percona Server 8.4", () -> new MySQLContainer<>(
          org.testcontainers.utility.DockerImageName.parse("percona/percona-server:8.4.11")
              .asCompatibleSubstituteFor("mysql"))
          .withDatabaseName("migrax_test").withUsername("test").withPassword("test"),
          DatabaseEngineIT::allowMySqlTriggers),
      embedded("Derby 10.16", () -> Started.of(
          new Database("jdbc:derby:memory:migrax_it;create=true", "", ""))),
      // In memory: every connection of this JVM shares the database by its name.
      embedded("HSQLDB 2.7", () -> Started.of(
          new Database("jdbc:hsqldb:mem:migrax_it", "SA", ""))),
      embedded("SQLite", () -> {
        Path file = Files.createTempFile("migrax-it-", ".db");
        return new Started(new Database("jdbc:sqlite:" + file, "", ""), () -> {
          Files.deleteIfExists(file);
          Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".migrax-lock"));
        });
      }));

  /** A check of the contract; its name tells which one failed. */
  private record Check(String name, CheckBody body) {
  }

  @FunctionalInterface
  private interface CheckBody {
    void run(Database database) throws Exception;
  }

  /** A database the checks run on: its name in the test report and how to start it. */
  private record Engine(String name, Starter starter) {
  }

  @FunctionalInterface
  private interface Starter {
    Started start() throws Exception;
  }

  /** A started database: where to reach it, and how to stop it and remove its files. */
  private record Started(Database database, AutoCloseable stop) {
    /** In memory: nothing to stop or remove. */
    static Started of(Database database) {
      return new Started(database, () -> { });
    }
  }

  /** Prepares a started container before the checks, for example grants a permission. */
  @FunctionalInterface
  private interface Setup {
    void prepare(JdbcDatabaseContainer<?> container) throws Exception;
  }

  private static Engine container(String name,
      java.util.function.Supplier<JdbcDatabaseContainer<?>> create, Setup... setup) {
    return new Engine(name, () -> {
      JdbcDatabaseContainer<?> container = create.get();
      try {
        container.start();
        for (Setup step : setup) {
          step.prepare(container);
        }
      } catch (Throwable e) {
        container.close();
        throw e;
      }
      return new Started(Database.of(container), container);
    });
  }

  /** A PostgreSQL-based image that takes the official image's settings. */
  private static PostgreSQLContainer<?> postgresImage(String image) {
    return new PostgreSQLContainer<>(org.testcontainers.utility.DockerImageName.parse(image)
        .asCompatibleSubstituteFor("postgres"))
        .withDatabaseName("migrax_test").withUsername("test").withPassword("test");
  }

  /** Installs a PostgreSQL extension in the test database, in its default schema. */
  private static Setup withExtension(String extension) {
    return container -> {
      try (Connection connection = DriverManager.getConnection(container.getJdbcUrl(),
          container.getUsername(), container.getPassword());
           Statement statement = connection.createStatement()) {
        statement.execute("CREATE EXTENSION IF NOT EXISTS " + extension);
      }
    };
  }

  /** In-process databases, or a container this class starts and stops itself. */
  private static Engine embedded(String name, Starter starter) {
    return new Engine(name, starter);
  }

  private static void startOrClose(org.testcontainers.containers.GenericContainer<?> container) {
    try {
      container.start();
    } catch (RuntimeException e) {
      container.close();
      throw e;
    }
  }

  /**
   * Supabase's database image, reached as its superuser role, as the other PostgreSQL engines
   * are: only a superuser can add a table to an extension (the extension objects check).
   */
  private static Started startSupabase() {
    org.testcontainers.containers.GenericContainer<?> supabase =
        new org.testcontainers.containers.GenericContainer<>("supabase/postgres:17.12.0.005")
            .withEnv("POSTGRES_PASSWORD", "test").withExposedPorts(5432)
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forLogMessage(
                ".*database system is ready to accept connections.*", 2)
                .withStartupTimeout(java.time.Duration.ofMinutes(5)));
    startOrClose(supabase);
    String url = "jdbc:postgresql://" + supabase.getHost() + ":" + supabase.getMappedPort(5432)
        + "/postgres";
    return new Started(new Database(url, "supabase_admin", "test"), supabase);
  }

  /** Vitess's test server: MySQL protocol on its base port + 3, no password. */
  private static Started startVitess() {
    int port = 33574;
    org.testcontainers.containers.GenericContainer<?> vitess =
        new org.testcontainers.containers.GenericContainer<>("vitess/vttestserver:v24.0.5-mysql84")
            .withEnv("PORT", String.valueOf(port)).withEnv("KEYSPACES", "migrax_test")
            .withEnv("NUM_SHARDS", "1").withEnv("MYSQL_BIND_HOST", "0.0.0.0")
            .withExposedPorts(port + 3)
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forListeningPort()
                .withStartupTimeout(java.time.Duration.ofMinutes(5)));
    startOrClose(vitess);
    String url = "jdbc:mysql://" + vitess.getHost() + ":" + vitess.getMappedPort(port + 3)
        + "/migrax_test";
    return new Started(new Database(url, "root", ""), vitess);
  }

  private static void runChecks(Engine engine) throws Exception {
    Started started = engine.starter().start();
    try (AutoCloseable stop = started.stop()) {
      // First, while the database is empty: the checks below assume they start from an empty
      // database, and the golden test drops its fixture again before they run.
      try (Connection connection = started.database().connect()) {
        SchemaReaderGolden.check(connection, SchemaReaderGolden.fileName(engine.name()));
      } catch (Exception | AssertionError e) {
        throw new AssertionError(engine.name() + ": schema reader golden test failed: "
            + e.getMessage(), e);
      }
      for (Check check : CHECKS) {
        try {
          check.body().run(started.database());
        } catch (Exception | AssertionError e) {
          throw new AssertionError(engine.name() + ": check '" + check.name() + "' failed: "
              + e.getMessage(), e);
        }
      }
    }
  }

  /** YugabyteDB through the PostgreSQL driver instead of its own. */
  private static final class YugabyteWithPostgresDriver
      extends org.testcontainers.containers.YugabyteDBYSQLContainer {
    YugabyteWithPostgresDriver(String image) {
      super(image);
    }

    @Override
    public String getDriverClassName() {
      return "org.postgresql.Driver";
    }

    @Override
    public String getJdbcUrl() {
      return super.getJdbcUrl().replaceFirst("^jdbc:yugabytedb:", "jdbc:postgresql:");
    }
  }

  /** Where a test database is reached. */
  private record Database(String url, String user, String password) {
    static Database of(JdbcDatabaseContainer<?> container) {
      return new Database(container.getJdbcUrl(), container.getUsername(),
          container.getPassword());
    }

    Connection connect() throws SQLException {
      return DriverManager.getConnection(url, user, password);
    }
  }

  /** Off by default: TiDB parses check constraints and ignores them. */
  private static void enableTidbCheckConstraints(JdbcDatabaseContainer<?> container)
      throws Exception {
    try (Connection root = Database.of(container).connect();
         Statement statement = root.createStatement()) {
      statement.execute("SET GLOBAL tidb_enable_check_constraint = ON");
    }
  }

  /**
   * MySQL with binary logging (its default) lets only SUPER users create triggers, unless
   * log_bin_trust_function_creators is set, as on most managed servers that allow triggers.
   */
  private static void allowMySqlTriggers(JdbcDatabaseContainer<?> container) throws Exception {
    try (Connection root = DriverManager.getConnection(container.getJdbcUrl(), "root",
        container.getPassword()); Statement statement = root.createStatement()) {
      statement.execute("SET GLOBAL log_bin_trust_function_creators = 1");
    }
  }

  /**
   * The migration lock needs DBMS_LOCK; the schema reader's golden test creates, reads and drops
   * a second schema (an Oracle user), as an administrator running clean --schema would.
   */
  private static void grantOraclePermissions(JdbcDatabaseContainer<?> container)
      throws Exception {
    String username = container.getUsername().toUpperCase(java.util.Locale.ROOT);
    java.util.Properties properties = new java.util.Properties();
    properties.setProperty("user", "sys");
    properties.setProperty("password", container.getPassword());
    properties.setProperty("internal_logon", "sysdba");
    try (Connection admin = DriverManager.getConnection(container.getJdbcUrl(), properties);
         Statement statement = admin.createStatement()) {
      statement.execute("GRANT EXECUTE ON SYS.DBMS_LOCK TO " + username);
      statement.execute("GRANT CREATE USER, DROP USER, CREATE ANY TABLE, DROP ANY TABLE,"
          + " CREATE ANY INDEX, SELECT ANY TABLE, CREATE ANY SEQUENCE, DROP ANY SEQUENCE,"
          + " SELECT ANY SEQUENCE, SELECT ANY DICTIONARY TO " + username);
    }
  }

  /**
   * The end-to-end proof for each engine: apply the migration Migrax generates for the fixture
   * entities, then start Hibernate with schema validation and save and load rows.
   */
  private static void exerciseGeneratedSchema(Database container) throws Exception {
    Path migrations = Files.createTempDirectory("migrax-generated-it");
    try (Connection connection = container.connect()) {
      // Start from a clean history; the runner checks above recorded their own files.
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("DELETE FROM migrax_history");
        statement.executeUpdate("DELETE FROM migrax_failures");
      }
      for (String probe : List.of("migration_probe", "partial_probe")) {
        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate("DROP TABLE " + probe);
        } catch (SQLException absent) {
          // Engines with transactional DDL rolled the failed probe back.
        }
      }
      // From the server, not the URL: CockroachDB is reached with the PostgreSQL driver.
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      // HyperSQL: Hibernate keeps Instant as timestamp, while annotation scanning (for
      // projects without a JPA provider) writes timestamp with time zone, so the schema comes
      // from Hibernate's mapping there, as it does in a Hibernate project.
      org.migrax.model.ModelExtractor.Mode mode = dialect.id().equals("hsqldb")
          ? org.migrax.model.ModelExtractor.Mode.HIBERNATE
          : org.migrax.model.ModelExtractor.Mode.ANNOTATIONS;
      HibernateValidationTest.generateAndApply(connection, org.migrax.model.NamingStrategy.SPRING,
          dialect, migrations.resolve("0100_entities.sql"), mode);
      // The schema reader (used by drift and the first generate) must see exactly the
      // schema Migrax created on this engine.
      var expected = HibernateValidationTest.model(org.migrax.model.NamingStrategy.SPRING,
          dialect, mode);
      var actual = org.migrax.plugin.DatabaseSchemaReader.read(connection);
      assertEquals(List.of(), org.migrax.verify.SchemaComparator.compare(expected, actual,
          dialect.id()).stream().map(Object::toString).toList(), dialect.id());
      // The first generate of a project compares the entities with the database. The database
      // already matches them, so it must find nothing to change.
      var previous = org.migrax.diff.DatabaseBaseline.read(connection, null, expected);
      var current = org.migrax.diff.DatabaseBaseline.align(expected, previous, dialect);
      assertEquals(List.of(), org.migrax.diff.Renames.diff(previous, current, List.of(), List.of())
          .stream().map(dialect::render).toList(), dialect.id() + ": first generate");
      // Most projects are read through Hibernate's own mapping, not annotation scanning.
      var hibernate = HibernateValidationTest.model(org.migrax.model.NamingStrategy.SPRING,
          dialect, org.migrax.model.ModelExtractor.Mode.HIBERNATE);
      var fromDatabase = org.migrax.diff.DatabaseBaseline.read(connection, null, hibernate);
      assertEquals(List.of(), org.migrax.diff.Renames.diff(fromDatabase,
              org.migrax.diff.DatabaseBaseline.align(hibernate, fromDatabase, dialect),
              List.of(), List.of()).stream().map(dialect::render).toList(),
          dialect.id() + ": first generate with Hibernate's mapping");
      // migrax import adopts a database: one built from the entities has no differences to
      // record and nothing left for the next generate.
      var adopted = org.migrax.diff.DatabaseBaseline.adopted(previous, expected, dialect);
      assertEquals(List.of(), org.migrax.verify.SchemaComparator.compare(adopted, actual,
          dialect.id()).stream().map(Object::toString).toList(), dialect.id() + ": adopted");
      assertEquals(List.of(), new org.migrax.diff.DiffEngine().diff(adopted,
              org.migrax.diff.DatabaseBaseline.align(expected, adopted, dialect)).stream()
          .map(dialect::render).toList(), dialect.id() + ": generate after an import");
    }
    // Hibernate's validator rejects the integer row-id columns its own SQLite dialect creates
    // for Long ids; on SQLite, saving and loading rows is the proof.
    boolean validate = !container.url().startsWith("jdbc:sqlite:");
    try (org.hibernate.SessionFactory factory = HibernateValidationTest.hibernate(
        container.url(), container.user(), container.password(), true, validate)) {
      HibernateValidationTest.persistAndQuery(factory, !validate, !yugabyte(container));
    }
    addExpressionAndPartialIndexes(container);
    addKeyActionsAndDefaults(container);
    addPostgresIndexDetails(container);
    exerciseDiff(container);
    exerciseClean(container);
    exerciseApi(container);
  }

  /**
   * PostgreSQL and YugabyteDB: indexes on expressions and partial indexes, as Keycloak's schema
   * has them, are read with their expressions and conditions, so the rebuild in
   * {@link #exerciseDiff} must make them again exactly.
   */
  private static void addExpressionAndPartialIndexes(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      String id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
      if (!id.equals("postgresql") && !id.equals("yugabytedb")) {
        return;
      }
      try (Statement statement = connection.createStatement()) {
        statement.execute("CREATE INDEX idx_customer_name_start "
            + "ON customer (id, substr(full_name, 1, 10))");
        statement.execute("CREATE INDEX idx_customer_named ON customer (id) "
            + "WHERE full_name IS NOT NULL");
        statement.execute("CREATE UNIQUE INDEX uk_customer_real_name "
            + "ON customer (full_name) WHERE full_name <> 'unknown'");
        // PostgreSQL writes a CASE expression back on several lines.
        statement.execute("CREATE INDEX idx_customer_case "
            + "ON customer ((CASE WHEN id > 0 THEN 1 ELSE 2 END))");
      }
      var indexes = org.migrax.plugin.DatabaseSchemaReader.read(connection).table("customer")
          .indexes();
      var byName = indexes.stream().collect(java.util.stream.Collectors.toMap(
          org.migrax.model.SchemaModel.Index::name, index -> index));
      assertEquals(new org.migrax.model.SchemaModel.Index("idx_customer_name_start",
          List.of("id", "(substr(full_name::text, 1, 10))"), false, null),
          byName.get("idx_customer_name_start"), id);
      assertEquals(new org.migrax.model.SchemaModel.Index("idx_customer_named",
          List.of("id"), false, "full_name IS NOT NULL"), byName.get("idx_customer_named"), id);
      assertEquals(new org.migrax.model.SchemaModel.Index("uk_customer_real_name",
          List.of("full_name"), true, "full_name::text <> 'unknown'::text"),
          byName.get("uk_customer_real_name"), id);
      String caseEntry = byName.get("idx_customer_case").columns().get(0);
      org.junit.jupiter.api.Assertions.assertTrue(
          org.migrax.model.SchemaModel.indexExpression(caseEntry) && caseEntry.contains("CASE"),
          id + ": " + caseEntry);
    }
  }

  /**
   * Foreign keys that cascade or clear on delete, and a column default: read exactly, so the
   * rebuild in {@link #exerciseDiff} must make them again.
   */
  private static void addKeyActionsAndDefaults(Database database) throws Exception {
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      String id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
      // Two parents: Derby refuses two paths to one table with different delete rules.
      statement.execute("CREATE TABLE mx_parent (id INT NOT NULL PRIMARY KEY)");
      statement.execute("CREATE TABLE mx_holder (id INT NOT NULL PRIMARY KEY)");
      statement.execute("CREATE TABLE mx_child (id INT NOT NULL PRIMARY KEY, "
          + "flag INT DEFAULT 7, owner_id INT, holder_id INT, "
          + "CONSTRAINT fk_mx_child_owner FOREIGN KEY (owner_id) REFERENCES mx_parent (id) "
          + "ON DELETE CASCADE, "
          + "CONSTRAINT fk_mx_child_holder FOREIGN KEY (holder_id) REFERENCES mx_holder (id) "
          + "ON DELETE SET NULL)");
      // A key to a unique column of a table later in name order: the rebuild must make the
      // unique constraint first.
      statement.execute("CREATE TABLE mx_codes (id INT NOT NULL PRIMARY KEY, "
          + "code VARCHAR(5) NOT NULL, CONSTRAINT mx_codes_code_key UNIQUE (code))");
      statement.execute("CREATE TABLE aa_mx_ref (id INT NOT NULL PRIMARY KEY, ref VARCHAR(5), "
          + "CONSTRAINT fk_aa_mx_ref_code FOREIGN KEY (ref) REFERENCES mx_codes (code))");
      var child = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null)
          .table("mx_child");
      var actions = new java.util.TreeMap<String, String>();
      child.foreignKeys().forEach(k -> actions.put(k.name().toLowerCase(java.util.Locale.ROOT),
          k.onDelete()));
      assertEquals(java.util.Map.of("fk_mx_child_owner", "CASCADE",
          "fk_mx_child_holder", "SET NULL"), actions, id);
      assertEquals("7", child.column("flag").defaultValue(), id);
    }
  }

  /**
   * PostgreSQL: an index's method, key options, included columns and NULLS NOT DISTINCT are read
   * exactly, so the rebuild in {@link #exerciseDiff} must make them again.
   */
  private static void addPostgresIndexDetails(Database database) throws Exception {
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      if (!org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id()
          .equals("postgresql")) {
        return;
      }
      statement.execute("CREATE TABLE mx_docs (id INT PRIMARY KEY, code TEXT, born DATE, "
          + "note VARCHAR(50), name TEXT)");
      statement.execute("CREATE INDEX idx_mx_docs_code ON mx_docs USING hash (code)");
      statement.execute("CREATE INDEX idx_mx_docs_born ON mx_docs "
          + "(born DESC NULLS LAST, name NULLS FIRST)");
      statement.execute("CREATE INDEX idx_mx_docs_cover ON mx_docs (born) INCLUDE (note, name)");
      statement.execute("CREATE INDEX idx_mx_docs_prefix ON mx_docs "
          + "(name COLLATE \"C\" text_pattern_ops)");
      statement.execute("CREATE UNIQUE INDEX uk_mx_docs_note ON mx_docs (note) "
          + "NULLS NOT DISTINCT");
      // Types the general ones would change, a unique constraint, and names with capitals.
      statement.execute("CREATE TABLE \"MxMixed\" (id INT CONSTRAINT \"MxMixed_PK\" PRIMARY KEY, "
          + "\"Code\" CHAR(3), tags TEXT[], doc JSON, stamp TIMESTAMP(3), span INTERVAL, "
          + "small SMALLINT, CONSTRAINT uq_mx_mixed UNIQUE (\"Code\", small))");
      var byName = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null)
          .table("mx_docs").indexes().stream().collect(java.util.stream.Collectors.toMap(
              org.migrax.model.SchemaModel.Index::name, index -> index));
      assertEquals(new org.migrax.model.SchemaModel.IndexDetails("hash", List.of(), List.of(),
          false), byName.get("idx_mx_docs_code").details());
      assertEquals(List.of("DESC NULLS LAST", "NULLS FIRST"),
          byName.get("idx_mx_docs_born").details().keyOptions());
      assertEquals(List.of("born"), byName.get("idx_mx_docs_cover").columns());
      assertEquals(List.of("note", "name"), byName.get("idx_mx_docs_cover").details().include());
      assertEquals(List.of("COLLATE \"C\" text_pattern_ops"),
          byName.get("idx_mx_docs_prefix").details().keyOptions());
      org.junit.jupiter.api.Assertions.assertTrue(
          byName.get("uk_mx_docs_note").details().nullsNotDistinct());
      var mixed = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null)
          .table("\"MxMixed\"");
      assertEquals(List.of("character(3)", "text[]", "json", "timestamp(3) without time zone",
          "interval", "smallint"), mixed.columns().stream().filter(c -> !c.name().equals("id"))
          .map(org.migrax.model.SchemaModel.Column::sqlType).toList());
      assertEquals("\"MxMixed_PK\"", mixed.primaryKey().constraintName());
      org.junit.jupiter.api.Assertions.assertTrue(mixed.indexes().stream().anyMatch(i ->
          i.name().equals("uq_mx_mixed") && i.details().constraint()
              && i.columns().equals(List.of("\"Code\"", "small"))), mixed.toString());
      // Read as entities are compared, the included columns are still no keys.
      assertEquals(List.of("born"), org.migrax.plugin.DatabaseSchemaReader.read(connection)
          .table("mx_docs").indexes().stream().filter(i -> i.name().equals("idx_mx_docs_cover"))
          .findFirst().orElseThrow().columns());
    }
  }

  /**
   * What migrax diff does, on each engine: the generated schema is read, the database emptied
   * and rebuilt from the changes diff finds, and then diff must find nothing.
   */
  private static void exerciseDiff(Database database) throws Exception {
    org.migrax.dialect.Dialect dialect;
    org.migrax.model.SchemaModel source;
    try (Connection connection = database.connect()) {
      dialect = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      source = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null);
    }
    clean(database);
    Path file = Files.createTempDirectory("migrax-diff-it").resolve("0001_diff.sql");
    try (Connection connection = database.connect()) {
      org.migrax.model.SchemaModel empty = org.migrax.plugin.DatabaseSchemaReader.readAsIs(
          connection, null);
      String sql = dialect.prepare(new org.migrax.diff.DiffEngine().diff(empty, source), empty,
              source).stream().map(operation -> dialect.render(operation) + ";\n")
          .collect(java.util.stream.Collectors.joining());
      Files.writeString(file, sql);
      try {
        new MigrationRunner().migrate(connection, List.of(file));
      } catch (Exception e) {
        throw new AssertionError(dialect.id() + ": rebuilding failed:\n" + sql, e);
      }
      org.migrax.model.SchemaModel rebuilt =
          org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null);
      assertEquals(List.of(), new org.migrax.diff.DiffEngine().diff(rebuilt, source).stream()
          .map(dialect::render).toList(), dialect.id() + ": diff after rebuilding\n" + sql);
    }
  }

  /** migrax clean leaves nothing behind: tables, foreign keys, views, sequences, history. */
  private static void exerciseClean(Database database) throws Exception {
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE VIEW customer_names AS SELECT full_name FROM customer");
    }
    String out = clean(database);
    try (Connection connection = database.connect()) {
      assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, null,
          "TABLE"), "tables after clean: " + out);
      assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, null,
          "VIEW"), "views after clean");
      assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.sequencesIn(connection, null),
          "sequences after clean");
    }
  }

  private static boolean tidb(Database database) throws SQLException {
    try (Connection connection = database.connect()) {
      return org.migrax.dialect.Dialects.forConnection(connection)
          .filter(d -> d.id().equals("tidb")).isPresent();
    }
  }

  private static boolean yugabyte(Database database) throws SQLException {
    try (Connection connection = database.connect()) {
      return org.migrax.dialect.Dialects.forConnection(connection)
          .filter(d -> d.id().equals("yugabytedb")).isPresent();
    }
  }

  /** Runs migrax clean; returns its output. */
  private static String clean(Database database) throws Exception {
    Path project = Files.createTempDirectory("migrax-clean-it");
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    int code = org.migrax.cli.Main.run(new String[] {"clean", "--yes", "--url", database.url(),
        "--user", database.user(), "--password", database.password(), "--dir",
        project.toString(), "--no-build"}, new java.io.PrintStream(out, true),
        new java.io.PrintStream(err, true));
    assertEquals(0, code, out + "\n" + err);
    return out.toString();
  }

  /**
   * The Java API on each engine: applies the generated migration, finds that the entities match
   * (read through Hibernate's mapping), tests the rollback script and rolls back.
   */
  private static void exerciseApi(Database database) throws Exception {
    Path folder = Files.createTempDirectory("migrax-api-it");
    org.migrax.dialect.Dialect dialect;
    try (Connection connection = database.connect()) {
      dialect = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
    }
    var model = HibernateValidationTest.model(org.migrax.model.NamingStrategy.SPRING, dialect,
        org.migrax.model.ModelExtractor.Mode.HIBERNATE);
    Files.writeString(folder.resolve("0001_entities.sql"),
        HibernateValidationTest.generate(org.migrax.model.NamingStrategy.SPRING, dialect,
            org.migrax.model.ModelExtractor.Mode.HIBERNATE));
    Files.createDirectories(folder.resolve("rollback"));
    Files.writeString(folder.resolve("rollback/0001_entities.sql"),
        new org.migrax.diff.DiffEngine().diff(model, org.migrax.model.SchemaModel.empty())
            .stream().map(dialect::render).map(statement -> statement + ";")
            .collect(java.util.stream.Collectors.joining("\n")));
    org.migrax.api.Migrax migrax = org.migrax.api.Migrax.configure()
        .url(database.url(), database.user(), database.password())
        .locations("filesystem:" + folder).javaPackage(null).projectDirectory(folder)
        .entities("org.migrax.hibernate.fixtures").naming("spring").load();
    assertEquals(1, migrax.migrate().applied(), dialect.id());
    var validation = migrax.validate();
    assertEquals(List.of(), validation.problems(), dialect.id());
    assertEquals("Hibernate", validation.entities().split(" ")[0], dialect.id());
    var rollbacks = migrax.testRollbacks();
    assertEquals("ok (1 rolled back and re-applied)", rollbacks.summary(), dialect.id());
    assertEquals(List.of("0001_entities.sql"), migrax.rollback(1), dialect.id());
    assertEquals(1, migrax.status().pending(), dialect.id());
    clean(database);
  }

  /**
   * --lock-timeout: while another connection holds the lock for about a second, a second
   * process waits for it instead of failing, and a too short wait fails with a clear message.
   */
  private static void waitsForTheLock(Database database) throws Exception {
    try (Connection holder = database.connect(); Connection waiter = database.connect()) {
      AutoCloseable held = DatabaseMigrationLock.acquire(holder);
      Thread releaser = new Thread(() -> {
        try {
          Thread.sleep(1200);
          held.close();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
      long start = System.nanoTime();
      releaser.start();
      try (AutoCloseable lock = DatabaseMigrationLock.acquire(waiter,
          java.time.Duration.ofSeconds(30))) {
        org.junit.jupiter.api.Assertions.assertTrue(System.nanoTime() - start > 500_000_000L);
      }
      releaser.join();

      try (AutoCloseable again = DatabaseMigrationLock.acquire(holder)) {
        var error = assertThrows(org.migrax.dialect.MigrationLockHeldException.class,
            () -> DatabaseMigrationLock.acquire(waiter, java.time.Duration.ofMillis(800)));
        org.junit.jupiter.api.Assertions.assertTrue(
            error.getMessage().contains("Waited 800ms"), error.getMessage());
      }
    }
  }

  private static void exerciseRunner(Database container) throws Exception {
    Path migrations = Files.createTempDirectory("migrax-db-it");
    Path initial = migrations.resolve("0001_initial.sql");
    Files.writeString(initial, """
        CREATE TABLE migration_probe (id INTEGER PRIMARY KEY, content VARCHAR(100));
        INSERT INTO migration_probe (id, content) VALUES (1, 'semicolon; inside');
        """);
    Path failed = migrations.resolve("0002_failure.sql");
    Files.writeString(failed, """
        CREATE TABLE partial_probe (id INTEGER PRIMARY KEY);
        INSERT INTO migrax_missing_table VALUES (1);
        """);

    try (Connection connection = container.connect()) {
      try (Connection competingConnection = container.connect();
           AutoCloseable lock = DatabaseMigrationLock.acquire(connection)) {
        assertThrows(SQLException.class,
            () -> DatabaseMigrationLock.acquire(competingConnection));
      }
      waitsForTheLock(container);
      exercisePreconditions(connection);
      MigrationRunner runner = new MigrationRunner();
      runner.migrate(connection, List.of(initial));
      runner.migrate(connection, List.of(initial));

      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery("SELECT COUNT(*) FROM migration_probe")) {
        rows.next();
        assertEquals(1, rows.getInt(1));
      }

      assertThrows(SQLException.class, () -> runner.migrate(connection, List.of(initial, failed)));
      boolean undoesDdl = org.migrax.dialect.Dialects.forConnection(connection)
          .map(org.migrax.dialect.Dialect::transactionalDdl).orElse(false);
      if (undoesDdl) {
        // The database undid all of it: nothing is left, and it runs again (and fails again).
        try (var tables = connection.getMetaData().getTables(null, null, "%",
            new String[] {"TABLE"})) {
          while (tables.next()) {
            assertFalse("partial_probe".equalsIgnoreCase(tables.getString("TABLE_NAME")),
                "the database kept part of the failed migration");
          }
        }
        MigrationRunner.MigrationStatus status =
            runner.statusOf(connection, List.of(Migration.load(failed))).get(0);
        assertEquals(MigrationRunner.State.FAILED, status.state());
        assertTrue(status.detail().startsWith("rolled back"), status.detail());
        SQLException again = assertThrows(SQLException.class,
            () -> runner.migrate(connection, List.of(initial, failed)));
        assertTrue(again.getMessage().contains("The database undid all of it"),
            again.getMessage());
      } else {
        // DDL commits at once here: the failed migration may have left changes behind, so a
        // rerun is refused until repair.
        assertThrows(IllegalStateException.class,
            () -> runner.migrate(connection, List.of(initial, failed)));
      }

      Files.writeString(initial, """
          CREATE TABLE migration_probe (id INTEGER PRIMARY KEY, content VARCHAR(101));
          INSERT INTO migration_probe (id, content) VALUES (1, 'semicolon; inside');
          """);
      assertThrows(IllegalStateException.class, () -> runner.migrate(connection, List.of(initial)));
    }
  }

  /**
   * {@code -- migrax:require} lines find tables and columns however the database folds names,
   * run queries, and skip a migration whose 'else skip' condition is not met. Leaves the
   * database as it found it.
   */
  private static void exercisePreconditions(Connection connection) throws Exception {
    List<Migration> migrations = List.of(
        Migration.ofSql("0001_pre_probe.sql", """
            CREATE TABLE pre_probe (id INTEGER PRIMARY KEY, note VARCHAR(10));
            INSERT INTO pre_probe (id, note) VALUES (1, 'one');
            """),
        Migration.ofSql("0002_pre_second.sql", """
            -- migrax:require table-exists pre_probe
            -- migrax:require table-exists PRE_PROBE
            -- migrax:require column-exists pre_probe.note
            -- migrax:require column-missing pre_probe.email
            -- migrax:require table-missing pre_absent
            -- migrax:require sql select count(*) from pre_probe where note = 'one'
            CREATE TABLE pre_second (id INTEGER PRIMARY KEY);
            """),
        Migration.ofSql("0003_pre_skipped.sql", """
            -- migrax:require table-exists pre_absent else skip
            DROP TABLE pre_absent;
            """));
    MigrationRunner runner = new MigrationRunner();
    assertEquals(2, runner.migrateAll(connection, migrations, MigrationRunner.Options.defaults()));
    assertEquals(List.of("0001_pre_probe.sql", "0002_pre_second.sql", "0003_pre_skipped.sql"),
        runner.applied(connection).stream().map(MigrationRunner.AppliedMigration::version)
            .toList());
    Migration unmet = Migration.ofSql("0004_pre_unmet.sql",
        "-- migrax:require column-exists pre_probe.email\nDROP TABLE pre_second;\n");
    List<Migration> withUnmet = new java.util.ArrayList<>(migrations);
    withUnmet.add(unmet);
    assertThrows(IllegalStateException.class,
        () -> runner.migrateAll(connection, withUnmet, MigrationRunner.Options.defaults()));
    try (Statement statement = connection.createStatement()) {
      statement.execute("DROP TABLE pre_second");
      statement.execute("DROP TABLE pre_probe");
      statement.execute("DELETE FROM migrax_history");
    }
    if (!connection.getAutoCommit()) {
      connection.commit();
    }
  }

  /**
   * Procedures and triggers written the way each database's own tools expect them: GO batches
   * (SQL Server), DELIMITER (MySQL, MariaDB), a / line after PL/SQL (Oracle, also used for the
   * SQLite trigger) and dollar quotes (PostgreSQL). The migration runs, then the procedure or
   * trigger is used.
   */
  private static void exerciseProcedures(Database database) throws Exception {
    if (tidb(database) || database.url().startsWith("jdbc:derby:")) {
      return; // TiDB has no stored procedures; Derby's are Java methods.
    }
    String url = database.url();
    String script;
    String call;
    if (url.startsWith("jdbc:sqlserver:")) {
      script = """
          CREATE TABLE note_log (id INT PRIMARY KEY, note VARCHAR(100));
          GO
          CREATE PROCEDURE add_note @note VARCHAR(100) AS
          BEGIN
            SET NOCOUNT ON;
            INSERT INTO note_log (id, note) SELECT COALESCE(MAX(id), 0) + 1, @note FROM note_log;
          END;
          GO
          """;
      call = "EXEC add_note 'a; b'";
    } else if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")) {
      script = """
          CREATE TABLE note_log (id INT PRIMARY KEY, note VARCHAR(100));
          DELIMITER $$
          CREATE PROCEDURE add_note(IN p_note VARCHAR(100))
          BEGIN
            DECLARE next_id INT;
            SELECT COALESCE(MAX(id), 0) + 1 INTO next_id FROM note_log;
            INSERT INTO note_log (id, note) VALUES (next_id, p_note);
          END$$
          DELIMITER ;
          """;
      call = "CALL add_note('a; b')";
    } else if (url.startsWith("jdbc:oracle:")) {
      script = """
          CREATE TABLE note_log (id NUMBER PRIMARY KEY, note VARCHAR2(100));
          CREATE OR REPLACE PROCEDURE add_note(p_note IN VARCHAR2) AS
          BEGIN
            INSERT INTO note_log (id, note) SELECT NVL(MAX(id), 0) + 1, p_note FROM note_log;
          END;
          /
          """;
      call = "BEGIN add_note('a; b'); END;";
    } else if (url.startsWith("jdbc:hsqldb:")) {
      script = """
          CREATE TABLE note_log (id INT PRIMARY KEY, note VARCHAR(100));
          CREATE PROCEDURE add_note(IN p_note VARCHAR(100))
          MODIFIES SQL DATA
          BEGIN ATOMIC
            INSERT INTO note_log (id, note) SELECT COALESCE(MAX(id), 0) + 1, p_note FROM note_log;
          END;
          """;
      call = "CALL add_note('a; b')";
    } else if (url.startsWith("jdbc:sqlite:")) {
      script = """
          CREATE TABLE note_log (id INTEGER PRIMARY KEY, note VARCHAR(100));
          CREATE TABLE note_source (note VARCHAR(100));
          CREATE TRIGGER add_note AFTER INSERT ON note_source
          BEGIN
            INSERT INTO note_log (id, note)
              SELECT COALESCE(MAX(id), 0) + 1, NEW.note FROM note_log;
          END;
          /
          """;
      call = "INSERT INTO note_source VALUES ('a; b')";
    } else {
      boolean cockroach;
      try (Connection connection = database.connect()) {
        cockroach = org.migrax.dialect.Dialects.forConnection(connection)
            .filter(d -> d.id().equals("cockroachdb")).isPresent();
      }
      if (cockroach) {
        return;
      }
      script = """
          CREATE TABLE note_log (id INTEGER PRIMARY KEY, note VARCHAR(100));
          CREATE FUNCTION add_note(p_note VARCHAR) RETURNS void AS $$
          BEGIN
            INSERT INTO note_log (id, note) SELECT COALESCE(MAX(id), 0) + 1, p_note FROM note_log;
          END;
          $$ LANGUAGE plpgsql;
          """;
      call = "SELECT add_note('a; b')";
    }
    Path folder = Files.createTempDirectory("migrax-procedures-it");
    Path file = folder.resolve("0001_procedures.sql");
    Files.writeString(file, script);
    try (Connection connection = database.connect()) {
      new MigrationRunner().migrate(connection, List.of(file));
      try (Statement statement = connection.createStatement()) {
        statement.execute(call);
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery("SELECT note FROM note_log")) {
        org.junit.jupiter.api.Assertions.assertTrue(rows.next(), url);
        assertEquals("a; b", rows.getString(1), url);
      }

      // The same script without GO, / or DELIMITER lines: Migrax finds where each body ends.
      String plain = script.lines()
          .filter(line -> !line.strip().matches("(?i)GO|/|DELIMITER\\s+\\S+"))
          .map(line -> line.replace("END$$", "END;"))
          .collect(java.util.stream.Collectors.joining("\n"))
          .replace("note_log", "note_log2").replace("add_note", "add_note2")
          .replace("note_source", "note_source2");
      Path plainFile = folder.resolve("0002_procedures_without_separators.sql");
      Files.writeString(plainFile, plain);
      List<Path> files = new java.util.ArrayList<>(List.of(file, plainFile));
      boolean sqlServer = url.startsWith("jdbc:sqlserver:");
      if (sqlServer) {
        Path repeat = folder.resolve("0003_repeat.sql");
        Files.writeString(repeat, "EXEC add_note2 'r'\nGO 3\n");
        files.add(repeat);
      }
      boolean oracle = url.startsWith("jdbc:oracle:");
      if (oracle) {
        // A package, its body and an anonymous block, also without / lines.
        Path pkg = folder.resolve("0003_package.sql");
        Files.writeString(pkg, """
            CREATE OR REPLACE PACKAGE notes AS
              PROCEDURE add(p_note IN VARCHAR2);
            END notes;
            CREATE OR REPLACE PACKAGE BODY notes AS
              PROCEDURE add(p_note IN VARCHAR2) IS
              BEGIN
                add_note2(p_note || '!');
              END add;
            END notes;
            DECLARE
              note VARCHAR2(10) := 'pkg';
            BEGIN
              notes.add(note);
            END;
            """);
        files.add(pkg);
      }
      try {
        new MigrationRunner().migrate(connection, files);
      } catch (Exception e) {
        throw new AssertionError(url + " failed:\n" + plain, e);
      }
      try (Statement statement = connection.createStatement()) {
        statement.execute(call.replace("add_note", "add_note2").replace("note_source",
            "note_source2"));
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery(
               "SELECT COUNT(*) FROM note_log2 WHERE note = 'a; b'")) {
        rows.next();
        assertEquals(1, rows.getInt(1), url);
      }
      if (sqlServer) {
        try (Statement statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM note_log2 WHERE note = 'r'")) {
          rows.next();
          assertEquals(3, rows.getInt(1), "GO 3");
        }
      }
      if (oracle) {
        try (Statement statement = connection.createStatement();
             var rows = statement.executeQuery(
                 "SELECT COUNT(*) FROM note_log2 WHERE note = 'pkg!'")) {
          rows.next();
          assertEquals(1, rows.getInt(1), "package and anonymous block");
        }
      }
    }
  }

  /**
   * Checks and comments change on a table that exists: a changed condition, a check added
   * later, a comment changed and one removed, then everything removed. After each migration the
   * database must have exactly the checks and comments of the model.
   */
  private static void exerciseCheckAndCommentChanges(Database database) throws Exception {
    org.migrax.model.SchemaModel first = probe(List.of("price >= 0"), "Things we sell",
        "In cents", null);
    // A backslash and a quote must read back as written on every database (MySQL reads \ as
    // an escape in strings, the others don't).
    org.migrax.model.SchemaModel second = probe(List.of("price > 0", "discount <= 100"),
        "Products we sell", null, "Percent, C:\\temp\\ and it's");
    org.migrax.model.SchemaModel third = probe(List.of(), null, null, null);
    Path folder = Files.createTempDirectory("migrax-checks-it");
    List<Path> files = new java.util.ArrayList<>();
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      boolean comments = !dialect.id().equals("sqlite") && !dialect.id().equals("derby");
      // Start from a clean history; the steps above recorded their own files (CockroachDB
      // skips the procedures, so after clean it has no history tables).
      for (String table : List.of("migrax_history", "migrax_failures")) {
        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate("DELETE FROM " + table);
        } catch (SQLException absent) {
          // Created by the first migration below.
        }
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
      org.migrax.model.SchemaModel before = org.migrax.model.SchemaModel.empty();
      int version = 9001;
      for (org.migrax.model.SchemaModel after : List.of(first, second, third)) {
        List<org.migrax.ops.Operation> operations = dialect.prepare(
            new org.migrax.diff.DiffEngine().diff(before, after), before, after);
        String sql = operations.stream().map(o -> dialect.render(o) + ";\n")
            .collect(java.util.stream.Collectors.joining());
        Path file = folder.resolve(version++ + "_checks.sql");
        Files.writeString(file, sql);
        files.add(file);
        try {
          new MigrationRunner().migrate(connection, files);
        } catch (Exception e) {
          throw new AssertionError(dialect.id() + " failed:\n" + sql, e);
        }
        org.migrax.model.SchemaModel.Table expected = after.table("price_probe");
        org.migrax.model.SchemaModel.Table actual =
            org.migrax.plugin.DatabaseSchemaReader.read(connection).table("price_probe");
        assertEquals(expected.checks().stream().map(c -> c.name().toLowerCase(
                java.util.Locale.ROOT)).sorted().toList(),
            actual.checks().stream().map(c -> c.name().toLowerCase(java.util.Locale.ROOT))
                .sorted().toList(), dialect.id() + " checks after:\n" + sql);
        if (comments) {
          assertEquals(expected.comment(), actual.comment(), dialect.id() + ":\n" + sql);
          for (org.migrax.model.SchemaModel.Column column : expected.columns()) {
            assertEquals(column.comment(), actual.column(column.name()).comment(),
                dialect.id() + " " + column.name() + ":\n" + sql);
          }
        }
        before = after;
      }
      try (Statement statement = connection.createStatement()) {
        statement.execute("DROP TABLE price_probe");
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
    }
  }

  /** The probe table with the given check conditions and comments. */
  private static org.migrax.model.SchemaModel probe(List<String> conditions, String comment,
                                                     String priceComment,
                                                     String discountComment) {
    org.migrax.model.SchemaModel.Column id = new org.migrax.model.SchemaModel.Column("id",
        "bigint", false, null, null, null, null, false, false, null, "bigint");
    org.migrax.model.SchemaModel.Column price = new org.migrax.model.SchemaModel.Column("price",
        "integer", false, null, null, null, null, false, false, null, "integer", priceComment);
    org.migrax.model.SchemaModel.Column discount = new org.migrax.model.SchemaModel.Column(
        "discount", "integer", true, null, null, null, null, false, false, null, "integer",
        discountComment);
    List<org.migrax.model.SchemaModel.Check> checks = conditions.stream()
        .map(c -> new org.migrax.model.SchemaModel.Check(
            org.migrax.model.SchemaModel.checkConstraintName("price_probe", c), c))
        .toList();
    return new org.migrax.model.SchemaModel(List.of(new org.migrax.model.SchemaModel.Table(
        "price_probe", List.of(id, price, discount),
        new org.migrax.model.SchemaModel.PrimaryKey(List.of("id"), "price_probe_pkey"),
        List.of(), List.of(), checks, comment)));
  }

  /**
   * A database Hibernate created: its unnamed check got a name from the database, and the
   * condition comes back in the database's own words. The first generate must recognize it
   * and neither add it again nor drop it.
   */
  private static void exerciseUnnamedCheck(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      try (Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE unnamed_probe (id INT NOT NULL PRIMARY KEY, "
            + "balance DECIMAL(12,2), CHECK (balance >= 0))");
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
      org.migrax.model.SchemaModel.Column id = new org.migrax.model.SchemaModel.Column("id",
          "integer", false, null, null, null, null, false, false, null, "integer");
      org.migrax.model.SchemaModel.Column balance = new org.migrax.model.SchemaModel.Column(
          "balance", "decimal", true, null, 12, 2, null, false, false, null, "decimal");
      org.migrax.model.SchemaModel entities = new org.migrax.model.SchemaModel(List.of(
          new org.migrax.model.SchemaModel.Table("unnamed_probe", List.of(id, balance),
              new org.migrax.model.SchemaModel.PrimaryKey(List.of("id")), List.of(), List.of(),
              List.of(new org.migrax.model.SchemaModel.Check(
                  org.migrax.model.SchemaModel.checkConstraintName("unnamed_probe",
                      "balance >= 0"), "balance >= 0")), null)));
      var previous = org.migrax.diff.DatabaseBaseline.read(connection, null, entities);
      var current = org.migrax.diff.DatabaseBaseline.align(entities, previous, dialect);
      List<String> checkChanges = new org.migrax.diff.DiffEngine().diff(previous, current)
          .stream().filter(o -> o instanceof org.migrax.ops.AddCheck
              || o instanceof org.migrax.ops.DropCheck).map(dialect::render).toList();
      assertEquals(List.of(), checkChanges, dialect.id() + ": database has "
          + previous.table("unnamed_probe"));
      try (Statement statement = connection.createStatement()) {
        statement.execute("DROP TABLE unnamed_probe");
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
    }
  }

  /**
   * CockroachDB narrows a column type only outside a transaction with its experimental
   * setting; the generated migration must say so and run.
   */
  /**
   * A {@code migrate --sql} script run in a session with another time zone (as psql uses the
   * server's zone) records its migrations at the same time of day as Migrax records its own.
   */
  private static void exerciseScriptTimestamps(Database database) throws Exception {
    try (Connection connection = database.connect();
         Connection other = database.connect()) {
      if (!connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT)
          .contains("postgresql")) {
        return;
      }
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("DELETE FROM migrax_history");
      }
      Path folder = Files.createTempDirectory("migrax-timestamps-it");
      Path first = folder.resolve("0001_first_stamp.sql");
      Files.writeString(first, "CREATE TABLE first_stamp (id INT);\n");
      MigrationRunner runner = new MigrationRunner();
      runner.migrate(connection, List.of(first));
      String script = runner.script(connection, List.of(
          org.migrax.runner.Migration.ofSql("0001_first_stamp.sql",
              Files.readString(first)),
          org.migrax.runner.Migration.ofSql("0002_second_stamp.sql",
              "CREATE TABLE second_stamp (id INT);\n")),
          MigrationRunner.Options.defaults());
      try (Statement statement = other.createStatement()) {
        statement.execute("SET TIME ZONE 'Pacific/Kiritimati'");
        for (String sql : org.migrax.runner.SqlScript.split(script, false)) {
          statement.execute(sql);
        }
      }
      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery("SELECT version, applied_at FROM migrax_history "
               + "WHERE version LIKE '%_stamp.sql' ORDER BY version")) {
        List<java.time.LocalDateTime> times = new java.util.ArrayList<>();
        while (rows.next()) {
          times.add(rows.getTimestamp(2).toLocalDateTime());
        }
        assertEquals(2, times.size());
        long minutes = java.time.Duration.between(times.get(0), times.get(1)).abs().toMinutes();
        org.junit.jupiter.api.Assertions.assertTrue(minutes < 10, times.toString());
      }
    }
  }

  /**
   * clean --schema lists and drops in the same schema: found by a name that differs only in case,
   * and refused on Oracle when two schemas differ only in case and the switch folds the name.
   */
  private static void exerciseCleanSchemaName(Database database) throws Exception {
    String id;
    try (Connection connection = database.connect()) {
      id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
    }
    if ("postgresql".equals(id)) {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA \"MxTen\"");
        statement.execute("CREATE TABLE \"MxTen\".orders (id INT)");
      }
      assertEquals(0, cleanSchema(database, "mxten"));
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
            "MxTen", "TABLE"));
        statement.execute("DROP SCHEMA \"MxTen\"");
      }
    }
    if (!"oracle".equals(id)) {
      return;
    }
    String quota = " IDENTIFIED BY \"Mx_Fold_1\" DEFAULT TABLESPACE users QUOTA UNLIMITED ON users";
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      for (String user : List.of("MX_FOLD", "\"mx_fold\"", "MX_ONLY")) {
        statement.execute("CREATE USER " + user + quota);
        statement.execute("CREATE TABLE " + user + ".shared (id NUMBER)");
      }
    }
    try {
      // A refused schema stops the command before the one before it is dropped.
      assertEquals(1, clean(database, "--schemas", "MX_ONLY,mx_fold"));
      try (Connection connection = database.connect()) {
        assertEquals(1, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, "MX_ONLY",
            "TABLE").size(), "MX_ONLY keeps its table");
      }
      assertEquals(0, cleanSchema(database, "mx_only"));
      assertEquals(1, cleanSchema(database, "mx_fold"));
      try (Connection connection = database.connect()) {
        assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
            "MX_ONLY", "TABLE"));
        for (String user : List.of("MX_FOLD", "mx_fold")) {
          assertEquals(1, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, user,
              "TABLE").size(), user + " keeps its table");
        }
      }
    } finally {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        for (String user : List.of("MX_FOLD", "\"mx_fold\"", "MX_ONLY")) {
          statement.execute("DROP USER " + user + " CASCADE");
        }
      }
    }
  }

  /**
   * PostgreSQL: the tables, views and sequences of an extension (as PostGIS's spatial_ref_sys
   * or the views of pg_stat_statements) are neither read as part of the schema nor dropped by
   * clean.
   */
  private static void exerciseExtensionObjects(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      if (!org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id()
          .equals("postgresql")) {
        return;
      }
    }
    try {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA ext_probe");
        // A view of its own, and a table and a sequence added to it.
        statement.execute("CREATE EXTENSION pg_buffercache SCHEMA ext_probe");
        statement.execute("CREATE TABLE ext_probe.member (id INT PRIMARY KEY)");
        statement.execute("CREATE SEQUENCE ext_probe.member_seq");
        statement.execute("ALTER EXTENSION pg_buffercache ADD TABLE ext_probe.member");
        statement.execute("ALTER EXTENSION pg_buffercache ADD SEQUENCE ext_probe.member_seq");
        statement.execute("CREATE TABLE ext_probe.own_table (id INT PRIMARY KEY)");
        assertEquals(List.of("own_table"), org.migrax.plugin.DatabaseSchemaReader.read(
            connection, "ext_probe", false).tables().stream()
            .map(org.migrax.model.SchemaModel.Table::name).toList());
        assertExtensionObjectsHidden(connection, List.of("own_table"));
      }
      assertEquals(0, cleanSchema(database, "ext_probe"));
      try (Connection connection = database.connect()) {
        assertExtensionObjectsHidden(connection, List.of());
      }
    } finally {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("DROP SCHEMA IF EXISTS ext_probe CASCADE");
      }
    }
  }

  /**
   * PostgreSQL: a column with a quote in its name (we"ird) is read for an index as the name
   * itself; written again, the index is created (it was quoted twice before).
   */
  /**
   * MySQL, MariaDB and TiDB read as they are keep each column's declared type and the names of
   * unique keys (found on Apache Fineract: tinyint(1), char(1) and text were written back as
   * bit(1), varchar(1) and longtext, and unique keys got made-up names).
   */
  private static void exerciseMySqlDeclaredTypes(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      String id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
      if (!List.of("mysql", "mariadb", "tidb").contains(id)) {
        return;
      }
      try (Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE declared_types (id INT PRIMARY KEY, flag TINYINT(1), "
            + "code CHAR(1), notes TEXT, amount INT UNSIGNED, "
            + "UNIQUE KEY code_once (code))");
      }
      try {
        var table = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null)
            .table("declared_types");
        java.util.Map<String, String> types = new java.util.HashMap<>();
        table.columns().forEach(c -> types.put(c.name(), c.sqlType()
            .toLowerCase(java.util.Locale.ROOT)));
        assertEquals("tinyint(1)", types.get("flag"), id);
        assertEquals("char(1)", types.get("code"), id);
        assertEquals("text", types.get("notes"), id);
        assertTrue(types.get("amount").startsWith("int")
            && types.get("amount").endsWith("unsigned"), id + ": " + types.get("amount"));
        assertTrue(table.indexes().stream().anyMatch(i -> i.unique()
            && i.name().equals("code_once")), id + ": " + table.indexes());
      } finally {
        try (Statement statement = connection.createStatement()) {
          statement.execute("DROP TABLE declared_types");
        }
      }
    }
  }

  /**
   * Generated columns are read as such, not as defaults (DHIS2's organisationunit.path), and the
   * table they are written back to has them again; on PostgreSQL the schema's own function the
   * expression calls, and the functions that one calls, are part of what a baseline writes,
   * before the tables.
   */
  private static void exerciseGeneratedColumns(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      String id = dialect.id();
      boolean postgres = List.of("postgresql", "yugabytedb").contains(id);
      if (!postgres && !List.of("mysql", "mariadb").contains(id)) {
        return;
      }
      // Generated columns came with PostgreSQL 12; YugabyteDB 2024.2 is based on 11.
      if (postgres && connection.getMetaData().getDatabaseMajorVersion() < 12) {
        return;
      }
      try (Statement statement = connection.createStatement()) {
        if (postgres) {
          // gen_join calls gen_separator, which reads a table: a baseline creates both before
          // any table.
          statement.execute("CREATE TABLE gen_settings (separator VARCHAR(1))");
          statement.execute("CREATE FUNCTION gen_separator() RETURNS varchar LANGUAGE sql "
              + "STABLE AS $$ SELECT coalesce(max(separator), '/') FROM gen_settings $$");
          statement.execute("CREATE FUNCTION gen_join(parts varchar[]) RETURNS varchar "
              + "LANGUAGE plpgsql IMMUTABLE AS $$ BEGIN RETURN '/' || "
              + "array_to_string(parts, gen_separator()); END $$");
          statement.execute("CREATE TABLE gen_source (id INT PRIMARY KEY, "
              + "first_name VARCHAR(20), last_name VARCHAR(20), parts VARCHAR(11)[], "
              + "full_name VARCHAR(41) GENERATED ALWAYS AS (first_name || ' ' || last_name) "
              + "STORED, path VARCHAR(255) GENERATED ALWAYS AS (gen_join(parts)) STORED)");
        } else {
          statement.execute("CREATE TABLE gen_source (id INT PRIMARY KEY, "
              + "first_name VARCHAR(20), last_name VARCHAR(20), "
              + "full_name VARCHAR(41) GENERATED ALWAYS AS (CONCAT(first_name, ' ', last_name)) "
              + "STORED, initials VARCHAR(2) GENERATED ALWAYS AS "
              + "(CONCAT(LEFT(first_name, 1), LEFT(last_name, 1))) VIRTUAL)");
        }
      }
      try {
        SchemaModel read = org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null);
        SchemaModel.Table table = read.table("gen_source");
        SchemaModel.Column fullName = table.column("full_name");
        assertNotNull(fullName.generated(), id + ": " + fullName);
        assertTrue(fullName.generated().stored(), id + ": " + fullName);
        assertNull(fullName.defaultValue(), id + ": " + fullName);
        if (postgres) {
          assertTrue(table.column("path").generated().expression().contains("gen_join"),
              id + ": " + table.column("path"));
          List<String> functions = dialect.schemaCatalog().functionDefinitions(connection, null,
              read);
          assertEquals(4, functions.size(), id + ": " + functions);
          assertEquals("SET check_function_bodies = false", functions.get(0), id);
          assertTrue(functions.get(1).contains("gen_join"), id + ": " + functions);
          assertTrue(functions.get(2).contains("gen_separator"), id + ": " + functions);
          assertEquals("RESET check_function_bodies", functions.get(3), id);
          // They run before the tables, in an empty schema.
          execute(connection, "CREATE SCHEMA gen_empty");
          try {
            execute(connection, "SET search_path = gen_empty");
            for (String function : functions) {
              execute(connection, function.replace("public.", "gen_empty."));
            }
          } finally {
            execute(connection, "SET search_path = public");
            execute(connection, "DROP SCHEMA gen_empty CASCADE");
          }
        } else {
          assertFalse(table.column("initials").generated().stored(),
              id + ": " + table.column("initials"));
        }
        // Written back under another name, the copy computes its columns the same way.
        SchemaModel.Table copy = new SchemaModel.Table("gen_copy", table.columns(),
            new SchemaModel.PrimaryKey(table.primaryKey().columns()), List.of(), List.of());
        try (Statement statement = connection.createStatement()) {
          statement.execute(dialect.render(new org.migrax.ops.CreateTable(copy)));
          statement.execute("INSERT INTO gen_copy (id, first_name, last_name) "
              + "VALUES (1, 'Ada', 'Lovelace')");
          try (ResultSet result = statement.executeQuery(
              "SELECT full_name FROM gen_copy WHERE id = 1")) {
            assertTrue(result.next());
            assertEquals("Ada Lovelace", result.getString(1), id);
          }
        }
        assertNotNull(org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, null)
            .table("gen_copy").column("full_name").generated(), id);
      } finally {
        try (Statement statement = connection.createStatement()) {
          statement.execute("DROP TABLE IF EXISTS gen_copy");
          statement.execute("DROP TABLE gen_source");
          if (postgres) {
            statement.execute("DROP FUNCTION gen_join(varchar[])");
            statement.execute("DROP FUNCTION gen_separator()");
            statement.execute("DROP TABLE gen_settings");
          }
        }
      }
    }
  }

  /**
   * A column whose default takes the next value of a sequence no column owns keeps that default
   * in an import baseline, and the baseline creates the sequence (DHIS2's changelog tables);
   * serial and identity columns stay identity columns.
   */
  private static void exerciseStandaloneSequences(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      String id = dialect.id();
      if (!List.of("postgresql", "yugabytedb").contains(id)) {
        return;
      }
      execute(connection, "CREATE SEQUENCE solo_seq START 10 INCREMENT 5");
      execute(connection, "CREATE SEQUENCE loose_seq");
      try {
        execute(connection, "CREATE TABLE solo_log (id BIGINT PRIMARY KEY "
            + "DEFAULT nextval('solo_seq'), counted SERIAL, "
            + "numbered BIGINT GENERATED BY DEFAULT AS IDENTITY, other BIGINT)");
        execute(connection, "ALTER SEQUENCE loose_seq OWNED BY solo_log.other");
        execute(connection, "ALTER SEQUENCE loose_seq OWNED BY NONE");
        Map<String, SchemaModel.Sequence> standalone =
            dialect.schemaCatalog().standaloneSequences(connection, null);
        assertEquals(new SchemaModel.Sequence("solo_seq", 10L, 5L), standalone.get("solo_seq"),
            id + ": " + standalone);
        assertTrue(standalone.containsKey("loose_seq"), id + ": " + standalone);
        assertFalse(standalone.keySet().stream().anyMatch(name -> name.startsWith("solo_log")),
            id + ": " + standalone);

        SchemaModel.Table table = org.migrax.diff.DatabaseBaseline
            .readAsIs(connection, null, SchemaModel.empty()).table("solo_log");
        assertFalse(table.column("id").identity(), id + ": " + table.column("id"));
        assertEquals("solo_seq", table.column("id").sequenceName(), id);
        assertTrue(table.column("counted").identity(), id + ": " + table.column("counted"));
        assertTrue(table.column("numbered").identity(), id + ": " + table.column("numbered"));
      } finally {
        execute(connection, "DROP TABLE IF EXISTS solo_log");
        execute(connection, "DROP SEQUENCE IF EXISTS solo_seq");
        execute(connection, "DROP SEQUENCE IF EXISTS loose_seq");
      }
    }
  }

  /**
   * What a baseline doesn't carry is listed, so an import can say so (SORMAS's 212 history
   * triggers and its versioning function).
   */
  private static void exerciseOtherObjects(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      if (!List.of("postgresql", "yugabytedb").contains(dialect.id())) {
        return;
      }
      execute(connection, "CREATE TABLE other_log (id INT PRIMARY KEY, note VARCHAR(20))");
      try {
        execute(connection, "CREATE FUNCTION other_touch() RETURNS trigger LANGUAGE plpgsql "
            + "AS $$ BEGIN NEW.note := 'touched'; RETURN NEW; END $$");
        execute(connection, "CREATE TRIGGER other_touch_trigger BEFORE INSERT ON other_log "
            + "FOR EACH ROW EXECUTE PROCEDURE other_touch()");
        execute(connection, "CREATE VIEW other_view AS SELECT id FROM other_log");
        execute(connection, "CREATE TYPE other_mood AS ENUM ('ok', 'not ok')");
        Map<String, List<String>> objects =
            dialect.schemaCatalog().otherObjects(connection, null);
        String id = dialect.id() + ": " + objects;
        assertTrue(objects.get("function").contains("other_touch"), id);
        assertTrue(objects.get("trigger").contains("other_log.other_touch_trigger"), id);
        assertTrue(objects.get("view").contains("other_view"), id);
        assertTrue(objects.get("type").contains("other_mood"), id);
      } finally {
        execute(connection, "DROP VIEW IF EXISTS other_view");
        execute(connection, "DROP TABLE IF EXISTS other_log");
        execute(connection, "DROP FUNCTION IF EXISTS other_touch()");
        execute(connection, "DROP TYPE IF EXISTS other_mood");
      }
    }
  }

  /**
   * Where names are compared without regard to case but kept as written (SQL Server's default
   * collation, SQLite), a table created as MX_CASE_ITEM is the entities' mx_case_item: the first
   * generate leaves it alone. Jmix CRM on SQL Server: EclipseLink's names in lower case, the
   * tables in upper case, and every table was to be made again.
   */
  private static void exerciseCaseInsensitiveNames(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      if (!List.of("sqlserver", "sqlite").contains(dialect.id())) {
        return;
      }
      assertTrue(dialect.schemaCatalog().caseInsensitiveNames(connection), dialect.id());
      execute(connection, "CREATE TABLE MX_CASE_ITEM (ID bigint NOT NULL, NAME varchar(50), "
          + "CONSTRAINT MX_CASE_ITEM_PK PRIMARY KEY (ID))");
      try {
        SchemaModel entities = new SchemaModel(List.of(new SchemaModel.Table("mx_case_item",
            List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false),
                new SchemaModel.Column("name", "varchar", true, 50, null, null, null, false)),
            new SchemaModel.PrimaryKey(List.of("id")), List.of(), List.of())));
        SchemaModel read = org.migrax.diff.DatabaseBaseline.read(connection, null, entities);
        List<String> tableChanges = new org.migrax.diff.DiffEngine().diff(read, entities)
            .stream().filter(op -> op instanceof org.migrax.ops.CreateTable
                || op instanceof org.migrax.ops.DropTable)
            .map(Object::toString).filter(op -> op.toLowerCase(java.util.Locale.ROOT)
                .contains("mx_case_item")).toList();
        assertEquals(List.of(), tableChanges, dialect.id());
      } finally {
        execute(connection, "DROP TABLE MX_CASE_ITEM");
      }
      if (dialect.id().equals("sqlserver")) {
        // A case-sensitive collation keeps CLIENT and client apart.
        execute(connection, "CREATE DATABASE mx_case_cs COLLATE Latin1_General_CS_AS");
        try {
          execute(connection, "USE mx_case_cs");
          assertFalse(dialect.schemaCatalog().caseInsensitiveNames(connection));
        } finally {
          execute(connection, "USE master");
          execute(connection, "DROP DATABASE mx_case_cs");
        }
      }
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void exerciseQuoteInIndexColumn(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      String id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
      if (!id.equals("postgresql") && !id.equals("yugabytedb")) {
        return;
      }
    }
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA quote_probe");
      statement.execute("CREATE TABLE quote_probe.t (id INT PRIMARY KEY, \"we\"\"ird\" INT)");
      statement.execute("CREATE INDEX ix_weird ON quote_probe.t (\"we\"\"ird\")");
      org.migrax.model.SchemaModel model =
          org.migrax.plugin.DatabaseSchemaReader.readAsIs(connection, "quote_probe");
      org.migrax.model.SchemaModel.Index weird = model.table("t").indexes().stream()
          .filter(index -> index.name().equals("ix_weird")).findFirst().orElseThrow();
      assertEquals(List.of("we\"ird"), weird.columns());
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      statement.execute("DROP INDEX quote_probe.ix_weird");
      statement.execute("SET search_path TO quote_probe");
      statement.execute(dialect.render(new org.migrax.ops.AddIndex("t", weird)));
    } finally {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("DROP SCHEMA IF EXISTS quote_probe CASCADE");
      }
    }
  }

  /**
   * PostgreSQL: a partitioned table is read as a table (the driver lists it as PARTITIONED
   * TABLE), its partitions are not (ThingsBoard's audit_log and its daily partitions), and
   * clean drops it with them. Also its comments, a foreign key that points at it and the
   * table-missing precondition.
   */
  private static void exercisePartitionedTables(Database database) throws Exception {
    String id;
    try (Connection connection = database.connect()) {
      id = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id();
      if (!id.equals("postgresql") && !id.equals("yugabytedb")) {
        return;
      }
    }
    // pg_partition_tree is PostgreSQL 12 and newer; YugabyteDB 2024.2 is PostgreSQL 11.
    boolean partitionTree = id.equals("postgresql");
    try {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA part_probe");
        statement.execute("CREATE TABLE part_probe.events (id BIGINT, created BIGINT, "
            + "note VARCHAR(50), PRIMARY KEY (id, created)) PARTITION BY RANGE (created)");
        statement.execute("CREATE TABLE part_probe.events_1 PARTITION OF part_probe.events "
            + "FOR VALUES FROM (0) TO (100)");
        statement.execute("CREATE TABLE part_probe.events_2 PARTITION OF part_probe.events "
            + "FOR VALUES FROM (100) TO (200)");
        if (partitionTree) {
          statement.execute("CREATE SCHEMA part_other");
          statement.execute("CREATE TABLE part_other.events_3 PARTITION OF part_probe.events "
              + "FOR VALUES FROM (200) TO (300)");
        }
        statement.execute("COMMENT ON TABLE part_probe.events IS 'All events'");
        statement.execute("COMMENT ON COLUMN part_probe.events.note IS 'Free text'");
        // YugabyteDB 2024.2 can't point a foreign key at a partitioned table yet.
        boolean keyToPartitioned = true;
        try {
          statement.execute("CREATE TABLE part_probe.plain (id INT PRIMARY KEY, event_id BIGINT, "
              + "event_created BIGINT, CONSTRAINT fk_plain_event FOREIGN KEY (event_id, "
              + "event_created) REFERENCES part_probe.events (id, created))");
        } catch (SQLException e) {
          if (!String.valueOf(e.getMessage()).contains("cannot reference partitioned table")) {
            throw e;
          }
          keyToPartitioned = false;
          statement.execute("CREATE TABLE part_probe.plain (id INT PRIMARY KEY, "
              + "event_id BIGINT, event_created BIGINT)");
        }
        org.migrax.model.SchemaModel model =
            org.migrax.plugin.DatabaseSchemaReader.read(connection, "part_probe", false);
        assertEquals(List.of("events", "plain"), model.tables().stream()
            .map(org.migrax.model.SchemaModel.Table::name).sorted().toList());
        org.migrax.model.SchemaModel.Table events = model.table("events");
        assertEquals(List.of("created", "id", "note"), events.columns().stream()
            .map(org.migrax.model.SchemaModel.Column::name).sorted().toList());
        assertEquals(List.of("id", "created"), events.primaryKey().columns());
        assertEquals("All events", events.comment());
        assertEquals("Free text", events.column("note").comment());
        // PostgreSQL keeps a copy of the key for each partition it points at.
        List<org.migrax.model.SchemaModel.ForeignKey> expectedKeys = !keyToPartitioned
            ? List.of() : List.of(new org.migrax.model.SchemaModel.ForeignKey("fk_plain_event",
                List.of("event_id", "event_created"), "events", List.of("id", "created"), null,
                null));
        assertEquals(expectedKeys, model.table("plain").foreignKeys().stream().map(key ->
            new org.migrax.model.SchemaModel.ForeignKey(key.name(), key.columns(),
                key.referencedTable(), key.referencedColumns(), null, null)).toList());
        // A guarded migration sees the partitioned table: its CREATE TABLE is skipped.
        connection.setSchema("part_probe");
        new org.migrax.runner.MigrationRunner().migrateAll(connection, List.of(
            org.migrax.runner.Migration.ofSql("0001_events.sql",
                "-- migrax:require table-missing part_probe.events else skip\n"
                    + "CREATE TABLE part_probe.events (id INT);")),
            org.migrax.runner.MigrationRunner.Options.defaults());
        // objectNames lists Migrax's own tables too, made by the migration above.
        assertEquals(List.of("events", "plain"), org.migrax.plugin.DatabaseSchemaReader
            .objectNames(connection, "part_probe", "TABLE").stream()
            .filter(name -> !name.startsWith("migrax_")).sorted().toList());
      }
      if (partitionTree) {
        // clean drops events_3 with its table: the dry run says so, though it is elsewhere.
        try (Connection connection = database.connect()) {
          assertEquals(java.util.Map.of("part_other.events_3", "events"),
              org.migrax.plugin.DatabaseSchemaReader.partitionsElsewhere(connection,
                  "part_probe"));
        }
        String dryRun = cleanOutput(database, "part_probe", "--dry-run");
        assertTrue(dryRun.contains("partition part_other.events_3 (of events, in another "
            + "schema)"), dryRun);
        String json = cleanOutput(database, "part_probe", "--dry-run", "--json");
        assertTrue(json.contains("\"partitionsInOtherSchemas\":[\"part_other.events_3\"]"), json);
      }
      assertEquals(0, cleanSchema(database, "part_probe"));
      if (partitionTree) {
        try (Connection connection = database.connect();
             Statement statement = connection.createStatement();
             java.sql.ResultSet gone = statement.executeQuery(
                 "SELECT to_regclass('part_other.events_3') IS NULL")) {
          assertTrue(gone.next() && gone.getBoolean(1), "the partition went with its table");
        }
      }
      try (Connection connection = database.connect()) {
        assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
            "part_probe", "TABLE"));
      }
    } finally {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("DROP SCHEMA IF EXISTS part_probe CASCADE");
        statement.execute("DROP SCHEMA IF EXISTS part_other CASCADE");
      }
    }
  }

  private static void assertExtensionObjectsHidden(Connection connection, List<String> tables)
      throws SQLException {
    assertEquals(tables, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
        "ext_probe", "TABLE"));
    assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
        "ext_probe", "VIEW"));
    assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.sequencesIn(connection,
        "ext_probe"));
  }

  private static int cleanSchema(Database database, String schema) throws Exception {
    return clean(database, "--schema", schema);
  }

  /** What clean prints for one schema, with the given flags (--dry-run, --json). */
  private static String cleanOutput(Database database, String schema, String... flags)
      throws Exception {
    List<String> args = new java.util.ArrayList<>(List.of("clean", "--schema", schema, "--url",
        database.url(), "--user", database.user(), "--password", database.password(), "--dir",
        Files.createTempDirectory("migrax-clean-it").toString(), "--no-build"));
    args.addAll(List.of(flags));
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    org.migrax.cli.Main.run(args.toArray(String[]::new), new java.io.PrintStream(out, true),
        new java.io.PrintStream(out, true));
    return out.toString(java.nio.charset.StandardCharsets.UTF_8);
  }

  private static int clean(Database database, String option, String schema) throws Exception {
    Path project = Files.createTempDirectory("migrax-clean-schema-it");
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    return org.migrax.cli.Main.run(new String[] {"clean", "--yes", option, schema, "--url",
        database.url(), "--user", database.user(), "--password", database.password(), "--dir",
        project.toString(), "--no-build"}, new java.io.PrintStream(out, true),
        new java.io.PrintStream(out, true));
  }

  /**
   * --schemas: the same migrations in two schemas, each with its own history, through migrate,
   * status, rollback, migrate --sql and clean. SQL Server can't switch schemas, so there the
   * generated migration names them with ${migrax.schema}; PostgreSQL switches the search path.
   * The default schema stays untouched.
   */
  private static void exerciseSchemas(Database database) throws Exception {
    org.migrax.dialect.Dialect dialect;
    try (Connection connection = database.connect()) {
      dialect = org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
    }
    boolean sqlServer = dialect instanceof org.migrax.dialect.SqlServerDialect;
    if (!sqlServer && !"postgresql".equals(dialect.id())) {
      return;
    }
    List<String> tenants = List.of("tenant_a", "tenant_b");
    List<String> defaultSchema;
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      for (String tenant : tenants) {
        statement.execute("CREATE SCHEMA " + tenant);
      }
      defaultSchema = org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, null,
          "TABLE");
    }
    Path project = Files.createTempDirectory("migrax-schemas-it");
    Path migrations = project.resolve("migrations");
    Files.createDirectories(migrations.resolve("rollback"));
    org.migrax.dialect.Dialect generating = sqlServer
        ? ((org.migrax.dialect.SqlServerDialect) dialect).inSchema("${migrax.schema}")
        : dialect;
    Files.writeString(migrations.resolve("0001_entities.sql"), HibernateValidationTest.generate(
        org.migrax.model.NamingStrategy.SPRING, generating,
        org.migrax.model.ModelExtractor.Mode.ANNOTATIONS));
    Files.writeString(migrations.resolve("0002_notes.sql"), """
        CREATE TABLE ${migrax.schema}.note (id INT PRIMARY KEY, body VARCHAR(100));
        INSERT INTO ${migrax.schema}.note (id, body) VALUES (1, 'in ${migrax.schema}');
        """);
    Files.writeString(migrations.resolve("rollback/0002_notes.sql"),
        "DROP TABLE ${migrax.schema}.note;\n");
    java.util.function.Function<String[], String> cli = args -> {
      List<String> all = new java.util.ArrayList<>(List.of(args));
      all.addAll(List.of("--schemas", String.join(",", tenants), "--url", database.url(),
          "--user", database.user(), "--password", database.password(), "--dir",
          project.toString(), "--no-build"));
      if (!args[0].equals("clean")) {
        all.addAll(List.of("--locations", migrations.toString()));
      }
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
      int code = org.migrax.cli.Main.run(all.toArray(String[]::new),
          new java.io.PrintStream(out, true), new java.io.PrintStream(err, true));
      assertEquals(0, code, all + "\n" + out + "\n" + err);
      return out.toString();
    };

    cli.apply(new String[] {"migrate"});
    assertSchemas(database, tenants, 2, true);
    String status = cli.apply(new String[] {"status"});
    org.junit.jupiter.api.Assertions.assertFalse(status.toLowerCase(java.util.Locale.ROOT)
        .contains("pending"), status);

    cli.apply(new String[] {"rollback", "--yes"});
    assertSchemas(database, tenants, 1, false);

    // The script a DBA would run: one part per schema, the history in each.
    String script = cli.apply(new String[] {"migrate", "--sql"});
    for (String tenant : tenants) {
      org.junit.jupiter.api.Assertions.assertTrue(script.contains(sqlServer
          ? "INSERT INTO [" + tenant + "].migrax_history" : "SET search_path TO " + tenant),
          script);
    }
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      for (String sql : org.migrax.runner.SqlScript.split(script, false)) {
        statement.execute(sql);
      }
    }
    assertSchemas(database, tenants, 2, true);

    // generate --keep-data in a schema: backups, restores and renames name it on SQL Server.
    try (Connection connection = database.connect()) {
      // The scenario brings its own migrations; the history of the ones above would be missing.
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("DELETE FROM tenant_b.migrax_history");
      }
      org.migrax.cli.KeepDataScenario.run(connection, generating, "tenant_b");
    }

    cli.apply(new String[] {"clean", "--yes"});
    try (Connection connection = database.connect()) {
      for (String tenant : tenants) {
        assertEquals(List.of(), org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
            tenant, "TABLE"), tenant + " after clean");
      }
      assertEquals(defaultSchema, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
          null, "TABLE"), "default schema after clean");
      try (Statement statement = connection.createStatement()) {
        for (String tenant : tenants) {
          statement.execute("DROP SCHEMA " + tenant);
        }
      }
    }
  }

  /** Each schema has its history, its own note (or none), and the default schema has none. */
  private static void assertSchemas(Database database, List<String> tenants, int applied,
                                    boolean notes) throws Exception {
    try (Connection connection = database.connect();
         Statement statement = connection.createStatement()) {
      for (String tenant : tenants) {
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + tenant
            + ".migrax_history")) {
          rows.next();
          assertEquals(applied, rows.getInt(1), tenant + " history");
        }
        if (notes) {
          try (var rows = statement.executeQuery("SELECT body FROM " + tenant + ".note")) {
            rows.next();
            assertEquals("in " + tenant, rows.getString(1));
          }
        }
        assertEquals(notes, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection,
            tenant, "TABLE").stream().anyMatch("note"::equalsIgnoreCase), tenant + " note");
      }
      assertEquals(false, org.migrax.plugin.DatabaseSchemaReader.objectNames(connection, null,
          "TABLE").stream().anyMatch("note"::equalsIgnoreCase), "note in the default schema");
    }
  }

  /**
   * A migration that waits for a table another session has locked stops after the table lock
   * timeout instead of holding up every query on that table, is not recorded as failed, and
   * runs once the table is free. Migrations outside a transaction keep the connection's own
   * timeout, and the connection gets its own value back after every run.
   */
  private static void exerciseTableLockTimeout(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      if (!org.migrax.dialect.Dialects.forConnection(connection).orElseThrow().id()
          .equals("postgresql")) {
        return;
      }
    }
    Path migrations = Files.createTempDirectory("migrax-table-lock");
    Path free = migrations.resolve("V1__free_table.sql");
    Files.writeString(free, "ALTER TABLE free_probe ADD COLUMN note VARCHAR(20);");
    Path busy = migrations.resolve("V2__busy_table.sql");
    Files.writeString(busy, "ALTER TABLE busy_probe ADD COLUMN note VARCHAR(20);");
    Path own = migrations.resolve("V3__own_timeout.sql");
    Files.writeString(own, "SET lock_timeout = '3s';\n"
        + "ALTER TABLE busy_probe ADD COLUMN tag VARCHAR(20);");
    Path index = migrations.resolve("V4__index.sql");
    Files.writeString(index, "-- migrax:no-transaction\n"
        + "CREATE INDEX CONCURRENTLY busy_note ON busy_probe (note);");
    try (Connection holder = database.connect(); Connection migrator = database.connect()) {
      try (Statement statement = holder.createStatement()) {
        statement.execute("CREATE SCHEMA lock_probe");
        statement.execute("CREATE TABLE lock_probe.busy_probe (id INT PRIMARY KEY)");
        statement.execute("CREATE TABLE lock_probe.free_probe (id INT PRIMARY KEY)");
      }
      holder.setSchema("lock_probe");
      migrator.setSchema("lock_probe");
      // The value an application's pool gave the connection.
      try (Statement statement = migrator.createStatement()) {
        statement.execute("SET lock_timeout = '7s'");
      }
      MigrationRunner runner = new MigrationRunner()
          .withTableLockTimeout(java.time.Duration.ofMillis(500));

      // A long-running read holds the lock that every ALTER TABLE waits for. V1 is committed
      // with the limit set, then V2 stops.
      holder.setAutoCommit(false);
      try (Statement statement = holder.createStatement()) {
        statement.execute("LOCK TABLE busy_probe IN ACCESS SHARE MODE");
      }
      long start = System.nanoTime();
      SQLException error = assertThrows(SQLException.class,
          () -> runner.migrate(migrator, List.of(free, busy)));
      assertTrue(System.nanoTime() - start < 20_000_000_000L, "it waited for the table");
      assertTrue(error.getMessage().contains("(table lock timeout 500ms)")
          && error.getMessage().contains("Nothing was changed"), error.getMessage());
      assertEquals("7s", lockTimeout(migrator));
      holder.rollback();

      // Not recorded as failed, so it runs again without repair; V3's own value doesn't stay.
      assertEquals(2, runner.migrate(migrator, List.of(free, busy, own)));
      assertEquals("7s", lockTimeout(migrator));
      try (Statement statement = migrator.createStatement()) {
        statement.execute("SELECT note, tag FROM busy_probe");
      }

      // CREATE INDEX CONCURRENTLY waits for writes in progress, longer than the limit here: it
      // runs outside a transaction, so the limit doesn't apply.
      try (Statement statement = holder.createStatement()) {
        statement.execute("INSERT INTO busy_probe (id) VALUES (1)");
      }
      Thread committer = new Thread(() -> {
        try {
          Thread.sleep(1500);
          holder.commit();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
      start = System.nanoTime();
      committer.start();
      assertEquals(1, runner.migrate(migrator, List.of(free, busy, own, index)));
      committer.join();
      assertTrue(System.nanoTime() - start > 1_000_000_000L, "the index didn't wait");
      assertEquals("7s", lockTimeout(migrator));

      // rollback stops the same way and keeps the migration applied.
      Migration undo = Migration.ofSql("U3__own_timeout.sql",
          "ALTER TABLE busy_probe DROP COLUMN tag;");
      String version = Migration.load(own).version();
      try (Statement statement = holder.createStatement()) {
        statement.execute("LOCK TABLE busy_probe IN ACCESS SHARE MODE");
      }
      error = assertThrows(SQLException.class,
          () -> runner.rollback(migrator, version, undo, MigrationRunner.Options.defaults()));
      assertTrue(error.getMessage().startsWith("Rolling back '" + version + "' stopped waiting")
          && error.getMessage().contains("run 'rollback' again"), error.getMessage());
      assertEquals("7s", lockTimeout(migrator));
      holder.rollback();
      runner.rollback(migrator, version, undo, MigrationRunner.Options.defaults());
      assertEquals("7s", lockTimeout(migrator));

      // A migration with a COMMIT of its own has the statements before it committed when the
      // wait runs out: it is recorded as failed, not run again as if nothing had changed. The
      // COMMIT comes from a placeholder, so only the statements as sent show it.
      Path committing = migrations.resolve("V5__own_commit.sql");
      Files.writeString(committing, "INSERT INTO busy_probe (id) VALUES (100);\n${endtx};\n"
          + "ALTER TABLE busy_probe ADD COLUMN extra INT;");
      MigrationRunner.Options withCommit =
          new MigrationRunner.Options(false, java.util.Map.of("endtx", "COMMIT"));
      // The rollback above removed V3: apply it again so only V5 is left to wait.
      assertEquals(1, runner.migrate(migrator, List.of(free, busy, own, index)), "V3 again");
      try (Statement statement = holder.createStatement()) {
        statement.execute("LOCK TABLE busy_probe IN ACCESS SHARE MODE");
      }
      error = assertThrows(SQLException.class, () -> runner.migrateAll(migrator,
          Migration.load(List.of(free, busy, own, index, committing)), withCommit));
      assertTrue(error.getMessage().startsWith(
              "Migration 'V5__own_commit.sql' failed and was not recorded as applied"),
          error.getMessage());
      assertFalse(error.getMessage().contains("Nothing was changed"), error.getMessage());
      holder.rollback();
      Exception again = assertThrows(Exception.class, () -> runner.migrateAll(migrator,
          Migration.load(List.of(free, busy, own, index, committing)), withCommit),
          "a failed migration waits for repair");
      assertTrue(again.getMessage().contains("V5__own_commit"), again.getMessage());
      try (Statement statement = migrator.createStatement();
           java.sql.ResultSet rows = statement.executeQuery(
               "SELECT COUNT(*) FROM busy_probe WHERE id = 100")) {
        rows.next();
        assertEquals(1, rows.getInt(1), "the committed row was not inserted twice");
      }
    } finally {
      try (Connection connection = database.connect();
           Statement statement = connection.createStatement()) {
        statement.execute("DROP SCHEMA IF EXISTS lock_probe CASCADE");
      }
    }
  }

  private static String lockTimeout(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
         java.sql.ResultSet result = statement.executeQuery("SHOW lock_timeout")) {
      result.next();
      return result.getString(1);
    }
  }

  private static void exerciseCockroachTypeChange(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      if (!dialect.id().equals("cockroachdb")) {
        return;
      }
      try (Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE type_probe (id INT8 PRIMARY KEY, n INT8, s VARCHAR(20))");
        statement.execute("INSERT INTO type_probe VALUES (1, 5, 'abc')");
      }
      var n = new org.migrax.model.SchemaModel.Column("n", "bigint", true, null, null, null,
          null, false, false, null, "bigint");
      var s = new org.migrax.model.SchemaModel.Column("s", "varchar", true, 20, null, null,
          null, false, false, null, "varchar");
      List<org.migrax.ops.Operation> operations = dialect.prepare(List.of(
          new org.migrax.ops.AlterColumn("type_probe", n, new org.migrax.model.SchemaModel.Column(
              "n", "integer", true, null, null, null, null, false, false, null, "integer")),
          new org.migrax.ops.AlterColumn("type_probe", s, new org.migrax.model.SchemaModel.Column(
              "s", "varchar", true, 10, null, null, null, false, false, null, "varchar"))),
          org.migrax.model.SchemaModel.empty(), org.migrax.model.SchemaModel.empty());
      String sql = operations.stream().map(o -> dialect.render(o) + ";\n")
          .collect(java.util.stream.Collectors.joining());
      Path folder = Files.createTempDirectory("migrax-cockroach-types");
      Path file = folder.resolve("0001_narrow.sql");
      Files.writeString(file, sql);
      for (String table : List.of("migrax_history", "migrax_failures")) {
        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate("DELETE FROM " + table);
        } catch (SQLException absent) {
          // Created by the migration below.
        }
      }
      try {
        new MigrationRunner().migrate(connection, List.of(file));
      } catch (Exception e) {
        throw new AssertionError("cockroachdb failed:\n" + sql, e);
      }
      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery("SELECT column_name, data_type, "
               + "character_maximum_length FROM information_schema.columns WHERE table_name = "
               + "'type_probe' AND column_name IN ('n', 's') ORDER BY column_name")) {
        rows.next();
        assertEquals("integer", rows.getString(2), sql);
        rows.next();
        assertEquals(10, rows.getInt(3), sql);
      }
      try (Statement statement = connection.createStatement();
           var rows = statement.executeQuery("SELECT n, s FROM type_probe")) {
        rows.next();
        assertEquals(5, rows.getInt(1));
        assertEquals("abc", rows.getString(2));
        statement.execute("DROP TABLE type_probe");
      }
    }
  }

  /** generate --keep-data: migrate, roll back, and every row and value is back. */
  private static void exerciseKeepData(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      for (String table : List.of("migrax_history", "migrax_failures")) {
        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate("DELETE FROM " + table);
        } catch (SQLException absent) {
          // Created by the first migration of the scenario.
        }
      }
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
      org.migrax.cli.KeepDataScenario.run(connection,
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow());
    }
  }

  /** migrax.schema-file: read twice alike, generated migration round-trips, no baseline changes. */
  private static void exerciseSchemaFile(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.cli.SchemaFileScenario.run(connection,
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow());
    }
  }

  /** generate --zero-downtime: both application versions between expand and contract. */
  private static void exerciseZeroDowntime(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      // Vitess (PlanetScale) can't create the triggers that keep old and new columns in sync.
      if (connection.getMetaData().getDatabaseProductVersion().contains("Vitess")) {
        return;
      }
      org.migrax.cli.ZeroDowntimeScenario.run(connection,
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow());
    }
  }

  /** Column, table and key renames, step by step and rolled back: rows and keys survive. */
  private static void exerciseRenames(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.cli.RenameScenario.run(connection,
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow());
    }
  }

  private static int count(Statement statement, String sql) throws Exception {
    try (java.sql.ResultSet rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private static java.math.BigDecimal sum(Statement statement) throws Exception {
    try (java.sql.ResultSet rows = statement.executeQuery("SELECT SUM(amount) FROM sn_payment")) {
      rows.next();
      return rows.getBigDecimal(1).stripTrailingZeros();
    }
  }

  /**
   * Oracle: a NUMBER made smaller with rows in it. A value with too many digits or decimals,
   * or an index made by hand, stops the migration before the column is changed; a run that
   * stopped half way is finished by the next one; and while a second session goes on writing,
   * every value is kept. Also proves what the move relies on: CREATE TRIGGER doesn't wait for
   * the transactions already writing to the table, and the SHARE lock after it does.
   */
  private static void exerciseOracleSmallerNumber(Database database) throws Exception {
    try (Connection connection = database.connect()) {
      org.migrax.dialect.Dialect dialect =
          org.migrax.dialect.Dialects.forConnection(connection).orElseThrow();
      if (!"oracle".equals(dialect.id())) {
        return;
      }
      var wide = new org.migrax.model.SchemaModel.Column("amount", "decimal", false, null, 14,
          3, null, false, false, null, "decimal", "Paid, in euros");
      var small = new org.migrax.model.SchemaModel.Column("amount", "decimal", false, null, 12,
          2, null, false, false, null, "decimal", "Paid, in euros");
      var id = new org.migrax.model.SchemaModel.Column("id", "bigint", false, null, null, null,
          null, false);
      var before = new org.migrax.model.SchemaModel(List.of(new org.migrax.model.SchemaModel.Table(
          "sn_payment", List.of(id, wide), null, List.of(), List.of())));
      var after = new org.migrax.model.SchemaModel(List.of(new org.migrax.model.SchemaModel.Table(
          "sn_payment", List.of(id, small), null, List.of(), List.of())));
      try (Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE sn_payment (id NUMBER(19) NOT NULL, "
            + "amount NUMBER(14,3) NOT NULL)");
        statement.execute("INSERT INTO sn_payment VALUES (1, 120.5)");
        statement.execute("INSERT INTO sn_payment VALUES (2, 1.234)");
        statement.execute("INSERT INTO sn_payment VALUES (3, 12345678901.5)");
      }
      // What the move relies on, with a transaction that inserted a row and hasn't committed:
      // CREATE TRIGGER doesn't wait for it, so that row could escape the trigger and the copy;
      // LOCK TABLE ... IN SHARE MODE does wait (here it gives up after a second).
      try (Connection other = database.connect();
           Statement writing = other.createStatement();
           Statement statement = connection.createStatement()) {
        other.setAutoCommit(false);
        writing.execute("INSERT INTO sn_payment VALUES (4, 4.5)");
        statement.execute("CREATE TRIGGER sn_payment_probe BEFORE INSERT ON "
            + "sn_payment FOR EACH ROW\nBEGIN\n  NULL;\nEND;");
        java.sql.SQLException waited = assertThrows(java.sql.SQLException.class,
            () -> statement.execute("LOCK TABLE sn_payment IN SHARE MODE WAIT 1"));
        assertTrue(waited.getErrorCode() == 54 || waited.getErrorCode() == 30006,
            waited.getMessage());
        other.rollback();
        statement.execute("DROP TRIGGER sn_payment_probe");
      }
      Path migrations = Files.createTempDirectory("migrax-oracle-number");
      Path file = migrations.resolve("0091_smaller.sql");
      Files.writeString(file, org.migrax.cli.MigrationSqlAccess.render(dialect,
          new org.migrax.diff.DiffEngine().diff(before, after), before, after));
      MigrationRunner runner = new MigrationRunner();
      Exception refused = assertThrows(Exception.class,
          () -> runner.migrate(connection, List.of(file)));
      String message = String.valueOf(refused.getMessage()) + " "
          + String.valueOf(refused.getCause());
      assertTrue(message.contains("do not fit NUMBER(12,2); the column was not changed"),
          message);
      try (Statement statement = connection.createStatement();
           java.sql.ResultSet rows = statement.executeQuery(
               "SELECT COUNT(*), SUM(amount) FROM sn_payment")) {
        rows.next();
        assertEquals(3, rows.getInt(1));
        assertEquals(0, new java.math.BigDecimal("12345679023.234").compareTo(
            rows.getBigDecimal(2)), "values unchanged");
      }
      // Nothing changed: no new column, and the migration can run again.
      try (Statement statement = connection.createStatement()) {
        statement.execute("DELETE FROM migrax_history WHERE version = '0091_smaller.sql'");
        statement.execute("DELETE FROM migrax_failures");
        statement.execute("DELETE FROM sn_payment WHERE id IN (2, 3)");
        // As a run that stopped after adding the new column leaves it: the next run drops it.
        statement.execute("ALTER TABLE sn_payment ADD (migrax_tmp_" + String.format(
            java.util.Locale.ROOT, "%08x", "sn_payment.amount".hashCode()) + " NUMBER(12,2))");
        // An index Migrax doesn't know about would go with the old column: it stops the run.
        statement.execute("CREATE INDEX sn_payment_amount_ix ON sn_payment (amount)");
      }
      Exception indexed = assertThrows(Exception.class,
          () -> runner.migrate(connection, List.of(file)));
      String why = String.valueOf(indexed.getMessage()) + " " + indexed.getCause();
      assertTrue(why.contains("has an index, constraint or column grant"), why);
      try (Statement statement = connection.createStatement()) {
        assertEquals(1, count(statement, "SELECT COUNT(*) FROM user_indexes "
            + "WHERE index_name = 'SN_PAYMENT_AMOUNT_IX'"), "the index is kept");
        assertEquals(0, count(statement, "SELECT COUNT(*) FROM user_tab_columns WHERE "
            + "table_name = 'SN_PAYMENT' AND column_name LIKE 'MIGRAX_TMP%'"), "leftover gone");
        statement.execute("DROP INDEX sn_payment_amount_ix");
        statement.execute("DELETE FROM migrax_history WHERE version = '0091_smaller.sql'");
        statement.execute("DELETE FROM migrax_failures");
        // Enough rows that the copy takes a while, and a second session writing all along:
        // no insert or update that succeeded may be lost.
        statement.execute("INSERT INTO sn_payment SELECT 10000000 + LEVEL, LEVEL / 4 FROM dual "
            + "CONNECT BY LEVEL <= 200000");
      }
      java.util.concurrent.ConcurrentHashMap<Long, java.math.BigDecimal> written =
          new java.util.concurrent.ConcurrentHashMap<>();
      java.util.concurrent.atomic.AtomicBoolean migrating =
          new java.util.concurrent.atomic.AtomicBoolean(true);
      java.util.concurrent.atomic.AtomicInteger during =
          new java.util.concurrent.atomic.AtomicInteger();
      Thread writer = new Thread(() -> {
        try (Connection other = database.connect();
             java.sql.PreparedStatement insert = other.prepareStatement(
                 "INSERT INTO sn_payment (id, amount) VALUES (?, ?)");
             java.sql.PreparedStatement update = other.prepareStatement(
                 "UPDATE sn_payment SET amount = ? WHERE id = 1")) {
          other.setAutoCommit(true);
          for (long next = 100; migrating.get(); next++) {
            java.math.BigDecimal value = java.math.BigDecimal.valueOf(next, 2);
            try {
              insert.setLong(1, next);
              insert.setBigDecimal(2, value);
              insert.executeUpdate();
              written.put(next, value);
              update.setBigDecimal(1, value);
              update.executeUpdate();
              written.put(1L, value);
              during.incrementAndGet();
            } catch (java.sql.SQLException e) {
              // Refused while the old column is dropped: the writer notices, nothing is lost.
            }
          }
        } catch (java.sql.SQLException e) {
          throw new IllegalStateException(e);
        }
      });
      writer.start();
      try {
        runner.migrate(connection, List.of(file));
      } finally {
        migrating.set(false);
        writer.join();
      }
      assertTrue(during.get() > 0, "the writer wrote while the column was moved");
      try (Statement statement = connection.createStatement()) {
        assertEquals(200001 + written.size() - 1, count(statement,
            "SELECT COUNT(*) FROM sn_payment"));
        assertEquals(0, count(statement, "SELECT COUNT(*) FROM sn_payment "
            + "WHERE id > 10000000 AND amount <> (id - 10000000) / 4"), "copied rows");
        assertEquals(0, count(statement, "SELECT COUNT(*) FROM user_triggers "
            + "WHERE trigger_name LIKE 'MIGRAX_TMP%'"), "the trigger is gone");
      }
      for (var entry : written.entrySet()) {
        try (java.sql.PreparedStatement select = connection.prepareStatement(
            "SELECT amount FROM sn_payment WHERE id = ?")) {
          select.setLong(1, entry.getKey());
          try (java.sql.ResultSet rows = select.executeQuery()) {
            assertTrue(rows.next(), "row " + entry.getKey());
            assertEquals(0, entry.getValue().compareTo(rows.getBigDecimal(1)),
                "row " + entry.getKey());
          }
        }
      }
      // As a run that stopped right after dropping the old column leaves it: the values only
      // in the new column, and its trigger, now broken, refusing every write. The next run
      // drops the trigger, gives the new column the name and finishes.
      String copy = "migrax_tmp_" + String.format(java.util.Locale.ROOT, "%08x",
          "sn_payment.amount".hashCode());
      String total;
      try (Statement statement = connection.createStatement()) {
        total = String.valueOf(count(statement, "SELECT COUNT(*) FROM sn_payment")) + "/"
            + sum(statement);
        statement.execute("ALTER TABLE sn_payment ADD (" + copy + " NUMBER(12,2))");
        statement.execute("UPDATE sn_payment SET " + copy + " = amount");
        statement.execute("CREATE TRIGGER " + copy + "_t BEFORE INSERT OR UPDATE ON sn_payment "
            + "FOR EACH ROW\nBEGIN\n  :NEW." + copy + " := :NEW.amount;\nEND;");
        statement.execute("ALTER TABLE sn_payment DROP COLUMN amount");
        assertThrows(java.sql.SQLException.class,
            () -> statement.execute("INSERT INTO sn_payment (id) VALUES (5)"),
            "the broken trigger refuses writes");
        statement.execute("DELETE FROM migrax_history WHERE version = '0091_smaller.sql'");
      }
      runner.migrate(connection, List.of(file));
      try (Statement statement = connection.createStatement()) {
        assertEquals(total, count(statement, "SELECT COUNT(*) FROM sn_payment") + "/"
            + sum(statement), "rows and values after the finished run");
        assertEquals(0, count(statement, "SELECT COUNT(*) FROM user_triggers "
            + "WHERE trigger_name LIKE 'MIGRAX_TMP%'"), "the trigger is gone");
        assertEquals(0, count(statement, "SELECT COUNT(*) FROM user_tab_columns WHERE "
            + "table_name = 'SN_PAYMENT' AND column_name LIKE 'MIGRAX_TMP%'"), "no new column");
      }
      var table = org.migrax.plugin.DatabaseSchemaReader.read(connection, null).tables()
          .stream().filter(t -> t.name().equalsIgnoreCase("sn_payment")).findFirst()
          .orElseThrow();
      var amount = table.columns().stream().filter(c -> c.name().equalsIgnoreCase("amount"))
          .findFirst().orElseThrow();
      assertEquals(12, amount.precision());
      assertEquals(2, amount.scale());
      assertFalse(amount.nullable());
      assertEquals("Paid, in euros", amount.comment());
      try (Statement statement = connection.createStatement()) {
        statement.execute("DROP TABLE sn_payment");
        statement.execute("DELETE FROM migrax_history WHERE version = '0091_smaller.sql'");
      }
    }
  }
}
