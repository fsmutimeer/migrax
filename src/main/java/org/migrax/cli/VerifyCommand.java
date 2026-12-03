package org.migrax.cli;

import static org.migrax.cli.ExitCode.ERROR;
import static org.migrax.cli.ExitCode.OK;

import org.migrax.dialect.Dialect;
import org.migrax.diff.SnapshotStore;
import org.migrax.model.JpaExtractor;
import org.migrax.model.ModelExtractor;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.plugin.RuntimeJdbc;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationRunner;
import org.migrax.verify.RollbackVerifier;
import org.migrax.verify.SchemaComparator;
import org.migrax.verify.ScratchDatabase;
import org.migrax.util.Log;

import java.io.PrintStream;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code migrax verify}: apply all migrations to a throwaway database and validate. */
final class VerifyCommand implements Command {

  @Override
  public String name() {
    return "verify";
  }

  @Override
  public Group group() {
    return Group.SAFETY;
  }

  @Override
  public String summary() {
    return "Apply all migrations to a throwaway database and validate";
  }

  @Override
  public String usage() {
    return "migrax verify [--url <scratch-db>] [--skip-rollbacks]";
  }

  @Override
  public String description() {
    return """
        Starts a throwaway database (H2, HSQLDB and Derby in memory, Docker for other
        engines), applies every migration, then checks the result: Hibernate's schema
        validation when Hibernate is in the project, otherwise a structural comparison with the
        entities. On a database that had differences when it was adopted with 'migrax import', a
        wrong column type found by Hibernate's validation is checked again structurally,
        leaving out the differences the database already had when it was adopted. It also
        tests every rollback script on its own: it rolls the migration back, applies it again
        and checks that the schema is the same, so a broken script is named.""";
  }

  @Override
  public List<String> options() {
    return List.of("--url", "--user", "--password", "--password-file", "--image",
        "--skip-rollbacks", "--json", "--env", "--dialect", "--package", "--naming", "--extractor",
        "--schema-file", "--scratch-url", "--locations", "--classpath", "--no-build", "--database");
  }

  @Override
  public int run(CommandContext context) throws Exception {
    Project project = context.project();
    project.serverOptional();
    Args args = context.args();
    PrintStream out = context.out();
    Dialect dialect = project.dialect(false, out);
    URLClassLoader loader = project.loader(true);
    List<Migration> migrations = project.migrationsToRun(true);
    // A schema file is the desired schema; there are no entities to look for.
    String packageName = project.schemaFile() != null ? null : project.entityPackages();
    boolean json = args.flag("--json");
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("dialect", dialect.id());
    boolean ok;

    String url = args.option("--url");
    try (ScratchDatabase database = !Project.blank(url)
        // Without --user/--password, use the configured credentials (env vars, application
        // config): a scratch database usually lives on the same server.
        ? ScratchDatabase.existing(url,
            Project.blank(args.option("--user")) ? project.credentials().user()
                : args.option("--user"),
            Project.blank(args.option("--password")) ? project.credentials().password()
                : args.option("--password"))
        // The server's own version, so the migrations are proven where they will run.
        : project.startScratch(dialect, args.option("--image"), loader)) {
      try (Connection connection = RuntimeJdbc.connect(loader, database.url(), database.user(),
          database.password())) {
        if (!Project.blank(url) && !DatabaseSchemaReader.read(connection).tables().isEmpty()
            && !args.flag("--yes", "-y")) {
          throw new UsageException("The database at --url is not empty.",
              "verify needs an empty scratch database; pass --yes if you are sure it may be "
                  + "changed.");
        }
        MigrationRunner runner = context.migrationRunner();
        int applied;
        try {
          applied = runner.migrateAll(connection, migrations, project.runOptions());
        } catch (java.sql.SQLException e) {
          throw failsOnEmptyDatabase(e);
        }
        report.put("applied", applied);
        if (!json) {
          out.println("Applied " + applied + " migration(s) to a fresh " + dialect.id()
              + " database.");
        }

        String hibernate = ModelExtractor.hibernateVersion(loader);
        List<String> problems = new ArrayList<>();
        String hibernateError = null;
        // Not every database passes Hibernate's validator (Dialect.hibernateValidationWorks);
        // those get the structural comparison.
        boolean validated = false;
        boolean schemaFile = project.schemaFile() != null;
        if (!schemaFile && ModelExtractor.readsMapping(hibernate)
            && dialect.hibernateValidationWorks()
            && project.extractorMode() != ModelExtractor.Mode.ANNOTATIONS
            && ModelExtractor.matchingEntities(loader, packageName, hibernate)) {
          try {
            hibernateError = ModelExtractor.validateWithHibernate(loader, packageName,
                project.naming(), dialect, project.hibernateSettings(), database.url(),
                database.user(), database.password());
            report.put("validation", "Hibernate " + hibernate + " schema validation");
            validated = true;
          } catch (Exception | LinkageError e) {
            // A class Hibernate needs is missing (JAXB for Hibernate 5.0 to 5.2 on Java 11+):
            // the structural comparison still checks the schema.
            if (!ModelExtractor.missingClass(e)) {
              throw e;
            }
            Log.warn("Hibernate " + hibernate + " could not start: "
                + ModelExtractor.explain(e, hibernate) + ". Comparing the schema structurally "
                + "instead.");
          }
        }
        // Entities mapped in orm.xml or hbm.xml have no annotations for the scan to find.
        boolean noEntities = validated && !schemaFile
            && JpaExtractor.scanEntities(loader, packageName).isEmpty()
            && !hasMappingFile(loader) && !ModelExtractor.hasHbmMappings(loader, packageName);
        List<List<String>> known = SnapshotStore.knownDifferences(project.snapshot());
        boolean adopted = validated && hibernateError != null
            && Adopted.applies(hibernateError, known);
        if (!validated || adopted) {
          SchemaModel expected = project.extract(dialect).model();
          if (!validated) {
            noEntities = !schemaFile && expected.tables().isEmpty();
          }
          SchemaModel actual = DatabaseSchemaReader.read(connection, null, schemaFile);
          List<String> structural = SchemaComparator.withoutKnown(
                  SchemaComparator.compare(expected, actual, dialect.id()), known)
              .stream().map(SchemaComparator.Difference::toString).toList();
          if (adopted) {
            Adopted result = Adopted.of(hibernateError, structural, known.size());
            problems.addAll(result.problems());
            report.put("hibernateValidation", hibernateError);
            if (result.warning() != null) {
              Log.warn(result.warning());
            }
          } else {
            problems.addAll(structural);
          }
          report.put("validation", "structural comparison");
        } else if (hibernateError != null) {
          problems.add(hibernateError);
        }
        if (noEntities) {
          Log.warn("verify found no entities, so nothing was compared with them. Build the "
              + "project, and check the entity package.");
        }
        report.put("problems", problems);
        if (!json) {
          if (problems.isEmpty()) {
            out.println("Schema matches the " + (schemaFile ? "schema file" : "entities") + " ("
                + report.get("validation") + ").");
          } else {
            out.println("The migrated schema does not match the "
                + (schemaFile ? "schema file:" : "entities:"));
            problems.forEach(p -> out.println("  - " + p));
          }
        }
        ok = problems.isEmpty();

        if (!args.flag("--skip-rollbacks")) {
          String rollbacks = RollbackVerifier.check(connection, runner, migrations,
              project.runOptions(), dialect.id(), version -> {
                Path script = project.rollbackScript(version);
                return script == null ? null : Files.readString(script);
              });
          report.put("rollbacks", rollbacks);
          if (!json) {
            out.println("Rollback scripts: " + rollbacks + ".");
          }
          ok &= !rollbacks.startsWith("failed");
        }
      }
    }
    report.put("ok", ok);
    if (json) {
      out.println(JsonOut.write(report));
    } else {
      out.println(ok ? "Verified." : "Verification failed.");
    }
    return ok ? OK : ERROR;
  }

