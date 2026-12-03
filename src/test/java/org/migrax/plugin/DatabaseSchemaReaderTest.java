package org.migrax.plugin;

import org.migrax.diff.DiffEngine;
import org.migrax.model.SchemaModel;
import org.migrax.ops.AddColumn;
import org.migrax.ops.DropPrimaryKey;
import org.migrax.dialect.Dialects;
import org.migrax.dialect.PostgresDialect;
import org.migrax.dialect.SchemaCatalog;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseSchemaReaderTest {
  // H2's catalog can't say how a generated column is computed: the column is read as a plain
  // one, never with its expression as a default (no database would accept it there).
  @Test
  void aGeneratedColumnTheCatalogCantReadHasNoDefault() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:generated_columns")) {
      try (var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE person (id INT PRIMARY KEY, first_name VARCHAR(20), "
            + "last_name VARCHAR(20), full_name VARCHAR(41) GENERATED ALWAYS AS "
            + "(first_name || ' ' || last_name), status VARCHAR(10) DEFAULT 'new')");
      }
      SchemaModel.Table table = DatabaseSchemaReader.readAsIs(connection, null).table("person");
      SchemaModel.Column fullName = table.column("full_name");
      assertNull(fullName.defaultValue(), fullName.toString());
      assertNull(fullName.generated(), fullName.toString());
      assertEquals("'new'", table.column("status").defaultValue());
    }
  }

  @org.junit.jupiter.api.Test
  void aSchemaNameIsNotAPattern() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:schema_pattern");
         var statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA TENANT_1");
      statement.execute("CREATE SCHEMA TENANTX1");
      statement.execute("CREATE TABLE TENANT_1.A (ID INT)");
      statement.execute("CREATE TABLE TENANTX1.A (ID INT, OTHER INT)");
      statement.execute("CREATE TABLE TENANTX1.B (ID INT)");
      assertEquals(List.of("A"), DatabaseSchemaReader.objectNames(connection, "TENANT_1", "TABLE"));
      var tables = DatabaseSchemaReader.read(connection, "TENANT_1").tables();
      assertEquals(1, tables.size());
      assertEquals(1, tables.get(0).columns().size());
    }
  }

  @Test
  void anIndexedColumnNamedLikeAnExpressionIsWrittenQuoted() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:expression_like_name");
         var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE T (ID INT, \"(a); DROP TABLE t; --)\" INT)");
      statement.execute("CREATE INDEX IDX_T_ODD ON T (\"(a); DROP TABLE t; --)\")");
      var index = DatabaseSchemaReader.read(connection).table("t").indexes().stream()
          .filter(i -> i.name().equals("idx_t_odd")).findFirst().orElseThrow();
      assertEquals(List.of("\"(a); DROP TABLE t; --)\""), index.columns());
      assertEquals("CREATE INDEX idx_t_odd ON t (\"(a); DROP TABLE t; --)\")",
          new PostgresDialect().render(new org.migrax.ops.AddIndex("t", index)));
    }
  }

  @Test
  void aMigrationHistoryTableUnderAnotherNameIsNoApplicationTable() throws Exception {
    // Found on Eclipse hawkBit: its history table is schema_version.
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:renamed_history");
         var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE SCHEMA_VERSION (INSTALLED_RANK INT PRIMARY KEY, "
          + "VERSION VARCHAR(50), DESCRIPTION VARCHAR(200), TYPE VARCHAR(20), "
          + "SCRIPT VARCHAR(1000), CHECKSUM INT, INSTALLED_BY VARCHAR(100), "
          + "INSTALLED_ON TIMESTAMP, EXECUTION_TIME INT, SUCCESS BOOLEAN)");
      // One column more: an application's own table.
      statement.execute("CREATE TABLE RELEASES (INSTALLED_RANK INT PRIMARY KEY, "
          + "VERSION VARCHAR(50), DESCRIPTION VARCHAR(200), TYPE VARCHAR(20), "
          + "SCRIPT VARCHAR(1000), CHECKSUM INT, INSTALLED_BY VARCHAR(100), "
          + "INSTALLED_ON TIMESTAMP, EXECUTION_TIME INT, SUCCESS BOOLEAN, NOTES VARCHAR(10))");
      var model = DatabaseSchemaReader.read(connection);
      assertNull(model.table("schema_version"));
      assertNotNull(model.table("releases"));
    }
  }

  @Test
  void generatedConstraintNamesAreReplacedWhenReadAsTheyAre() throws Exception {
    for (String database : List.of("h2", "hsqldb")) {
      String url = "jdbc:" + database + ":mem:generated_names";
      try (var connection = DriverManager.getConnection(url, "SA", "");
           var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE P (ID INT PRIMARY KEY)");
        statement.execute("CREATE TABLE Q (ID INT PRIMARY KEY)");
        // Two keys on one column, a unique pair, a check, and keys on user.profile_id and
        // user_profile.id, whose names fk_user_profile_id would collide.
        statement.execute("CREATE TABLE NODE (ID INT PRIMARY KEY, CODE VARCHAR(10), "
            + "A INT REFERENCES P (ID), CHECK (ID > 0), UNIQUE (CODE, A))");
        statement.execute("ALTER TABLE NODE ADD FOREIGN KEY (A) REFERENCES Q (ID)");
        statement.execute("CREATE TABLE \"USER\" (ID INT PRIMARY KEY, "
            + "PROFILE_ID INT REFERENCES P (ID))");
        statement.execute("CREATE TABLE USER_PROFILE (ID INT PRIMARY KEY REFERENCES P (ID))");
        // Ten unnamed keys: past a few, H2 adds a number to its names (CONSTRAINT_3A36D885_0).
        StringBuilder many = new StringBuilder("CREATE TABLE M (ID INT PRIMARY KEY");
        for (int i = 0; i < 10; i++) {
          many.append(", C").append(i).append(" INT REFERENCES P (ID)");
        }
        statement.execute(many + ")");
        var source = DatabaseSchemaReader.readAsIs(connection, null);
        var node = source.table("node");
        assertNull(node.primaryKey().constraintName(), database);
        assertEquals(List.of("fk_node_a", "fk_node_a_2"),
            node.foreignKeys().stream().map(SchemaModel.ForeignKey::name).sorted().toList(),
            database);
        assertEquals(1, node.checks().size(), database);
        assertTrue(node.checks().get(0).name().startsWith("ck_node_"), database);
        assertTrue(node.indexes().stream().anyMatch(i -> i.name().equals("uk_node_code_a")),
            database + " " + node.indexes());
        assertEquals(List.of("fk_user_profile_id", "fk_user_profile_id_2"),
            java.util.stream.Stream.concat(source.table("user").foreignKeys().stream(),
                    source.table("user_profile").foreignKeys().stream())
                .map(SchemaModel.ForeignKey::name).sorted().toList(), database);
        for (SchemaModel.Table table : source.tables()) {
          java.util.stream.Stream.of(table.foreignKeys().stream().map(k -> k.name()),
                  table.indexes().stream().map(i -> i.name()),
                  table.checks().stream().map(c -> c.name()))
              .flatMap(names -> names)
              .forEach(name -> assertFalse(name.toUpperCase(java.util.Locale.ROOT)
                  .matches("(SYS|CONSTRAINT|PRIMARY_KEY)_.*"), database + " " + name));
        }
        // Written out, the names run on a new database without colliding.
        var dialect = Dialects.byName(database);
        try (var fresh = DriverManager.getConnection(url + "_fresh", "SA", "");
             var create = fresh.createStatement()) {
          var empty = new SchemaModel(List.of());
          for (var operation : dialect.prepare(new DiffEngine().diff(empty, source), empty,
              source)) {
            for (String sql : dialect.render(operation).split(";\n")) {
              create.execute(sql);
            }
          }
          assertEquals(List.of(), new DiffEngine().diff(
              DatabaseSchemaReader.readAsIs(fresh, null), source), database);
        }
      }
    }
  }

  @Test
  void foreignKeyActionsAndSmallIntegersAreReadOnlyAsTheyAre() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:key_actions");
         var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE PARENT (ID INT PRIMARY KEY)");
      statement.execute("CREATE TABLE CHILD (ID INT PRIMARY KEY, FLAG SMALLINT DEFAULT 0, "
          + "A INT, B INT, C INT, "
          + "CONSTRAINT FK_A FOREIGN KEY (A) REFERENCES PARENT (ID) ON DELETE CASCADE, "
          + "CONSTRAINT FK_B FOREIGN KEY (B) REFERENCES PARENT (ID) "
          + "ON DELETE SET NULL ON UPDATE CASCADE, "
          + "CONSTRAINT FK_C FOREIGN KEY (C) REFERENCES PARENT (ID) ON DELETE RESTRICT)");
      var asIs = DatabaseSchemaReader.readAsIs(connection, null).table("child");
      assertEquals(List.of("CASCADE/null", "SET NULL/CASCADE", "null/null"),
          asIs.foreignKeys().stream().sorted(java.util.Comparator.comparing(
              SchemaModel.ForeignKey::name)).map(k -> k.onDelete() + "/" + k.onUpdate()).toList());
      assertEquals("0", asIs.column("flag").defaultValue());
      assertEquals("smallint", asIs.column("flag").sqlType());
      // Snapshots and schema files keep the readings they had: no actions, general types.
      for (var reading : List.of(DatabaseSchemaReader.read(connection).table("child"),
          DatabaseSchemaReader.read(connection, null, true).table("child"))) {
        assertEquals("integer", reading.column("flag").sqlType());
        assertTrue(reading.foreignKeys().stream()
            .allMatch(k -> k.onDelete() == null && k.onUpdate() == null), reading.toString());
      }
    }
  }

  @Test
  void aUniqueKeyStaysAnIndexWhereItsColumnsConstraintNameIsTaken() throws Exception {
    // Found on Apache Fineract (MariaDB): a unique key named external_id next to one named
    // uk_m_group_external_id on (external_id, level_id). Folded into the column's unique flag,
    // the first was written back as uk_m_group_external_id and the rebuild failed.
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:unique_names");
         var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE M_GROUP (ID INT PRIMARY KEY, EXTERNAL_ID VARCHAR(100), "
          + "LEVEL_ID INT, CODE VARCHAR(10), REF VARCHAR(10))");
      statement.execute("CREATE UNIQUE INDEX EXTERNAL_ID ON M_GROUP (EXTERNAL_ID)");
      statement.execute("CREATE UNIQUE INDEX UK_M_GROUP_EXTERNAL_ID ON M_GROUP "
          + "(EXTERNAL_ID, LEVEL_ID)");
      statement.execute("ALTER TABLE M_GROUP ADD CONSTRAINT UK_M_GROUP_CODE UNIQUE (CODE)");
      statement.execute("ALTER TABLE M_GROUP ADD CONSTRAINT REF_KEY UNIQUE (REF)");
      statement.execute("CREATE TABLE M_MEMBER (ID INT PRIMARY KEY, GROUP_REF VARCHAR(10), "
          + "CONSTRAINT FK_MEMBER_GROUP FOREIGN KEY (GROUP_REF) REFERENCES M_GROUP (REF))");
      SchemaModel asIs = DatabaseSchemaReader.readAsIs(connection, null);
      SchemaModel.Table group = asIs.table("m_group");
      assertTrue(group.indexes().stream().anyMatch(index -> index.name().equalsIgnoreCase(
          "external_id") && index.unique()), group.toString());
      assertFalse(group.column("external_id").unique(), group.toString());
      // Without a clash, single-column keys are read as the column's flag, as before.
      assertTrue(group.column("code").unique(), group.toString());
      assertTrue(group.column("ref").unique(), group.toString());
      // Written back, the schema builds without a name clash.
      var dialect = Dialects.byName("h2");
      try (var rebuilt = DriverManager.getConnection("jdbc:h2:mem:unique_names_rebuilt");
           var write = rebuilt.createStatement()) {
        for (var operation : new DiffEngine().diff(SchemaModel.empty(), asIs)) {
          write.execute(dialect.render(operation));
        }
      }
      // Snapshots keep the reading they had: the single-column key is the column's flag.
      assertTrue(DatabaseSchemaReader.read(connection).table("m_group").column("external_id")
          .unique());
    }
  }

  @Test
  void aTableNameIsNotAPattern() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:table_pattern");
         var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE A_B (ID INT)");
      statement.execute("CREATE TABLE AXB (ID INT, OTHER INT)");
      var tables = DatabaseSchemaReader.read(connection).tables();
      var ab = tables.stream().filter(t -> t.name().equals("a_b")).findFirst().orElseThrow();
      assertEquals(1, ab.columns().size(), ab.toString());
    }
  }

  @Test
  void readsTheSequenceBehindAColumnDefault() {
    assertEquals("customer_seq",
        DatabaseSchemaReader.defaultSequence("nextval('customer_seq'::regclass)"));
    assertEquals("Orders_SEQ",
        DatabaseSchemaReader.defaultSequence("nextval('public.\"Orders_SEQ\"'::regclass)"));
    assertEquals(null, DatabaseSchemaReader.defaultSequence("'draft'::character varying"));
    assertEquals(null, DatabaseSchemaReader.defaultSequence(null));
  }

  @Test
  void readsColumnDefaultsAsSqlThatCanBeWrittenBack() {
    SchemaCatalog pg = catalog("postgresql");
    assertEquals("'new'", DatabaseSchemaReader.columnDefault(pg, "varchar",
        "'new'::character varying"));
    assertEquals("'a::b'", DatabaseSchemaReader.columnDefault(pg, "varchar",
        "'a::b'::character varying"));
    assertEquals("0", DatabaseSchemaReader.columnDefault(pg, "decimal", "0::numeric(10,2)"));
    assertEquals("now()", DatabaseSchemaReader.columnDefault(pg, "timestamp", "now()"));
    assertEquals(null, DatabaseSchemaReader.columnDefault(pg, "bigint",
        "nextval('x_seq'::regclass)"));
    // Oracle 21 and later quote the sequence call.
    assertEquals(null, DatabaseSchemaReader.columnDefault(catalog("oracle"), "bigint",
        "\"SHOP\".\"ORDERS_SEQ\".\"NEXTVAL\""));
    assertEquals(null, DatabaseSchemaReader.columnDefault(catalog("oracle"), "bigint",
        "orders_seq.nextval"));
    assertEquals("'new'", DatabaseSchemaReader.columnDefault(catalog("cockroachdb"), "varchar",
        "'new':::STRING"));

    SchemaCatalog sqlServer = catalog("sqlserver");
    assertEquals("0", DatabaseSchemaReader.columnDefault(sqlServer, "integer", "((0))"));
    assertEquals("N'x'", DatabaseSchemaReader.columnDefault(sqlServer, "nvarchar", "(N'x')"));
    assertEquals("getdate()", DatabaseSchemaReader.columnDefault(sqlServer, "timestamp",
        "(getdate())"));
    assertEquals("(1)+(2)", DatabaseSchemaReader.columnDefault(sqlServer, "integer",
        "(1)+(2)"));

    SchemaCatalog mysql = catalog("mysql");
    assertEquals("'active'", DatabaseSchemaReader.columnDefault(mysql, "varchar", "active"));
    assertEquals("'it''s'", DatabaseSchemaReader.columnDefault(mysql, "varchar", "it's"));
    assertEquals("(uuid())", DatabaseSchemaReader.columnDefault(mysql, "varchar", "(uuid())"));
    assertEquals("CURRENT_TIMESTAMP", DatabaseSchemaReader.columnDefault(mysql, "timestamp",
        "CURRENT_TIMESTAMP"));
    assertEquals("0", DatabaseSchemaReader.columnDefault(mysql, "integer", "0"));
    assertEquals("'active'", DatabaseSchemaReader.columnDefault(catalog("tidb"), "varchar",
        "active"), "TiDB answers through the MySQL driver");
    assertEquals("'active'", DatabaseSchemaReader.columnDefault(catalog("mariadb"), "varchar",
        "'active'"), "MariaDB's driver keeps the quotes");
    assertEquals("active", DatabaseSchemaReader.columnDefault(catalog("mariadb"), "varchar",
        "active"));

    assertEquals(null, DatabaseSchemaReader.columnDefault(catalog("h2"), "varchar", "NULL"));
    assertEquals(null, DatabaseSchemaReader.columnDefault(catalog("h2"), "varchar", null));
    assertEquals("'new'", DatabaseSchemaReader.columnDefault(catalog("oracle"), "varchar",
        "'new' \n"));
  }

  @Test
  void ignoresTheIndexH2CreatesForAForeignKey() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:foreign-key-index")) {
      try (var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE customer (id BIGINT PRIMARY KEY)");
        statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_id BIGINT, "
            + "note VARCHAR(20), CONSTRAINT fk_orders_customer_id FOREIGN KEY (customer_id) "
            + "REFERENCES customer (id))");
        statement.execute("CREATE INDEX fk_orders_note_index_1 ON orders (note)");
      }

      SchemaModel.Table orders = DatabaseSchemaReader.read(connection).table("orders");

      assertEquals(1, orders.foreignKeys().size());
      assertEquals(List.of("fk_orders_note_index_1"),
          orders.indexes().stream().map(SchemaModel.Index::name).toList(),
          "only the index H2 created for the foreign key is left out");
    }
  }

  @Test
  void ignoresTheIndexHsqldbCreatesForAForeignKey() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:hsqldb:mem:fk-index", "SA", "")) {
      try (var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE customer (id BIGINT PRIMARY KEY)");
        statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_id BIGINT, "
            + "note VARCHAR(20), CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) "
            + "REFERENCES customer (id))");
        statement.execute("CREATE INDEX ix_orders_note ON orders (note)");
      }

      SchemaModel.Table orders = DatabaseSchemaReader.read(connection).table("orders");

      assertEquals(1, orders.foreignKeys().size());
      assertEquals(List.of("ix_orders_note"), orders.indexes().stream()
          .map(i -> i.name().toLowerCase(java.util.Locale.ROOT)).toList(),
          "only the index HSQLDB created for the foreign key is left out");
    }
  }

  @Test
  void anIndexNamedLikeItsForeignKeyIsKeptWhenThePrimaryKeyAlreadyCoversIt() {
    // Found on OpenMRS (MariaDB): the primary key (user_id, role) starts with the foreign key's
    // column, so MariaDB made no index for it; Liquibase created user_role_to_users.
    var key = new SchemaModel.ForeignKey("user_role_to_users", List.of("user_id"), "users",
        List.of("user_id"));
    var index = new SchemaModel.Index("user_role_to_users", List.of("user_id"), false);
    var primaryKey = new SchemaModel.PrimaryKey(List.of("user_id", "role"), "user_role_pkey");
    assertFalse(DatabaseSchemaReader.backsForeignKey(index, List.of(key), primaryKey,
        List.of(index)), "made on purpose");
    var other = new SchemaModel.PrimaryKey(List.of("role", "user_id"), "user_role_pkey");
    assertTrue(DatabaseSchemaReader.backsForeignKey(index, List.of(key), other,
        List.of(index)), "the database's own index for the key");
    var covering = new SchemaModel.Index("ix_user_role", List.of("user_id", "role"), false);
    assertFalse(DatabaseSchemaReader.backsForeignKey(index, List.of(key), other,
        List.of(index, covering)), "another index covers the key");
  }

  @Test
  void readsAnIndexNamedLikeItsForeignKeyWhereTheDatabaseDoesNotCreateOne() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE customer (id BIGINT PRIMARY KEY)");
        statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_id BIGINT, "
            + "CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES customer (id))");
        // Written by a migration, as MySQL would have named it: an index of its own here.
        statement.execute("CREATE INDEX fk_orders_customer ON orders (customer_id)");
      }

      SchemaModel.Table orders = DatabaseSchemaReader.read(connection).table("orders");

      assertEquals(List.of("fk_orders_customer"), orders.foreignKeys().stream()
          .map(k -> k.name().toLowerCase(java.util.Locale.ROOT)).toList());
      assertEquals(List.of("fk_orders_customer"),
          orders.indexes().stream().map(i -> i.name().toLowerCase(java.util.Locale.ROOT))
              .toList(),
          "an index named like its foreign key is read where the database made none itself");
    }
  }

  @Test
  void readsSchemaMetadataForAnExistingDatabaseBaseline() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:baseline-reader")) {
      try (var statement = connection.createStatement()) {
        statement.execute("""
            CREATE TABLE existing_records (
              id BIGINT GENERATED BY DEFAULT AS IDENTITY,
              CONSTRAINT pk_existing_records PRIMARY KEY (id),
              username VARCHAR(40) NOT NULL
            )
            """);
        statement.execute("CREATE INDEX ix_existing_records_username ON existing_records(username)");
      }

      SchemaModel database = DatabaseSchemaReader.read(connection);
      SchemaModel.Table table = database.table("EXISTING_RECORDS");
      if (table == null) {
        table = database.table("existing_records");
      }

      assertTrue(table != null);
      assertEquals(List.of("id"), table.primaryKey().columns());
      assertEquals("pk_existing_records", table.primaryKey().constraintName());
      assertTrue(table.column("USERNAME") != null || table.column("username") != null);
      assertEquals(1, table.indexes().size());

      SchemaModel.Table updated = new SchemaModel.Table(
          table.name(),
          java.util.stream.Stream.concat(table.columns().stream(), java.util.stream.Stream.of(
              new SchemaModel.Column("email", "varchar", true, 255, null, null,
                  null, false, false, null, "varchar"))).toList(),
          table.primaryKey(),
          table.indexes(),
          table.foreignKeys());
      var changes = new DiffEngine().diff(database, new SchemaModel(List.of(updated)));
      assertEquals(1, changes.size());
      assertInstanceOf(AddColumn.class, changes.get(0));

      SchemaModel.Table withoutPrimaryKey = new SchemaModel.Table(
          table.name(), table.columns(), null, table.indexes(), table.foreignKeys());
      var drop = new DiffEngine().diff(database, new SchemaModel(List.of(withoutPrimaryKey))).stream()
          .filter(DropPrimaryKey.class::isInstance)
          .map(DropPrimaryKey.class::cast)
          .findFirst()
          .orElseThrow();
      assertEquals("pk_existing_records", drop.constraintName());
      assertTrue(new PostgresDialect().render(drop).contains("DROP CONSTRAINT pk_existing_records"));
    }
  }

  @Test
  void onlyTheDatabasesWithTheQuirkAskForIt() {
    for (String name : Dialects.NAMES) {
      SchemaCatalog catalog = catalog(name);
      boolean sqlite = name.equals("sqlite");
      assertEquals(sqlite, catalog.precisionIncludesScale(), name);
      assertEquals(sqlite, catalog.integerPrimaryKeyIsRowId(), name);
      boolean mysqlFamily = Set.of("mysql", "mariadb", "tidb").contains(name);
      assertEquals(mysqlFamily ? "timestamp(3)" : null,
          catalog.exactDateTimeType("timestamp", 3, null), name);
    }
  }

  @Test
  void findsASchemaWhoseNameDiffersOnlyInCaseUnlessTheMatchIsExactOrAmbiguous()
      throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:schema-case");
         var statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA app");
      statement.execute("CREATE TABLE app.upper_only (id INT)");
      statement.execute("CREATE SCHEMA \"lower\"");
      statement.execute("CREATE TABLE \"lower\".exact_lower (id INT)");
      statement.execute("CREATE SCHEMA lower");
      statement.execute("CREATE TABLE lower.upper_lower (id INT)");
      statement.execute("CREATE SCHEMA \"Twice\"");
      statement.execute("CREATE SCHEMA \"TWICE\"");
      statement.execute("CREATE TABLE \"TWICE\".twice (id INT)");

      assertEquals(List.of("UPPER_ONLY"),
          DatabaseSchemaReader.objectNames(connection, "app", "TABLE"));
      assertEquals(List.of("EXACT_LOWER"),
          DatabaseSchemaReader.objectNames(connection, "lower", "TABLE"));
      assertEquals(List.of(), DatabaseSchemaReader.objectNames(connection, "twice", "TABLE"));
    }
  }

  @Test
  void schemasAreDatabasesOnTheMySqlFamily() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:catalog-for")) {
      String own = connection.getCatalog();
      for (String dialect : List.of("mysql", "mariadb", "tidb")) {
        assertEquals("other", catalog(dialect).catalogFor(connection, " other "));
        assertEquals(own, catalog(dialect).catalogFor(connection, null));
        assertEquals(own, catalog(dialect).catalogFor(connection, " "));
      }
      assertEquals(own, catalog("postgresql").catalogFor(connection, "other"));
    }
  }

  /** Checks come sorted by name, whatever order the database returned them in. */
  @Test
  void checksAreSortedByName() {
    var details = new SchemaCatalog.Details();
    details.addCheck("T", "b_ck", "x > 1");
    details.addCheck("t", "B_ck", "x > 2");
    details.addCheck("t", "a_ck", "x > 0");
    assertEquals(List.of("a_ck", "B_ck", "b_ck"),
        details.checks("t").stream().map(SchemaModel.Check::name).toList());
  }

  /** PostgreSQL asks pg_depend; where that fails (here H2 has none), nothing is left out. */
  @Test
  void extensionObjectsAreEmptyWhereThereAreNone() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:extension-objects")) {
      for (String name : Dialects.NAMES) {
        assertEquals(Set.of(), catalog(name).extensionObjects(connection, "PUBLIC"), name);
        assertEquals(Set.of(), catalog(name).extensionObjects(connection, null), name);
      }
    }
  }

  @Test
  void indexColumnNamesAreUndoubledOnlyWherePostgreSqlsDriverDoublesThem() {
    // pgjdbc reports we"ird as we""ird: written again, it was quoted twice.
    for (String name : Dialects.NAMES) {
      boolean postgres = List.of("postgresql", "yugabytedb").contains(name);
      assertEquals(postgres ? "we\"ird" : "we\"\"ird",
          catalog(name).indexColumnName("we\"\"ird"), name);
      assertEquals("MixT", catalog(name).indexColumnName("MixT"), name);
    }
  }

  @Test
  void partitionsAreEmptyWhereThereAreNone() throws Exception {
    // H2 has no partitions: PostgreSQL's query fails there and gives none, quietly.
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:partitions")) {
      for (String name : Dialects.NAMES) {
        assertEquals(Set.of(), catalog(name).partitions(connection, "PUBLIC"), name);
        assertEquals(Set.of(), catalog(name).partitions(connection, null), name);
        assertEquals(Set.of(), catalog(name).derivedForeignKeys(connection, null, "T"), name);
        assertEquals(java.util.Map.of(), catalog(name).partitionsElsewhere(connection, null), name);
      }
    }
  }

  private static SchemaCatalog catalog(String dialect) {
    return Dialects.byName(dialect).schemaCatalog();
  }
}
