package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.util.Log;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * MySQL database dialect; MariaDB extends it.
 *
 * @since 0.1.0
 */
public class MySqlDialect extends AbstractDialect {
  private static final Set<String> RESERVED = Set.of(
      "accessible", "add", "analyze", "before", "bigint", "binary", "blob", "both", "call",
      "cascade", "change", "char", "character", "collate", "condition", "continue", "convert",
      "cume_dist", "cursor", "database", "databases", "dec", "decimal", "declare", "delayed",
      "dense_rank", "describe", "distinctrow", "div", "double", "dual", "each", "elseif",
      "enclosed", "escaped", "exit", "explain", "first_value", "float", "force", "fulltext",
      "generated", "get", "groups", "high_priority", "if", "ignore", "index", "infile", "inout",
      "int", "integer", "interval", "iterate", "key", "keys", "kill", "lag", "last_value",
      "lateral", "lead", "leading", "leave", "limit", "linear", "lines", "load", "lock", "long",
      "loop", "low_priority", "match", "maxvalue", "mod", "modifies", "nth_value", "ntile",
      "numeric", "of", "optimize", "option", "out", "outfile", "over", "partition",
      "percent_rank", "precision", "procedure", "purge", "range", "rank", "read", "reads", "real",
      "recursive", "regexp", "release", "rename", "repeat", "replace", "require", "restrict",
      "return", "revoke", "rlike", "row", "row_number", "rows", "schema", "schemas",
      "separator", "show", "signal", "smallint", "spatial", "specific", "sql", "sqlexception",
      "sqlstate", "sqlwarning", "ssl", "starting", "stored", "straight_join", "system",
      "terminated", "tinyint", "trailing", "trigger", "undo", "unlock", "unsigned", "usage",
      "varbinary", "varchar", "varying", "virtual", "while", "window", "write", "xor",
      "zerofill");

  @Override
  public String id() {
    return "mysql";
  }

  @Override
  protected Set<String> reservedWords() {
    return RESERVED;
  }

  /** Unless the session's sql_mode has NO_BACKSLASH_ESCAPES. */
  @Override
  public boolean backslashEscapes() {
    return true;
  }

