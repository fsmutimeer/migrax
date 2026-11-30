package org.migrax.dialect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * The facts each dialect states about its database. The expected values are the lists the code
 * outside the dialect package used before it asked the dialect, so a dialect that changes one
 * changes behavior on purpose.
 */
class DialectCapabilitiesTest {

  @Test
  void postgresSetsLockTimeoutAndKnowsItsFailure() {
    TableLockTimeoutSql postgres = Dialects.byName("postgresql").tableLockTimeout().orElseThrow();
    assertEquals("SHOW lock_timeout", postgres.read());
    assertEquals("SET lock_timeout = '5000ms'", postgres.set(java.time.Duration.ofSeconds(5)));
    assertEquals("SET lock_timeout = '1ms'", postgres.set(java.time.Duration.ofNanos(10)));
    // PostgreSQL refuses more than 2147483647 ms.
    assertEquals("SET lock_timeout = '2147483647ms'",
        postgres.set(java.time.Duration.ofHours(800)));
    assertEquals("SET lock_timeout = '7s'", postgres.restore("7s"));
    assertEquals("SET lock_timeout = 'a''b'", postgres.restore("a'b"));
    java.sql.SQLException timeout = new java.sql.SQLException(
        "canceling statement due to lock timeout", "55P03");
    assertTrue(postgres.isTimeout(timeout));
    assertTrue(postgres.isTimeout(new java.sql.SQLException("wrapped", timeout)));
    assertFalse(postgres.isTimeout(new java.sql.SQLException("syntax error", "42601")));
  }

