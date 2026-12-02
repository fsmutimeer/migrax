package org.migrax.cli;

import static org.migrax.cli.ExitCode.OK;

import org.migrax.dialect.Dialect;
import org.migrax.diff.DatabaseBaseline;
import org.migrax.diff.DiffEngine;
import org.migrax.diff.SnapshotStore;
import org.migrax.importer.Importer;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.runner.MigrationRunner;
import org.migrax.util.Log;
import org.migrax.verify.SchemaComparator;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;

/** {@code migrax import}: adopt a database managed by Flyway or Liquibase. */
final class ImportCommand implements Command {

  @Override
  public String name() {
    return "import";
  }

  @Override
  public Group group() {
    return Group.GETTING_STARTED;
  }

  @Override
  public String summary() {
    return "Adopt a database managed by another migration tool";
  }

  @Override
  public String usage() {
    return "migrax import flyway|liquibase";
  }

  @Override
  public String description() {
    return """
        flyway: records every migration in flyway_schema_history as applied, so Migrax
        continues where Flyway stopped; V*__, B*__ and R__ files keep working. When the
        Flyway files don't create the tables (Hibernate made them), it also writes the
        current schema as a baseline migration, B<version>__migrax_baseline.sql.
        liquibase: writes a baseline migration with the current schema and records it.
        Then it lists the dependencies, build plugins and settings of Flyway or Liquibase
        still in the project or in other modules of its build, each with its file and line,
        so you can remove them.
        With entities, it also saves the snapshot: the entities, as far as the database
        has them. The next 'migrax generate' then writes only what the database lacks and
        later entity changes; it never undoes what the database has in its own way.
        Differences between the entities and the database are recorded there, and drift
        checks leave them out ('migrax drift --entities' lists them).""";
  }

  @Override
  public List<String> options() {
    return List.of("--table", "--name", "--schema", "--url", "--user", "--password",
        "--password-file", "--locations", "--dialect", "--classpath", "--no-build", "--database");
  }

  @Override
  public int run(CommandContext context) throws Exception {
    Project project = context.project();
    Args args = context.args();
    PrintStream out = context.out();
    if (args.positionals.size() < 2) {
      throw new UsageException("Missing what to import from.",
          "Usage: migrax import flyway  or  migrax import liquibase");
    }
    String source = args.positionals.get(1).toLowerCase(Locale.ROOT);
    project.requireUrl();
    Path folder = project.migrations();
    String schema = args.option("--schema");
    String name = null;
    if (source.equals("liquibase")) {
      name = args.option("--name");
      if (Project.blank(name)) {
        name = String.format(Locale.ROOT, "%04d_liquibase_baseline",
            MigrationFiles.nextNumber(folder));
      }
    } else if (!source.equals("flyway")) {
      throw new UsageException("Unknown source '" + source + "'.",
          "Use 'migrax import flyway' or 'migrax import liquibase'.");
    }
    // Before connecting: reading the entities may rebuild the class loader the driver is in.
    Dialect dialect = source.equals("liquibase") ? project.dialect(false, out)
        : tolerant(() -> project.dialect(false, out));
    SchemaModel entities = dialect == null ? null
        : source.equals("liquibase") ? entities(project, dialect)
        : tolerant(() -> entities(project, dialect));
    boolean keptSnapshot = entities != null && Files.exists(project.snapshot());
    Importer.Report report;
    Adoption adoption = null;
    long pending;
    try (Connection connection = project.connect()) {
      // Read before anything is written, so a failure leaves no half-done import.
      if (dialect != null) {
        // The import may write the database's names into a baseline migration (always for
        // Liquibase; for Flyway when its files don't create the tables), and that can't be
        // told before the history is read: names a migration can't hold refuse the import.
        Names.check(DatabaseSchemaReader.readAsIs(connection, schema), "the database");
      }
      if (entities != null && !keptSnapshot) {
        adoption = adoption(project, connection, dialect, entities, schema);
      }
      report = source.equals("flyway")
          ? Importer.flyway(connection, dialect, folder, args.option("--table"), schema,
              entities)
          : Importer.liquibase(connection, dialect, folder, name, schema, entities,
              changelogRows(project));
      pending = context.migrationRunner().statusOf(connection, project.migrationsToRun(true))
          .stream().filter(row -> row.state() == MigrationRunner.State.PENDING).count();
    }
    report.notes().forEach(out::println);
    out.println("Recorded " + report.recorded() + " migration(s) as applied.");
    String generate = keptSnapshot ? "run 'migrax generate'."
        : "run 'migrax generate'; its first run uses the current database as the baseline.";
    if (adoption != null && pending > 0) {
      // The snapshot would miss what the waiting files create, and generate would write it again.
      out.println(pending + " migration(s) are not applied yet, so no snapshot was saved.");
      generate = "run 'migrax migrate', then 'migrax import " + source + "' again to save the "
          + "snapshot, then 'migrax generate'.";
    } else if (adoption != null) {
      adoption.save(project, dialect, report.createdFile());
      out.println("Saved " + project.display(project.snapshot())
          + ": the entities, as far as the database has them.");
      if (!adoption.known().isEmpty()) {
        out.println(adoption.known().size() + " difference(s) between the entities and the "
            + "database are recorded there; drift checks leave them out. 'migrax drift "
            + "--entities' lists them.");
      }
      generate = "run 'migrax generate'. " + (adoption.missing() == 0
          ? "The database has everything the entities map, so it should find no changes."
          : "It writes " + adoption.missing() + " change(s) for the tables, columns, indexes "
              + "and sequences that the entities map and the database lacks.");
    } else if (keptSnapshot) {
      out.println("Kept the existing snapshot " + project.display(project.snapshot()) + ".");
    }
    String tool = source.equals("flyway") ? "Flyway" : "Liquibase";
    List<ImportLeftovers.Leftover> leftovers =
        ImportLeftovers.findInBuild(project.root(), source);
    if (leftovers.isEmpty()) {
      out.println("Found no " + tool + " dependency or setting in the build files and "
          + "application settings of this project and the modules of its build. Dependencies "
          + "added by a POM or script outside this build are not checked.");
      out.println("Next: " + generate);
    } else {
      out.println(tool + " is still in the project. Remove it so that only Migrax migrates "
          + "at startup:");
      leftovers.forEach(leftover -> out.println("  " + leftover));
      out.println("Then " + generate);
    }
    return OK;
  }