  /**
   * What verify reports when Hibernate's validation failed on a database adopted with import.
   * Such a database can differ from the entities in ways it always had; Hibernate's validation
   * knows nothing of them and stops at the first one, so the structural comparison, which leaves
   * them out, decides. Only for a wrong column type: the structural comparison doesn't see other
   * problems Hibernate reports, such as a missing sequence, nor an integer column narrowed to
   * smallint.
   *
   * @param problems what fails verify: none when the structural comparison found nothing,
   *     otherwise its problems and Hibernate's
   * @param warning Hibernate's message explained, when it doesn't fail verify; otherwise null
   */
  record Adopted(List<String> problems, String warning) {
    /** Whether a failed Hibernate validation is checked again structurally. */
    static boolean applies(String hibernateError, List<List<String>> known) {
      // Hibernate's message text: "wrong column type encountered" since Hibernate 5,
      // "Wrong column type in ..." on Hibernate 4.
      return !known.isEmpty()
          && hibernateError.toLowerCase(Locale.ROOT).contains("wrong column type");
    }

    static Adopted of(String hibernateError, List<String> structural, int known) {
      if (!structural.isEmpty()) {
        List<String> all = new ArrayList<>(structural);
        all.add(hibernateError);
        return new Adopted(all, null);
      }
      return new Adopted(List.of(), "Hibernate's schema validation failed: " + hibernateError
          + ". Hibernate stops at the first difference and does not know the " + known
          + " difference(s) recorded when this database was adopted. verify compared the "
          + "schema structurally without them and found nothing else. Hibernate's other "
          + "checks, such as sequences, did not run. If you changed this column's type in a "
          + "migration since the import, check that migration.");
    }
  }

  /**
   * Whether the project maps entities in XML: orm.xml, a mapping-file in persistence.xml, or
   * hibernate.cfg.xml.
   */
  private static boolean hasMappingFile(ClassLoader loader) {
    // hibernate.cfg.xml lists hbm.xml mapping files (OpenMRS).
    if (loader.getResource("META-INF/orm.xml") != null
        || loader.getResource("hibernate.cfg.xml") != null) {
      return true;
    }
    java.net.URL persistence = loader.getResource("META-INF/persistence.xml");
    if (persistence == null) {
      return false;
    }
    try (java.io.InputStream in = persistence.openStream()) {
      return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
          .contains("<mapping-file");
    } catch (java.io.IOException e) {
      return false;
    }
  }

  /**
   * A migration that fails on the throwaway database: the runner's advice (inspect the database,
   * repair, resume) is meant for a real one, so say what the failure means here instead.
   */
  private static RuntimeException failsOnEmptyDatabase(java.sql.SQLException e) {
    java.util.regex.Matcher name = java.util.regex.Pattern.compile("^Migration '([^']+)' failed")
        .matcher(String.valueOf(e.getMessage()));
    if (!name.find()) {
      return new IllegalStateException(e.getMessage(), e);
    }
    Throwable cause = e.getCause() != null ? e.getCause() : e;
    return new UsageException(ErrorCode.MIGRATION_FAILED,
        "Migration '" + name.group(1) + "' fails on an empty database: "
            + Errors.describe(cause),
        "verify applies every migration, in order, to a new empty database. Fix the migration "
            + "so it works there: it may use something that no earlier migration creates.");
  }
}
