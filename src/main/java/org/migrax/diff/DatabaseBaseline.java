package org.migrax.diff;

import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * How the first {@code generate} of a project, which has no snapshot yet, compares the entities
 * with the live database. When the database already matches the entities this must find no
 * changes at all; the real-database tests check exactly that on every supported engine.
 *
 * @since 0.2.0
 */
public final class DatabaseBaseline {
  private DatabaseBaseline() {}

  /**
   * The database schema, prepared for comparison with {@code entities}: the entities' sequences
   * that already exist are included; on databases that fold unquoted names or compare names
   * without regard to case (SQL Server, SQLite), names that differ only in letter case are
   * spelled as in the entities; and a one-column unique index the entities declare stays an
   * index.
   *
   * @param schema the schema to read, or null for the connection's default
   */
  public static SchemaModel read(Connection connection, String schema, SchemaModel entities)
      throws SQLException {
    return read(connection, schema, entities, false);
  }

  /**
   * As {@link #read(Connection, String, SchemaModel)}; with {@code exact}, the database is read
   * as it is ({@link DatabaseSchemaReader#read(Connection, String, boolean)}), for a desired
   * schema that was itself read from a database (a schema file).
   *
   * @since 0.17.0
   */
  public static SchemaModel read(Connection connection, String schema, SchemaModel entities,
                                 boolean exact) throws SQLException {
    return prepared(connection, schema, entities,
        DatabaseSchemaReader.read(connection, schema, exact), false);
  }

  /**
   * As {@link #read(Connection, String, SchemaModel)}, with the database read as it is
   * ({@link DatabaseSchemaReader#readAsIs}), for a baseline that rebuilds it: names keep the
   * database's spelling rather than the entities', and every check constraint and comment the
   * database has stays, also those the entities don't declare (written by hand in the old
   * tool's migrations), since a new database made from the baseline needs them too.
   *
   * @since 0.20.0
   */
  public static SchemaModel readAsIs(Connection connection, String schema, SchemaModel entities)
      throws SQLException {
    return prepared(connection, schema, entities,
        DatabaseSchemaReader.readAsIs(connection, schema), true);
  }

  /**
   * The database as read, with the entities' sequences, name case, checks and comments; read
   * {@code asIs}, with every check and comment the database has.
   */
  private static SchemaModel prepared(Connection connection, String schema,
                                      SchemaModel entities, SchemaModel read, boolean asIs)
      throws SQLException {
    SchemaModel database = withTableSequenceRows(connection, schema,
        read.withSequencesFrom(entities, DatabaseSchemaReader.sequenceNames(connection)),
        entities);
    // By connection: the product name doesn't tell CockroachDB or YugabyteDB from PostgreSQL.
    Optional<Dialect> dialect = Dialects.forConnection(connection);
    // Where names are case-insensitive, CLIENT in the database is the entities' client.
    if (!asIs && (DatabaseSchemaReader.foldsNames(connection)
        || dialect.map(d -> d.schemaCatalog().caseInsensitiveNames(connection)).orElse(false))) {
      database = database.withNameCaseFrom(entities);
    }
    if (asIs) {
      // Only a baseline that rebuilds the database keeps standalone sequence defaults; the
      // first generate compares with the entities, which name no such sequences.
      return withStandaloneSequences(withSequenceDefaults(database, entities),
          dialect.map(d -> d.schemaCatalog().standaloneSequences(connection, schema))
              .orElse(null));
    }
    boolean keepsComments = dialect.map(Dialect::keepsComments).orElse(true);
    return withEntityChecks(withSequenceDefaults(withEntityUniqueIndexes(database, entities),
        entities), entities, keepsComments);
  }