  @Override
  public boolean backslashEscapes(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
         ResultSet result = statement.executeQuery("SELECT @@SESSION.sql_mode")) {
      return !result.next() || !result.getString(1).toUpperCase(Locale.ROOT)
          .contains("NO_BACKSLASH_ESCAPES");
    }
  }

  @Override
  public boolean schemasAreDatabases() {
    return true;
  }

  @Override
  public java.util.Optional<String> tableSizeQuery() {
    return java.util.Optional.of("SELECT table_rows, data_length + index_length "
        + "FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?");
  }

  /** The MySQL driver also reaches TiDB. */
  @Override
  public boolean urlReachesOtherDatabases() {
    return true;
  }

  /** The databases whose Hibernate dialects MySQL, MariaDB and TiDB applications use. */
  private static final Set<String> HIBERNATE_FAMILY = Set.of("mysql", "mariadb", "tidb");

  /** MySQL, MariaDB and TiDB applications name each other's Hibernate dialects. */
  @Override
  public boolean usesHibernateDialect(String className, int hibernateMajor) {
    return super.usesHibernateDialect(className, hibernateMajor)
        || HibernateDialectNames.named(className, HIBERNATE_FAMILY);
  }

  /**
   * Hibernate 5's unversioned MySQLDialect describes very old servers; its resolver picks
   * MySQL8Dialect for current ones. Hibernate 5.0 to 5.2 don't have that class yet, so the newest
   * one they have is used there.
   */
  @Override
  public java.util.List<String> hibernateDialects(int hibernateMajor) {
    if (hibernateMajor == 4) {
      return java.util.List.of("org.hibernate.dialect.MySQL5InnoDBDialect");
    }
    if (hibernateMajor == 5) {
      return java.util.List.of("org.hibernate.dialect.MySQL8Dialect",
          "org.hibernate.dialect.MySQL57Dialect", "org.hibernate.dialect.MySQL57InnoDBDialect");
    }
    return java.util.List.of("org.hibernate.dialect.MySQLDialect");
  }

  @Override
  public String eclipseLinkPlatform() {
    return "org.eclipse.persistence.platform.database.MySQLPlatform";
  }

  @Override
  public String openJpaDictionary() {
    return "mysql";
  }

  /** Table names are case-sensitive on Linux. */
  @Override
  public boolean caseSensitiveTableNames() {
    return true;
  }

  /** Migrax's blob holds 64 KB; the ORMs pick larger types. */
  @Override
  public boolean largeObjectTypesFromOrm() {
    return true;
  }

  /** Micronaut Data's MySQL dialect (also used for MariaDB and TiDB) keeps UUIDs as text. */
  @Override
  public boolean micronautDataTextUuids() {
    return true;
  }

  /** MySQL has no sequences: Hibernate keeps them as tables. */
  @Override
  public boolean hibernateSequencesAreTables() {
    return true;
  }

  @Override
  public java.util.Optional<String> unenforcedChecks(Connection connection) throws SQLException {
    return ignoresChecks(connection.getMetaData().getDatabaseProductVersion())
        ? java.util.Optional.of("MySQL before 8.0.16 accepts them but doesn't enforce them; "
            + "the entities' @Check conditions are not checked on this server")
        : java.util.Optional.empty();
  }

  /** MySQL before 8.0.16 parses check constraints and ignores them. MariaDB enforces them. */
  static boolean ignoresChecks(String version) {
    if (version == null || version.toLowerCase(java.util.Locale.ROOT).contains("mariadb")
        || version.contains("TiDB")) {
      return false;
    }
    java.util.regex.Matcher matcher =
        java.util.regex.Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)").matcher(version);
    if (!matcher.find()) {
      return false;
    }
    int major = Integer.parseInt(matcher.group(1));
    int minor = Integer.parseInt(matcher.group(2));
    int patch = Integer.parseInt(matcher.group(3));
    return major < 8 || major == 8 && minor == 0 && patch < 16;
  }

  /** MySQL itself (or MariaDB); TiDB reports the same product name. */
  @Override
  public boolean acceptsConnection(Connection connection) throws SQLException {
    return super.acceptsConnection(connection) && !TidbDialect.isTidb(connection);
  }

  /** DDL statements commit at once. */
  @Override
  public boolean transactionalDdl() {
    return false;
  }

  @Override
  public ScriptTool scriptTool() {
    return MYSQL_CLIENT;
  }

  /** The mysql client: no transactions; a routine body is sent between DELIMITER lines. */
  private static final ScriptTool MYSQL_CLIENT = new ScriptTool() {
    @Override
    public String runCommand() {
      return "mysql <database> < <this file>";
    }

    @Override
    public boolean transactions() {
      return false;
    }

    @Override
    public String useSchema(String schema) {
      return "USE " + ScriptNames.schema(schema, ScriptNames.PLAIN, '`');
    }

    @Override
    public String terminate(String statement, boolean procedural) {
      return statement.contains(";") ? "DELIMITER $$\n" + statement + "$$\nDELIMITER ;\n"
          : statement + ";\n";
    }
  };

  @Override
  protected String logicalType(SchemaModel.Column c, String logical) {
    return switch (logical) {
      case "varchar", "nvarchar" -> "varchar(" + length(c) + ")";
      case "text", "clob" -> "longtext";
      case "varbinary" -> "varbinary(" + length(c) + ")";
      case "integer" -> "int";
      case "bigint" -> "bigint";
      case "boolean" -> "bit";
      case "decimal" -> numeric("decimal", c, "decimal(38,2)");
      case "double" -> "double";
      case "float" -> "float";
      case "uuid" -> uuidType();
      case "date" -> "date";
      case "time" -> "time";
      case "timestamp", "timestamptz" -> "datetime(6)";
      case "blob" -> "longblob";
      case "json" -> "json";
      default -> null;
    };
  }

  /** Hibernate 6 stores UUIDs in MySQL as binary(16). */
  protected String uuidType() {
    return "binary(16)";
  }

  @Override
  protected String identityType(SchemaModel.Column c) {
    return renderType(c) + " AUTO_INCREMENT";
  }

  @Override
  public String quote(String identifier) {
    return "`" + identifier.replace("`", "``") + "`";
  }

  /**
   * MySQL has no sequences. Hibernate emulates them with a one-row table holding
   * {@code next_val}, so Migrax creates the same table.
   */
  @Override
  protected String createSequence(SchemaModel.Sequence s) {
    return "CREATE TABLE " + q(s.name()) + " (next_val bigint)" + ";\n"
        + "INSERT INTO " + q(s.name()) + " VALUES (" + s.initialValue() + ")";
  }

  @Override
  protected String dropSequence(String name) {
    return "DROP TABLE " + q(name);
  }

  @Override
  protected String sequenceDefault(String name) {
    return null;
  }

  @Override
  protected String alterColumn(String table, SchemaModel.Column before, SchemaModel.Column after) {
    return "ALTER TABLE " + q(table) + " MODIFY COLUMN " + column(after);
  }

  /**
   * A column's comment is part of its definition here: MODIFY COLUMN without it would remove
   * the comment, so every definition carries it.
   */
  @Override
  protected String column(SchemaModel.Column c) {
    return super.column(c) + (c.comment() == null ? "" : " COMMENT " + commentValue(c.comment()));
  }

  /**
   * Text as a string literal here. MySQL, MariaDB and TiDB read a backslash in a string as an
   * escape (unless sql_mode has NO_BACKSLASH_ESCAPES): {@code 'x\'} doesn't end the string, so
   * text with a backslash could end it later and turn the rest into SQL. Doubling it keeps the
   * text as written. With NO_BACKSLASH_ESCAPES it is still safe, but the text reads back with
   * doubled backslashes.
   */
  static String quoted(String value) {
    return literal(value.replace("\\", "\\\\"));
  }

  @Override
  protected String tableComment(String table, String comment) {
    return "ALTER TABLE " + q(table) + " COMMENT = " + commentValue(comment == null ? "" : comment);
  }

  @Override
  protected String columnComment(String table, SchemaModel.Column column, String comment) {
    return "ALTER TABLE " + q(table) + " MODIFY COLUMN " + column(column);
  }

  /** MySQL 8.0.16+; MariaDB uses DROP CONSTRAINT. */
  @Override
  protected String dropCheck(String table, String name) {
    return "ALTER TABLE " + q(table) + " DROP CHECK " + q(name);
  }

  /**
   * Column comments of new tables, new columns and changed columns are already in their
   * definitions; a separate statement would only repeat them.
   */
  @Override
  public java.util.List<org.migrax.ops.Operation> prepare(
      java.util.List<org.migrax.ops.Operation> operations, SchemaModel before,
      SchemaModel after) {
    java.util.Set<String> defined = new java.util.HashSet<>();
    for (org.migrax.ops.Operation operation : operations) {
      if (operation instanceof org.migrax.ops.CreateTable x) {
        x.table().columns().forEach(c -> defined.add(x.table().name() + "." + c.name()));
      } else if (operation instanceof org.migrax.ops.AddColumn x) {
        defined.add(x.table() + "." + x.column().name());
      } else if (operation instanceof org.migrax.ops.AlterColumn x) {
        defined.add(x.table() + "." + x.after().name());
      }
    }
    return operations.stream().filter(operation -> !(operation
        instanceof org.migrax.ops.SetComment x && x.column() != null
        && defined.contains(x.table() + "." + x.column().name()))).toList();
  }

  @Override
  protected String renameTable(String from, String to) {
    return "RENAME TABLE " + q(from) + " TO " + q(to);
  }

  @Override
  protected String dropPrimaryKey(String table, String constraintName) {
    return "ALTER TABLE " + q(table) + " DROP PRIMARY KEY";
  }

  @Override
  protected String dropIndex(String table, String name) {
    return "DROP INDEX " + q(name) + " ON " + q(table);
  }

  @Override
  protected String dropForeignKey(String table, String name) {
    return "ALTER TABLE " + q(table) + " DROP FOREIGN KEY " + q(name);
  }

  @Override
  protected String dropUnique(String table, String name) {
    return "ALTER TABLE " + q(table) + " DROP INDEX " + q(name);
  }

  /** A named user lock (GET_LOCK), held by the session. */
  @Override
  public AutoCloseable acquireMigrationLock(Connection connection, String resource)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
      statement.setString(1, resource);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next() || result.getInt(1) != 1) {
          throw new MigrationLockHeldException("Another Migrax process is applying migrations.");
        }
      }
    }
    return () -> {
      try (PreparedStatement statement =
               connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
        statement.setString(1, resource);
        try (ResultSet result = statement.executeQuery()) {
          if (!result.next() || result.getInt(1) != 1) {
            throw new SQLException("Could not release the MySQL migration lock.");
          }
        }
      }
    };
  }

  /** Two triggers: MySQL has one trigger per event and timing. */
  @Override
  public java.util.List<String> syncColumns(String table, String oldColumn, String newColumn) {
    String name = Dialect.syncTriggerName(table, newColumn, 62);
    String a = identifier(oldColumn);
    String b = identifier(newColumn);
    return java.util.List.of("CREATE TRIGGER " + name + "_i BEFORE INSERT ON "
        + tableName(table) + " FOR EACH ROW\n"
        + "BEGIN\n"
        + "  IF NEW." + b + " IS NULL THEN SET NEW." + b + " = NEW." + a + "; END IF;\n"
        + "  IF NEW." + a + " IS NULL THEN SET NEW." + a + " = NEW." + b + "; END IF;\n"
        + "END",
        "CREATE TRIGGER " + name + "_u BEFORE UPDATE ON " + tableName(table)
            + " FOR EACH ROW\n"
            + "BEGIN\n"
            + "  IF NOT (NEW." + b + " <=> OLD." + b + ") THEN SET NEW." + a + " = NEW." + b
            + ";\n"
            + "  ELSEIF NOT (NEW." + a + " <=> OLD." + a + ") THEN SET NEW." + b + " = NEW." + a
            + ";\n"
            + "  END IF;\n"
            + "END");
  }

  @Override
  public java.util.List<String> dropSyncColumns(String table, String oldColumn,
                                                String newColumn) {
    String name = Dialect.syncTriggerName(table, newColumn, 62);
    return java.util.List.of("DROP TRIGGER " + name + "_i", "DROP TRIGGER " + name + "_u");
  }

  @Override
  public boolean updatableViews() {
    return true;
  }

  @Override
  public ScratchSetup scratch() {
    return new ScratchSetup("mysql:8.4", 3306,
        "jdbc:mysql://127.0.0.1:{port}/migrax?allowPublicKeyRetrieval=true&useSSL=false",
        "root", "migrax", 180, "MYSQL_ROOT_PASSWORD=migrax", "MYSQL_DATABASE=migrax") {
      @Override
      public boolean hasVersionImages() {
        return true;
      }

      @Override
      public String versionImage(int major, int minor) {
        return major >= 8 ? "mysql:" + major + "." + minor : null;
      }
    };
  }

  @Override
  public SchemaCatalog schemaCatalog() {
    return new Catalog(true);
  }

  /**
   * MySQL's catalog, also MariaDB's and TiDB's: checks and comments in
   * {@code information_schema} of the connection's database, timestamps read with their
   * precision.
   */
  static class Catalog extends SchemaCatalog {

    private final boolean bareTextDefaults;

    /**
     * A MySQL family catalog.
     *
     * @param bareTextDefaults whether the driver reports a text default without its quotes
     */
    Catalog(boolean bareTextDefaults) {
      this.bareTextDefaults = bareTextDefaults;
    }

    /**
     * information_schema's generation expression, with quotes escaped as in check conditions
     * ({@link #unescape}); EXTRA says STORED or VIRTUAL (PERSISTENT on old MariaDB).
     */
    @Override
    public java.util.Map<String, SchemaModel.Generated> generatedColumns(
        Connection connection, String schema, String table) {
      java.util.Map<String, SchemaModel.Generated> generated = new java.util.LinkedHashMap<>();
      for (String[] row : query(connection, "SELECT column_name, generation_expression, extra "
          + "FROM information_schema.columns WHERE table_schema = "
          + (schema == null ? "DATABASE()" : "?") + " AND table_name = ? "
          + "AND generation_expression IS NOT NULL AND generation_expression <> ''",
          schema == null ? new String[] {table} : new String[] {schema, table})) {
        String extra = row[2] == null ? "" : row[2].toUpperCase(java.util.Locale.ROOT);
        generated.put(row[0], new SchemaModel.Generated(unescape(row[1]),
            extra.contains("STORED") || extra.contains("PERSISTENT")));
      }
      return generated;
    }

    /** InnoDB creates an index named like the foreign key when the key has none. */
    @Override
    public boolean indexesForeignKeys() {
      return true;
    }

    /** A schema is a database here, and the driver reads the one named as the catalog. */
    @Override
    public String catalogFor(Connection connection, String schema) throws SQLException {
      return schema == null || schema.isBlank() ? connection.getCatalog() : schema.trim();
    }

    /** A UNIQUE KEY is a unique index named by the index. */
    @Override
    public boolean uniqueKeysAreIndexes() {
      return true;
    }

    /** MariaDB and TiDB list sequences as tables; MySQL has none. */
    @Override
    public List<String> sequencesIn(Connection connection, String catalog, String schema)
        throws SQLException {
      return catalog == null ? List.of() : names(connection, "SELECT table_name FROM "
          + "information_schema.tables WHERE table_type = 'SEQUENCE' AND table_schema = ?",
          catalog);
    }

    /**
     * The standard view where the server has it (TiDB), and the sequences MariaDB and TiDB list
     * as tables of the connection's database.
     */
    @Override
    public List<String> sequenceNames(Connection connection) throws SQLException {
      List<String> found = new ArrayList<>();
      try {
        // Only where the view exists: on MySQL the failed query made the MariaDB driver log a
        // warning of its own.
        if (!names(connection, "SELECT table_name FROM information_schema.tables WHERE "
            + "UPPER(table_schema) = 'INFORMATION_SCHEMA' AND UPPER(table_name) = 'SEQUENCES'")
            .isEmpty()) {
          found.addAll(super.sequenceNames(connection));
        }
      } catch (SQLException e) {
        Log.debug("No information_schema.sequences: {}", e.getMessage());
      }
      try {
        found.addAll(names(connection, "SELECT table_name FROM information_schema.tables WHERE "
            + "table_type = 'SEQUENCE' AND table_schema = DATABASE()"));
      } catch (SQLException e) {
        Log.debug("No sequences listed as tables: {}", e.getMessage());
      }
      return found;
    }

    /**
     * Every column's type as the database declares it ({@code COLUMN_TYPE}: {@code tinyint(1)},
     * {@code char(1)}, {@code text}, {@code bigint(20) unsigned}, {@code enum(...)}), which MySQL,
     * MariaDB and TiDB all take back as it is; the general types would write {@code bit(1)},
     * {@code varchar(1)} and {@code longtext} instead.
     */
    @Override
    public java.util.Map<String, String> exactColumnTypes(Connection connection, String schema,
                                                String table) {
      java.util.Map<String, String> types = new java.util.LinkedHashMap<>();
      for (String[] row : query(connection, "SELECT COLUMN_NAME, COLUMN_TYPE FROM "
          + "information_schema.COLUMNS WHERE TABLE_SCHEMA = COALESCE(?, DATABASE()) "
          + "AND TABLE_NAME = ?", schema, table)) {
        types.put(row[0], row[1]);
      }
      return types;
    }

    @Override
    public void readChecksAndComments(Connection connection, String catalog, String schema,
                                      List<String> tables, Details details) {
      // MySQL's schemas are databases: the connection's catalog is the one read.
      String owner = catalog;
      readChecks(connection, owner, tables, details);
      for (String[] row : query(connection, "SELECT TABLE_NAME, NULL, TABLE_COMMENT FROM "
          + "information_schema.TABLES WHERE TABLE_SCHEMA = ? UNION ALL SELECT TABLE_NAME, "
          + "COLUMN_NAME, COLUMN_COMMENT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ?",
          owner, owner)) {
        details.addComment(row[0], row[1], row[2]);
      }
    }

    /** The checks of the tables in the database {@code owner}. */
    void readChecks(Connection connection, String owner, List<String> tables, Details details) {
      addChecks(connection, "SELECT tc.TABLE_NAME, tc.CONSTRAINT_NAME, "
          + "cc.CHECK_CLAUSE FROM information_schema.TABLE_CONSTRAINTS tc JOIN "
          + "information_schema.CHECK_CONSTRAINTS cc ON cc.CONSTRAINT_SCHEMA = "
          + "tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME WHERE "
          + "tc.CONSTRAINT_TYPE = 'CHECK' AND tc.TABLE_SCHEMA = ?", owner, details);
    }

    /** The checks a query returns as table, name, condition. */
    final void addChecks(Connection connection, String sql, String owner, Details details) {
      for (String[] row : query(connection, sql, owner)) {
        // MariaDB's json type is longtext with a json_valid() check of its own.
        if (row[2] != null && !row[2].toLowerCase(Locale.ROOT).contains("json_valid(")) {
          details.addCheck(row[0], row[1], unwrapCheck(unescape(row[2])));
        }
      }
    }

    @Override
    public String columnDefault(String logicalType, String value) {
      if (bareTextDefaults && !value.startsWith("'") && !value.endsWith(")")
          && ("varchar".equals(logicalType) || "nvarchar".equals(logicalType)
              || "char".equals(logicalType) || "text".equals(logicalType))) {
        // MySQL reports a text default without its quotes. A text column's default is a literal
        // unless it is an expression, which ends in a parenthesis: (uuid()).
        return quoted(value);
      }
      return value;
    }

    /**
     * MySQL's timestamp is stored in UTC and its datetime isn't, and CURRENT_TIMESTAMP must have
     * the column's precision: read exactly, they keep their own type, written in full.
     */
    @Override
    public String exactDateTimeType(String type, Integer scale, Integer size) {
      // MariaDB's driver leaves the scale out and puts the fraction into the size: 20 + n.
      int fraction = scale != null ? scale : size != null && size > 19 ? size - 20 : 0;
      return type + "(" + fraction + ")";
    }

    /**
     * A check condition as MySQL reports it, with its quotes escaped
     * ({@code email <> _utf8mb4\'\'}), back as SQL. Other databases report no backslashes there.
     */
    private static String unescape(String condition) {
      if (condition.indexOf('\\') < 0) {
        return condition;
      }
      StringBuilder sql = new StringBuilder(condition.length());
      for (int i = 0; i < condition.length(); i++) {
        char ch = condition.charAt(i);
        if (ch == '\\' && i + 1 < condition.length()) {
          ch = condition.charAt(++i);
        }
        sql.append(ch);
      }
      return sql.toString();
    }
  }
}
