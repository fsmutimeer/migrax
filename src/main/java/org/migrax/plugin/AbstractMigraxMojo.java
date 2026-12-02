package org.migrax.plugin;

import org.migrax.cli.Main;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

/**
 * Base of every Maven goal: runs the matching {@code migrax} CLI command with the project's
 * runtime classpath, so the Maven plugin and the CLI behave the same.
 */
abstract class AbstractMigraxMojo extends AbstractMojo {
  /** A hint already rewritten to a goal, such as 'mvn migrax:drift --entities'. */
  private static final Pattern GOAL_HINT = Pattern.compile("'mvn migrax:([a-z]+)([^']*)'");
  /** Flags of goal hints and their Maven property, set to true. */
  private static final Map<String, String> FLAGS = Map.of("--sql", "sql", "--safe", "safe",
      "--zero-downtime", "zeroDowntime", "--contract", "contract", "--entities", "entities",
      "--drop", "drop");
  private static final Pattern FLAG =
      Pattern.compile("--(sql|safe|zero-downtime|contract|entities|drop)\\b");

  @Parameter(defaultValue = "${project}", readonly = true, required = true)
  protected MavenProject project;

  /** Project folder. */
  @Parameter(property = "migrax.dir", defaultValue = "${project.basedir}")
  protected File directory;

  /** Package that contains the entities; defaults to the groupId. */
  @Parameter(property = "migrax.package")
  protected String basePackage;

  @Parameter(property = "migrax.url")
  protected String url;

  @Parameter(property = "migrax.user")
  protected String user;

  @Parameter(property = "migrax.password")
  protected String password;

  /** Migration folder, e.g. classpath:db/migration or filesystem:db/sql. */
  @Parameter(property = "migrax.locations")
  protected String locations;

  /** Naming strategy: spring, jpa, jpa-snake or micronaut. Detected from application config if unset. */
  @Parameter(property = "migrax.naming")
  protected String naming;

  /** How entities are read: auto, hibernate or annotations. */
  @Parameter(property = "migrax.extractor")
  protected String extractor;

  /** SQL dialect; detected from the database URL if unset. */
  @Parameter(property = "migrax.dialect")
  protected String dialect;

  /** Comma-separated schemas to migrate one after another (multi-tenant). */
  @Parameter(property = "migrax.schemas")
  protected String schemas;

  /** Package of Java migrations. */
  @Parameter(property = "migrax.javaPackage")
  protected String javaPackage;

  /** A further database from migrax.databases.&lt;name&gt; instead of the default one. */
  @Parameter(property = "migrax.database")
  protected String database;

  /** Machine-readable output where the command supports it. */
  @Parameter(property = "migrax.json", defaultValue = "false")
  protected boolean json;

  /** The CLI command, e.g. migrate. */
  protected abstract String command();

  /** Command-specific arguments. */
  protected void addArguments(List<String> args) {}

  /** Whether exit code 2 (differences found) fails the build. */
  protected boolean failOnDifferences() {
    return true;
  }

  @Override
  public void execute() throws MojoExecutionException, MojoFailureException {
    List<String> args = new ArrayList<>();
    args.add(command());
    addArguments(args);
    option(args, "--dir", directory == null ? null : directory.getAbsolutePath());
    option(args, "--package", basePackage);
    option(args, "--url", url);
    option(args, "--user", user);
    option(args, "--password", password);
    option(args, "--locations", locations);
    option(args, "--naming", naming);
    option(args, "--extractor", extractor);
    option(args, "--schemas", schemas);
    option(args, "--java-package", javaPackage);
    option(args, "--database", database);
    if (usesDialect()) {
      option(args, "--dialect", dialect);
    }
    flag(args, "--json", json);
    try {
      List<String> elements = project.getRuntimeClasspathElements();
      List<String> classpath = existing(elements);
      String classes = project.getBuild().getOutputDirectory();
      if (elements.contains(classes) && !classpath.contains(classes)) {
        getLog().info(classes + " does not exist yet, so Java migrations of this module are "
            + "not seen. If it has some, run 'mvn compile' first.");
      }
      // With nothing left, the CLI would start its own Maven build: pass them all and let it
      // report the missing folder instead.
      option(args, "--classpath", String.join(File.pathSeparator,
          classpath.isEmpty() ? elements : classpath));
    } catch (Exception e) {
      throw new MojoExecutionException("Could not resolve the runtime classpath.", e);
    }
    flag(args, "--verbose", getLog().isDebugEnabled());

    Log log = getLog();
    ByteArrayOutputStream errors = new ByteArrayOutputStream();
    int code;
    try (PrintStream out = new PrintStream(new LineLog(log, false), true, StandardCharsets.UTF_8);
         PrintStream err = new PrintStream(new TeeLog(log, errors), true, StandardCharsets.UTF_8)) {
      code = Main.run(args.toArray(String[]::new), json ? System.out : out, err);
    }
    if (code == 1 || code == 2 && failOnDifferences()) {
      String message = mavenHints(errors.toString(StandardCharsets.UTF_8).strip());
      throw new MojoFailureException(message.isEmpty()
          ? "migrax " + command() + " failed (exit code " + code + ")." : message);
    }
  }

