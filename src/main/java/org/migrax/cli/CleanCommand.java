package org.migrax.cli;

import static org.migrax.cli.ExitCode.OK;

import org.migrax.dialect.Dialect;
import org.migrax.model.SchemaModel;
import org.migrax.ops.DropForeignKey;
import org.migrax.ops.DropSequence;
import org.migrax.ops.DropTable;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.plugin.RuntimeJdbc;
import org.migrax.runner.DatabaseMigrationLock;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code migrax clean}: drop every table, view and sequence, for development databases. */
final class CleanCommand implements Command {

  /** CockroachDB's migration lock lives in this table; it goes last, after the lock is free. */
  private static final String LOCK_TABLE = "migrax_lock";

  @Override
  public String name() {
    return "clean";
  }

  @Override
  public Group group() {
    return Group.MAINTENANCE;
  }

  @Override
  public String summary() {
    return "Drop every table, view and sequence (development databases)";
  }

  @Override
  public String usage() {
    return "migrax clean [--dry-run] [--yes]";
  }

  @Override
  public String description() {
    return """
        Empties the database so 'migrax migrate' can rebuild it from the migrations: drops every
        table (the migration history too), view and sequence in the configured schema. Data is
        deleted and can't be restored. Migration files and the snapshot are not touched. On
        PostgreSQL, objects that belong to an extension are kept. Asks before dropping; --yes
        confirms without asking. --dry-run lists what would be dropped. Set
        MIGRAX_CLEAN_DISABLED=true on servers where clean must never run.""";
  }

  @Override
  public boolean jsonResult() {
    return true;
  }

  @Override
  public List<String> options() {
    return List.of("--json", "--dry-run", "--yes", "--lock-timeout", "--url", "--user",
        "--password", "--password-file", "--schema", "--schemas", "--classpath", "--no-build",
        "--database");
  }

  @Override
  public int run(CommandContext context) throws Exception {
    Project project = context.project();
    Args args = context.args();
    PrintStream out = context.out();
    if (disabled()) {
      throw new UsageException(ErrorCode.CLEAN_DISABLED, "clean is disabled here (MIGRAX_CLEAN_DISABLED is true).",
          "It drops everything in the database; unset MIGRAX_CLEAN_DISABLED only on a "
              + "development or test database.");
    }
    project.requireUrl();
    Dialect dialect = project.dialect(false, out);
    // Only shown to the user (project.connect() connects): never with its password.
    String url = RuntimeJdbc.sanitizeUrl(project.credentials().url());
    try (Connection connection = project.connect()) {
      // The URL may hide its database, and this asks before dropping everything in it.
      String catalog = connection.getCatalog();
      String target = catalog == null || catalog.isBlank() ? url
          : "database " + catalog + " at " + url;
      // All of them first: a schema that is refused stops the command before anything is dropped.
      for (String schema : schemas(project, args)) {
        if (schema != null) {
          Project.useStoredSchema(connection, schema);
        }
      }
      for (String schema : schemas(project, args)) {
        String stored = schema == null ? null : Project.useStoredSchema(connection, schema);
        String where = schema == null ? target : "schema " + schema + " of " + target;
        Objects objects = Objects.read(connection, stored);
        if (objects.isEmpty()) {
          out.println("Nothing to clean in " + where + ".");
          context.resultList("schemas").add(JsonOut.object("schema", schema, "dropped",
              objects.json()));
          continue;
        }
        if (args.flag("--dry-run")) {
          out.println("Would drop from " + where + ":");
          objects.print(out);
          context.resultList("schemas").add(JsonOut.object("schema", schema, "wouldDrop",
              objects.json()));
          continue;
        }
        String question = "Drop " + objects.count() + " from " + where
            + "? This deletes all their data.";
        if (!args.flag("--yes", "-y")) {
          if (!context.interactive()) {
            throw new UsageException("clean deletes everything in " + where + ".",
                "Check it is the right database (migrax clean --dry-run), then rerun with --yes.");
          }
          objects.print(out);
          if (!context.confirm(question)) {
            out.println("Nothing dropped.");
            return OK;
          }
        }
        drop(connection, inSchema(dialect, stored), objects, stored, project.lockTimeout());
        out.println("Dropped " + objects.count() + " from " + where + ".");
        context.resultList("schemas").add(JsonOut.object("schema", schema, "dropped",
            objects.json()));
      }
    }
    if (!args.flag("--dry-run")) {
      out.println("Run 'migrax migrate' to rebuild the schema from the migrations.");
    }
    return OK;
  }

  private static boolean disabled() {
    return "true".equalsIgnoreCase(System.getenv("MIGRAX_CLEAN_DISABLED"))
        || "true".equalsIgnoreCase(System.getProperty("migrax.cleanDisabled"));
  }

  private static List<String> schemas(Project project, Args args) throws Exception {
    String schema = args.option("--schema");
    if (!Project.blank(schema)) {
      List<String> one = new ArrayList<>();
      one.add(schema.trim());
      return one;
    }
    return project.schemasOrDefault();
  }

  /** Databases that can't switch schemas name the schema in their statements instead. */
  static Dialect inSchema(Dialect dialect, String schema) {
    return schema != null ? dialect.inSchema(schema) : dialect;
  }

  /** Whether the schema (null: the connection's default) has nothing {@link #empty} drops. */
  static boolean isEmpty(Connection connection, String schema) throws SQLException {
    return Objects.read(connection, schema).isEmpty();
  }

  /** Drops everything in the schema (null: the connection's default), as {@code clean} does. */
  static void empty(Connection connection, Dialect dialect, String schema,
                    java.time.Duration lockTimeout) throws Exception {
    drop(connection, dialect, Objects.read(connection, schema), schema, lockTimeout);
  }

