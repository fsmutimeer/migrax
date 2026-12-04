package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.ops.AddColumn;
import org.migrax.ops.AddForeignKey;
import org.migrax.ops.AddIndex;
import org.migrax.ops.AddPrimaryKey;
import org.migrax.ops.AddUnique;
import org.migrax.ops.AlterColumn;
import org.migrax.ops.CreateTable;
import org.migrax.ops.DropColumn;
import org.migrax.ops.DropForeignKey;
import org.migrax.ops.DropIndex;
import org.migrax.ops.DropPrimaryKey;
import org.migrax.ops.DropTable;
import org.migrax.ops.DropUnique;
import org.migrax.ops.Operation;
import org.migrax.ops.RenameColumn;
import org.migrax.ops.RenameTable;
import org.migrax.ops.RunSql;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * SQLite dialect (SQLite 3.35 or newer, with the {@code org.xerial:sqlite-jdbc} driver).
 *
 * <p>SQLite changes little in place: it adds, renames and drops columns, renames tables, and
 * creates and drops indexes. Every other change to an existing table (column types and
 * nullability, primary keys, foreign keys, unique constraints) is made by rebuilding the table:
 * create the new table, copy the rows, drop the old one and rename the new one, which is the
 * procedure SQLite's documentation gives. {@link #prepare} turns those changes into rebuilds.
 *
 * @since 0.2.0
 */
public final class SqliteDialect extends AbstractDialect {
  /** Migration locks for in-memory databases, per URL; shared by every instance. */
  private static final ConcurrentHashMap<String, ReentrantLock> MEMORY_LOCKS =
      new ConcurrentHashMap<>();

  private static final Set<String> RESERVED = Set.of(
      "abort", "action", "after", "analyze", "attach", "autoincrement", "before", "begin",
      "cascade", "cast", "collate", "commit", "conflict", "database", "deferrable", "deferred",
      "detach", "each", "escape", "exclusive", "explain", "fail", "glob", "if", "ignore",
      "immediate", "index", "indexed", "initially", "instead", "isnull", "key", "limit", "match",
      "no", "notnull", "of", "offset", "plan", "pragma", "query", "raise", "recursive", "regexp",
      "reindex", "release", "rename", "replace", "restrict", "rollback", "row", "savepoint",
      "temp", "temporary", "transaction", "trigger", "vacuum", "view", "virtual", "without");

  @Override
  public String id() {
    return "sqlite";
  }

  @Override
  public ScriptTool scriptTool() {
    return SQLITE3;
  }

  /** SQLite's sqlite3 shell. */
  private static final ScriptTool SQLITE3 = new ScriptTool() {
    @Override
    public String runCommand() {
      return "sqlite3 -bail <database file> < <this file>";
    }
  };

  @Override
  public boolean keepsComments() {
    return false;
  }

  /** Each SQLite database is its own file. */
  @Override
  public boolean hasSchemas() {
    return false;
  }

  @Override
  public boolean countsRowsForTableSize() {
    return true;
  }

  /** {@link #prepare} rebuilds the table instead. */
  @Override
  public boolean dropsForeignKeys() {
    return false;
  }

  /**
   * In hibernate-community-dialects, which SQLite projects add. Hibernate 5 has no SQLite
   * dialect: the project's own hibernate.dialect setting applies.
   */
  @Override
  public List<String> hibernateDialects(int hibernateMajor) {
    return hibernateMajor <= 5 ? List.of()
        : List.of("org.hibernate.community.dialect.SQLiteDialect");
  }

  /** SQLite has no sequences: Hibernate keeps them as tables. */
  @Override
  public boolean hibernateSequencesAreTables() {
    return true;
  }

  /**
   * Hibernate's validator rejects the integer row-id columns that its own SQLite dialect
   * creates for Long ids.
   */
  @Override
  public boolean hibernateValidationWorks() {
    return false;
  }

  @Override
  protected Set<String> reservedWords() {
    return RESERVED;
  }

