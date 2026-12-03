package org.migrax.cli;

import static org.migrax.cli.ExitCode.CHANGES_DETECTED;
import static org.migrax.cli.ExitCode.OK;

import org.migrax.dialect.Dialect;
import org.migrax.diff.SnapshotStore;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.runner.MigrationRunner;
import org.migrax.util.Log;
import org.migrax.verify.MigrationTables;
import org.migrax.verify.SchemaComparator;

import java.io.PrintStream;
import java.nio.file.Files;
import java.sql.Connection;
import java.util.List;

/** {@code migrax drift}: compare the live database with the expected schema. */
final class DriftCommand implements Command {

  @Override
  public String name() {
    return "drift";
  }

  @Override
  public Group group() {
    return Group.SAFETY;
  }

  @Override
  public String summary() {
    return "Compare the live database with the expected schema";
  }

  @Override
  public String usage() {
    return "migrax drift [--entities] [--json]";
  }

  @Override
  public String description() {
    return """
        Reads the database schema and reports manual changes: missing or extra tables,
        columns, keys and unique constraints, nullability and type differences. Compares
        with the snapshot (what migrations produce) or, with --entities, the entities.
        Differences the database already had when 'migrax import' adopted it are left out,
        except with --entities. Exits with code 2 when drift is found.""";
  }

  @Override
  public List<String> options() {
    return List.of("--entities", "--json", "--env", "--schema", "--url", "--user", "--password",
        "--password-file", "--package", "--naming", "--extractor", "--classpath", "--no-build",
        "--database");
  }

  @Override
  public int run(CommandContext context) throws Exception {
    Project project = context.project();
    Args args = context.args();
    PrintStream out = context.out();
    project.requireUrl();
    Dialect dialect = project.dialect(false, out);
    SchemaModel expected;
    String against;
    if (args.flag("--entities")) {
      expected = project.extract(dialect).model();
      against = "entities";
    } else {
      if (!Files.exists(project.snapshot())) {
        throw new UsageException("There is no snapshot to compare with.",
            "Run 'migrax generate' first, or pass --entities.");
      }
      expected = SnapshotStore.load(project.snapshot());
      against = "snapshot";
    }
    List<SchemaComparator.Difference> differences;
    long pending;
    int known;
    List<String> fromMigrations;
    try (Connection connection = project.connect()) {
      List<SchemaComparator.Difference> found = SchemaComparator.compare(expected,
          DatabaseSchemaReader.read(connection, args.option("--schema")), dialect.id());
      // Compared with the entities, every difference is listed, also those already known.
      differences = args.flag("--entities") ? found : SchemaComparator.withoutKnown(found,
          SnapshotStore.knownDifferences(project.snapshot()));
      known = found.size() - differences.size();
      // Tables a migration created that no entity maps (a library's table written by hand);
      // compared with the entities, every difference is listed.
      List<SchemaComparator.Difference> kept = args.flag("--entities") ? differences
          : MigrationTables.without(differences,
              MigrationTables.created(project.migrationsToRun(false)));
      fromMigrations = differences.stream().filter(d -> !kept.contains(d))
          .map(SchemaComparator.Difference::object).toList();
      differences = kept;
      pending = context.migrationRunner().statusOf(connection, project.migrationsToRun(true))
          .stream().filter(r -> r.state() == MigrationRunner.State.PENDING).count();
    }
    if (args.flag("--json")) {
      out.println(JsonOut.write(JsonOut.object("against", against, "pending", pending,
          "differences", differences.stream().map(d -> (Object) JsonOut.object(
              "kind", d.kind(), "object", d.object(), "detail", d.detail())).toList())));
    } else {
      if (pending > 0) {
        out.println(pending + " migration(s) are pending; differences they cover are expected.");
      }
      if (known > 0) {
        out.println("Left out " + known + " difference(s) the database already had when Migrax "
            + "adopted it (" + project.display(project.snapshot()) + ").");
      }
      if (!fromMigrations.isEmpty()) {
        out.println("Left out " + fromMigrations.size() + " table(s) that migrations create "
            + "and no entity maps: " + Log.terminalText(String.join(", ", fromMigrations))
            + ".");
      }
      if (differences.isEmpty()) {
        out.println("No drift: the database matches the " + against + ".");
      } else {
        out.println(differences.size() + " difference(s) between the database and the "
            + against + ":");
        differences.forEach(d -> out.println("  - " + Log.terminalText(d.toString())));
        if (args.flag("--entities")) {
          out.println("For an entity change, run 'migrax generate'.");
        } else {
          out.println("Someone changed the database outside migrations. Write a migration for "
              + "intended changes ('migrax new <name>'), or revert them.");
        }
      }
    }
    return differences.isEmpty() ? OK : CHANGES_DETECTED;
  }
}