  /** Something a Flyway import can do without. */
  private interface Step<T> {
    T run() throws Exception;
  }

  /**
   * The step's result, or null with a warning when it fails: a Flyway import only needs the
   * history table, so without the dialect or the entities it just saves no snapshot.
   */
  private static <T> T tolerant(Step<T> step) {
    try {
      return step.run();
    } catch (Exception | LinkageError e) {
      Log.warn("Could not read the entities, so no snapshot is saved: {}", Errors.describe(e));
      return null;
    }
  }

  /** The project's entities, or null without any. */
  private static SchemaModel entities(Project project, Dialect dialect) throws Exception {
    SchemaModel entities = project.extract(dialect).model();
    return entities.tables().isEmpty() ? null : entities;
  }

  /**
   * The snapshot of the adopted database ({@link DatabaseBaseline#adopted}), the differences it
   * already had, and how many changes the next generate writes.
   */
  private record Adoption(SchemaModel snapshot, List<List<String>> known, int missing) {
    /**
     * Saves the snapshot with its known differences, and the same model as the history
     * snapshot of the baseline migration, so {@code generate --rebuild-snapshot} can go back to
     * it.
     */
    void save(Project project, Dialect dialect, Path baseline) throws Exception {
      SnapshotStore.save(project.snapshot(), snapshot, dialect.id(), project.recordedNaming(),
          dialect.serverVersion(), known);
      if (baseline != null) {
        SnapshotStore.save(project.historySnapshot(String.valueOf(baseline.getFileName())),
            snapshot, dialect.id());
      }
    }
  }

  private static Adoption adoption(Project project, Connection connection, Dialect dialect,
                                   SchemaModel entities, String schema) throws Exception {
    // A schema file is read from a database exactly as it is, as on a first generate.
    boolean schemaFile = project.schemaFile() != null;
    SchemaModel database = DatabaseBaseline.read(connection, schema, entities, schemaFile);
    SchemaModel wanted = schemaFile ? SchemaFile.withNamesFrom(entities, database) : entities;
    SchemaModel adopted = DatabaseBaseline.adopted(database, wanted, dialect);
    List<List<String>> known = SchemaComparator.compare(adopted,
            DatabaseSchemaReader.read(connection, schema), dialect.id()).stream()
        .map(SchemaComparator.Difference::parts).toList();
    int missing = new DiffEngine().diff(adopted, DatabaseBaseline.align(wanted, adopted, dialect))
        .size();
    return new Adoption(adopted, known, missing);
  }

  /**
   * The tables the project's changelogs add rows to; none when the project can't be read, since
   * they only name the tables in a note.
   */
  private static java.util.Set<String> changelogRows(Project project) {
    try {
      return ImportLeftovers.liquibaseRows(project.root());
    } catch (java.io.IOException e) {
      return java.util.Set.of();
    }
  }
}
