package org.migrax.plugin;

import org.migrax.model.SchemaModel;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.dialect.SchemaCatalog;
import org.migrax.util.Log;

public final class DatabaseSchemaReader {

  private DatabaseSchemaReader() {}

  public static SchemaModel read(Connection connection) throws SQLException {
    return read(connection, null);
  }

  public static SchemaModel read(Connection connection, String explicitSchema) throws SQLException {
    return read(connection, explicitSchema, false);
  }

  /**
   * Reads the schema; with {@code exact}, as the database has it, for comparing it with another
   * database read the same way (a schema file and its baseline): the columns' defaults are read
   * in a form that can be written back as SQL, and MySQL's timestamp and datetime columns keep
   * their exact type. Otherwise defaults are left out and types are the general ones entities
   * declare: databases report defaults in their own form, which never matches the entities'.
   *
   * @since 0.17.0
   */
  public static SchemaModel read(Connection connection, String explicitSchema,
                                 boolean exact) throws SQLException {
    return read(connection, explicitSchema, exact, false);
  }

  /**
   * Reads the schema exactly, and also everything a new database needs to be the same: what
   * foreign keys do on delete or update, the size of small integer columns, and where the
   * database's catalog tells them (PostgreSQL), the exact column types, unique constraints, names
   * with capital letters and every part of an index. For a baseline that rebuilds the database
   * ({@code import}) and for comparing two databases ({@code diff}). Models read this way are
   * not stored: snapshots and schema files keep the {@linkplain #read(Connection, String,
   * boolean) exact} reading, so their comparisons don't change.
   *
   * @since 0.20.0
   */
  public static SchemaModel readAsIs(Connection connection, String explicitSchema)
      throws SQLException {
    return read(connection, explicitSchema, true, true);
  }

  private static SchemaModel read(Connection connection, String explicitSchema, boolean exact,
                                  boolean asIs) throws SQLException {
    DatabaseMetaData metadata = connection.getMetaData();
    SchemaCatalog schemaCatalog = schemaCatalog(connection);
    String catalog = schemaCatalog.catalogFor(connection, explicitSchema);
    String schema = resolveSchema(connection, metadata, explicitSchema, () -> schemaCatalog);
    Log.debug("Reading database schema metadata for catalog '{}', schema '{}'", catalog, schema);
    List<SchemaModel.Table> tables = new ArrayList<>();
    List<String> names = new ArrayList<>();
    Set<String> extension = schemaCatalog.extensionObjects(connection, schema);
    Set<String> partitions = schemaCatalog.partitions(connection, schema);
    try (ResultSet result = metadata.getTables(catalog, schema, "%", schemaCatalog.tableTypes())) {
      while (result.next()) {
        String name = result.getString("TABLE_NAME");
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (name == null || inOtherSchema(result, schema) || extension.contains(name)
            || partitions.contains(name)
            || lower.startsWith("migrax_")
            || lower.equals("flyway_schema_history")
            || lower.equals("databasechangelog") || lower.equals("databasechangeloglock")
            // SQL Server's master database reports these system tables as user tables.
            || lower.startsWith("spt_") || lower.equals("msreplication_options")
            // SQLite's own tables (row id counters, statistics).
            || lower.startsWith("sqlite_")) {
          continue;
        }
        names.add(name);
      }
    }
    // Unique indexes the catalog described: read as they are, they stay indexes.
    Set<String> keptIndexes = new java.util.HashSet<>();
    for (String name : names) {
      if (!isHibernateHelperTable(name, names)) {
        SchemaModel.Table table = readTable(metadata, schemaCatalog, catalog, schema, name,
            exact, asIs, keptIndexes);
        if (!isRenamedHistoryTable(table)) {
          tables.add(table);
        }
      }
    }
    tables = withChecksAndComments(connection, schemaCatalog, catalog, schema, tables);
    boolean upperCase = metadata.storesUpperCaseIdentifiers();
    // Where the database makes unquoted names lower case (PostgreSQL and the databases built on
    // it), a name with a capital was created quoted: read as it is, it stays an exact name, so
    // it is written quoted again.
    boolean keepCapitals = asIs && lowerCasesUnquotedNames(connection);
    List<SchemaModel.Table> normalized = new ArrayList<>();
    for (SchemaModel.Table table : tables) {
      SchemaModel.Table folded = foldUniqueIndexes(upperCase ? lowerCaseNames(table) : table,
          keptIndexes, asIs);
      SchemaModel.Table named = keepCapitals
          ? withNames(folded, DatabaseSchemaReader::exactIfCapitals) : folded;
      normalized.add(named);
    }
    if (asIs) {
      normalized = ownNames(normalized, schemaCatalog);
    }
    normalized.sort(Comparator.comparing(SchemaModel.Table::name));
    return new SchemaModel(normalized);
  }

  /** The columns of the migration history table that 'migrax import flyway' reads. */
  private static final Set<String> HISTORY_COLUMNS = Set.of("installed_rank", "version",
      "description", "type", "script", "checksum", "installed_by", "installed_on",
      "execution_time", "success");

  /**
   * A migration history table kept under another name than the usual one (hawkBit's
   * {@code schema_version}, OpenMRS's {@code liquibasechangelog}), told by its columns: like the
   * usual one, it is no table of the application's.
   */
  private static boolean isRenamedHistoryTable(SchemaModel.Table table) {
    Set<String> columns = new java.util.HashSet<>();
    table.columns().forEach(c -> columns.add(c.name().toLowerCase(java.util.Locale.ROOT)));
    return columns.equals(HISTORY_COLUMNS) || isLiquibaseTable(columns);
  }

  /** Columns every Liquibase history table has. */
  private static final Set<String> LIQUIBASE_CORE = Set.of("id", "author", "filename",
      "dateexecuted", "orderexecuted");
  /** Columns of Liquibase's history table, all versions. */
  private static final Set<String> LIQUIBASE_COLUMNS = Set.of("id", "author", "filename",
      "dateexecuted", "orderexecuted", "exectype", "md5sum", "description", "comments", "tag",
      "liquibase", "contexts", "labels", "deployment_id");
  /** Columns of Liquibase's lock table. */
  private static final Set<String> LIQUIBASE_LOCK = Set.of("id", "locked", "lockgranted",
      "lockedby");

