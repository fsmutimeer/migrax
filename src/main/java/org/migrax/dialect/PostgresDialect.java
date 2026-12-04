package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.ops.AlterColumn;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * PostgreSQL database dialect.
 *
 * @since 0.1.0
 */
public class PostgresDialect extends AbstractDialect {
  private static final Set<String> RESERVED = Set.of(
      "analyse", "analyze", "array", "asymmetric", "authorization", "binary", "both", "cast",
      "collate", "collation", "concurrently", "current_catalog", "current_role",
      "current_schema", "deferrable", "do", "freeze", "ilike", "initially", "isnull", "lateral",
      "leading", "limit", "localtime", "localtimestamp", "notnull", "offset", "only", "overlaps",
      "placing", "returning", "similar", "symmetric", "tablesample", "trailing", "variadic",
      "verbose", "window");

  @Override
  public String id() {
    return "postgresql";
  }

  /**
   * {@code CURRENT_TIMESTAMP} goes into a {@code TIMESTAMP} column in the session's time zone,
   * which is this machine's zone for Migrax but the server's zone for psql: the script names
   * the zone, so its rows match the ones Migrax writes itself. CockroachDB and YugabyteDB
   * inherit this.
   */
  @Override
  public String scriptTimestamp(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
         ResultSet result = statement.executeQuery("SELECT current_setting('TimeZone')")) {
      String zone = result.next() ? result.getString(1) : null;
      return zone == null ? "CURRENT_TIMESTAMP"
          : "(CURRENT_TIMESTAMP AT TIME ZONE '" + zone.replace("'", "''") + "')";
    }
  }

  @Override
  public ScriptTool scriptTool() {
    return PSQL;
  }

  /** PostgreSQL's psql. */
  private static final ScriptTool PSQL = new ScriptTool() {
    @Override
    public String runCommand() {
      return "psql -v ON_ERROR_STOP=1 -f <this file>";
    }
  };

  @Override
  public java.util.Optional<String> tableSizeQuery() {
    return java.util.Optional.of("SELECT c.reltuples::bigint, pg_total_relation_size(c.oid) "
        + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
        + "WHERE c.relname = ? AND n.nspname = current_schema()");
  }

  @Override
  public boolean rendersOnline() {
    return true;
  }

  /** The lock checks of {@code migrax lint} are written for PostgreSQL. */
  @Override
  public boolean lintsLockingDdl() {
    return true;
  }

  /** MySQL's text, blob and small integer types and its datetime; binary of MySQL and H2. */
  @Override
  public Map<String, String> missingColumnTypes() {
    return Map.ofEntries(Map.entry("tinytext", "text"), Map.entry("mediumtext", "text"),
        Map.entry("longtext", "text"), Map.entry("tinyblob", "bytea"),
        Map.entry("blob", "bytea"), Map.entry("mediumblob", "bytea"),
        Map.entry("longblob", "bytea"), Map.entry("datetime", "timestamp"),
        Map.entry("tinyint", "smallint (boolean for a tinyint(1) flag)"),
        Map.entry("mediumint", "integer"), Map.entry("binary", "bytea"),
        Map.entry("varbinary", "bytea"));
  }

  /** pg_dump writes psql scripts. */
  @Override
  public boolean dumpsHavePsqlCommands() {
    return true;
  }

  /** The PostgreSQL driver also reaches CockroachDB and YugabyteDB. */
  @Override
  public boolean urlReachesOtherDatabases() {
    return true;
  }

  /** The databases whose Hibernate dialects PostgreSQL-protocol applications use. */
  private static final Set<String> HIBERNATE_FAMILY = Set.of("postgresql", "postgres",
      "postgresplus", "cockroach", "cockroachdb", "yugabytedb");

  /** PostgreSQL and the databases that speak its protocol share their Hibernate dialects. */
  @Override
  public boolean usesHibernateDialect(String className, int hibernateMajor) {
    return super.usesHibernateDialect(className, hibernateMajor)
        || HibernateDialectNames.named(className, HIBERNATE_FAMILY);
  }

  /**
   * Hibernate 5's unversioned PostgreSQLDialect describes very old servers; its resolver picks
   * PostgreSQL10Dialect for current ones. Hibernate 5.0 to 5.3 don't have that class yet, so the
   * newest one they have is used there.
   */
  @Override
  public List<String> hibernateDialects(int hibernateMajor) {
    if (hibernateMajor == 4) {
      return List.of("org.hibernate.dialect.PostgreSQL9Dialect",
          "org.hibernate.dialect.PostgreSQL82Dialect", "org.hibernate.dialect.PostgreSQLDialect");
    }
    if (hibernateMajor == 5) {
      return List.of("org.hibernate.dialect.PostgreSQL10Dialect",
          "org.hibernate.dialect.PostgreSQL95Dialect", "org.hibernate.dialect.PostgreSQL94Dialect");
    }
    return List.of("org.hibernate.dialect.PostgreSQLDialect");
  }

  @Override
  public String eclipseLinkPlatform() {
    return "org.eclipse.persistence.platform.database.PostgreSQLPlatform";
  }

  @Override
  public String openJpaDictionary() {
    return "postgres";
  }

  /** Large objects go to oid columns, where the ORMs write bytea or text. */
  @Override
  public boolean largeObjectTypesFromOrm() {
    return true;
  }

  /** Plain bytes go to bytea, not to a large object. */
  @Override
  public java.util.Optional<String> plainBytesType() {
    return java.util.Optional.of("bytea");
  }

  @Override
  public java.util.Optional<String> micronautDataUuidDefault() {
    return java.util.Optional.of("gen_random_uuid()");
  }

  @Override
  public java.util.List<String> aliases() {
    return java.util.List.of("postgres", "pg");
  }

  /** PostgreSQL itself; CockroachDB and YugabyteDB report the same product name. */
  @Override
  public boolean acceptsConnection(Connection connection) throws SQLException {
    return super.acceptsConnection(connection) && !CockroachDialect.isCockroach(connection)
        && !YugabyteDialect.isYugabyte(connection);
  }

  @Override
  protected Set<String> reservedWords() {
    return RESERVED;
  }

  @Override
  protected String logicalType(SchemaModel.Column c, String logical) {
    return switch (logical) {
      case "varchar", "nvarchar" -> "varchar(" + length(c) + ")";
      case "text" -> "text";
      // Hibernate stores @Lob values as PostgreSQL large objects.
      case "clob", "blob" -> "oid";
      case "varbinary" -> "bytea";
      case "integer" -> "integer";
      case "bigint" -> "bigint";
      case "boolean" -> "boolean";
      case "decimal" -> numeric("numeric", c, "numeric(38,2)");
      case "double" -> "double precision";
      case "float" -> "real";
      case "uuid" -> "uuid";
      case "date" -> "date";
      case "time" -> "time(6)";
      case "timestamp" -> "timestamp(6)";
      case "timestamptz" -> "timestamp(6) with time zone";
      case "json" -> "jsonb";
      default -> null;
    };
  }

  /**
   * Non-blocking form of an operation on an existing table, for migrations marked
   * {@code -- migrax:no-transaction}: indexes are built CONCURRENTLY, unique constraints are
   * attached to a concurrently built index, and foreign keys and check constraints are added
   * NOT VALID and then validated without blocking writes.
   */
  @Override
  public String renderOnline(org.migrax.ops.Operation operation) {
    if (operation instanceof org.migrax.ops.AddIndex x && x.index().details().constraint()) {
      return "CREATE UNIQUE INDEX CONCURRENTLY " + q(x.index().name()) + " ON " + q(x.table())
          + " " + indexKeys(x.index()) + ";\nALTER TABLE " + q(x.table()) + " ADD CONSTRAINT "
          + q(x.index().name()) + " UNIQUE USING INDEX " + q(x.index().name());
    }
    if (operation instanceof org.migrax.ops.AddIndex x) {
      return "CREATE " + (x.index().unique() ? "UNIQUE " : "") + "INDEX CONCURRENTLY "
          + q(x.index().name()) + " ON " + q(x.table()) + " " + indexKeys(x.index());
    }
    if (operation instanceof org.migrax.ops.AddUnique x) {
      return "CREATE UNIQUE INDEX CONCURRENTLY " + q(x.name()) + " ON " + q(x.table())
          + " (" + q(x.column()) + ");\nALTER TABLE " + q(x.table()) + " ADD CONSTRAINT "
          + q(x.name()) + " UNIQUE USING INDEX " + q(x.name());
    }
    if (operation instanceof org.migrax.ops.AddForeignKey x) {
      return render(operation) + " NOT VALID;\nALTER TABLE " + q(x.table())
          + " VALIDATE CONSTRAINT " + q(x.fk().name());
    }
    if (operation instanceof org.migrax.ops.AddCheck x) {
      return render(operation) + " NOT VALID;\nALTER TABLE " + q(x.table())
          + " VALIDATE CONSTRAINT " + q(x.check().name());
    }
    return render(operation);
  }

  @Override
  public NameCase unquotedNames() {
    return NameCase.LOWER;
  }

  @Override
  public String quote(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  /** Emits only the clauses that changed, combined into one ALTER TABLE. */
  @Override
  protected String alterColumn(AlterColumn change) {
    SchemaModel.Column after = change.after();
    String column = " ALTER COLUMN " + q(after.name());
    List<String> clauses = new ArrayList<>();
    if (change.typeChanged() || change.sizeChanged()) {
      clauses.add(column + " TYPE " + renderType(after));
    }
    if (change.nullabilityChanged()) {
      clauses.add(column + (after.nullable() ? " DROP NOT NULL" : " SET NOT NULL"));
    }
    if (change.defaultChanged()) {
      clauses.add(column + (after.defaultValue() == null || after.defaultValue().isBlank()
          ? " DROP DEFAULT" : " SET DEFAULT " + after.defaultValue()));
    }
    if (change.before().identity() != after.identity()) {
      clauses.add(column + (after.identity()
          ? " ADD GENERATED BY DEFAULT AS IDENTITY" : " DROP IDENTITY IF EXISTS"));
    }
    if (clauses.isEmpty()) {
      clauses.add(column + " TYPE " + renderType(after));
    }
    return "ALTER TABLE " + q(change.table()) + String.join(",", clauses);
  }

  /** PostgreSQL's {@code lock_timeout}. */
  @Override
  public java.util.Optional<TableLockTimeoutSql> tableLockTimeout() {
    return java.util.Optional.of(LOCK_TIMEOUT);
  }

  private static final TableLockTimeoutSql LOCK_TIMEOUT = new TableLockTimeoutSql() {
    @Override
    public String read() {
      return "SHOW lock_timeout";
    }

    /** In milliseconds, at most the largest value PostgreSQL accepts (about 24 days). */
    @Override
    public String set(java.time.Duration timeout) {
      long millis = Math.min(Integer.MAX_VALUE, Math.max(1, timeout.toMillis()));
      return "SET lock_timeout = '" + millis + "ms'";
    }

    @Override
    public String restore(String value) {
      return "SET lock_timeout = '" + value.replace("'", "''") + "'";
    }

    /** SQLSTATE 55P03, lock_not_available. */
    @Override
    public boolean isTimeout(SQLException failure) {
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
          return true;
        }
      }
      return false;
    }
  };

  /** A session-level advisory lock. */
  @Override
  public AutoCloseable acquireMigrationLock(Connection connection, String resource)
      throws SQLException {
    long key = lockKey(resource);
    try (PreparedStatement statement =
             connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
      statement.setLong(1, key);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next() || !result.getBoolean(1)) {
          throw new MigrationLockHeldException("Another Migrax process is applying migrations.");
        }
      }
    }
    return () -> {
      try (PreparedStatement statement =
               connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
        statement.setLong(1, key);
        try (ResultSet result = statement.executeQuery()) {
          if (!result.next() || !result.getBoolean(1)) {
            throw new SQLException("Could not release the PostgreSQL migration lock.");
          }
        }
      }
    };
  }

  @Override
  public List<String> syncColumns(String table, String oldColumn, String newColumn) {
    String name = Dialect.syncTriggerName(table, newColumn, 63);
    String a = identifier(oldColumn);
    String b = identifier(newColumn);
    return List.of("CREATE FUNCTION " + name + "() RETURNS trigger AS $$\n"
        + "BEGIN\n"
        + "  IF TG_OP = 'INSERT' THEN\n"
        + "    IF NEW." + b + " IS NULL THEN NEW." + b + " := NEW." + a + "; END IF;\n"
        + "    IF NEW." + a + " IS NULL THEN NEW." + a + " := NEW." + b + "; END IF;\n"
        + "  ELSIF NEW." + b + " IS DISTINCT FROM OLD." + b + " THEN\n"
        + "    NEW." + a + " := NEW." + b + ";\n"
        + "  ELSIF NEW." + a + " IS DISTINCT FROM OLD." + a + " THEN\n"
        + "    NEW." + b + " := NEW." + a + ";\n"
        + "  END IF;\n"
        + "  RETURN NEW;\n"
        + "END\n"
        + "$$ LANGUAGE plpgsql",
        "CREATE TRIGGER " + name + " BEFORE INSERT OR UPDATE ON " + tableName(table)
            + " FOR EACH ROW EXECUTE FUNCTION " + name + "()");
  }

  @Override
  public List<String> dropSyncColumns(String table, String oldColumn, String newColumn) {
    String name = Dialect.syncTriggerName(table, newColumn, 63);
    return List.of("DROP TRIGGER " + name + " ON " + tableName(table),
        "DROP FUNCTION " + name + "()");
  }

  @Override
  public boolean updatableViews() {
    return true;
  }

  /** Renames the key in place: no new key is built, so nothing checks the table's rows. */
  @Override
  public String renameForeignKey(String table, String from, String to) {
    return "ALTER TABLE " + tableName(table) + " RENAME CONSTRAINT " + q(from) + " TO " + q(to);
  }

  @Override
  public boolean largeObjectsAreOids() {
    return true;
  }

  @Override
  public ScratchSetup scratch() {
    return new ScratchSetup("postgres:16-alpine", 5432,
        "jdbc:postgresql://127.0.0.1:{port}/migrax", "migrax", "migrax", 120,
        "POSTGRES_USER=migrax", "POSTGRES_PASSWORD=migrax", "POSTGRES_DB=migrax") {
      @Override
      public boolean hasVersionImages() {
        return true;
      }

      @Override
      public String versionImage(int major, int minor) {
        return major >= 12 ? "postgres:" + major + "-alpine" : null;
      }
    };
  }

  @Override
  public SchemaCatalog schemaCatalog() {
    return new Catalog();
  }

  /**
   * PostgreSQL's catalog, also CockroachDB's and YugabyteDB's: checks and comments in
   * {@code pg_catalog}, defaults with type casts.
   */
  static class Catalog extends SchemaCatalog {

    /** A PostgreSQL or CockroachDB type cast: ::character varying, :::INT8, ::numeric(10,2). */
    private static final Pattern POSTGRES_CAST = Pattern.compile(
        "(?i):{2,3}\\s*[a-z_][a-z0-9_ ]*(\\(\\s*\\d+(\\s*,\\s*\\d+)?\\s*\\))?(\\[])?");

    @Override
    public String defaultSchema(DatabaseMetaData metadata) {
      return "public";
    }

    @Override
    public void readChecksAndComments(Connection connection, String catalog, String schema,
                                      List<String> tables, Details details) {
      String namespace = schema == null ? "current_schema()" : "?";
      for (String[] row : query(connection, "SELECT rel.relname, con.conname, "
          + "pg_get_constraintdef(con.oid) FROM pg_constraint con JOIN pg_class rel ON rel.oid = "
          + "con.conrelid JOIN pg_namespace n ON n.oid = rel.relnamespace WHERE con.contype = 'c' "
          + "AND n.nspname = " + namespace, schema)) {
        details.addCheck(row[0], row[1], unwrapCheck(row[2]));
      }
      for (String[] row : query(connection, "SELECT c.relname, NULL, obj_description(c.oid, "
          + "'pg_class') FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE "
          + "c.relkind IN ('r', 'p') AND n.nspname = " + namespace + " UNION ALL SELECT "
          + "c.relname, a.attname, col_description(c.oid, a.attnum) FROM pg_class c JOIN "
          + "pg_namespace n ON n.oid = c.relnamespace JOIN pg_attribute a ON a.attrelid = c.oid "
          + "WHERE c.relkind IN ('r', 'p') AND a.attnum > 0 AND n.nspname = " + namespace,
          schema, schema)) {
        details.addComment(row[0], row[1], row[2]);
      }
    }

    /**
     * From {@code pg_index}: an entry whose {@code indkey} is 0 is an expression, which
     * {@code pg_get_indexdef} writes out; {@code indpred} holds a partial index's condition, and
     * {@code indnkeyatts} tells the keys from the included columns. A key's options are written
     * as {@code pg_get_indexdef} writes them: a collation other than the column's, an operator
     * class other than the type's default, {@code DESC}, and {@code NULLS} when not the default
     * for that direction. {@code indnullsnotdistinct} (PostgreSQL 15+) is read through
     * {@code to_jsonb} so the query runs on older servers too.
     */
    @Override
    public Map<String, IndexDefinition> indexDefinitions(Connection connection, String schema,
                                                         String table) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, Map<Integer, String>> expressions = new LinkedHashMap<>();
      Map<String, Map<Integer, String>> options = new LinkedHashMap<>();
      Map<String, String[]> indexes = new LinkedHashMap<>();
      for (String[] row : query(connection, "SELECT i.relname, k.n, "
          + "pg_get_indexdef(x.indexrelid, k.n, true), x.indkey[k.n - 1] = 0, "
          + "pg_get_expr(x.indpred, x.indrelid, true), x.indnkeyatts, quote_ident(am.amname), "
          + "x.indoption[k.n - 1], CASE WHEN opc.opcdefault THEN NULL "
          + "WHEN pg_opclass_is_visible(opc.oid) THEN quote_ident(opc.opcname) "
          + "ELSE quote_ident(ons.nspname) || '.' || quote_ident(opc.opcname) END, "
          + "CASE WHEN a.attnum IS NOT NULL AND x.indcollation[k.n - 1] <> 0 "
          + "AND x.indcollation[k.n - 1] <> a.attcollation THEN CASE "
          + "WHEN pg_collation_is_visible(co.oid) THEN quote_ident(co.collname) "
          + "ELSE quote_ident(cns.nspname) || '.' || quote_ident(co.collname) END END, "
          + "to_jsonb(x) ->> 'indnullsnotdistinct', EXISTS (SELECT 1 FROM pg_constraint pc "
          + "WHERE pc.conindid = x.indexrelid AND pc.contype = 'u') FROM pg_index x "
          + "JOIN pg_class i ON i.oid = x.indexrelid JOIN pg_am am ON am.oid = i.relam "
          + "JOIN pg_class t ON t.oid = x.indrelid "
          + "JOIN pg_namespace n ON n.oid = t.relnamespace "
          + "CROSS JOIN LATERAL generate_series(1, x.indnkeyatts) AS k(n) "
          + "LEFT JOIN pg_opclass opc ON opc.oid = x.indclass[k.n - 1] "
          + "LEFT JOIN pg_namespace ons ON ons.oid = opc.opcnamespace "
          + "LEFT JOIN pg_attribute a ON a.attrelid = x.indrelid "
          + "AND a.attnum = x.indkey[k.n - 1] AND x.indkey[k.n - 1] <> 0 "
          + "LEFT JOIN pg_collation co ON co.oid = x.indcollation[k.n - 1] "
          + "LEFT JOIN pg_namespace cns ON cns.oid = co.collnamespace "
          + "WHERE t.relname = ? AND n.nspname = " + namespace + " ORDER BY 1, 2",
          table, schema)) {
        int position = Integer.parseInt(row[1]);
        indexes.putIfAbsent(row[0], row);
        if (isTrue(row[3])) {
          expressions.computeIfAbsent(row[0], name -> new LinkedHashMap<>())
              .put(position, row[2]);
        }
        String keyOption = keyOption(row[9], row[8],
            row[7] == null ? 0 : Integer.parseInt(row[7]));
        if (!keyOption.isEmpty()) {
          options.computeIfAbsent(row[0], name -> new LinkedHashMap<>()).put(position, keyOption);
        }
      }
      Map<String, IndexDefinition> definitions = new LinkedHashMap<>();
      indexes.forEach((name, row) -> definitions.put(name, new IndexDefinition(
          expressions.getOrDefault(name, Map.of()), row[4], Integer.parseInt(row[5]),
          "btree".equals(row[6]) ? null : row[6], options.getOrDefault(name, Map.of()),
          isTrue(row[10]), isTrue(row[11]))));
      return definitions;
    }

    private static boolean isTrue(String value) {
      return "t".equals(value) || "true".equals(value);
    }

    /**
     * The text after an index key: its collation, operator class and order. In
     * {@code indoption}, bit 1 is DESC and bit 2 NULLS FIRST; nulls come last ascending and first
     * descending unless told otherwise.
     */
    static String keyOption(String collation, String operatorClass, int flags) {
      boolean descending = (flags & 1) != 0;
      boolean nullsFirst = (flags & 2) != 0;
      List<String> parts = new ArrayList<>();
      if (collation != null) {
        parts.add("COLLATE " + collation);
      }
      if (operatorClass != null) {
        parts.add(operatorClass);
      }
      if (descending) {
        parts.add("DESC");
      }
      if (descending && !nullsFirst) {
        parts.add("NULLS LAST");
      } else if (!descending && nullsFirst) {
        parts.add("NULLS FIRST");
      }
      return String.join(" ", parts);
    }

    /** Functions, procedures, triggers, views and types of the schema, extensions' left out. */
    @Override
    public Map<String, List<String>> otherObjects(Connection connection, String schema) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, List<String>> objects = new LinkedHashMap<>();
      // pg_proc.prokind: f a function, p a procedure.
      for (String[] routine : List.of(new String[] {"f", "function"},
          new String[] {"p", "procedure"})) {
        add(objects, routine[1], query(connection, "SELECT p.proname FROM pg_proc p "
            + "JOIN pg_namespace n ON n.oid = p.pronamespace WHERE p.prokind = '"
            + routine[0] + "' AND n.nspname = " + namespace
            + notExtension("p.oid", "pg_proc") + " ORDER BY 1", schema));
      }
      add(objects, "trigger", query(connection, "SELECT c.relname || '.' || t.tgname "
          + "FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n "
          + "ON n.oid = c.relnamespace WHERE NOT t.tgisinternal AND n.nspname = " + namespace
          + " ORDER BY 1", schema));
      add(objects, "view", query(connection, "SELECT c.relname FROM pg_class c JOIN "
          + "pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind IN ('v', 'm') AND "
          + "n.nspname = " + namespace + notExtension("c.oid", "pg_class") + " ORDER BY 1",
          schema));
      add(objects, "type", query(connection, "SELECT t.typname FROM pg_type t JOIN "
          + "pg_namespace n ON n.oid = t.typnamespace WHERE t.typtype IN ('e', 'd') AND "
          + "n.nspname = " + namespace + notExtension("t.oid", "pg_type") + " ORDER BY 1",
          schema));
      return objects;
    }

    /**
     * A condition: the object (its oid in {@code catalog}) belongs to no extension. The catalog
     * is checked too, as oids are only unique within one.
     */
    private static String notExtension(String oid, String catalog) {
      return " AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = " + oid
          + " AND d.classid = '" + catalog + "'::regclass AND d.deptype = 'e')";
    }

    private static void add(Map<String, List<String>> objects, String kind, List<String[]> rows) {
      if (!rows.isEmpty()) {
        objects.put(kind, rows.stream().map(row -> row[0]).toList());
      }
    }

    /** Sequences without an owning column ({@code pg_depend} 'a' or 'i'), from pg_sequence. */
    @Override
    public Map<String, SchemaModel.Sequence> standaloneSequences(Connection connection,
                                                                 String schema) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, SchemaModel.Sequence> sequences = new LinkedHashMap<>();
      for (String[] row : query(connection, "SELECT c.relname, s.seqstart, s.seqincrement "
          + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
          + "JOIN pg_sequence s ON s.seqrelid = c.oid WHERE c.relkind = 'S' AND n.nspname = "
          + namespace + " AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid = c.oid "
          + "AND d.deptype IN ('a', 'i'))", schema)) {
        sequences.put(row[0].toLowerCase(Locale.ROOT), new SchemaModel.Sequence(row[0],
            Long.valueOf(row[1]), Long.valueOf(row[2])));
      }
      return sequences;
    }

    /** The schema's own functions by {@code pg_get_functiondef}, those of extensions left out. */
    @Override
    public List<String> functionDefinitions(Connection connection, String schema,
                                            SchemaModel model) {
      String namespace = schema == null ? "current_schema()" : "?";
      String own = "FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace "
          + "WHERE p.prokind = 'f' AND n.nspname = " + namespace + " AND NOT EXISTS (SELECT 1 "
          + "FROM pg_depend d WHERE d.objid = p.oid AND d.deptype = 'e')";
      // The schema's own function names, once; names in SQL text are matched in lower case, as
      // PostgreSQL stores unquoted ones (OU_PATH_JOIN is ou_path_join).
      Set<String> functions = new HashSet<>();
      for (String[] row : query(connection, "SELECT DISTINCT p.proname " + own, schema)) {
        functions.add(row[0]);
      }
      Deque<String> todo = new ArrayDeque<>();
      Set<String> seen = new HashSet<>();
      for (String name : calledNames(model)) {
        String key = name.toLowerCase(Locale.ROOT);
        if (functions.contains(key) && seen.add(key)) {
          todo.add(key);
        }
      }
      List<String> definitions = new ArrayList<>();
      // The functions called, then the ones their bodies call, until no new one turns up.
      while (!todo.isEmpty()) {
        String name = todo.removeFirst();
        for (String[] row : query(connection, "SELECT pg_get_functiondef(p.oid) " + own
            + " AND p.proname = ? ORDER BY p.oid",
            schema == null ? new String[] {name} : new String[] {schema, name})) {
          String definition = row[0].strip();
          definitions.add(definition);
          for (String called : calledNames(definition)) {
            String key = called.toLowerCase(Locale.ROOT);
            if (functions.contains(key) && seen.add(key)) {
              todo.addLast(key);
            }
          }
        }
      }
      if (definitions.isEmpty()) {
        return List.of();
      }
      // They come before the tables: a LANGUAGE sql function that reads one, or calls one
      // created later, would otherwise fail (pg_dump does the same). The setting lasts for the
      // session until the RESET; where DDL runs outside a transaction (YugabyteDB), a baseline
      // that fails in between leaves it off on that connection, which only skips body checks.
      List<String> statements = new ArrayList<>();
      statements.add("SET check_function_bodies = false");
      statements.addAll(definitions);
      statements.add("RESET check_function_bodies");
      return statements;
    }

    /** {@code attgenerated} names the generated columns: 's' stored, 'v' virtual (18+). */
    @Override
    public Map<String, SchemaModel.Generated> generatedColumns(Connection connection,
                                                               String schema, String table) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, SchemaModel.Generated> generated = new LinkedHashMap<>();
      // attgenerated: 's' stored, 'v' virtual (PostgreSQL 18).
      for (String[] row : query(connection, "SELECT a.attname, a.attgenerated, "
          + "pg_get_expr(d.adbin, d.adrelid) FROM pg_attribute a "
          + "JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
          + "JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum "
          + "WHERE c.relname = ? AND n.nspname = " + namespace
          + " AND a.attnum > 0 AND NOT a.attisdropped AND a.attgenerated IN ('s', 'v')",
          table, schema)) {
        generated.put(row[0], new SchemaModel.Generated(row[2], "s".equals(row[1])));
      }
      return generated;
    }

    /**
     * {@code format_type} of the columns whose type the general types would change: arrays,
     * {@code character(n)}, {@code json} (written back as {@code jsonb} otherwise), intervals,
     * times and timestamps not declared with the general types' precision 6 (also those
     * declared without one, as {@code timestamp}), ranges, money,
     * network, geometric and bit-string types, and base types of extensions ({@code citext},
     * {@code vector}, {@code geometry}). Enums,
     * domains and composite types are left to the general types: a new database would need
     * their {@code CREATE TYPE} first.
     */
    @Override
    public Map<String, String> exactColumnTypes(Connection connection, String schema,
                                                String table) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, String> types = new LinkedHashMap<>();
      for (String[] row : query(connection, "SELECT a.attname, "
          + "format_type(a.atttypid, a.atttypmod) FROM pg_attribute a "
          + "JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
          + "JOIN pg_type t ON t.oid = a.atttypid LEFT JOIN pg_type e ON e.oid = t.typelem "
          + "AND t.typcategory = 'A' WHERE c.relname = ? AND n.nspname = " + namespace
          + " AND a.attnum > 0 AND NOT a.attisdropped AND ("
          + "(t.typcategory = 'A' AND e.typtype IN ('b', 'r') AND e.typcategory <> 'E') "
          + "OR (t.typtype IN ('b', 'r') AND t.typcategory <> 'A' "
          + "AND (t.typcategory IN ('G', 'I', 'R', 'T', 'V') "
          + "OR t.typname IN ('bpchar', 'json', 'xml', 'money', 'timetz', 'tsvector', "
          + "'tsquery') OR t.typname IN ('time', 'timestamp', 'timestamptz') "
          + "AND a.atttypmod <> 6 OR t.typnamespace <> 'pg_catalog'::regnamespace)))",
          table, schema)) {
        types.put(row[0], row[1]);
      }
      return types;
    }

    /**
     * The driver takes the column from {@code pg_get_indexdef} and drops the outer quotes only:
     * a quote in the name stays doubled ({@code we""ird} for {@code we"ird}).
     */
    @Override
    public String indexColumnName(String reported) {
      return reported.replace("\"\"", "\"");
    }

    /** Partitioned tables are tables too; the driver reports them as PARTITIONED TABLE. */
    @Override
    public String[] tableTypes() {
      return new String[] {"TABLE", "PARTITIONED TABLE"};
    }

    /** Tables with {@code relispartition} (PostgreSQL 10 and newer). */
    @Override
    public Set<String> partitions(Connection connection, String schema) {
      return relationNames(connection, schema, "", "c.relispartition AND ");
    }

    /**
     * Partitions of the schema's partitioned tables that live in another schema, at every
     * level ({@code pg_partition_tree}, PostgreSQL 12 and newer).
     */
    @Override
    public Map<String, String> partitionsElsewhere(Connection connection, String schema) {
      String namespace = schema == null ? "current_schema()" : "?";
      Map<String, String> partitions = new TreeMap<>();
      for (String[] row : query(connection, "SELECT pn.nspname || '.' || c.relname, p.relname "
          + "FROM pg_class p JOIN pg_namespace n ON n.oid = p.relnamespace "
          + "CROSS JOIN LATERAL pg_partition_tree(p.oid) t JOIN pg_class c ON c.oid = t.relid "
          + "JOIN pg_namespace pn ON pn.oid = c.relnamespace WHERE p.relkind = 'p' "
          + "AND NOT p.relispartition AND pn.nspname <> n.nspname AND n.nspname = "
          + namespace, schema)) {
        partitions.put(row[0], row[1]);
      }
      return partitions;
    }

    /** Foreign keys with a parent key ({@code conparentid}, PostgreSQL 11 and newer). */
    @Override
    public Set<String> derivedForeignKeys(Connection connection, String schema, String table) {
      String namespace = schema == null ? "current_schema()" : "?";
      Set<String> names = new HashSet<>();
      for (String[] row : query(connection, "SELECT con.conname FROM pg_constraint con "
          + "JOIN pg_class rel ON rel.oid = con.conrelid JOIN pg_namespace n "
          + "ON n.oid = rel.relnamespace WHERE con.contype = 'f' AND con.conparentid <> 0 "
          + "AND rel.relname = ? AND n.nspname = " + namespace, table, schema)) {
        names.add(row[0]);
      }
      return names;
    }

    /** Objects with an extension dependency ({@code deptype 'e'}) in {@code pg_depend}. */
    @Override
    public Set<String> extensionObjects(Connection connection, String schema) {
      return relationNames(connection, schema, "JOIN pg_depend d ON d.objid = c.oid AND "
          + "d.classid = 'pg_class'::regclass AND d.deptype = 'e' ", "");
    }

    /** Names in {@code pg_class} of a schema, with a join and a condition added. */
    private static Set<String> relationNames(Connection connection, String schema, String join,
                                             String condition) {
      String namespace = schema == null ? "current_schema()" : "?";
      Set<String> names = new HashSet<>();
      for (String[] row : query(connection, "SELECT c.relname FROM pg_class c JOIN pg_namespace n "
          + "ON n.oid = c.relnamespace " + join + "WHERE " + condition + "n.nspname = "
          + namespace, schema)) {
        names.add(row[0]);
      }
      return names;
    }

    @Override
    public String columnDefault(String logicalType, String value) {
      return withoutCasts(value).strip();
    }

    /** The default without type casts, leaving text inside quotes as it is. */
    private static String withoutCasts(String value) {
      // Parts at odd positions are inside quotes; '' inside a literal adds an empty part.
      String[] parts = value.split("'", -1);
      StringBuilder result = new StringBuilder();
      for (int i = 0; i < parts.length; i++) {
        if (i > 0) {
          result.append('\'');
        }
        result.append(i % 2 == 0 ? POSTGRES_CAST.matcher(parts[i]).replaceAll("") : parts[i]);
      }
      return result.toString();
    }
  }
}