  /** Commands that accept --dialect. */
  protected boolean usesDialect() {
    return true;
  }

  /**
   * Runtime classpath entries that exist. Before the first compile target/classes doesn't exist
   * yet: goals that read the entities compile first, the others only need the dependencies.
   */
  static List<String> existing(List<String> elements) {
    List<String> result = new ArrayList<>();
    for (String element : elements) {
      if (new File(element).exists()) {
        result.add(element);
      }
    }
    return result;
  }

  /** Rewrites the CLI's hints, such as 'migrax generate --allow-destructive', for Maven. */
  static String mavenHints(String text) {
    String goals = text
        .replace("--allow-destructive", "-Dmigrax.allowDestructive=true")
        // Only where a hint says to pass it; "--keep-data can't keep ..." stays as it is.
        .replaceAll("\\b(Add|Use) --keep-data\\b", "$1 -Dmigrax.keepData=true")
        .replace("--rename-table ", "-Dmigrax.renameTables=")
        .replace("--rename ", "-Dmigrax.renames=")
        .replace("pass --entities", "pass -Dmigrax.entities=true")
        // rollback, repair, clean, baseline and backups; the goal generate has no confirm.
        .replaceAll("\\b(then rerun|Rerun) with --yes\\b", "$1 with -Dmigrax.confirm=true")
        .replace("(--dry-run lists them)", "(-Dmigrax.dryRun=true lists them)")
        .replaceAll("'migrax (generate|migrate|check|plan|status|drift|lint|verify|merge|squash"
            + "|rollback|repair|new|import|backups|baseline)\\b", "'mvn migrax:$1");
    Matcher hint = GOAL_HINT.matcher(goals);
    StringBuilder result = new StringBuilder();
    while (hint.find()) {
      String goal = hint.group(1);
      hint.appendReplacement(result, Matcher.quoteReplacement(
          "'mvn migrax:" + goal + goalArguments(goal, hint.group(2)) + "'"));
    }
    return hint.appendTail(result).toString();
  }

  /** The arguments of a goal hint as Maven properties: --sql becomes -Dmigrax.sql=true. */
  private static String goalArguments(String goal, String arguments) {
    String rewritten = FLAG.matcher(arguments)
        .replaceAll(flag -> "-Dmigrax." + FLAGS.get(flag.group()) + "=true");
    rewritten = rewritten.replaceAll("--to (\\S+)", "-Dmigrax.to=$1");
    if (goal.equals("import")) {
      rewritten = rewritten.replaceAll("^ (flyway|liquibase|database)\\b", " -Dmigrax.from=$1");
    } else if (goal.equals("baseline")) {
      rewritten = rewritten.replaceAll("^ (\\S+)", " -Dmigrax.version=$1");
    } else if (goal.equals("new")) {
      rewritten = rewritten.replaceAll("^ (\\S+)", " -Dmigrax.name=$1");
    }
    return rewritten;
  }

  protected static void option(List<String> args, String name, String value) {
    if (value != null && !value.isBlank()) {
      args.add(name);
      args.add(value);
    }
  }

  protected static void flag(List<String> args, String name, boolean set) {
    if (set) {
      args.add(name);
    }
  }

  /** Forwards complete lines to the Maven log. */
  private static class LineLog extends OutputStream {
    private final Log log;
    private final boolean warn;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();

    LineLog(Log log, boolean warn) {
      this.log = log;
      this.warn = warn;
    }

    @Override
    public void write(int b) {
      if (b == '\n') {
        flushLine();
      } else if (b != '\r') {
        line.write(b);
      }
    }

    @Override
    public void flush() {
      // Lines are forwarded when complete.
    }

    @Override
    public void close() {
      flushLine();
    }

    private void flushLine() {
      if (line.size() > 0) {
        String text = mavenHints(line.toString(StandardCharsets.UTF_8));
        if (warn) {
          log.warn(text);
        } else {
          log.info(text);
        }
        line.reset();
      }
    }
  }

  /** Error output: logged as warnings and kept for the failure message. */
  private static final class TeeLog extends LineLog {
    private final ByteArrayOutputStream copy;

    TeeLog(Log log, ByteArrayOutputStream copy) {
      super(log, true);
      this.copy = copy;
    }

    @Override
    public void write(int b) {
      copy.write(b);
      super.write(b);
    }
  }
}