  /**
   * Whether a table with these columns (lower case) is Liquibase's history or lock table, kept
   * under another name than DATABASECHANGELOG (OpenMRS's liquibasechangelog).
   *
   * @since 0.21.0
   */
  private static boolean isLiquibaseTable(Set<String> columns) {
    return columns.equals(LIQUIBASE_LOCK) || isLiquibaseHistory(columns);
  }

  /**
   * Whether a table with these columns (lower case) is Liquibase's history table.
   *
   * @since 0.21.0
   */
  public static boolean isLiquibaseHistory(Set<String> columns) {
    return columns.containsAll(LIQUIBASE_CORE) && LIQUIBASE_COLUMNS.containsAll(columns);
  }

  /**
   * The tables read as they are, with the names the database made up for unnamed constraints
   * and indexes ({@link SchemaCatalog#generatedName}) replaced: written into a baseline, they
   * would collide with the next name the database makes up. A primary key goes without a name
   * (the SQL names it after its table); keys and indexes get names from their table and columns,
   * checks from their table and condition. The names are unique in the whole schema, as the
   * database wants them, and at most 128 characters long.
   */
  private static List<SchemaModel.Table> ownNames(List<SchemaModel.Table> tables,
                                                  SchemaCatalog catalog) {
    Set<String> used = new java.util.HashSet<>();
    for (SchemaModel.Table table : tables) {
      table.foreignKeys().stream().map(SchemaModel.ForeignKey::name)
          .filter(name -> name != null && !catalog.generatedName(name))
          .forEach(name -> used.add(name.toLowerCase(java.util.Locale.ROOT)));
      table.indexes().stream().map(SchemaModel.Index::name)
          .filter(name -> name != null && !catalog.generatedName(name))
          .forEach(name -> used.add(name.toLowerCase(java.util.Locale.ROOT)));
      table.checks().stream().map(SchemaModel.Check::name)
          .filter(name -> name != null && !catalog.generatedName(name))
          .forEach(name -> used.add(name.toLowerCase(java.util.Locale.ROOT)));
    }
    List<SchemaModel.Table> named = new ArrayList<>();
    for (SchemaModel.Table table : tables) {
      String t = table.name();
      SchemaModel.PrimaryKey primaryKey = table.primaryKey();
      if (primaryKey != null && catalog.generatedName(primaryKey.constraintName())) {
        primaryKey = new SchemaModel.PrimaryKey(primaryKey.columns(), null);
      }
      List<SchemaModel.ForeignKey> keys = table.foreignKeys().stream()
          .map(key -> catalog.generatedName(key.name()) ? key.withName(
              unused("fk_" + t + "_" + String.join("_", key.columns()), used)) : key)
          .toList();
      List<SchemaModel.Index> indexes = table.indexes().stream()
          .map(index -> catalog.generatedName(index.name()) ? index.withName(
              unused((index.unique() ? "uk_" : "ix_") + t + "_"
                  + String.join("_", index.columns()), used)) : index)
          .toList();
      List<SchemaModel.Check> checks = table.checks().stream()
          .map(check -> catalog.generatedName(check.name()) ? new SchemaModel.Check(
              unused(SchemaModel.checkConstraintName(t, check.expression()), used),
              check.expression()) : check)
          .toList();
      named.add(new SchemaModel.Table(t, table.columns(), primaryKey, indexes, keys, checks,
          table.comment()));
    }
    return named;
  }

  /** The name, or with _2, _3... after it when taken; at most 128 characters. */
  private static String unused(String wanted, Set<String> used) {
    String base = wanted.length() <= 128 ? wanted : wanted.substring(0, 115) + "_"
        + String.format(java.util.Locale.ROOT, "%08x", wanted.hashCode());
    String name = base;
    for (int n = 2; !used.add(name.toLowerCase(java.util.Locale.ROOT)); n++) {
      name = base + "_" + n;
    }
    return name;
  }

  /**
   * H2 and Oracle store unquoted names in upper case. Entity names are compared in lower case,
   * so upper-case names are lowercased; names that were created quoted in mixed or lower case
   * keep their spelling.
   */
  private static SchemaModel.Table lowerCaseNames(SchemaModel.Table table) {
    return withNames(table, DatabaseSchemaReader::fold);
  }

  /** The table with every name, of the table and all its parts, changed by {@code rename}. */
  private static SchemaModel.Table withNames(SchemaModel.Table table,
                                             UnaryOperator<String> rename) {
    UnaryOperator<List<String>> all = names -> names.stream().map(rename).toList();
    List<SchemaModel.Column> columns = table.columns().stream()
        .map(c -> new SchemaModel.Column(rename.apply(c.name()), c.sqlType(), c.nullable(),
            c.length(), c.precision(), c.scale(), c.defaultValue(), c.unique(), c.identity(),
            rename.apply(c.sequenceName()), c.logicalType(), c.comment(), c.generated()))
        .toList();
    SchemaModel.PrimaryKey key = table.primaryKey() == null ? null
        : new SchemaModel.PrimaryKey(all.apply(table.primaryKey().columns()),
            rename.apply(table.primaryKey().constraintName()));
    List<SchemaModel.Index> indexes = table.indexes().stream()
        .map(i -> i.withColumnNames(all).withName(rename.apply(i.name())))
        .toList();
    List<SchemaModel.ForeignKey> keys = table.foreignKeys().stream()
        .map(k -> k.withColumns(all.apply(k.columns()), rename.apply(k.referencedTable()),
            all.apply(k.referencedColumns())).withName(rename.apply(k.name())))
        .toList();
    List<SchemaModel.Check> checks = table.checks().stream()
        .map(c -> new SchemaModel.Check(rename.apply(c.name()), c.expression())).toList();
    return new SchemaModel.Table(rename.apply(table.name()), columns, key, indexes, keys,
        checks, table.comment());
  }

  private static String fold(String name) {
    return name != null && name.equals(name.toUpperCase(java.util.Locale.ROOT))
        ? name.toLowerCase(java.util.Locale.ROOT)
        : name;
  }

  /**
   * A name with a capital letter as an exact name ({@code "MixT"}); other names, and index
   * expressions, as they are.
   */
  private static String exactIfCapitals(String name) {
    return name == null || SchemaModel.exactName(name) || SchemaModel.indexExpression(name)
        || name.equals(name.toLowerCase(java.util.Locale.ROOT)) ? name : "\"" + name + "\"";
  }

