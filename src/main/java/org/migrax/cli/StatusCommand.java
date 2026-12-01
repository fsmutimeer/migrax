package org.migrax.cli;

import static org.migrax.cli.ExitCode.ERROR;
import static org.migrax.cli.ExitCode.OK;

import org.migrax.plugin.RuntimeJdbc;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationRunner;

import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code migrax status}: show applied and pending migrations. */
final class StatusCommand implements Command {

  @Override
  public String name() {
    return "status";
  }

  @Override
  public List<String> aliases() {
    return List.of("showmigrations");
  }

  @Override
  public Group group() {
    return Group.EVERYDAY;
  }

  @Override
  public String summary() {
    return "Show applied and pending migrations";
  }

  @Override
  public String usage() {
    return "migrax status [--json] [--check]";
  }

  @Override
  public String description() {
    return """
        Lists migrations as applied [X], pending [ ] or a problem [!], without changing the
        database. Exits with code 1 when a migration failed, changed or is missing.
        --check also does what 'migrax check' does, in the same run: exits with code 2 when
        the entities changed without a migration. With --json the output is then
        {"status": <the status JSON>, "check": <the check JSON>}.""";
  }

  @Override
  public List<String> options() {
    return List.of("--json", "--check", "--env", "--schemas", "--url", "--user", "--password",
        "--password-file", "--locations", "--java-package", "--package", "--naming",
        "--extractor", "--schema-file", "--scratch-url", "--classpath", "--no-build",
        "--refresh", "--database");
  }

  @Override
  public int run(CommandContext context) throws Exception {
    Project project = context.project();
    Args args = context.args();
    PrintStream out = context.out();
    PrintStream err = context.err();
    project.requireUrl();
    List<Migration> migrations = project.migrationsToRun(true);
    boolean problems = false;
    boolean needsRepair = false;
    List<Object> json = new ArrayList<>();
    // For --json: each migration's file relative to the project folder, so tools can open it.
    Map<String, String> files = new LinkedHashMap<>();
    for (Path file : project.migrationFiles()) {
      files.put(String.valueOf(file.getFileName()), project.display(file));
    }
    try (Connection connection = project.connect()) {
      for (String schema : project.schemasOrDefault()) {
        if (schema != null) {
          Project.useSchema(connection, schema);
        }
        List<MigrationRunner.MigrationStatus> rows =
            context.migrationRunner().statusOf(connection, migrations);
        problems |= rows.stream().anyMatch(row -> row.state() == MigrationRunner.State.FAILED
            || row.state() == MigrationRunner.State.CHANGED
            || row.state() == MigrationRunner.State.MISSING);
        needsRepair |= rows.stream().anyMatch(row -> row.state() == MigrationRunner.State.CHANGED
            || row.state() == MigrationRunner.State.MISSING
            || row.state() == MigrationRunner.State.FAILED && !undone(row));
        if (args.flag("--json")) {
          json.add(JsonOut.object("schema", schema, "migrations", rows.stream().map(row ->
              (Object) JsonOut.object("version", row.version(), "state", row.state(),
                  "detail", row.detail(), "file", files.get(row.version()))).toList()));
          continue;
        }
        out.println("Migrations in " + project.displayMigrations() + " for "
            + RuntimeJdbc.sanitizeUrl(project.credentials().url())
            + (schema == null ? "" : ", schema " + schema));
        if (rows.isEmpty()) {
          out.println("  (none) Run 'migrax generate' to create the first migration.");
          continue;
        }
        int width = rows.stream().mapToInt(row -> row.version().length()).max().orElse(10);
        Map<MigrationRunner.State, Integer> counts = new LinkedHashMap<>();
        for (MigrationRunner.MigrationStatus row : rows) {
          counts.merge(row.state(), 1, Integer::sum);
          String mark = switch (row.state()) {
            case APPLIED -> "[X]";
            case PENDING -> "[ ]";
            case OUTDATED -> "[~]";
            case SKIPPED -> "[-]";
            default -> "[!]";
          };
          String detail = switch (row.state()) {
            case APPLIED, OUTDATED, SKIPPED -> row.detail();
            case PENDING -> row.detail().isEmpty() ? "pending" : "pending: " + row.detail();
            case FAILED -> undone(row)
                ? "FAILED, rolled back: " + row.detail().substring(UNDONE.length())
                : "FAILED: " + row.detail().replaceFirst("^failed: ", "");
            default -> row.state().name() + ": " + row.detail();
          };
          out.printf("  %s %-" + width + "s  %s%n", mark, row.version(), detail);
        }
        List<String> summary = new ArrayList<>();
        counts.forEach((state, count) ->
            summary.add(count + " " + state.name().toLowerCase(Locale.ROOT)));
        out.println(String.join(", ", summary) + ".");
      }
    }
    Object status = json.size() == 1 ? json.get(0) : json;
    if (!args.flag("--json") && problems) {
      err.println(needsRepair ? "Some migrations need attention. See 'migrax help repair'."
          : "The database undid the failed migration: nothing of it was applied. Fix it and "
              + "run 'migrax migrate' again.");
    }
    if (!args.flag("--check")) {
      if (args.flag("--json")) {
        out.println(JsonOut.write(status));
      }
      return problems ? ERROR : OK;
    }
    CheckCommand.Result check = CheckCommand.check(context, args.flag("--json"));
    if (args.flag("--json")) {
      out.println(JsonOut.write(JsonOut.object("status", status, "check", check.json())));
    }
    return problems ? ERROR : check.code();
  }

  /** How the history describes a failed attempt the database undid completely. */
  private static final String UNDONE = "rolled back: ";

  /** A failed migration that the database undid: fixing the file is enough. */
  private static boolean undone(MigrationRunner.MigrationStatus row) {
    return row.state() == MigrationRunner.State.FAILED && row.detail().startsWith(UNDONE);
  }
}
