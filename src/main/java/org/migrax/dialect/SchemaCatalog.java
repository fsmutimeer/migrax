package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.util.Log;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What reading a live schema needs to know about one database beyond standard JDBC metadata:
 * the default schema, where check constraints and comments are kept, how column defaults are
 * reported, and a few quirks of the drivers. A dialect returns one from
 * {@link Dialect#schemaCatalog()}. This class gives the standard JDBC behavior; a database
 * that differs overrides the hooks it needs.
 *
 * @since 0.19.0
 */
public class SchemaCatalog {

  /** A name followed by an opening parenthesis: a call, in SQL text. */
  private static final java.util.regex.Pattern CALL =
      java.util.regex.Pattern.compile("([A-Za-z_][A-Za-z0-9_$]*)\\s*\\(");

  /** A catalog with the standard JDBC behavior. */
  public SchemaCatalog() {}

  /**
   * The JDBC catalog to read a schema in.
   *
   * @param connection the connection
   * @param schema the schema the caller names, or null
   * @return the connection's catalog (the default); where schemas are databases, the named
   *     schema
   * @throws SQLException when the connection can't tell its catalog
   */
  public String catalogFor(Connection connection, String schema) throws SQLException {
    return connection.getCatalog();
  }

  /**
   * The schema to read when neither the caller nor the connection names one.
   *
   * @param metadata the connection's metadata
   * @return the schema, or null to read without one (the default)
   * @throws SQLException when the metadata can't be read
   */
  public String defaultSchema(DatabaseMetaData metadata) throws SQLException {
    return null;
  }

  /**
   * Adds the check constraints and comments the database has. JDBC has no portable way to list
   * either, so each database is asked in its own catalog; a database that can't answer (an older
   * version, missing rights) reports none. The default reports none.
   *
   * @param connection the connection
   * @param catalog the connection's catalog
   * @param schema the schema read, or null for the connection's default
   * @param tables the names of the tables read, as the database spells them
   * @param details where the checks and comments go
   * @throws SQLException when the database can't be asked
   */
  public void readChecksAndComments(Connection connection, String catalog, String schema,
                                    List<String> tables, Details details) throws SQLException {
  }

  /**
   * A column default as SQL that can be written into a migration. The default returns it as
   * the driver reports it.
   *
   * @param logicalType the column's type as Migrax names it, such as {@code varchar}
   * @param value the default as the driver reports it, stripped, never empty, never one that
   *     takes values from a sequence or identity
   * @return the default as SQL
   */
  public String columnDefault(String logicalType, String value) {
    return value;
  }

  /**
   * Whether the driver reports a decimal's size as its precision plus its scale. False by
   * default.
   *
   * @return true when the scale is part of the reported size
   */
  public boolean precisionIncludesScale() {
    return false;
  }

  /**
   * Whether a single-column primary key declared exactly {@code integer} is the row id, which
   * fills itself like an identity column although the driver doesn't report it as
   * auto-increment. False by default.
   *
   * @return true when such a key is an identity column
   */
  public boolean integerPrimaryKeyIsRowId() {
    return false;
  }

  /**
   * The exact types of a table's columns whose type has no general equivalent that writes it
   * back (arrays, network addresses, extension types), by column name as the database spells
   * it; read for comparing the table with another database read the same way. None by default:
   * the columns keep their general types.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the types; empty when there are none or they can't be read
   * @since 0.20.0
   */
  public Map<String, String> exactColumnTypes(Connection connection, String schema,
                                              String table) {
    return Map.of();
  }

  /**
   * Whether the database compares names without regard to case although it keeps them as
   * written, so {@code CLIENT} and {@code client} name the same table. The first generate then
   * takes the entities' spelling, as where the database folds names. The default is false.
   *
   * @param connection the connection
   * @return true when names are compared case-insensitively
   * @since 0.20.1
   */
  public boolean caseInsensitiveNames(Connection connection) {
    return false;
  }

  /**
   * The definitions of the schema's own functions that the model's generated columns, defaults
   * and checks call, so a baseline can create them before its tables (DHIS2's
   * organisationunit.path is computed by its own ou_path_join). Functions an extension owns are
   * left out. The default finds none.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param model the schema read from the database
   * @return the statements without their closing semicolon, in the order to run them
   * @since 0.20.1
   */
  public List<String> functionDefinitions(Connection connection, String schema,
                                          SchemaModel model) {
    return List.of();
  }

  /**
   * What the schema holds besides tables, indexes and sequences, which a baseline written from
   * it doesn't carry: kind ("function", "trigger", "view", ...) to names. SORMAS keeps the
   * history of its main tables with 212 triggers and a versioning function; a new database
   * built from the baseline alone would silently keep none. The default finds none.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @return the names by kind, in a stable order; empty when there are none or can't be read
   * @since 0.20.1
   */
  public Map<String, List<String>> otherObjects(Connection connection, String schema) {
    return Map.of();
  }

  /**
   * The schema's sequences that no column owns (not a {@code serial} column's), by lower-case
   * name, with their start and increment. A column whose default takes the next value of one is
   * no identity column: a baseline keeps its {@code DEFAULT} and creates the sequence (DHIS2's
   * trackedentitychangelog_sequence, which its own SQL inserts rely on).
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @return the sequences, or null when this database's can't be told apart (the default)
   * @since 0.20.1
   */
  public Map<String, SchemaModel.Sequence> standaloneSequences(Connection connection,
                                                               String schema) {
    return null;
  }

  /** The names called in the model's generated columns, defaults and checks: {@code f(}. */
  static java.util.Set<String> calledNames(SchemaModel model) {
    java.util.Set<String> names = new java.util.TreeSet<>();
    for (SchemaModel.Table table : model.tables()) {
      for (SchemaModel.Column column : table.columns()) {
        if (column.generated() != null) {
          names.addAll(calledNames(column.generated().expression()));
        }
        if (column.defaultValue() != null) {
          names.addAll(calledNames(column.defaultValue()));
        }
      }
      table.checks().forEach(check -> names.addAll(calledNames(check.expression())));
    }
    return names;
  }

  /** The names called in SQL text: {@code f(}, also in a function's body. */
  static java.util.Set<String> calledNames(String sql) {
    java.util.Set<String> names = new java.util.TreeSet<>();
    java.util.regex.Matcher matcher = CALL.matcher(sql);
    while (matcher.find()) {
      names.add(matcher.group(1));
    }
    return names;
  }

  /**
   * The generated columns of a table: each one's expression and whether it is stored. Read only
   * for tables where the driver reports a generated column. Where a catalog reads them, its
   * answer decides: MySQL's driver also reports a column whose default is an expression
   * ({@code DEFAULT CURRENT_TIMESTAMP}) as generated. The default can't tell: such a column is
   * then read as a plain one without its expression.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the generated columns by name, or null when this database's can't be read
   * @since 0.20.1
   */
  public Map<String, SchemaModel.Generated> generatedColumns(Connection connection,
                                                             String schema, String table) {
    return null;
  }

  /**
   * The exact type of a {@code timestamp} or {@code datetime} column, read for comparing it with
   * another database read the same way, or null to keep the general type (the default).
   *
   * @param type the type name in lower case: {@code timestamp} or {@code datetime}
   * @param scale the reported scale, or null when there is none or it is 0
   * @param size the reported size, or null
   * @return the exact type, or null
   */
  public String exactDateTimeType(String type, Integer scale, Integer size) {
    return null;
  }

  /**
   * Indexes the database made for a table's unique constraints whose index reports itself as
   * not unique. None by default.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the index names
   * @throws SQLException when the database can't be asked
   */
  public Set<String> uniqueConstraintIndexes(Connection connection, String schema, String table)
      throws SQLException {
    return Set.of();
  }

  /**
   * What JDBC metadata doesn't tell about an index: which of its entries are expressions, the
   * condition of a partial index, which entries are only included, and the rest of how the
   * index is defined.
   *
   * @param expressions the expression at each 1-based position that indexes one instead of a
   *     column, as the database writes it
   * @param where the condition of a partial index, or null
   * @param keyCount how many entries are keys; the entries after them are included columns
   * @param method the access method, or null for the database's default one
   * @param keyOptions the options after the key at each 1-based position that has any
   *     ({@code DESC}, an operator class, {@code COLLATE "C"})
   * @param nullsNotDistinct whether two nulls count as equal for a unique index
   * @param constraint whether the index belongs to a unique constraint
   * @since 0.20.0
   */
  public record IndexDefinition(Map<Integer, String> expressions, String where, int keyCount,
                                String method, Map<Integer, String> keyOptions,
                                boolean nullsNotDistinct, boolean constraint) {
    public IndexDefinition {
      expressions = Map.copyOf(expressions);
      keyOptions = Map.copyOf(keyOptions);
    }

    /** Only the expressions, condition and keys, for a database whose details differ. */
    public IndexDefinition withoutDetails() {
      return new IndexDefinition(expressions, where, keyCount, null, Map.of(), false, false);
    }
  }

  /**
   * What the database's catalog tells about the table's indexes beyond JDBC metadata, by index
   * name as the database spells it (PostgreSQL describes every index). None by default: the
   * indexes are read as plain column lists.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the definitions; empty when there are none or they can't be read
   */
  public Map<String, IndexDefinition> indexDefinitions(Connection connection, String schema,
                                                       String table) {
    return Map.of();
  }

  /**
   * Indexes the database made for a table's foreign keys, which the entities don't declare.
   * None by default.
   *
   * @param connection the connection
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the index names
   * @throws SQLException when the database can't be asked
   */
  public Set<String> foreignKeyIndexes(Connection connection, String schema, String table)
      throws SQLException {
    return Set.of();
  }

  /**
   * Whether the database itself creates an index for a foreign key that has none, named like
   * the key (MySQL, MariaDB, TiDB, HSQLDB) or like the key plus {@code _INDEX_} and a number
   * (H2). Such an index belongs to the key, not to the entities, so it is not read as an
   * index. Elsewhere an index named like its key was written on purpose, often by migrations
   * that come from one of those databases, and is read like any other. False by default.
   *
   * @return true when the database adds an index for every foreign key
   * @since 0.20.1
   */
  public boolean indexesForeignKeys() {
    return false;
  }

  /**
   * Whether the database's own foreign key index ({@link #indexesForeignKeys()}) is made even
   * when the primary key or another index already starts with the key's columns (H2, HSQLDB).
   * MySQL and MariaDB make none then, so an index named like the key there was created on
   * purpose. False by default.
   *
   * @return true when every foreign key gets an index of the database's own
   * @since 0.20.1
   */
  public boolean indexesCoveredForeignKeys() {
    return false;
  }

  /**
   * Whether the database made this constraint or index name itself, for a constraint created
   * without one (H2's {@code CONSTRAINT_B}, HSQLDB's {@code SYS_FK_10093}). Written into a
   * baseline, such a name collides with the next one the database makes up, so a database read
   * as it is gets names of Migrax's own instead. False by default.
   *
   * @param name a constraint or index name
   * @return true when the database generated it
   * @since 0.20.1
   */
  public boolean generatedName(String name) {
    return false;
  }

  /**
   * Whether a unique key is just a unique index here, named by its index (MySQL, MariaDB,
   * TiDB): read as it is, it stays an index with its name instead of becoming a column's
   * unique flag, whose constraint name Migrax would make up. False by default.
   *
   * @return true when unique keys are indexes
   * @since 0.20.1
   */
  public boolean uniqueKeysAreIndexes() {
    return false;
  }

  /**
   * A table's foreign key columns, with the columns of
   * {@link DatabaseMetaData#getImportedKeys} ({@code FK_NAME}, {@code FKCOLUMN_NAME},
   * {@code PKCOLUMN_NAME}, {@code PKTABLE_NAME}, {@code KEY_SEQ}, and {@code DELETE_RULE} and
   * {@code UPDATE_RULE} when it can tell them). The default asks the driver.
   *
   * @param metadata the connection's metadata
   * @param catalog the connection's catalog
   * @param schema the schema read, or null for the connection's default
   * @param table the table, as the database spells it
   * @return the rows; the caller closes them
   * @throws SQLException when they can't be read
   */
  public ResultSet importedKeys(DatabaseMetaData metadata, String catalog, String schema,
                                String table) throws SQLException {
    return metadata.getImportedKeys(catalog, schema, table);
  }

  /**
   * The tables, views and sequences of a schema that belong to an installed extension (PostGIS's
   * {@code spatial_ref_sys}, the views of {@code pg_stat_statements}), as the database spells
   * their names. Migrax leaves them alone: they come and go with the extension. None by default.
   *
   * @param connection the connection
   * @param schema the schema, or null for the connection's default
   * @return the names; empty when there are none or they can't be read
   */
  public Set<String> extensionObjects(Connection connection, String schema) {
    return Set.of();
  }

  /**
   * An index column's name as the driver reports it in {@code getIndexInfo}, turned into the
   * name itself. The default returns it unchanged.
   *
   * @param reported the reported name
   * @return the name
   * @since 0.20.0
   */
  public String indexColumnName(String reported) {
    return reported;
  }

  /**
   * The JDBC table types that are tables of a schema. {@code TABLE} by default; PostgreSQL's
   * driver lists partitioned tables under a type of their own.
   *
   * @return the types, for {@link java.sql.DatabaseMetaData#getTables}
   */
  public String[] tableTypes() {
    return new String[] {"TABLE"};
  }

  /**
   * The tables of a schema that are partitions of another table, as the database spells their
   * names. They are part of their parent, which is the table Migrax reads and changes; the
   * database adds and removes partitions as data comes and goes. None by default.
   *
   * @param connection the connection
   * @param schema the schema, or null for the connection's default
   * @return the names; empty when there are none or they can't be read
   */
  public Set<String> partitions(Connection connection, String schema) {
    return Set.of();
  }

  /**
   * The foreign keys of a table that the database derived from another of its keys, by name:
   * PostgreSQL keeps a copy of a key for each partition of the table it points at. They come
   * and go with that key and the partitions. None by default.
   *
   * @param connection the connection
   * @param schema the schema, or null for the connection's default
   * @param table the table, as the database spells its name
   * @return the names; empty when there are none or they can't be read
   */
  public Set<String> derivedForeignKeys(Connection connection, String schema, String table) {
    return Set.of();
  }

  /**
   * Partitions of the schema's tables that live in another schema, as {@code schema.name},
   * each with the table it belongs to. Dropping the table drops them too. None by default.
   *
   * @param connection the connection
   * @param schema the schema, or null for the connection's default
   * @return partition to its table, sorted; empty when there are none or they can't be read
   * @since 0.20.0
   */
  public Map<String, String> partitionsElsewhere(Connection connection, String schema) {
    return Map.of();
  }

  /**
   * The sequences in a schema, as the database spells their names. The default asks the
   * standard {@code information_schema.sequences} view.
   *
   * @param connection the connection
   * @param catalog the JDBC catalog the schema is in ({@link #catalogFor})
   * @param schema the schema, as the database stores its name, or null when none is known
   * @return the names; empty when the schema has none, or no schema is known
   * @throws SQLException when the database can't list them
   */
  public List<String> sequencesIn(Connection connection, String catalog, String schema)
      throws SQLException {
    return schema == null ? List.of() : names(connection, "SELECT sequence_name FROM "
        + "information_schema.sequences WHERE UPPER(sequence_schema) = UPPER(?)", schema);
  }

  /**
   * The sequences in every schema the login can see, as the database spells their names. The
   * default asks the standard {@code information_schema.sequences} view.
   *
   * @param connection the connection
   * @return the names
   * @throws SQLException when the database can't list them
   */
  public List<String> sequenceNames(Connection connection) throws SQLException {
    return names(connection, "SELECT sequence_name FROM information_schema.sequences");
  }

  /**
   * The first column of a catalog query's rows.
   *
   * @param connection the connection
   * @param sql the query
   * @param params the values of its {@code ?} parameters
   * @return the values, in the order read
   * @throws SQLException when the database can't answer the query
   */
  protected static List<String> names(Connection connection, String sql, String... params)
      throws SQLException {
    List<String> names = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setString(i + 1, params[i]);
      }
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          names.add(result.getString(1));
        }
      }
    }
    return names;
  }

  /**
   * Rows of a catalog query as strings; none when the database can't answer it.
   *
   * @param connection the connection
   * @param sql the query; a parameter beyond its last {@code ?} is left out
   * @param params the values of its {@code ?} parameters
   * @return the rows
   */
  protected static List<String[]> query(Connection connection, String sql, String... params) {
    List<String[]> rows = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      int index = 1;
      for (String param : params) {
        if (sql.chars().filter(c -> c == '?').count() >= index) {
          statement.setString(index++, param);
        }
      }
      try (ResultSet result = statement.executeQuery()) {
        int count = result.getMetaData().getColumnCount();
        while (result.next()) {
          String[] row = new String[count];
          for (int i = 0; i < count; i++) {
            row[i] = result.getString(i + 1);
          }
          rows.add(row);
        }
      }
    } catch (SQLException e) {
      Log.debug("Could not read catalog details: {}", e.getMessage());
      if (!autoCommit(connection)) {
        try {
          connection.rollback();
        } catch (SQLException ignored) {
          // The read still goes on without them.
        }
      }
    }
    return rows;
  }

  /**
   * The condition of {@code CHECK (condition)} as databases report it.
   *
   * @param definition the check's definition, or null
   * @return the condition, or null
   */
  protected static String unwrapCheck(String definition) {
    if (definition == null) {
      return null;
    }
    String text = definition.strip();
    if (text.regionMatches(true, 0, "CHECK", 0, 5)) {
      text = text.substring(5).strip();
    }
    return text;
  }

  private static boolean autoCommit(Connection connection) {
    try {
      return connection.getAutoCommit();
    } catch (SQLException e) {
      return true;
    }
  }

  /**
   * The check constraints and comments found for the tables read. Table and column names are
   * matched in any case.
   */
  public static final class Details {

    // table -> checks, table -> comment, table.column -> comment (names in lower case)
    private final Map<String, List<SchemaModel.Check>> checks = new LinkedHashMap<>();
    private final Map<String, String> comments = new LinkedHashMap<>();

    /** No checks or comments yet. */
    public Details() {}

    /**
     * Adds a check constraint; left out without a table or a name.
     *
     * @param table the table
     * @param name the constraint's name
     * @param expression its condition, or null for an empty one
     */
    public void addCheck(String table, String name, String expression) {
      if (table != null && name != null) {
        checks.computeIfAbsent(table.toLowerCase(Locale.ROOT), t -> new ArrayList<>())
            .add(new SchemaModel.Check(name, expression == null ? "" : expression.strip()));
      }
    }

    /**
     * Adds a comment; left out without a table or with a blank text.
     *
     * @param table the table
     * @param column the column, or null for the table's own comment
     * @param text the comment
     */
    public void addComment(String table, String column, String text) {
      if (table != null && text != null && !text.isBlank()) {
        comments.put(table.toLowerCase(Locale.ROOT)
            + (column == null ? "" : "." + column.toLowerCase(Locale.ROOT)), text);
      }
    }

    /**
     * The checks of a table.
     *
     * @param table the table
     * @return its checks, sorted by name, unmodifiable; empty when it has none
     */
    public List<SchemaModel.Check> checks(String table) {
      // Sorted, so the list is the same on every run; databases return rows in no fixed order.
      return checks.getOrDefault(table.toLowerCase(Locale.ROOT), List.of()).stream()
          .sorted(Comparator.comparing(
              (SchemaModel.Check check) -> check.name().toLowerCase(Locale.ROOT))
              .thenComparing(SchemaModel.Check::name))
          .toList();
    }

    /**
     * A comment.
     *
     * @param table the table
     * @param column the column, or null for the table's own comment
     * @return the comment, or null
     */
    public String comment(String table, String column) {
      return comments.get(table.toLowerCase(Locale.ROOT)
          + (column == null ? "" : "." + column.toLowerCase(Locale.ROOT)));
    }
  }
}