  /**
   * Whether the unique constraint written for this index's column would have another index's
   * name: written back folded, it would clash. Found on Apache Fineract (MariaDB), with a key
   * named external_id next to uk_m_group_external_id on (external_id, level_id).
   */
  private static boolean namesAnotherIndex(SchemaModel.Table table, SchemaModel.Index index) {
    String generated = SchemaModel.uniqueConstraintName(table.name(), index.columns().get(0));
    return table.indexes().stream()
        .anyMatch(other -> other != index && other.name().equalsIgnoreCase(generated));
  }

  /**
   * A single-column unique index or constraint is how a unique column looks in the database.
   * Recording it as the column's unique flag makes the baseline match the entity model. The
   * indexes in {@code kept} (table and index name, read as they are) stay indexes. Read as it
   * is, so are those whose column's unique constraint would get another index's name.
   */
  private static SchemaModel.Table foldUniqueIndexes(SchemaModel.Table table, Set<String> kept,
                                                     boolean asIs) {
    List<SchemaModel.Index> remaining = new ArrayList<>();
    java.util.Set<String> uniqueColumns = new java.util.HashSet<>();
    for (SchemaModel.Index index : table.indexes()) {
      if (index.unique() && index.where() == null && index.columns().size() == 1
          && index.details().equals(SchemaModel.IndexDetails.NONE)
          && !kept.contains(table.name() + "." + index.name())
          && !(asIs && namesAnotherIndex(table, index))
          && table.column(index.columns().get(0)) != null) {
        uniqueColumns.add(index.columns().get(0));
      } else {
        remaining.add(index);
      }
    }
    if (uniqueColumns.isEmpty()) {
      return table;
    }
    List<SchemaModel.Column> columns = table.columns().stream()
        .map(c -> uniqueColumns.contains(c.name())
            ? new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(), c.length(),
                c.precision(), c.scale(), c.defaultValue(), true, c.identity(),
                c.sequenceName(), c.logicalType(), c.comment(), c.generated())
            : c)
        .toList();
    return new SchemaModel.Table(table.name(), columns, table.primaryKey(), remaining,
        table.foreignKeys(), table.checks(), table.comment());
  }

  /**
   * The connection's dialect's catalog; the standard JDBC one for an unknown database, or when
   * the dialect can't be told (telling some apart asks the server for its version). The reading
   * then goes on without checks and comments rather than failing.
   */
  private static SchemaCatalog schemaCatalog(Connection connection) {
    try {
      return Dialects.forConnection(connection).map(Dialect::schemaCatalog)
          .orElseGet(SchemaCatalog::new);
    } catch (SQLException e) {
      Log.debug("Could not tell the database's dialect: {}", e.getMessage());
      return new SchemaCatalog();
    }
  }

  private static boolean lowerCasesUnquotedNames(Connection connection) {
    try {
      return Dialects.forConnection(connection)
          .map(d -> d.unquotedNames() == Dialect.NameCase.LOWER).orElse(false);
    } catch (SQLException e) {
      Log.debug("Could not tell the database's dialect: {}", e.getMessage());
      return false;
    }
  }

  /** The catalog is only looked up when neither the caller nor the connection names a schema. */
  private static String resolveSchema(Connection connection, DatabaseMetaData metadata,
                                      String explicitSchema, Supplier<SchemaCatalog> catalog) {
    if (explicitSchema != null && !explicitSchema.isBlank()) {
      return storedSchemaName(metadata, explicitSchema.trim());
    }
    String schema = null;
    try {
      schema = connection.getSchema();
    } catch (Throwable ignored) {}
    if (schema != null && !schema.isBlank()) {
      return schema;
    }
    try {
      return catalog.get().defaultSchema(metadata);
    } catch (Throwable ignored) {}
    return null;
  }

  /**
   * Whether a metadata row belongs to another schema than the one asked for: JDBC reads the
   * schema as a pattern, so {@code tenant_1} also finds {@code tenantx1}. Databases without
   * schemas leave the column empty.
   */
  private static boolean inOtherSchema(ResultSet row, String schema) throws SQLException {
    String found = row.getString("TABLE_SCHEM");
    return schema != null && found != null && !schema.equals(found);
  }

  /**
   * The schema's name as the database stores it, the one {@link #read} and
   * {@link #objectNames} look in for that name.
   *
   * @param connection the connection
   * @param name the schema as the user wrote it
   * @return the stored name; the name itself when no schema matches it
   * @throws SQLException when the connection can't be read
   * @since 0.19.0
   */
  public static String storedSchema(Connection connection, String name) throws SQLException {
    return storedSchemaName(connection.getMetaData(), name);
  }

  /**
   * The schema's name as the database stores it. A schema created without quotes is stored in
   * upper case on H2, Derby, HSQLDB and Oracle, so {@code app} is found as {@code APP}. On any
   * database, an exact match wins, then the one schema whose name differs only in case; a name
   * that matches several schemas when case is ignored, or none, stays as it is.
   */
  private static String storedSchemaName(DatabaseMetaData metadata, String name) {
    List<String> sameIgnoringCase = new ArrayList<>();
    try (ResultSet schemas = metadata.getSchemas()) {
      while (schemas.next()) {
        String stored = schemas.getString("TABLE_SCHEM");
        if (name.equals(stored)) {
          return name;
        }
        if (name.equalsIgnoreCase(stored)) {
          sameIgnoringCase.add(stored);
        }
      }
    } catch (SQLException | RuntimeException e) {
      return name;
    }
    return sameIgnoringCase.size() == 1 ? sameIgnoringCase.get(0) : name;
  }

  // ------------------------------------------------------------------ checks and comments

  /** The tables with the check constraints and comments the database has. */
  private static List<SchemaModel.Table> withChecksAndComments(Connection connection,
      SchemaCatalog schemaCatalog, String catalog, String schema, List<SchemaModel.Table> tables)
      throws SQLException {
    SchemaCatalog.Details details = new SchemaCatalog.Details();
    schemaCatalog.readChecksAndComments(connection, catalog, schema,
        tables.stream().map(SchemaModel.Table::name).toList(), details);
    List<SchemaModel.Table> result = new ArrayList<>();
    for (SchemaModel.Table table : tables) {
      List<SchemaModel.Column> columns = table.columns().stream()
          .map(c -> new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(), c.length(),
              c.precision(), c.scale(), c.defaultValue(), c.unique(), c.identity(),
              c.sequenceName(), c.logicalType(), details.comment(table.name(), c.name()),
              c.generated()))
          .toList();
      result.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(),
          table.indexes(), table.foreignKeys(), details.checks(table.name()),
          details.comment(table.name(), null)));
    }
    return result;
  }

  /**
   * Defaults that hand out ids: sequences (Oracle: "APP"."ISEQ$$_7".nextval, and from Oracle 21
   * quoted, "SHOP"."ORDERS_SEQ"."NEXTVAL"), row ids.
   */
  private static final Pattern GENERATED_DEFAULT = Pattern.compile(
      "(?is).*(nextval\\(|\\.\"?nextval\\b|next value for|unique_rowid\\().*");
  /** MySQL's and MariaDB's unsigned integer types, as their drivers name them. */
  private static final Pattern UNSIGNED_INTEGER = Pattern.compile(
      "(tiny|small|medium|big)?int(eger)? unsigned");

  /**
   * A column default as SQL that can be written into a migration, or null when there is none or
   * it belongs to an identity or sequence.
   */
  static String columnDefault(SchemaCatalog schemaCatalog, String logicalType, String raw) {
    if (raw == null || raw.isBlank() || GENERATED_DEFAULT.matcher(raw).matches()) {
      return null;
    }
    String value = schemaCatalog.columnDefault(logicalType, raw.strip());
    return value.isEmpty() || "NULL".equalsIgnoreCase(value) ? null : value;
  }

  private static SchemaModel.Table readTable(DatabaseMetaData metadata,
      SchemaCatalog schemaCatalog, String catalog, String schema, String table, boolean exact,
      boolean asIs, Set<String> keptIndexes) throws SQLException {
    List<SchemaModel.Column> columns = new ArrayList<>();
    List<String> declaredInteger = new ArrayList<>();
    Map<String, SchemaModel.Generated> generatedColumns = null;
    boolean generatedRead = false;
    Map<String, String> exactTypes = asIs
        ? schemaCatalog.exactColumnTypes(metadata.getConnection(), schema, table) : Map.of();
    try (ResultSet result = metadata.getColumns(catalog, schema, table, "%")) {
      while (result.next()) {
        // The table name is a pattern here: _ and % in it match other tables too (a_b, axb).
        if (inOtherSchema(result, schema) || !table.equals(result.getString("TABLE_NAME"))) {
          continue;
        }
        // Oracle returns the default as a LONG, readable only before any later column.
        String rawDefault = optionalString(result, "COLUMN_DEF");
        String databaseType = result.getString("TYPE_NAME");
        String logicalType = logicalType(databaseType, result.getInt("DATA_TYPE"));
        Integer size = result.getInt("COLUMN_SIZE");
        if (result.wasNull()) {
          size = null;
        }
        int scaleValue = result.getInt("DECIMAL_DIGITS");
        boolean noScale = result.wasNull() || scaleValue == 0;
        // Oracle reports every integer type as NUMBER(p,0).
        if ("decimal".equals(logicalType) && "number".equalsIgnoreCase(databaseType)
            && noScale && size != null) {
          logicalType = size == 1 ? "boolean" : size <= 10 ? "integer"
              : size <= 19 ? "bigint" : logicalType;
        }
        String typeLower = databaseType == null ? "" : databaseType.toLowerCase(java.util.Locale.ROOT);
        // SQL Server's varchar(max), nvarchar(max) and varbinary(max) report a length of about 2^30
        // or 2^31: they are the large-object types, which entities map as @Lob or text.
        if (size != null && size >= 1_073_741_823 && (typeLower.equals("varchar")
            || typeLower.equals("nvarchar") || typeLower.equals("varbinary"))) {
          logicalType = typeLower.equals("varbinary") ? "blob" : "text";
          size = null;
        }
        // MySQL has no UUID type: Hibernate stores UUIDs as binary(16).
        if (typeLower.equals("binary") && size != null && size == 16) {
          logicalType = "uuid";
        }
        boolean textual = "varchar".equals(logicalType) || "nvarchar".equals(logicalType)
            || "varbinary".equals(logicalType);
        Integer length = textual && size != null && size != 255 ? size : null;
        Integer precision = "decimal".equals(logicalType) ? size : null;
        Integer scale = "decimal".equals(logicalType) && !result.wasNull() ? scaleValue : null;
        if (schemaCatalog.precisionIncludesScale() && precision != null && scale != null) {
          precision = precision - scale;
        }
        if (schemaCatalog.integerPrimaryKeyIsRowId() && "integer".equalsIgnoreCase(databaseType)) {
          declaredInteger.add(result.getString("COLUMN_NAME"));
        }
        // Hibernate's default BigDecimal column is numeric(38,2), which entities leave unsized.
        if (precision != null && precision == 38 && scale != null && scale == 2) {
          precision = null;
          scale = null;
        }
        // Databases report defaults in their own normalized form (for example
        // 'x'::character varying), which would never match entity defaults; leave them out.
        String autoIncrement = optionalString(result, "IS_AUTOINCREMENT");
        String defaultValue = exact && !"YES".equalsIgnoreCase(autoIncrement)
            ? columnDefault(schemaCatalog, logicalType, rawDefault)
            : null;
        if (isHiddenRowId(result.getString("COLUMN_NAME"), rawDefault)) {
          continue;
        }
        // A fixed-length binary(n) is not a varbinary: keep its real type, which is what
        // Hibernate writes for byte arrays and serialized values on some databases.
        String sqlType = typeLower.equals("binary") && "varbinary".equals(logicalType)
            && size != null ? "binary(" + size + ")" : logicalType;
        if (exact && (typeLower.equals("timestamp") || typeLower.equals("datetime"))) {
          String exactType = schemaCatalog.exactDateTimeType(typeLower,
              noScale ? null : scaleValue, size);
          if (exactType != null) {
            sqlType = exactType;
          }
        }
        // Read as they are, small integers keep their size rather than becoming integer.
        // MySQL's tinyint(1) is reported as BIT and stays a boolean.
        int jdbcType = result.getInt("DATA_TYPE");
        if (asIs && jdbcType == java.sql.Types.SMALLINT) {
          sqlType = "smallint";
        } else if (asIs && jdbcType == java.sql.Types.TINYINT && typeLower.equals("tinyint")) {
          sqlType = typeLower;
        }
        // MySQL's unsigned integers hold other values than the signed ones: read exactly, they
        // keep their type.
        if (exact && UNSIGNED_INTEGER.matcher(typeLower).matches()) {
          sqlType = typeLower;
        }
        // Types the general ones would change (PostgreSQL arrays, for example), as the database
        // writes them.
        String exactType = exactTypes.get(result.getString("COLUMN_NAME"));
        if (exactType != null) {
          sqlType = exactType;
          // A database type named like a general one (PostgreSQL's json) is written as it is,
          // not as the general type's mapping (jsonb).
          if (exactType.equalsIgnoreCase(logicalType)) {
            logicalType = null;
          }
        } else if (asIs && "varchar".equals(logicalType) && size != null
            && size == Integer.MAX_VALUE) {
          // A text type without a length (a PostgreSQL enum read as text) has no varchar size.
          logicalType = "text";
          sqlType = "text";
          length = null;
        }
        // A generated column: its expression is no default (DHIS2's organisationunit.path,
        // GENERATED ALWAYS AS (ou_path_join(patharray)) STORED, came out as a DEFAULT).
        SchemaModel.Generated generated = null;
        String name = result.getString("COLUMN_NAME");
        if ("YES".equalsIgnoreCase(optionalString(result, "IS_GENERATEDCOLUMN"))
            && !"YES".equalsIgnoreCase(autoIncrement)) {
          if (!generatedRead) {
            // Null when this database's catalog can't tell (MySQL's driver also flags a
            // DEFAULT CURRENT_TIMESTAMP column, so a catalog that reads them decides).
            generatedColumns = schemaCatalog.generatedColumns(metadata.getConnection(), schema,
                table);
            generatedRead = true;
          }
          generated = generatedColumns == null ? null : generatedColumns.get(name);
          if (generated != null || generatedColumns == null) {
            defaultValue = null;
            rawDefault = null;
          }
          if (generatedColumns == null) {
            Log.warnOnce("generated " + table + "." + name, "{}.{} is a generated column; "
                + "Migrax reads it as a plain column on this database.",
                Log.terminalText(table), Log.terminalText(name));
          }
        }
        columns.add(new SchemaModel.Column(
            result.getString("COLUMN_NAME"),
            sqlType,
            result.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
            length,
            precision,
            scale,
            defaultValue,
            false,
            "YES".equalsIgnoreCase(autoIncrement),
            defaultSequence(rawDefault),
            logicalType,
            null,
            generated));
      }
    }

    SchemaModel.PrimaryKey key = readPrimaryKey(metadata, catalog, schema, table);
    // Without its columns (CockroachDB's hidden row id, left out above) there is no key.
    SchemaModel.PrimaryKey primaryKey = key != null && key.columns().stream().allMatch(
        name -> columns.stream().anyMatch(c -> c.name().equalsIgnoreCase(name))) ? key : null;
    if (schemaCatalog.integerPrimaryKeyIsRowId() && primaryKey != null
        && primaryKey.columns().size() == 1
        && declaredInteger.stream().anyMatch(c -> c.equalsIgnoreCase(primaryKey.columns().get(0)))) {
      List<SchemaModel.Column> withRowId = rowIdAsIdentity(columns, primaryKey.columns().get(0));
      columns.clear();
      columns.addAll(withRowId);
    }
    List<SchemaModel.ForeignKey> foreignKeys =
        readForeignKeys(metadata, schemaCatalog, catalog, schema, table, asIs);
    List<SchemaModel.Index> read = readIndexes(metadata, schemaCatalog, catalog, schema,
        table, asIs, keptIndexes);
    boolean always = schemaCatalog.indexesCoveredForeignKeys();
    List<SchemaModel.Index> indexes = read.stream()
        .filter(index -> !schemaCatalog.indexesForeignKeys()
            || !backsForeignKey(index, foreignKeys, always ? null : primaryKey,
                always ? List.of() : read))
        .toList();
    return new SchemaModel.Table(table, columns, primaryKey, indexes, foreignKeys);
  }

  /**
   * In SQLite a primary key declared exactly {@code integer} is the row id: it fills itself like
   * an identity column, although the driver doesn't report it as auto-increment.
   */
  private static List<SchemaModel.Column> rowIdAsIdentity(List<SchemaModel.Column> columns,
                                                          String key) {
    return columns.stream().map(c -> !c.name().equalsIgnoreCase(key) ? c
        : new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(), c.length(), c.precision(),
            c.scale(), c.defaultValue(), c.unique(), true, c.sequenceName(), c.logicalType()))
        .toList();
  }

  /**
   * Hibernate's own helper tables for bulk updates and deletes, {@code HTE_<table>} (Hibernate 6
   * and 7) or {@code HT_<table>} (Hibernate 5), which it creates at startup on some databases
   * such as CockroachDB. Only names whose table also exists count, so user tables stay.
   */
  private static boolean isHibernateHelperTable(String name, List<String> names) {
    String lower = name.toLowerCase(Locale.ROOT);
    String rest = lower.startsWith("hte_") ? lower.substring(4)
        : lower.startsWith("ht_") ? lower.substring(3) : null;
    return rest != null && names.stream().anyMatch(other -> other.equalsIgnoreCase(rest));
  }

  /**
   * CockroachDB gives a table without a primary key a hidden {@code rowid} column, filled by
   * {@code unique_rowid()}, as its primary key. Entities never declare it.
   */
  private static boolean isHiddenRowId(String column, String defaultValue) {
    return "rowid".equalsIgnoreCase(column) && defaultValue != null
        && defaultValue.toLowerCase(Locale.ROOT).contains("unique_rowid()");
  }

  /**
   * MySQL, MariaDB and HSQLDB create an index for every foreign key that has none, named like
   * the key; H2 does the same, naming it like the key plus {@code _INDEX_} and a number. It
   * belongs to the foreign key, not to the entity model, so it is not reported as an index
   * (otherwise the first generate, which compares with the database, would drop it). Only
   * asked where {@link SchemaCatalog#indexesForeignKeys()} says the database makes them.
   */
  static boolean backsForeignKey(SchemaModel.Index index,
                                 List<SchemaModel.ForeignKey> foreignKeys,
                                 SchemaModel.PrimaryKey primaryKey,
                                 List<SchemaModel.Index> indexes) {
    return !index.unique() && foreignKeys.stream().anyMatch(key ->
        key.columns().equals(index.columns()) && (key.name().equalsIgnoreCase(index.name())
            || index.name().toLowerCase(Locale.ROOT).matches(
                Pattern.quote(key.name().toLowerCase(Locale.ROOT)) + "_index_[0-9a-f]+"))
        && !covered(key.columns(), index, primaryKey, indexes));
  }

  /**
   * Whether the primary key or another index starts with the columns: then the database made no
   * index for the foreign key, so one named like it was created on purpose (OpenMRS's
   * user_role_to_users on user_role, whose primary key is (user_id, role)).
   */
  private static boolean covered(List<String> columns, SchemaModel.Index index,
                                 SchemaModel.PrimaryKey primaryKey,
                                 List<SchemaModel.Index> indexes) {
    if (primaryKey != null && startsWith(primaryKey.columns(), columns)) {
      return true;
    }
    return indexes.stream().anyMatch(other -> other != index
        && startsWith(other.columns(), columns));
  }

  private static boolean startsWith(List<String> columns, List<String> prefix) {
    if (columns.size() < prefix.size()) {
      return false;
    }
    for (int i = 0; i < prefix.size(); i++) {
      if (!columns.get(i).equalsIgnoreCase(prefix.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Partitions of the schema's tables that live in another schema ({@code schema.name}), each
   * with its table: dropping the table drops them too, though another schema lists them.
   *
   * @param schema the schema, or null for the connection's default
   * @since 0.20.0
   */
  public static Map<String, String> partitionsElsewhere(Connection connection, String schema)
      throws SQLException {
    SchemaCatalog schemaCatalog = schemaCatalog(connection);
    String resolved = resolveSchema(connection, connection.getMetaData(), schema,
        () -> schemaCatalog);
    return schemaCatalog.partitionsElsewhere(connection, resolved);
  }

  /**
   * Every object of a type ({@code TABLE} or {@code VIEW}) in the schema, Migrax's own tables
   * included, as the database spells the names. SQLite's internal tables, Oracle's recycle bin
   * and objects that belong to an extension (PostGIS's {@code spatial_ref_sys}) are left out.
   * Tables include PostgreSQL's partitioned tables, but not their partitions.
   *
   * @param schema the schema, or null for the connection's default
   * @since 0.2.0
   */
  public static List<String> objectNames(Connection connection, String schema, String type)
      throws SQLException {
    DatabaseMetaData metadata = connection.getMetaData();
    List<String> names = new ArrayList<>();
    SchemaCatalog schemaCatalog = schemaCatalog(connection);
    String catalog = schema == null || schema.isBlank() ? connection.getCatalog()
        : schemaCatalog.catalogFor(connection, schema);
    String resolved = resolveSchema(connection, metadata, schema, () -> schemaCatalog);
    Set<String> extension = schemaCatalog.extensionObjects(connection, resolved);
    // Tables include partitioned ones, not their partitions: dropping a table drops them.
    boolean forTables = "TABLE".equals(type);
    Set<String> partitions = forTables ? schemaCatalog.partitions(connection, resolved)
        : Set.of();
    try (ResultSet result = metadata.getTables(catalog, resolved, "%",
        forTables ? schemaCatalog.tableTypes() : new String[]{type})) {
      while (result.next()) {
        String name = result.getString("TABLE_NAME");
        if (name != null && !inOtherSchema(result, resolved) && !extension.contains(name)
            && !partitions.contains(name)
            && !name.toLowerCase(Locale.ROOT).startsWith("sqlite_")
            && !name.startsWith("BIN$")) {
          names.add(name);
        }
      }
    }
    return names;
  }

  /**
   * The sequences of one schema, as the database spells the names; empty when the database has
   * none or can't list them. Each dialect's {@link SchemaCatalog#sequencesIn} knows where its
   * database keeps them.
   *
   * @param schema the schema, or null for the connection's default
   * @since 0.2.0
   */
  public static List<String> sequencesIn(Connection connection, String schema)
      throws SQLException {
    SchemaCatalog schemaCatalog = schemaCatalog(connection);
    String resolved = resolveSchema(connection, connection.getMetaData(), schema,
        () -> schemaCatalog);
    String database = schema == null || schema.isBlank() ? connection.getCatalog()
        : schemaCatalog.catalogFor(connection, schema);
    Set<String> extension = schemaCatalog.extensionObjects(connection, resolved);
    try {
      List<String> names = schemaCatalog.sequencesIn(connection, database, resolved).stream()
          .filter(name -> name == null || !extension.contains(name)).toList();
      if (names.isEmpty() && schema != null && !schema.isBlank()) {
        // A login without rights on another schema sees none of its sequences either.
        Log.debug("No sequences visible in schema '{}'", resolved);
      }
      return names;
    } catch (SQLException e) {
      Log.debug("Sequence listing not available: {}", e.getMessage());
      if (!connection.getAutoCommit()) {
        connection.rollback();
      }
      return List.of();
    }
  }

  /**
   * Names of the sequences in the database, in lower case; empty when the database has none or
   * can't list them. Each dialect's {@link SchemaCatalog#sequenceNames} knows where its database
   * keeps them.
   */
  public static java.util.Set<String> sequenceNames(Connection connection) {
    java.util.Set<String> names = new java.util.HashSet<>();
    try {
      for (String name : schemaCatalog(connection).sequenceNames(connection)) {
        if (name != null) {
          names.add(name.toLowerCase(java.util.Locale.ROOT));
        }
      }
    } catch (SQLException e) {
      Log.debug("Sequence listing not available: {}", e.getMessage());
    }
    return names;
  }

  /**
   * True when the database treats unquoted table names case-insensitively, by storing them in
   * one case: MySQL with lower_case_table_names set (the Windows and macOS default), PostgreSQL,
   * H2 and Oracle.
   */
  public static boolean foldsNames(Connection connection) {
    try {
      DatabaseMetaData metadata = connection.getMetaData();
      return metadata.storesLowerCaseIdentifiers() || metadata.storesUpperCaseIdentifiers();
    } catch (SQLException e) {
      return false;
    }
  }

  private static SchemaModel.PrimaryKey readPrimaryKey(
      DatabaseMetaData metadata, String catalog, String schema, String table) throws SQLException {
    Map<Short, String> columns = new LinkedHashMap<>();
    String constraintName = null;
    try (ResultSet result = metadata.getPrimaryKeys(catalog, schema, table)) {
      while (result.next()) {
        columns.put(result.getShort("KEY_SEQ"), result.getString("COLUMN_NAME"));
        if (constraintName == null) {
          constraintName = result.getString("PK_NAME");
        }
      }
    }
    if (columns.isEmpty()) {
      return null;
    }
    // MySQL, MariaDB and TiDB call every primary key PRIMARY, a name no statement may use.
    return new SchemaModel.PrimaryKey(columns.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(Map.Entry::getValue)
        .toList(), "PRIMARY".equals(constraintName) ? null : constraintName);
  }

  /**
   * The table's indexes. Columns an index only includes are never taken for keys; with
   * {@code asIs}, the index also keeps its access method, key options, included columns and
   * whether it belongs to a unique constraint, as far as the database's catalog tells them, and
   * its name goes into {@code kept} so it isn't folded into a unique column.
   */
  private static List<SchemaModel.Index> readIndexes(DatabaseMetaData metadata,
      SchemaCatalog schemaCatalog, String catalog, String schema, String table, boolean asIs,
      Set<String> kept) throws SQLException {
    Map<String, List<IndexedColumn>> grouped = new LinkedHashMap<>();
    Map<String, Boolean> unique = new LinkedHashMap<>();
    List<String> primaryKeyIndexes = new ArrayList<>();
    Map<Short, String> primaryKeyColumns = new LinkedHashMap<>();
    try (ResultSet primaryKeys = metadata.getPrimaryKeys(catalog, schema, table)) {
      while (primaryKeys.next()) {
        String primaryKeyName = primaryKeys.getString("PK_NAME");
        if (primaryKeyName != null) {
          primaryKeyIndexes.add(primaryKeyName);
        }
        primaryKeyColumns.put(primaryKeys.getShort("KEY_SEQ"), primaryKeys.getString("COLUMN_NAME"));
      }
    }
    List<String> orderedPrimaryKey = primaryKeyColumns.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(Map.Entry::getValue)
        .toList();
    java.util.Set<String> uniqueKeys =
        schemaCatalog.uniqueConstraintIndexes(metadata.getConnection(), schema, table);
    java.util.Set<String> foreignKeyIndexes =
        schemaCatalog.foreignKeyIndexes(metadata.getConnection(), schema, table);
    // approximate=true: only names and columns are read, so the database needn't compute
    // statistics (Oracle's driver gathers them, and fails on a quoted mixed-case table).
    try (ResultSet result = metadata.getIndexInfo(catalog, schema, table, false, true)) {
      while (result.next()) {
        String name = result.getString("INDEX_NAME");
        String column = result.getString("COLUMN_NAME");
        if (name == null || column == null || primaryKeyIndexes.contains(name)
            || foreignKeyIndexes.contains(name)) {
          continue;
        }
        grouped.computeIfAbsent(name, ignored -> new ArrayList<>())
            .add(new IndexedColumn(result.getShort("ORDINAL_POSITION"), column));
        unique.put(name, !result.getBoolean("NON_UNIQUE") || uniqueKeys.contains(name));
      }
    }
    Map<String, SchemaCatalog.IndexDefinition> definitions = grouped.isEmpty() ? Map.of()
        : schemaCatalog.indexDefinitions(metadata.getConnection(), schema, table);
    List<SchemaModel.Index> indexes = new ArrayList<>();
    for (var entry : grouped.entrySet()) {
      SchemaCatalog.IndexDefinition definition = definitions.get(entry.getKey());
      Map<Integer, String> expressions = definition == null ? Map.of() : definition.expressions();
      String where = definition == null ? null : definition.where();
      int keyCount = definition == null ? Integer.MAX_VALUE : definition.keyCount();
      // JDBC reports an expression as if it were a column name; the catalog tells them apart.
      // A real column whose name looks like an expression is kept as an exact name, so it is
      // quoted when written and never runs as SQL.
      List<String> columns = new ArrayList<>();
      List<String> keyOptions = new ArrayList<>();
      List<String> include = new ArrayList<>();
      for (IndexedColumn c : entry.getValue().stream()
          .sorted(Comparator.comparingInt(IndexedColumn::position)).toList()) {
        int position = c.position();
        String reported = schemaCatalog.indexColumnName(c.name());
        String name = SchemaModel.indexExpression(reported) ? "\"" + reported + "\"" : reported;
        if (position > keyCount) {
          include.add(name);
        } else {
          columns.add(expressions.containsKey(position)
              ? "(" + expressions.get(position) + ")" : name);
          keyOptions.add(definition == null ? ""
              : definition.keyOptions().getOrDefault(position, ""));
        }
      }
      if (unique.getOrDefault(entry.getKey(), false) && where == null && include.isEmpty()
          && columns.equals(orderedPrimaryKey)) {
        continue;
      }
      if (asIs && (definition != null || (unique.getOrDefault(entry.getKey(), false)
          && schemaCatalog.uniqueKeysAreIndexes()))) {
        // The names as read: only databases that keep unquoted names lower case describe their
        // indexes, so lowerCaseNames never changes them before foldUniqueIndexes looks them up.
        kept.add(table + "." + entry.getKey());
      }
      SchemaModel.IndexDetails details = !asIs || definition == null
          ? SchemaModel.IndexDetails.NONE
          : new SchemaModel.IndexDetails(definition.method(), keyOptions, include,
              definition.nullsNotDistinct(), definition.constraint());
      indexes.add(new SchemaModel.Index(entry.getKey(),
          columns,
          unique.getOrDefault(entry.getKey(), false),
          where,
          details));
    }
    return indexes;
  }

  /**
   * The table's foreign keys; with {@code asIs}, also what deleting or changing a referenced row
   * does.
   */
  private static List<SchemaModel.ForeignKey> readForeignKeys(DatabaseMetaData metadata,
      SchemaCatalog schemaCatalog, String catalog, String schema, String table, boolean asIs)
      throws SQLException {
    Map<String, List<ForeignKeyColumn>> grouped = new LinkedHashMap<>();
    Map<String, String> targetTables = new LinkedHashMap<>();
    Map<String, String> onDelete = new LinkedHashMap<>();
    Map<String, String> onUpdate = new LinkedHashMap<>();
    // PostgreSQL's copies of a key for each partition it points at: the key itself is read.
    Set<String> derived =
        schemaCatalog.derivedForeignKeys(metadata.getConnection(), schema, table);
    try (ResultSet result = schemaCatalog.importedKeys(metadata, catalog, schema, table)) {
      while (result.next()) {
        String name = result.getString("FK_NAME");
        if (name != null && derived.contains(name)) {
          continue;
        }
        if (name == null) {
          name = "fk_" + table + "_" + result.getString("FKCOLUMN_NAME");
        }
        String fkName = name;
        grouped.computeIfAbsent(fkName, ignored -> new ArrayList<>()).add(
            new ForeignKeyColumn(result.getShort("KEY_SEQ"),
                result.getString("FKCOLUMN_NAME"), result.getString("PKCOLUMN_NAME")));
        targetTables.put(fkName, result.getString("PKTABLE_NAME"));
        if (asIs) {
          onDelete.put(fkName, action(result, "DELETE_RULE"));
          onUpdate.put(fkName, action(result, "UPDATE_RULE"));
        }
      }
    }
    List<SchemaModel.ForeignKey> keys = new ArrayList<>();
    for (var entry : grouped.entrySet()) {
      List<ForeignKeyColumn> columns = entry.getValue().stream()
          .sorted(Comparator.comparingInt(ForeignKeyColumn::position))
          .toList();
      keys.add(new SchemaModel.ForeignKey(
          entry.getKey(),
          columns.stream().map(ForeignKeyColumn::name).toList(),
          targetTables.get(entry.getKey()),
          columns.stream().map(ForeignKeyColumn::referencedName).toList(),
          onDelete.get(entry.getKey()),
          onUpdate.get(entry.getKey())));
    }
    return keys;
  }

  /**
   * A foreign key rule of {@code getImportedKeys} as SQL, or null for the default. RESTRICT
   * counts as the default too: it differs from NO ACTION only in when the check runs, and some
   * drivers report one for the other, which would write a clause the database doesn't accept.
   */
  static String action(ResultSet result, String column) {
    try {
      short rule = result.getShort(column);
      if (result.wasNull()) {
        return null;
      }
      return switch (rule) {
        case DatabaseMetaData.importedKeyCascade -> "CASCADE";
        case DatabaseMetaData.importedKeySetNull -> "SET NULL";
        case DatabaseMetaData.importedKeySetDefault -> "SET DEFAULT";
        default -> null;
      };
    } catch (SQLException e) {
      Log.warn("Could not read the foreign key's {}, so it is left out: {}", column,
          e.getMessage());
      return null;
    }
  }

  private static String logicalType(String typeName, int jdbcType) {
    if (typeName != null) {
      String type = typeName.toLowerCase(java.util.Locale.ROOT);
      if (type.contains("json")) return "json";
      // H2 names its LOB types BINARY LARGE OBJECT and CHARACTER LARGE OBJECT.
      if (type.contains("large object")) return type.contains("char") ? "clob" : "blob";
      if (type.contains("uuid") || type.equals("uniqueidentifier")) return "uuid";
      if (type.contains("time zone") || type.contains("datetimeoffset")
          || type.equals("timestamptz")) return "timestamptz";
      if (type.contains("clob")) return "clob";
      // Derby's binary strings: VARCHAR () FOR BIT DATA.
      if (type.contains("for bit data")) return "varbinary";
      if (type.contains("text")) return "text";
      if (type.equals("oid")) return "blob";
      if (type.startsWith("datetime")) return "timestamp";
      if (type.startsWith("nvarchar") || type.startsWith("nchar")) return "nvarchar";
      if (type.contains("char") || type.equals("enum")) return "varchar";
      // PostgreSQL reports int8/int4/int2 and bigserial; the JDBC type settles the size.
      if (type.contains("int") || type.contains("serial")) {
        return jdbcType == java.sql.Types.BIGINT || type.contains("big") || type.equals("int8")
            ? "bigint" : "integer";
      }
      if (type.equals("float8")) return "double";
      if (type.contains("decimal") || type.contains("numeric")) return "decimal";
      if (type.contains("bool") || type.equals("bit")) return "boolean";
      if (type.contains("timestamp") || type.equals("datetime")) return "timestamp";
      if (type.equals("date")) return "date";
      if (type.equals("time")) return "time";
      if (type.contains("double")) return "double";
      if (type.contains("float") || type.contains("real")) return "float";
      if (type.contains("blob")) return "blob";
      if (type.contains("binary") || type.equals("bytea") || type.equals("raw")) return "varbinary";
      if (type.contains("uuid")) return "uuid";
    }
    return switch (jdbcType) {
      case java.sql.Types.TINYINT, java.sql.Types.SMALLINT, java.sql.Types.INTEGER -> "integer";
      case java.sql.Types.BIGINT -> "bigint";
      case java.sql.Types.NUMERIC, java.sql.Types.DECIMAL -> "decimal";
      case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "boolean";
      case java.sql.Types.DATE -> "date";
      case java.sql.Types.TIME, java.sql.Types.TIME_WITH_TIMEZONE -> "time";
      case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> "timestamp";
      case java.sql.Types.DOUBLE -> "double";
      case java.sql.Types.FLOAT, java.sql.Types.REAL -> "float";
      case java.sql.Types.BINARY, java.sql.Types.VARBINARY, java.sql.Types.LONGVARBINARY ->
          "varbinary";
      case java.sql.Types.BLOB -> "blob";
      case java.sql.Types.CLOB, java.sql.Types.NCLOB -> "clob";
      default -> "varchar";
    };
  }

  /**
   * The sequence a column default takes values from, such as {@code customer_seq} in
   * PostgreSQL's {@code nextval('customer_seq'::regclass)}; null for other defaults.
   */
  static String defaultSequence(String columnDefault) {
    if (columnDefault == null) {
      return null;
    }
    java.util.regex.Matcher matcher = java.util.regex.Pattern
        .compile("(?i)^nextval\\('([^']+)'(?:::regclass)?\\)$")
        .matcher(columnDefault.trim());
    if (!matcher.matches()) {
      return null;
    }
    // Possibly schema-qualified and quoted: public."Orders_SEQ"
    String name = matcher.group(1);
    return name.substring(name.lastIndexOf('.') + 1).replace("\"", "");
  }

  private static String optionalString(ResultSet result, String column) {
    try {
      return result.getString(column);
    } catch (SQLException ignored) {
      return null;
    }
  }

  private record IndexedColumn(short position, String name) {}

  private record ForeignKeyColumn(short position, String name, String referencedName) {}
}