  @Override
  public String quote(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  @Override
  protected String logicalType(SchemaModel.Column c, String logical) {
    return switch (logical) {
      case "varchar", "nvarchar" -> "varchar(" + length(c) + ")";
      case "text", "json" -> "text";
      case "clob" -> "clob";
      case "varbinary", "blob" -> "blob";
      // Not "integer": only an integer primary key declared exactly so becomes the row id.
      case "integer" -> "int";
      case "bigint" -> "bigint";
      case "boolean" -> "boolean";
      case "decimal" -> numeric("numeric", c, "numeric(38,2)");
      case "double" -> "double";
      case "float" -> "float";
      case "uuid" -> "blob";
      case "date" -> "date";
      case "time" -> "time";
      case "timestamp" -> "timestamp";
      case "timestamptz" -> "timestamp";
      default -> null;
    };
  }

  /**
   * SQLite stores every integer type the same way (up to 8 bytes), and an identity column must
   * be declared {@code integer}: compare them all as {@code integer}.
   */
  @Override
  public String columnType(SchemaModel.Column column) {
    String type = super.columnType(column);
    return type.toLowerCase(Locale.ROOT).matches("bigint|int|smallint|tinyint|int8|int4|int2")
        ? "integer" : type;
  }

  /**
   * An identity column is SQLite's row id: an {@code integer} primary key gets its value from
   * the row id when none is given. Only the exact type {@code integer} does that.
   */
  @Override
  protected String identityType(SchemaModel.Column c) {
    return "integer";
  }

  /** Foreign keys are part of the table: SQLite can't add them later. */
  @Override
  protected String createTable(SchemaModel.Table t) {
    String table = super.createTable(t);
    if (t.foreignKeys().isEmpty()) {
      return table;
    }
    String keys = t.foreignKeys().stream()
        .map(k -> "CONSTRAINT " + q(k.name()) + " FOREIGN KEY (" + join(k.columns())
            + ") REFERENCES " + q(k.referencedTable()) + " (" + join(k.referencedColumns()) + ")"
            + foreignKeyActions(k))
        .collect(Collectors.joining(", "));
    return table.substring(0, table.length() - 1) + ", " + keys + ")";
  }

  /** A unique constraint added later is a unique index, which SQLite treats the same. */
  @Override
  public String render(Operation o) {
    if (o instanceof org.migrax.ops.SetComment) {
      return "-- SQLite keeps no comments";
    }
    if (o instanceof AddUnique x) {
      return "CREATE UNIQUE INDEX " + q(x.name()) + " ON " + q(x.table()) + " (" + q(x.column())
          + ")";
    }
    if (needsRebuild(o) && !(o instanceof AddColumn) && !(o instanceof DropColumn)) {
      // Shown when one change is printed on its own (plan, error reports); migration files
      // get the rebuild from prepare().
      return "-- SQLite rebuilds table " + table(o) + " for this change";
    }
    return super.render(o);
  }

  @Override
  protected String sequenceDefault(String name) {
    return null;
  }

  /** SQLite has no sequences: Hibernate keeps the next value in a one-row table. */
  @Override
  protected String createSequence(SchemaModel.Sequence s) {
    return "CREATE TABLE " + q(s.name()) + " (next_val bigint);\n"
        + "INSERT INTO " + q(s.name()) + " VALUES (" + s.initialValue() + ")";
  }

  @Override
  protected String dropSequence(String name) {
    return "DROP TABLE " + q(name);
  }

  // ------------------------------------------------------------------ table rebuilds

  /**
   * Replaces changes SQLite can't make in place with a rebuild of the table, and moves the
   * foreign keys of new tables into their CREATE TABLE.
   */
  @Override
  public List<Operation> prepare(List<Operation> operations, SchemaModel before,
                                 SchemaModel after) {
    Set<String> created = new LinkedHashSet<>();
    Set<String> dropped = new LinkedHashSet<>();
    for (Operation operation : operations) {
      if (operation instanceof CreateTable x) {
        created.add(x.table().name());
      } else if (operation instanceof DropTable x) {
        dropped.add(x.table());
      }
    }
    Set<String> rebuilt = new LinkedHashSet<>();
    for (Operation operation : operations) {
      String table = table(operation);
      if (table != null && !created.contains(table) && !dropped.contains(table)
          && needsRebuild(operation)) {
        rebuilt.add(table);
      }
    }
    SchemaModel renamed = before;
    for (Operation operation : operations) {
      renamed = applyRename(renamed, operation);
    }
    List<Operation> result = new ArrayList<>();
    for (Operation operation : operations) {
      String table = table(operation);
      if (operation instanceof AddForeignKey && created.contains(table)
          || operation instanceof org.migrax.ops.SetComment) {
        continue;
      }
      if (table != null && rebuilt.contains(table)
          && !(operation instanceof RenameTable) && !(operation instanceof RenameColumn)) {
        continue;
      }
      result.add(operation);
    }
    for (String table : rebuilt) {
      // The rebuild runs after every rename: a rollback changes a table and then gives it its
      // old name back, so the table is found under the name it has at the end.
      String name = finalName(table, operations);
      SchemaModel.Table target = after.table(name);
      SchemaModel.Table current = renamed.table(name);
      if (target == null || current == null) {
        throw new IllegalStateException("Cannot rebuild SQLite table '" + table + "': it is "
            + "not in the schema after this migration. This is a bug in Migrax; please report "
            + "it with the entity changes of this migration.");
      }
      result.add(new RunSql(rebuild(current, target), false));
    }
    return result;
  }

  /**
   * A table's name at the end of the list: only the table renames after the last operation
   * that changes it count (renames before it already gave it the name that operation uses).
   */
  private static String finalName(String table, List<Operation> operations) {
    int last = -1;
    for (int i = 0; i < operations.size(); i++) {
      if (table.equalsIgnoreCase(table(operations.get(i)))
          && !(operations.get(i) instanceof RenameTable)) {
        last = i;
      }
    }
    String name = table;
    for (int i = last + 1; i < operations.size(); i++) {
      if (operations.get(i) instanceof RenameTable x && x.from().equalsIgnoreCase(name)) {
        name = x.to();
      }
    }
    return name;
  }

  /** The schema after a rename operation; other operations leave it as it is. */
  private static SchemaModel applyRename(SchemaModel model, Operation operation) {
    List<SchemaModel.Table> tables = new ArrayList<>();
    for (SchemaModel.Table t : model.tables()) {
      if (operation instanceof RenameTable x && t.name().equalsIgnoreCase(x.from())) {
        t = new SchemaModel.Table(x.to(), t.columns(), t.primaryKey(), t.indexes(),
            t.foreignKeys(), t.checks(), t.comment());
      } else if (operation instanceof RenameColumn x && t.name().equalsIgnoreCase(x.table())) {
        List<SchemaModel.Column> columns = t.columns().stream()
            .map(c -> !c.name().equalsIgnoreCase(x.from()) ? c : new SchemaModel.Column(x.to(),
                c.sqlType(), c.nullable(), c.length(), c.precision(), c.scale(),
                c.defaultValue(), c.unique(), c.identity(), c.sequenceName(), c.logicalType(),
                c.comment(), c.generated()))
            .toList();
        t = new SchemaModel.Table(t.name(), columns, t.primaryKey(), t.indexes(),
            t.foreignKeys(), t.checks(), t.comment());
      }
      tables.add(t);
    }
    return new SchemaModel(tables, model.sequences());
  }

  private static boolean needsRebuild(Operation operation) {
    if (operation instanceof AddColumn x) {
      SchemaModel.Column c = x.column();
      return c.unique() || c.identity() || !c.nullable() && c.defaultValue() == null;
    }
    return operation instanceof AlterColumn || operation instanceof DropColumn
        || operation instanceof AddPrimaryKey || operation instanceof DropPrimaryKey
        || operation instanceof AddForeignKey || operation instanceof DropForeignKey
        || operation instanceof org.migrax.ops.RenameForeignKey
        || operation instanceof DropUnique || operation instanceof org.migrax.ops.AddCheck
        || operation instanceof org.migrax.ops.DropCheck;
  }

  /** The table an operation changes, or null for sequences and plain SQL. */
  private static String table(Operation operation) {
    if (operation instanceof CreateTable x) return x.table().name();
    if (operation instanceof DropTable x) return x.table();
    if (operation instanceof AddColumn x) return x.table();
    if (operation instanceof DropColumn x) return x.table();
    if (operation instanceof RenameColumn x) return x.table();
    if (operation instanceof RenameTable x) return x.to();
    if (operation instanceof AlterColumn x) return x.table();
    if (operation instanceof AddPrimaryKey x) return x.table();
    if (operation instanceof DropPrimaryKey x) return x.table();
    if (operation instanceof AddIndex x) return x.table();
    if (operation instanceof DropIndex x) return x.table();
    if (operation instanceof AddForeignKey x) return x.table();
    if (operation instanceof DropForeignKey x) return x.table();
    if (operation instanceof org.migrax.ops.RenameForeignKey x) return x.table();
    if (operation instanceof AddUnique x) return x.table();
    if (operation instanceof DropUnique x) return x.table();
    if (operation instanceof org.migrax.ops.AddCheck x) return x.table();
    if (operation instanceof org.migrax.ops.DropCheck x) return x.table();
    if (operation instanceof org.migrax.ops.SetComment x) return x.table();
    return null;
  }

  /**
   * SQLite's procedure for changing a table: create the new table under a temporary name, copy
   * the columns both versions have, drop the old table, rename the new one and recreate its
   * indexes. Foreign keys of the new table are then checked, so a rebuild that breaks one
   * fails and is rolled back.
   */
  private String rebuild(SchemaModel.Table before, SchemaModel.Table after) {
    String name = after.name();
    String temporary = "migrax_new_" + name;
    List<String> statements = new ArrayList<>();
    statements.add("-- SQLite can't change this table in place: it is rebuilt with its rows.\n"
        + createTable(new SchemaModel.Table(temporary, after.columns(), after.primaryKey(),
            List.of(), after.foreignKeys(), after.checks(), after.comment())));
    if (before != null) {
      List<String> copied = after.columns().stream().map(SchemaModel.Column::name)
          .filter(column -> before.column(column) != null).toList();
      if (!copied.isEmpty()) {
        statements.add("INSERT INTO " + q(temporary) + " (" + join(copied) + ") SELECT "
            + join(copied) + " FROM " + q(name));
      }
    }
    statements.add("DROP TABLE " + q(name));
    statements.add("ALTER TABLE " + q(temporary) + " RENAME TO " + q(name));
    for (SchemaModel.Index index : after.indexes()) {
      statements.add("CREATE " + (index.unique() ? "UNIQUE " : "") + "INDEX " + q(index.name())
          + " ON " + q(name) + " " + indexKeys(index));
    }
    if (!after.foreignKeys().isEmpty()) {
      statements.add("CREATE TEMP TABLE migrax_foreign_key_check (broken integer "
          + "CONSTRAINT rebuilt_table_breaks_a_foreign_key CHECK (broken = 0))");
      statements.add("INSERT INTO migrax_foreign_key_check SELECT COUNT(*) FROM "
          + "pragma_foreign_key_check('" + name.replace("'", "''") + "')");
      statements.add("DROP TABLE migrax_foreign_key_check");
    }
    return String.join(";\n", statements);
  }

  // ------------------------------------------------------------------ migration lock

  /**
   * SQLite has no lock that another process can see, so the lock is an operating-system lock
   * on a file next to the database ({@code <database>.migrax-lock}); in-memory databases are
   * only locked within this JVM. While it is held, the connection's foreign key enforcement is
   * off: SQLite can only rebuild a table that others refer to with it off, and it can only be
   * switched outside a transaction.
   */
  @Override
  public AutoCloseable acquireMigrationLock(Connection connection, String resource)
      throws SQLException {
    String url = connection.getMetaData().getURL();
    Path file = databaseFile(url);
    AutoCloseable lock = file == null ? memoryLock(url) : fileLock(file);
    boolean foreignKeys;
    try {
      foreignKeys = pragma(connection, "foreign_keys") == 1;
      if (foreignKeys) {
        setForeignKeys(connection, false);
      }
    } catch (SQLException e) {
      closeQuietly(lock, e);
      throw e;
    }
    return () -> {
      try {
        if (foreignKeys) {
          setForeignKeys(connection, true);
        }
      } finally {
        lock.close();
      }
    };
  }

  /** The database file of a {@code jdbc:sqlite:} URL, or null for an in-memory database. */
  static Path databaseFile(String url) {
    String path = url.substring(url.indexOf(':', "jdbc:".length()) + 1);
    int query = path.indexOf('?');
    String parameters = query < 0 ? "" : path.substring(query + 1);
    path = query < 0 ? path : path.substring(0, query);
    if (path.startsWith("file:")) {
      path = path.substring("file:".length());
    }
    if (path.isBlank() || path.equals(":memory:") || path.startsWith(":resource:")
        || parameters.toLowerCase(Locale.ROOT).contains("mode=memory")) {
      return null;
    }
    return Path.of(path).toAbsolutePath();
  }

  private static AutoCloseable memoryLock(String url) throws SQLException {
    ReentrantLock lock = MEMORY_LOCKS.computeIfAbsent(url, ignored -> new ReentrantLock());
    if (!lock.tryLock()) {
      throw new MigrationLockHeldException("Another Migrax invocation in this JVM is applying migrations.");
    }
    return lock::unlock;
  }

  private static AutoCloseable fileLock(Path database) throws SQLException {
    Path lockFile = database.resolveSibling(database.getFileName() + ".migrax-lock");
    FileChannel channel;
    try {
      channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    } catch (IOException e) {
      throw new SQLException("Could not open the migration lock file " + lockFile + ": "
          + e.getMessage(), e);
    }
    FileLock lock;
    try {
      lock = channel.tryLock();
    } catch (OverlappingFileLockException | IOException e) {
      lock = null;
    }
    if (lock == null) {
      try {
        channel.close();
      } catch (IOException ignored) {
        // The lock is held by someone else either way.
      }
      throw new MigrationLockHeldException("Another Migrax process is applying migrations to " + database
          + ".");
    }
    FileLock held = lock;
    return () -> {
      try {
        held.release();
      } finally {
        channel.close();
      }
    };
  }

  private static int pragma(Connection connection, String name) throws SQLException {
    try (Statement statement = connection.createStatement();
         ResultSet result = statement.executeQuery("PRAGMA " + name)) {
      return result.next() ? result.getInt(1) : 0;
    }
  }

  /** PRAGMA foreign_keys does nothing inside a transaction, so it runs outside one. */
  private static void setForeignKeys(Connection connection, boolean on) throws SQLException {
    boolean autoCommit = connection.getAutoCommit();
    if (!autoCommit) {
      // Nothing of the migration is pending here: it has committed, or failed and rolled back.
      connection.rollback();
      connection.setAutoCommit(true);
    }
    try (Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA foreign_keys = " + (on ? "ON" : "OFF"));
    } finally {
      if (!autoCommit) {
        connection.setAutoCommit(false);
      }
    }
  }

  private static void closeQuietly(AutoCloseable closeable, Exception failure) {
    try {
      closeable.close();
    } catch (Exception e) {
      failure.addSuppressed(e);
    }
  }

  @Override
  public boolean integersShareOneSize() {
    return true;
  }

  @Override
  public ScratchSetup scratch() {
    return ScratchSetup.inFile("jdbc:sqlite:{file}", "", "");
  }

  private static final Pattern CHECK = Pattern.compile(
      "(?i)CONSTRAINT\\s+[\"`\\[]?([A-Za-z0-9_$]+)[\"`\\]]?\\s+CHECK\\s*\\(");
  private static final Pattern UNNAMED_CHECK = Pattern.compile("(?i)\\bCHECK\\s*\\(");

  /**
   * Checks only in the table's CREATE statement (SQLite keeps no comments); decimals sized as
   * precision plus scale; an {@code integer} primary key is the row id.
   */
  @Override
  public SchemaCatalog schemaCatalog() {
    return new SchemaCatalog() {
      /** SQLite keeps a name as written and compares names without regard to case. */
      @Override
      public boolean caseInsensitiveNames(Connection connection) {
        return true;
      }

      @Override
      public void readChecksAndComments(Connection connection, String catalog, String schema,
                                        List<String> tables, Details details) {
        for (String[] row : query(connection,
            "SELECT name, NULL, sql FROM sqlite_master WHERE type = 'table'")) {
          if (row[2] == null) {
            continue;
          }
          Set<Integer> named = new HashSet<>();
          Matcher matcher = CHECK.matcher(row[2]);
          while (matcher.find()) {
            named.add(matcher.end() - 1);
            details.addCheck(row[0], matcher.group(1), parenthesized(row[2], matcher.end() - 1));
          }
          // A check without a name has none in SQLite either; it gets the one Migrax would give.
          Matcher unnamed = UNNAMED_CHECK.matcher(row[2]);
          while (unnamed.find()) {
            if (!named.contains(unnamed.end() - 1)) {
              String condition = parenthesized(row[2], unnamed.end() - 1).strip();
              details.addCheck(row[0], SchemaModel.checkConstraintName(row[0], condition),
                  condition);
            }
          }
        }
      }

      /** The driver reports numeric(10,2) with a size of 12. */
      @Override
      public boolean precisionIncludesScale() {
        return true;
      }

      @Override
      public boolean integerPrimaryKeyIsRowId() {
        return true;
      }
    };
  }

  /** The text inside the parentheses that open at {@code open}. */
  private static String parenthesized(String sql, int open) {
    int depth = 0;
    for (int i = open; i < sql.length(); i++) {
      char ch = sql.charAt(i);
      if (ch == '(') {
        depth++;
      } else if (ch == ')' && --depth == 0) {
        return sql.substring(open + 1, i);
      }
    }
    return sql.substring(open + 1);
  }
}