  @Test
  void factsPerDatabase() {
    assertDialects("backslashEscapes", Dialect::backslashEscapes, "mysql", "mariadb", "tidb");
    assertDialects("partitionedTableType", d -> List.of(d.schemaCatalog().tableTypes())
        .contains("PARTITIONED TABLE"), "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("dumpsHavePsqlCommands", Dialect::dumpsHavePsqlCommands,
        "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("keepsComments", d -> !d.keepsComments(), "sqlite", "derby");
    assertDialects("hasSchemas", d -> !d.hasSchemas(), "sqlite");
    assertDialects("switchesSchemas", d -> !d.switchesSchemas(), "sqlserver");
    assertDialects("urlReachesOtherDatabases", Dialect::urlReachesOtherDatabases,
        "postgresql", "cockroachdb", "yugabytedb", "mysql", "mariadb", "tidb");
    assertDialects("hibernateSequencesAreTables", Dialect::hibernateSequencesAreTables,
        "mysql", "tidb", "sqlite");
    assertDialects("hibernateValidationWorks", d -> !d.hibernateValidationWorks(), "sqlite");
    assertDialects("migrationLockLimit", d -> d.migrationLockLimit().isPresent(), "h2");
    assertDialects("tableLockTimeout", d -> d.tableLockTimeout().isPresent(), "postgresql");
    assertDialects("caseSensitiveTableNames", Dialect::caseSensitiveTableNames,
        "mysql", "mariadb", "tidb");
    assertDialects("largeObjectTypesFromOrm", Dialect::largeObjectTypesFromOrm,
        "mysql", "mariadb", "tidb", "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("plainBytesType", d -> d.plainBytesType().equals(Optional.of("bytea")),
        "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("plainBytesType present", d -> d.plainBytesType().isPresent(),
        "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("micronautDataSequenceIds", Dialect::micronautDataSequenceIds, "oracle");
    assertDialects("micronautDataTextUuids", Dialect::micronautDataTextUuids,
        "mysql", "mariadb", "tidb", "oracle");
    // The PostgreSQL and MySQL drivers report PostgreSQL and MySQL for the databases that
    // speak their protocol, so those got the same size query. (A driver that reports its own
    // name, such as TiDB, got no estimate before and now gets its family's.)
    assertDialects("tableSizeQuery", d -> d.tableSizeQuery().isPresent(),
        "postgresql", "cockroachdb", "yugabytedb", "mysql", "mariadb", "tidb", "sqlserver",
        "oracle");
    assertDialects("countsRowsForTableSize", Dialect::countsRowsForTableSize, "h2", "sqlite");
    assertDialects("dropsForeignKeys", d -> !d.dropsForeignKeys(), "sqlite");
    assertDialects("schemasAreDatabases", Dialect::schemasAreDatabases,
        "mysql", "mariadb", "tidb");
    assertDialects("rendersOnline", Dialect::rendersOnline,
        "postgresql", "cockroachdb", "yugabytedb");
    assertDialects("buildsIndexesWithoutBlocking", Dialect::buildsIndexesWithoutBlocking,
        "yugabytedb");
    assertDialects("keepDataRestoreNote", d -> d.keepDataRestoreNote().isPresent(),
        "cockroachdb", "yugabytedb");
    assertDialects("lintsLockingDdl", Dialect::lintsLockingDdl, "postgresql");
    assertDialects("changesTypesThroughNewColumn", Dialect::changesTypesThroughNewColumn,
        "oracle");
    assertDialects("changesTypesWithAlterColumn", Dialect::changesTypesWithAlterColumn,
        "sqlserver");
    assertDialects("hasOnlineIndexOption", Dialect::hasOnlineIndexOption, "sqlserver", "oracle");
    assertDialects("historyTimestampType",
        d -> d.historyTimestampType().equals("DATETIME2"), "sqlserver");
    assertDialects("historyTimestampType other",
        d -> !d.historyTimestampType().matches("TIMESTAMP|DATETIME2"));
    assertDialects("currentTimestamp", d -> !d.currentTimestamp().equals("CURRENT_TIMESTAMP"),
        "sqlserver", "oracle");
    assertDialects("scriptTool transactions", d -> !d.scriptTool().transactions(),
        "mysql", "mariadb", "tidb", "oracle");
    assertDialects("scriptTool generic", d -> d.scriptTool() == ScriptTool.GENERIC,
        "hsqldb", "derby");
    assertDialects("largeObjectsAreOids", Dialect::largeObjectsAreOids,
        "postgresql", "yugabytedb");
    assertDialects("integersShareOneSize", Dialect::integersShareOneSize, "sqlite");
    assertDialects("scratch", d -> d.scratch() != null, Dialects.NAMES.toArray(String[]::new));
    assertDialects("scratch version images", d -> d.scratch().hasVersionImages(),
        "postgresql", "mysql", "mariadb");
  }

  /** The settings {@code verify}'s scratch databases had before the dialects stated them. */
  @Test
  void scratchSetupsPerDatabase() {
    assertScratch("sqlite", "FILE null 0 jdbc:sqlite:{file}   0 [] []");
    assertScratch("h2", "MEMORY null 0 jdbc:h2:mem:{name};DB_CLOSE_DELAY=-1 sa  0 [] []");
    assertScratch("derby", "MEMORY null 0 jdbc:derby:memory:{name};create=true   0 [] []");
    assertScratch("hsqldb", "MEMORY null 0 jdbc:hsqldb:mem:{name} SA  0 [] []");
    assertScratch("postgresql", "CONTAINER postgres:16-alpine 5432 "
        + "jdbc:postgresql://127.0.0.1:{port}/migrax migrax migrax 120 [POSTGRES_USER=migrax, "
        + "POSTGRES_PASSWORD=migrax, POSTGRES_DB=migrax] []");
    assertScratch("mysql", "CONTAINER mysql:8.4 3306 jdbc:mysql://127.0.0.1:{port}/migrax"
        + "?allowPublicKeyRetrieval=true&useSSL=false root migrax 180 "
        + "[MYSQL_ROOT_PASSWORD=migrax, MYSQL_DATABASE=migrax] []");
    assertScratch("mariadb", "CONTAINER mariadb:11.4 3306 jdbc:mariadb://127.0.0.1:{port}/migrax"
        + " root migrax 180 [MARIADB_ROOT_PASSWORD=migrax, MARIADB_DATABASE=migrax] []");
    assertScratch("sqlserver", "CONTAINER mcr.microsoft.com/mssql/server:2022-latest 1433 "
        + "jdbc:sqlserver://127.0.0.1:{port};encrypt=false;trustServerCertificate=true sa "
        + "Migrax_Passw0rd! 300 [ACCEPT_EULA=Y, MSSQL_SA_PASSWORD=Migrax_Passw0rd!] []");
    assertScratch("oracle", "CONTAINER gvenzl/oracle-free:slim-faststart 1521 "
        + "jdbc:oracle:thin:@127.0.0.1:{port}/FREEPDB1 migrax migrax 300 "
        + "[ORACLE_PASSWORD=migrax, APP_USER=migrax, APP_USER_PASSWORD=migrax] []");
    assertScratch("cockroachdb", "CONTAINER cockroachdb/cockroach:v24.3.11 26257 "
        + "jdbc:postgresql://127.0.0.1:{port}/defaultdb?sslmode=disable root  180 [] "
        + "[start-single-node, --insecure]");
    assertScratch("yugabytedb", "CONTAINER yugabytedb/yugabyte:2026.1.2.0-b137 5433 "
        + "jdbc:postgresql://127.0.0.1:{port}/yugabyte yugabyte yugabyte 240 [] "
        + "[bin/yugabyted, start, --background=false]");
    assertScratch("tidb", "CONTAINER pingcap/tidb:v8.5.3 4000 "
        + "jdbc:mysql://127.0.0.1:{port}/test?useSSL=false root  120 [] []");

    ScratchSetup oracle = Dialects.byName("oracle").scratch();
    assertEquals("jdbc:oracle:thin:@127.0.0.1:{port}/XEPDB1",
        oracle.url("gvenzl/oracle-xe:21-slim-faststart"));
    assertEquals(List.of("docker", "exec", "c1", "bash", "-c", "printf 'ALTER SESSION SET "
        + "CONTAINER=FREEPDB1;\nGRANT EXECUTE ON SYS.DBMS_LOCK TO migrax;\n' | sqlplus -s / "
        + "as sysdba"), oracle.prepareCommand("c1", "jdbc:oracle:thin:@127.0.0.1:1/FREEPDB1"));
    for (String name : Dialects.NAMES) {
      if (!name.equals("oracle")) {
        assertEquals(List.of(), Dialects.byName(name).scratch().prepareCommand("c1", "u"), name);
      }
    }
    assertEquals("postgres:17-alpine", Dialects.byName("postgresql").scratch()
        .versionImage(17, 6));
    assertNull(Dialects.byName("postgresql").scratch().versionImage(11, 9));
    assertEquals("mysql:8.0", Dialects.byName("mysql").scratch().versionImage(8, 0));
    assertNull(Dialects.byName("mysql").scratch().versionImage(5, 7));
    assertEquals("mariadb:10.6", Dialects.byName("mariadb").scratch().versionImage(10, 6));
    assertNull(Dialects.byName("mariadb").scratch().versionImage(5, 5));
    assertNull(Dialects.byName("cockroachdb").scratch().versionImage(24, 3));
  }

  private static void assertScratch(String name, String expected) {
    ScratchSetup s = Dialects.byName(name).scratch();
    assertEquals(expected, String.join(" ", s.kind().name(), String.valueOf(s.image()),
        String.valueOf(s.port()), s.url(s.image()), s.user(), s.password(),
        String.valueOf(s.startupSeconds()), s.environment().toString(),
        s.command().toString()), name);
  }

  @Test
  void scriptToolsPerDatabase() {
    Map<String, String> commands = Map.ofEntries(
        Map.entry("postgresql", "psql -v ON_ERROR_STOP=1 -f <this file>"),
        Map.entry("cockroachdb", "psql -v ON_ERROR_STOP=1 -f <this file>"),
        Map.entry("yugabytedb", "psql -v ON_ERROR_STOP=1 -f <this file>"),
        Map.entry("mysql", "mysql <database> < <this file>"),
        Map.entry("mariadb", "mysql <database> < <this file>"),
        Map.entry("tidb", "mysql <database> < <this file>"),
        Map.entry("sqlserver", "sqlcmd -b -i <this file>"),
        Map.entry("oracle", "sqlplus <user>@<database> @<this file>"),
        Map.entry("h2", "java -cp h2.jar org.h2.tools.RunScript -url <url> -script <this file>"),
        Map.entry("sqlite", "sqlite3 -bail <database file> < <this file>"),
        Map.entry("hsqldb", "your database's SQL tool, stopping at the first error"),
        Map.entry("derby", "your database's SQL tool, stopping at the first error"));
    for (String name : Dialects.NAMES) {
      assertEquals(commands.get(name), Dialects.byName(name).scriptTool().runCommand(), name);
    }
    ScriptTool oracle = new OracleDialect().scriptTool();
    assertEquals("BEGIN NULL; END;\n/\n", oracle.terminate("BEGIN NULL; END;", true));
    assertEquals("DROP TABLE t;\n", oracle.terminate("DROP TABLE t;  ", false));
    assertFalse(oracle.transactions());
    assertEquals("WHENEVER SQLERROR EXIT FAILURE ROLLBACK\n\n", oracle.start());
    assertEquals("EXIT\n", oracle.end());
    assertEquals("COMMIT;\n", oracle.afterEachMigration());
    assertEquals("ALTER SESSION SET CURRENT_SCHEMA = app", oracle.useSchema("app"));
    assertEquals("ALTER SESSION SET CURRENT_SCHEMA = \"a b\"", oracle.useSchema("a b"));
    assertEquals("USE `x; DROP TABLE t; --`",
        new MariaDbDialect().scriptTool().useSchema("x; DROP TABLE t; --"));
    assertEquals("SET search_path TO \"Tenant\"", ScriptTool.GENERIC.useSchema("Tenant"));
    assertEquals("SET search_path TO \"x\"\"; DROP TABLE t; --\"",
        ScriptTool.GENERIC.useSchema("x\"; DROP TABLE t; --"));
    assertEquals("SET SCHEMA \"a;b\"", new H2Dialect().scriptTool().useSchema("a;b"));
    ScriptTool sqlServer = new SqlServerDialect().scriptTool();
    assertEquals("BEGIN TRANSACTION\nGO\n", sqlServer.begin());
    assertEquals("COMMIT\nGO\n", sqlServer.commit());
    assertFalse(new TidbDialect().scriptTool().transactions());
    assertEquals("SET SCHEMA app", new H2Dialect().scriptTool().useSchema("app"));
    assertTrue(ScriptTool.GENERIC.transactions());
    assertEquals("BEGIN;\n", ScriptTool.GENERIC.begin());
    assertEquals("COMMIT;\n", ScriptTool.GENERIC.commit());
    assertEquals("", ScriptTool.GENERIC.start() + ScriptTool.GENERIC.end()
        + ScriptTool.GENERIC.afterEachMigration());
    assertEquals("DELIMITER $$\nCREATE PROCEDURE p() BEGIN SELECT 1; END$$\nDELIMITER ;\n",
        new MySqlDialect().scriptTool().terminate("CREATE PROCEDURE p() BEGIN SELECT 1; END",
            true));
    assertEquals("DROP TABLE t\nGO\n", new SqlServerDialect().scriptTool().terminate(
        "DROP TABLE t", false));
    assertEquals("DROP TABLE t;\n", ScriptTool.GENERIC.terminate("DROP TABLE t", false));
    assertEquals("USE app", new MariaDbDialect().scriptTool().useSchema("app"));
    assertEquals("SET search_path TO app", new YugabyteDialect().scriptTool().useSchema("app"));
  }

  @Test
  void tableSizeNames() {
    assertEquals("BOOK_ORDER", new OracleDialect().tableSizeName("book_order"));
    assertEquals("book_order", new PostgresDialect().tableSizeName("book_order"));
  }

  @Test
  void ormSettingsPerDatabase() {
    String platforms = "org.eclipse.persistence.platform.database.";
    Map<String, String> eclipseLink = Map.ofEntries(
        Map.entry("postgresql", platforms + "PostgreSQLPlatform"),
        Map.entry("cockroachdb", platforms + "PostgreSQLPlatform"),
        Map.entry("yugabytedb", platforms + "PostgreSQLPlatform"),
        Map.entry("mysql", platforms + "MySQLPlatform"),
        Map.entry("mariadb", platforms + "MySQLPlatform"),
        Map.entry("tidb", platforms + "MySQLPlatform"),
        Map.entry("sqlserver", platforms + "SQLServerPlatform"),
        Map.entry("oracle", platforms + "OraclePlatform"),
        Map.entry("h2", platforms + "H2Platform"),
        Map.entry("sqlite", platforms + "DatabasePlatform"),
        Map.entry("hsqldb", platforms + "HSQLPlatform"),
        Map.entry("derby", platforms + "DerbyPlatform"));
    Map<String, String> openJpa = Map.ofEntries(
        Map.entry("postgresql", "postgres"),
        Map.entry("cockroachdb", "postgres"),
        Map.entry("yugabytedb", "postgres"),
        Map.entry("mysql", "mysql"),
        Map.entry("tidb", "mysql"),
        Map.entry("mariadb", "mariadb"),
        Map.entry("sqlserver", "sqlserver"),
        Map.entry("oracle", "oracle"),
        Map.entry("h2", "h2"),
        Map.entry("sqlite", "org.apache.openjpa.jdbc.sql.DBDictionary"),
        Map.entry("hsqldb", "hsql"),
        Map.entry("derby", "derby"));
    Map<String, String> uuidDefaults = Map.of(
        "postgresql", "gen_random_uuid()", "cockroachdb", "gen_random_uuid()",
        "yugabytedb", "gen_random_uuid()", "h2", "random_uuid()", "sqlserver", "newid()",
        "oracle", "sys_guid()");
    for (String name : Dialects.NAMES) {
      Dialect dialect = Dialects.byName(name);
      assertEquals(eclipseLink.get(name), dialect.eclipseLinkPlatform(), name + ", EclipseLink");
      assertEquals(openJpa.get(name), dialect.openJpaDictionary(), name + ", OpenJPA");
      assertEquals(Optional.ofNullable(uuidDefaults.get(name)),
          dialect.micronautDataUuidDefault(), name + ", Micronaut Data UUID default");
    }
  }

  @Test
  void hibernateDialectsPerDatabase() {
    Map<String, List<String>> hibernate6 = Map.ofEntries(
        Map.entry("postgresql", List.of("org.hibernate.dialect.PostgreSQLDialect")),
        Map.entry("mysql", List.of("org.hibernate.dialect.MySQLDialect")),
        Map.entry("mariadb", List.of("org.hibernate.dialect.MariaDBDialect")),
        Map.entry("tidb", List.of("org.hibernate.dialect.MySQLDialect")),
        Map.entry("sqlserver", List.of("org.hibernate.dialect.SQLServerDialect")),
        Map.entry("oracle", List.of("org.hibernate.dialect.OracleDialect")),
        Map.entry("h2", List.of("org.hibernate.dialect.H2Dialect")),
        Map.entry("cockroachdb", List.of("org.hibernate.dialect.CockroachDialect")),
        Map.entry("yugabytedb", List.of("org.hibernate.dialect.PostgreSQLDialect")),
        Map.entry("sqlite", List.of("org.hibernate.community.dialect.SQLiteDialect")),
        Map.entry("hsqldb", List.of("org.hibernate.dialect.HSQLDialect")),
        Map.entry("derby", List.of("org.hibernate.dialect.DerbyDialect",
            "org.hibernate.community.dialect.DerbyDialect")));
    // Hibernate 5.0 to 5.3 lack the newest names, so older ones follow as fallbacks.
    List<String> postgres5 = List.of("org.hibernate.dialect.PostgreSQL10Dialect",
        "org.hibernate.dialect.PostgreSQL95Dialect", "org.hibernate.dialect.PostgreSQL94Dialect");
    List<String> mysql5 = List.of("org.hibernate.dialect.MySQL8Dialect",
        "org.hibernate.dialect.MySQL57Dialect", "org.hibernate.dialect.MySQL57InnoDBDialect");
    Map<String, List<String>> hibernate5 = Map.ofEntries(
        Map.entry("postgresql", postgres5),
        Map.entry("mysql", mysql5),
        Map.entry("mariadb", List.of("org.hibernate.dialect.MariaDB103Dialect",
            "org.hibernate.dialect.MySQL57InnoDBDialect")),
        Map.entry("tidb", mysql5),
        Map.entry("sqlserver", List.of("org.hibernate.dialect.SQLServer2012Dialect")),
        Map.entry("oracle", List.of("org.hibernate.dialect.Oracle12cDialect")),
        Map.entry("h2", List.of("org.hibernate.dialect.H2Dialect")),
        Map.entry("cockroachdb", List.of("org.hibernate.dialect.CockroachDB201Dialect",
            "org.hibernate.dialect.CockroachDB192Dialect",
            "org.hibernate.dialect.PostgreSQL95Dialect", "org.hibernate.dialect.PostgreSQL94Dialect")),
        Map.entry("yugabytedb", postgres5),
        Map.entry("sqlite", List.of()),
        Map.entry("hsqldb", List.of("org.hibernate.dialect.HSQLDialect")),
        Map.entry("derby", List.of("org.hibernate.dialect.DerbyTenSevenDialect")));
    List<String> postgres4 = List.of("org.hibernate.dialect.PostgreSQL9Dialect",
        "org.hibernate.dialect.PostgreSQL82Dialect", "org.hibernate.dialect.PostgreSQLDialect");
    List<String> mysql4 = List.of("org.hibernate.dialect.MySQL5InnoDBDialect");
    Map<String, List<String>> hibernate4 = Map.ofEntries(
        Map.entry("postgresql", postgres4),
        Map.entry("cockroachdb", postgres4),
        Map.entry("yugabytedb", postgres4),
        Map.entry("mysql", mysql4),
        Map.entry("mariadb", mysql4),
        Map.entry("tidb", mysql4),
        Map.entry("sqlserver", List.of("org.hibernate.dialect.SQLServer2012Dialect",
            "org.hibernate.dialect.SQLServer2008Dialect")),
        Map.entry("oracle", List.of("org.hibernate.dialect.Oracle10gDialect")),
        Map.entry("h2", List.of("org.hibernate.dialect.H2Dialect")),
        Map.entry("sqlite", List.of()),
        Map.entry("hsqldb", List.of("org.hibernate.dialect.HSQLDialect")),
        Map.entry("derby", List.of("org.hibernate.dialect.DerbyTenSevenDialect")));
    for (String name : Dialects.NAMES) {
      Dialect dialect = Dialects.byName(name);
      assertEquals(hibernate6.get(name), dialect.hibernateDialects(6), name + ", Hibernate 6");
      assertEquals(hibernate6.get(name), dialect.hibernateDialects(7), name + ", Hibernate 7");
      assertEquals(hibernate5.get(name), dialect.hibernateDialects(5), name + ", Hibernate 5");
      assertEquals(hibernate4.get(name), dialect.hibernateDialects(4), name + ", Hibernate 4");
    }
  }

  @Test
  void onlyCockroachIsNamedByTheHibernateDialectSetting() {
    for (String name : Dialects.NAMES) {
      assertEquals("cockroachdb".equals(name), Dialects.byName(name)
          .acceptsHibernateDialect("org.hibernate.dialect.CockroachDialect"), name);
      assertFalse(Dialects.byName(name)
          .acceptsHibernateDialect("org.hibernate.dialect.PostgreSQLDialect"), name);
    }
  }

  @Test
  void serverDescriptions() {
    assertEquals("PostgreSQL 16.4", new PostgresDialect().describeServer("PostgreSQL", "16.4"));
    assertEquals("CockroachDB (PostgreSQL protocol)",
        new CockroachDialect().describeServer("PostgreSQL", "13.0.0"));
    assertEquals("YugabyteDB, PostgreSQL 11.2-YB-2.20 protocol",
        new YugabyteDialect().describeServer("PostgreSQL", "11.2-YB-2.20"));
    assertEquals("TiDB v8.5.3 (MySQL protocol)",
        new TidbDialect().describeServer("MySQL", "8.0.11-TiDB-v8.5.3"));
  }

  @Test
  void schemaNamesOnlyWhereTheConnectionCantSwitch() {
    Dialect postgres = new PostgresDialect();
    assertSame(postgres, postgres.inSchema("${migrax.schema}"));
    assertEquals("${migrax.schema}.t",
        new SqlServerDialect().inSchema("${migrax.schema}").tableName("t"));
  }

  @Test
  void mysqlBefore8016IgnoresCheckConstraints() throws Exception {
    assertTrue(MySqlDialect.ignoresChecks("8.0.15"));
    assertTrue(MySqlDialect.ignoresChecks("5.7.44-log"));
    assertFalse(MySqlDialect.ignoresChecks("8.0.16"));
    // TiDB reports MySQL 8.0.11; its own setting decides (TidbDialect asks it).
    assertFalse(MySqlDialect.ignoresChecks("8.0.11-TiDB-v8.5.3"));
    assertFalse(MySqlDialect.ignoresChecks("8.4.3"));
    assertFalse(MySqlDialect.ignoresChecks("5.5.5-10.11.6-MariaDB"));
    assertFalse(new PostgresDialect().unenforcedChecks(null).isPresent());
    assertFalse(new MariaDbDialect().unenforcedChecks(null).isPresent());
    assertEquals(java.util.Optional.of("MySQL before 8.0.16 accepts them but doesn't enforce "
            + "them; the entities' @Check conditions are not checked on this server"),
        new MySqlDialect().unenforcedChecks(server("5.7.44-log", null)));
    assertFalse(new MySqlDialect().unenforcedChecks(server("8.4.3", null)).isPresent());
  }

  @Test
  void tidbWarnsWhileItsCheckSettingIsOff() {
    assertFalse(new TidbDialect().unenforcedChecks(server("8.0.11-TiDB-v8.5.3", 1)).isPresent());
    assertTrue(new TidbDialect().unenforcedChecks(server("8.0.11-TiDB-v8.5.3", 0)).get()
        .startsWith("TiDB ignores them while tidb_enable_check_constraint is OFF"));
    // An older TiDB without the setting fails the query: its checks aren't enforced either.
    assertTrue(new TidbDialect().unenforcedChecks(server("8.0.11-TiDB-v6.5.0", null))
        .isPresent());
  }

  @Test
  void connectionFactsDefaultToTheFixedOnes() throws Exception {
    try (java.sql.Connection connection =
             java.sql.DriverManager.getConnection("jdbc:h2:mem:capabilities")) {
      H2Dialect h2 = new H2Dialect();
      assertFalse(h2.backslashEscapes(connection));
      assertEquals("CURRENT_TIMESTAMP", h2.scriptTimestamp(connection));
      assertEquals("SYSTIMESTAMP", new OracleDialect().scriptTimestamp(connection));
      assertEquals("TIMESTAMP", h2.historyTimestampType());
    }
  }

  @Test
  void defaultsForOtherDatabases() {
    assertEquals("H2 2.5 (2026)", new H2Dialect().describeServer("H2", "2.5 (2026)"));
    assertFalse(new PostgresDialect().migrationLockLimit().isPresent());
  }

  /**
   * A connection whose server reports {@code version} and answers a one-value query with
   * {@code queryResult}; a null result makes queries fail.
   */
  private static java.sql.Connection server(String version, Integer queryResult) {
    java.sql.DatabaseMetaData metadata = proxy(java.sql.DatabaseMetaData.class, (method, args) ->
        "getDatabaseProductVersion".equals(method) ? version : null);
    java.sql.ResultSet result = proxy(java.sql.ResultSet.class, (method, args) ->
        switch (method) {
          case "next" -> true;
          case "getInt" -> queryResult;
          default -> null;
        });
    java.sql.Statement statement = proxy(java.sql.Statement.class, (method, args) -> {
      if ("executeQuery".equals(method)) {
        if (queryResult == null) {
          throw new java.sql.SQLException("Unknown system variable");
        }
        return result;
      }
      return null;
    });
    return proxy(java.sql.Connection.class, (method, args) -> switch (method) {
      case "getMetaData" -> metadata;
      case "createStatement" -> statement;
      default -> null;
    });
  }

  private interface Answer {
    Object answer(String method, Object[] args) throws Exception;
  }

  private static <T> T proxy(Class<T> type, Answer answer) {
    return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
        new Class<?>[] {type}, (self, method, args) -> answer.answer(method.getName(), args)));
  }

  private static void assertDialects(String fact, Predicate<Dialect> test, String... expected) {
    Set<String> found = new TreeSet<>();
    for (String name : Dialects.NAMES) {
      if (test.test(Dialects.byName(name))) {
        found.add(name);
      }
    }
    assertEquals(new TreeSet<>(Set.of(expected)), found, fact);
  }
}