  /**
   * Drops views, then foreign keys (so tables can go in any order), tables and the sequences
   * that are left, with the migration lock held so no migration runs meanwhile.
   */
  private static void drop(Connection connection, Dialect dialect, Objects objects,
                           String schema, java.time.Duration lockTimeout) throws Exception {
    boolean autoCommit = connection.getAutoCommit();
    connection.setAutoCommit(true);
    try {
      try (AutoCloseable lock = DatabaseMigrationLock.acquire(connection, lockTimeout)) {
        // The lock may have switched auto-commit off for its own work.
        connection.setAutoCommit(true);
        dropViews(connection, dialect, schema, objects.views);
        // SQLite drops tables in any order while the lock has foreign keys switched off, and it
        // can't drop a foreign key on its own.
        if (dialect.dropsForeignKeys()) {
          for (SchemaModel.Table table : objects.schema.tables()) {
            // The model folds names; the table list has them as the database spells them.
            String name = objects.tables.stream().filter(t -> t.equalsIgnoreCase(table.name()))
                .findFirst().orElse(table.name());
            for (SchemaModel.ForeignKey key : table.foreignKeys()) {
              execute(connection, dialect.render(new DropForeignKey(stored(dialect, name),
                  key.name())));
            }
          }
        }
        for (String table : objects.tables) {
          if (!table.equalsIgnoreCase(LOCK_TABLE)) {
            execute(connection, dialect.render(new DropTable(stored(dialect, table))));
          }
        }
        // Sequences behind identity columns went with their tables.
        for (String sequence : DatabaseSchemaReader.sequencesIn(connection, schema)) {
          execute(connection, dialect.render(new DropSequence(stored(dialect, sequence))));
        }
      }
      if (objects.tables.stream().anyMatch(t -> t.equalsIgnoreCase(LOCK_TABLE))) {
        execute(connection, dialect.render(new DropTable(LOCK_TABLE)));
      }
    } finally {
      connection.setAutoCommit(autoCommit);
    }
  }

  /**
   * A name as the database spells it, written so it names that object: quoted when an unquoted
   * name would get another letter case ({@code Publisher} on PostgreSQL, {@code customers} on
   * H2), else as it is.
   */
  static String stored(Dialect dialect, String name) {
    boolean changes = switch (dialect.unquotedNames()) {
      case UPPER -> !name.equals(name.toUpperCase(Locale.ROOT));
      case LOWER -> !name.equals(name.toLowerCase(Locale.ROOT));
      case KEPT -> false;
    };
    return changes ? dialect.quote(name) : name;
  }

  /** Views can depend on each other: drop what can go, then try the rest again. */
  private static void dropViews(Connection connection, Dialect dialect, String schema,
                                List<String> views) throws SQLException {
    String prefix = schema != null && !dialect.switchesSchemas()
        ? dialect.quote(schema) + "." : "";
    List<String> pending = new ArrayList<>(views);
    while (!pending.isEmpty()) {
      SQLException last = null;
      List<String> failed = new ArrayList<>();
      for (String view : pending) {
        try {
          execute(connection, "DROP VIEW " + prefix + dialect.quote(view));
        } catch (SQLException e) {
          failed.add(view);
          last = e;
        }
      }
      if (failed.size() == pending.size()) {
        throw last;
      }
      pending = failed;
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    for (String statement : sql.split(";\n")) {
      try (Statement run = connection.createStatement()) {
        run.execute(statement);
      }
    }
  }

  /** What clean finds in one schema. */
  private record Objects(List<String> tables, List<String> views, List<String> sequences,
                         SchemaModel schema, Map<String, String> partitionsElsewhere) {
    static Objects read(Connection connection, String schema) throws SQLException {
      return new Objects(DatabaseSchemaReader.objectNames(connection, schema, "TABLE"),
          DatabaseSchemaReader.objectNames(connection, schema, "VIEW"),
          DatabaseSchemaReader.sequencesIn(connection, schema),
          DatabaseSchemaReader.read(connection, schema),
          DatabaseSchemaReader.partitionsElsewhere(connection, schema));
    }

    boolean isEmpty() {
      return tables.isEmpty() && views.isEmpty() && sequences.isEmpty();
    }

    String count() {
      List<String> parts = new ArrayList<>();
      parts.add(tables.size() + " table(s)");
      if (!partitionsElsewhere.isEmpty()) {
        parts.add(partitionsElsewhere.size() + " partition(s) in another schema");
      }
      if (!views.isEmpty()) {
        parts.add(views.size() + " view(s)");
      }
      if (!sequences.isEmpty()) {
        parts.add(sequences.size() + " sequence(s)");
      }
      return String.join(", ", parts);
    }

    Object json() {
      return partitionsElsewhere.isEmpty()
          ? JsonOut.object("tables", tables, "views", views, "sequences", sequences)
          : JsonOut.object("tables", tables, "views", views, "sequences", sequences,
              "partitionsInOtherSchemas", List.copyOf(partitionsElsewhere.keySet()));
    }

    void print(PrintStream out) {
      tables.forEach(t -> out.println("  table    " + t));
      // PostgreSQL drops every partition with its table, also one in another schema.
      partitionsElsewhere.forEach((partition, table) ->
          out.println("  partition " + partition + " (of " + table + ", in another schema)"));
      views.forEach(v -> out.println("  view     " + v));
      sequences.forEach(s -> out.println("  sequence " + s.toLowerCase(Locale.ROOT)));
    }
  }
}