  /**
   * A one-column unique index of the entities, where the database's is read as a unique column:
   * the entities' index. The database reader takes such an index for the column's unique
   * constraint, as Hibernate does, but EclipseLink keeps an {@code @Index(unique = true)} an
   * index, and the first generate dropped the constraint to add the same index again (Jmix CRM:
   * IDX_USER__ON_USERNAME on SQL Server).
   */
  private static SchemaModel withEntityUniqueIndexes(SchemaModel database, SchemaModel entities) {
    List<SchemaModel.Table> tables = new ArrayList<>();
    for (SchemaModel.Table table : database.tables()) {
      SchemaModel.Table entity = entityTable(entities, table.name());
      // By column: of two unique indexes on one column, the last is taken.
      Map<String, SchemaModel.Index> adopted = new HashMap<>();
      for (SchemaModel.Index index : entity == null ? List.<SchemaModel.Index>of()
          : entity.indexes()) {
        if (!index.unique() || index.where() != null || index.columns().size() != 1
            || !index.details().equals(SchemaModel.IndexDetails.NONE)) {
          continue;
        }
        SchemaModel.Column column = entityColumn(table, index.columns().get(0));
        SchemaModel.Column declared = entityColumn(entity, index.columns().get(0));
        if (column != null && column.unique() && declared != null && !declared.unique()) {
          adopted.put(column.name(), new SchemaModel.Index(index.name(),
              List.of(column.name()), true));
        }
      }
      if (adopted.isEmpty()) {
        tables.add(table);
        continue;
      }
      List<SchemaModel.Column> columns = table.columns().stream()
          .map(c -> !adopted.containsKey(c.name()) ? c : new SchemaModel.Column(c.name(),
              c.sqlType(), c.nullable(), c.length(), c.precision(), c.scale(), c.defaultValue(),
              false, c.identity(), c.sequenceName(), c.logicalType(), c.comment(),
              c.generated()))
          .toList();
      List<SchemaModel.Index> indexes = new ArrayList<>(table.indexes());
      indexes.addAll(adopted.values());
      tables.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(), indexes,
          table.foreignKeys(), table.checks(), table.comment()));
    }
    return new SchemaModel(tables, database.sequences());
  }

  /**
   * The entities' sequences that are rows in a table (EclipseLink's table sequencing) and whose
   * row the database already has: they exist, so the first generate doesn't insert them again.
   */
  private static SchemaModel withTableSequenceRows(Connection connection, String schema,
                                                  SchemaModel database, SchemaModel entities) {
    List<SchemaModel.Sequence> found = new java.util.ArrayList<>(database.sequences());
    for (SchemaModel.Sequence sequence : entities.sequences()) {
      boolean tableExists = database.tables().stream()
          .anyMatch(t -> t.name().equalsIgnoreCase(sequence.table()));
      if (!sequence.inTable() || !tableExists
          || found.stream().anyMatch(s -> s.name().equalsIgnoreCase(sequence.name()))) {
        continue;
      }
      String table = (schema == null ? "" : schema + ".") + sequence.table();
      try (java.sql.PreparedStatement query = connection.prepareStatement("SELECT COUNT(*) FROM "
          + table + " WHERE " + sequence.nameColumn() + " = ?")) {
        query.setString(1, sequence.name());
        try (java.sql.ResultSet rows = query.executeQuery()) {
          if (rows.next() && rows.getLong(1) > 0) {
            found.add(sequence);
          }
        }
      } catch (SQLException e) {
        org.migrax.util.Log.debug("Could not read sequence {} from {}: {}", sequence.name(),
            table, e.getMessage());
      }
    }
    return new SchemaModel(database.tables(), found);
  }

  /**
   * The entity's version of a database check: the check with the same name, or else an
   * unnamed entity check with the same condition (Hibernate created it without a name, so the
   * database chose one), kept under the database's name. Null when the entities don't declare
   * it.
   */
  private static SchemaModel.Check entityCheck(SchemaModel.Table entity,
                                               SchemaModel.Check check) {
    return entity.checks().stream().filter(c -> c.name().equalsIgnoreCase(check.name()))
        .findFirst()
        .or(() -> entity.checks().stream()
            .filter(c -> SchemaModel.hasGeneratedName(entity.name(), c)
                && SchemaModel.sameCheckCondition(c.expression(), check.expression()))
            .findFirst()
            .map(c -> new SchemaModel.Check(check.name(), c.expression())))
        .orElse(null);
  }

  /**
   * The entity table for a database table: the same name, or else the one name that differs
   * only in letter case or quotes (a database read as it is keeps its own spelling).
   */
  private static SchemaModel.Table entityTable(SchemaModel entities, String name) {
    SchemaModel.Table table = entities.table(name);
    if (table != null) {
      return table;
    }
    java.util.List<SchemaModel.Table> matches = entities.tables().stream()
        .filter(t -> SchemaModel.bareName(t.name()).equalsIgnoreCase(SchemaModel.bareName(name)))
        .toList();
    return matches.size() == 1 ? matches.get(0) : null;
  }

  /** The entity column for a database column, found the same way as {@link #entityTable}. */
  private static SchemaModel.Column entityColumn(SchemaModel.Table entity, String name) {
    SchemaModel.Column column = entity.column(name);
    if (column != null) {
      return column;
    }
    java.util.List<SchemaModel.Column> matches = entity.columns().stream()
        .filter(c -> SchemaModel.bareName(c.name()).equalsIgnoreCase(SchemaModel.bareName(name)))
        .toList();
    return matches.size() == 1 ? matches.get(0) : null;
  }

  /**
   * Only the checks and comments the entities declare are Migrax's: others in the database
   * (Hibernate's enum checks, hand-written ones) are left out, so the first generate never
   * drops or clears them. Databases report a check's condition in their own words
   * ({@code balance >= 0} comes back as {@code (balance >= (0)::numeric)} on PostgreSQL), so a
   * check with the entity's name is taken as that check, written as the entity writes it. A
   * database that keeps no comments (SQLite) is taken to have the entities' comments.
   */
  private static SchemaModel withEntityChecks(SchemaModel database, SchemaModel entities,
                                              boolean keepsComments) {
    java.util.List<SchemaModel.Table> tables = new java.util.ArrayList<>();
    for (SchemaModel.Table table : database.tables()) {
      SchemaModel.Table entity = entityTable(entities, table.name());
      java.util.List<SchemaModel.Check> checks = entity == null ? java.util.List.of()
          : table.checks().stream().map(check -> entityCheck(entity, check))
              .filter(java.util.Objects::nonNull).toList();
      java.util.List<SchemaModel.Column> columns = table.columns().stream().map(c -> {
        SchemaModel.Column wanted = entity == null ? null : entityColumn(entity, c.name());
        String comment = wanted == null || wanted.comment() == null ? null
            : keepsComments ? c.comment() : wanted.comment();
        return new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(), c.length(),
            c.precision(), c.scale(), c.defaultValue(), c.unique(), c.identity(),
            c.sequenceName(), c.logicalType(), comment, c.generated());
      }).toList();
      String comment = entity == null || entity.comment() == null ? null
          : keepsComments ? table.comment() : entity.comment();
      tables.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(),
          table.indexes(), table.foreignKeys(), checks, comment));
    }
    return new SchemaModel(tables, database.sequences());
  }

  /**
   * Columns whose default takes the next value of a sequence no column owns keep that default,
   * and the baseline creates the sequence: they are not identity columns, which would count on
   * their own (DHIS2's changelog tables, whose rows its own SQL inserts). A {@code serial}
   * column's own sequence stays an identity column, which works the same.
   *
   * @param standalone {@link org.migrax.dialect.SchemaCatalog#standaloneSequences}, or null
   */
  static SchemaModel withStandaloneSequences(SchemaModel database,
                                             Map<String, SchemaModel.Sequence> standalone) {
    if (standalone == null || standalone.isEmpty()) {
      return database;
    }
    List<SchemaModel.Sequence> sequences = new ArrayList<>(database.sequences());
    List<SchemaModel.Table> tables = new ArrayList<>();
    for (SchemaModel.Table table : database.tables()) {
      List<SchemaModel.Column> columns = table.columns().stream().map(c -> {
        SchemaModel.Sequence sequence = c.identity() && c.sequenceName() != null
            ? standalone.get(c.sequenceName().toLowerCase(java.util.Locale.ROOT)) : null;
        if (sequence == null) {
          return c;
        }
        if (sequences.stream().noneMatch(s -> s.name().equalsIgnoreCase(sequence.name()))) {
          sequences.add(sequence);
        }
        return new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(), c.length(),
            c.precision(), c.scale(), c.defaultValue(), c.unique(), false, c.sequenceName(),
            c.logicalType(), c.comment(), c.generated());
      }).toList();
      tables.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(), table.indexes(),
          table.foreignKeys(), table.checks(), table.comment()));
    }
    return new SchemaModel(tables, sequences);
  }

  /**
   * Ids that take their value from the entity's own sequence. Migrax writes them with a
   * {@code DEFAULT nextval('customer_seq')}, which PostgreSQL's driver reports as an
   * auto-increment column; they are not identity columns. Columns whose default uses any other
   * sequence (such as a legacy {@code serial} column) keep the identity flag the database
   * reports; a baseline that rebuilds the database then also keeps a sequence no column owns
   * ({@link #withStandaloneSequences}).
   */
  static SchemaModel withSequenceDefaults(SchemaModel database, SchemaModel entities) {
    java.util.List<SchemaModel.Table> tables = new java.util.ArrayList<>();
    for (SchemaModel.Table table : database.tables()) {
      SchemaModel.Table entity = entityTable(entities, table.name());
      java.util.List<SchemaModel.Column> columns = table.columns().stream().map(c -> {
        SchemaModel.Column wanted = entity == null ? null : entityColumn(entity, c.name());
        boolean ownSequence = c.identity() && c.sequenceName() != null && wanted != null
            && !wanted.identity()
            && (c.sequenceName().equalsIgnoreCase(wanted.sequenceName())
                || entities.sequences().stream()
                    .anyMatch(s -> s.name().equalsIgnoreCase(c.sequenceName())));
        // The database's sequence default stays where the entity names no sequence of its own
        // (it takes ids from the sequence through its generator): native inserts rely on it
        // (DHIS2's changelog tables, DEFAULT nextval('trackedentitychangelog_sequence')).
        return !ownSequence ? c : new SchemaModel.Column(c.name(), c.sqlType(), c.nullable(),
            c.length(), c.precision(), c.scale(), c.defaultValue(), c.unique(), false,
            wanted.sequenceName() != null ? wanted.sequenceName() : c.sequenceName(),
            c.logicalType(), c.comment(), c.generated());
      }).toList();
      tables.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(), table.indexes(),
          table.foreignKeys(), table.checks(), table.comment()));
    }
    return new SchemaModel(tables, database.sequences());
  }

  /**
   * The snapshot of a database Migrax adopts from another tool ({@code migrax import}): the
   * entities, as far as the database already has them. Entity tables, columns, non-unique
   * indexes and sequences the database lacks are left out, so the next {@code generate} creates
   * them, together with the foreign keys on them. Everything else is the entities' version: a
   * table, column or constraint the database has in its own way (a stricter {@code NOT NULL},
   * another size, a hand-written index, a table no entity maps) stays as it is, and only later
   * entity changes become migrations. Unique indexes, checks and foreign keys between what the
   * database has are taken as the entities have them, so they are never generated: they would
   * have to hold for the data already there.
   *
   * @param database the database as {@link #read(Connection, String, SchemaModel)} reads it
   * @since 0.20.0
   */
  public static SchemaModel adopted(SchemaModel database, SchemaModel entities, Dialect dialect) {
    SchemaModel aligned = align(entities, database, dialect);
    List<SchemaModel.Table> tables = new java.util.ArrayList<>();
    for (SchemaModel.Table table : aligned.tables()) {
      SchemaModel.Table found = entityTable(database, table.name());
      if (found == null) {
        continue;
      }
      List<SchemaModel.Column> columns = table.columns().stream()
          .filter(c -> entityColumn(found, c.name()) != null).toList();
      java.util.Set<String> kept = new java.util.HashSet<>();
      columns.forEach(c -> kept.add(bareKey(c.name())));
      // An index expression, in parentheses, uses columns the table has.
      java.util.function.Predicate<List<String>> existing = names -> names.stream()
          .allMatch(n -> n.startsWith("(") || kept.contains(bareKey(n)));
      // A key on a column the database lacks: the database's own key, when it uses columns the
      // snapshot has, so generate changes it with the new column; else the entity's.
      SchemaModel.PrimaryKey primaryKey = table.primaryKey() == null
          || existing.test(table.primaryKey().columns()) || found.primaryKey() == null
          || !existing.test(found.primaryKey().columns()) ? table.primaryKey()
          : found.primaryKey();
      List<SchemaModel.Index> indexes = table.indexes().stream()
          .filter(index -> index.unique() ? existing.test(index.columns())
              : found.indexes().stream().anyMatch(i -> i.name().equalsIgnoreCase(index.name())
                  || i.sameAs(index)))
          .toList();
      List<SchemaModel.ForeignKey> foreignKeys = table.foreignKeys().stream()
          .filter(key -> existing.test(key.columns()) && referencesExisting(database, key))
          .toList();
      tables.add(new SchemaModel.Table(table.name(), columns, primaryKey, indexes, foreignKeys,
          table.checks(), table.comment()));
    }
    List<SchemaModel.Sequence> sequences = aligned.sequences().stream()
        .filter(s -> database.sequences().stream()
            .anyMatch(d -> d.name().equalsIgnoreCase(s.name())))
        .toList();
    return new SchemaModel(tables, sequences);
  }

  /** True when the database has the table and columns a foreign key points at. */
  private static boolean referencesExisting(SchemaModel database, SchemaModel.ForeignKey key) {
    SchemaModel.Table referenced = entityTable(database, key.referencedTable());
    return referenced != null && key.referencedColumns().stream()
        .allMatch(c -> entityColumn(referenced, c) != null);
  }

  private static String bareKey(String name) {
    return SchemaModel.bareName(name).toLowerCase(java.util.Locale.ROOT);
  }

  /**
   * The entities with the constraint names and column types of {@code previous} (the snapshot or
   * the database) wherever they mean the same thing, so only real differences remain.
   */
  public static SchemaModel align(SchemaModel entities, SchemaModel previous, Dialect dialect) {
    return entities.withConstraintNamesFrom(previous)
        .withCompatibleTypesFrom(previous, (existing, wanted) -> sameType(dialect, existing, wanted));
  }

  /** True when the dialect writes the same SQL type for both columns. */
  private static boolean sameType(Dialect dialect, SchemaModel.Column existing,
                                  SchemaModel.Column wanted) {
    // A UUID column stays as it is, whether stored natively or as binary(16): Hibernate reads
    // both, and converting it would rewrite every value.
    try {
      if ("uuid".equals(existing.logicalType()) && ("uuid".equals(wanted.logicalType())
          || List.of("binary(16)", "raw(16)", "uniqueidentifier", "uuid")
              .contains(normalize(dialect.columnType(wanted))))) {
        return true;
      }
      // Without a UUID type (Derby), the database reports the 16 bytes as binary.
      if ("varbinary".equals(existing.logicalType())
          && Integer.valueOf(16).equals(existing.length())
          && ("uuid".equals(wanted.logicalType()) || List.of("char(16)forbitdata", "binary(16)")
              .contains(normalize(dialect.columnType(wanted))))) {
        return true;
      }
      return normalize(dialect.columnType(existing)).equals(normalize(dialect.columnType(wanted)));
    } catch (RuntimeException e) {
      return false; // a type this dialect can't write: let the normal comparison decide
    }
  }

  /**
   * SQL type text with spacing, case and standard synonyms (numeric = decimal, double precision
   * = double) evened out.
   */
  static String normalize(String type) {
    return type.toLowerCase(java.util.Locale.ROOT).replace(" ", "")
        .replace("numeric", "decimal").replace("charactervarying", "varchar")
        .replace("doubleprecision", "double");
  }
}
