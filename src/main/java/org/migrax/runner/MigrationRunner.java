package org.migrax.runner;

import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.dialect.ScriptTool;
import org.migrax.util.Log;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Applies migrations and keeps the history in {@code migrax_history} and
 * {@code migrax_failures}.
 *
 * <p>Applied migrations are verified by checksum, failed or interrupted ones block further runs
 * until they are repaired, and concurrent runs are serialized with a database lock.
 *
 * @since 0.1.0
 */
public final class MigrationRunner {
  /** A failed attempt the database undid completely (see {@link #undidWhole}). */
  private static final String ROLLED_BACK = "ROLLED BACK";
  private static final Pattern LEADING_NUMBER = Pattern.compile("^(?:[vV])?(\\d+)");
  private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.$-]*");
  private static final DateTimeFormatter TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  public static final Comparator<Path> MIGRATION_PATH_COMPARATOR = (p1, p2) ->
      compareMigrationFilenames(p1.getFileName().toString(), p2.getFileName().toString());

  /** Orders migrations by their leading version number, then by name. */
  public static final Comparator<Migration> ORDER =
      (a, b) -> compareMigrationFilenames(a.version(), b.version());

  /** How long to wait for the migration lock when another process holds it. */
  private final java.time.Duration lockTimeout;

  /** The environment migrations run in, or null; see {@link #appliesHere}. */
  private final String environment;

  /** Listeners told about each run of {@link #migrateAll}. */
  private final List<org.migrax.api.MigrationListener> listeners;

  /**
   * How long a migration statement waits for a lock on a table, or null for
   * {@link TableLockTimeout#configured()}; zero waits as long as the database does.
   */
  private final java.time.Duration tableLockTimeout;

  /** A runner that fails at once when another process holds the migration lock. */
  public MigrationRunner() {
    this(java.time.Duration.ZERO, null, List.of(), null);
  }

  private MigrationRunner(java.time.Duration lockTimeout, String environment,
                          List<org.migrax.api.MigrationListener> listeners,
                          java.time.Duration tableLockTimeout) {
    this.lockTimeout = lockTimeout;
    this.tableLockTimeout = tableLockTimeout;
    this.environment = environment == null || environment.isBlank() ? null : environment.trim();
    this.listeners = List.copyOf(listeners);
  }

  /**
   * A runner that waits up to {@code timeout} for the migration lock.
   *
   * @since 0.3.0
   */
  public MigrationRunner withLockTimeout(java.time.Duration timeout) {
    return new MigrationRunner(timeout == null ? java.time.Duration.ZERO : timeout, environment,
        listeners, tableLockTimeout);
  }

  /**
   * A runner whose migration statements wait at most {@code timeout} for a lock that another
   * session holds on a table (PostgreSQL), then stop the migration; zero waits as long as the
   * database does. Default: {@link TableLockTimeout#configured()}, 5 seconds unless set.
   *
   * @param timeout the longest wait, zero, or null for the default
   * @since 0.19.0
   */
  public MigrationRunner withTableLockTimeout(java.time.Duration timeout) {
    return new MigrationRunner(lockTimeout, environment, listeners, timeout);
  }

  /**
   * A runner for an environment such as {@code dev}: migrations marked
   * {@code -- migrax:env dev,test} run only there; unmarked migrations run everywhere.
   *
   * @param environment the environment name, or null or blank for none
   * @since 0.5.0
   */
  public MigrationRunner withEnvironment(String environment) {
    return new MigrationRunner(lockTimeout, environment, listeners, tableLockTimeout);
  }

  /**
   * A runner that tells these listeners about each run of {@link #migrateAll}, besides the
   * ones it has.
   *
   * @since 0.13.0
   */
  public MigrationRunner withListeners(List<? extends org.migrax.api.MigrationListener> more) {
    List<org.migrax.api.MigrationListener> all = new ArrayList<>(listeners);
    all.addAll(more);
    return new MigrationRunner(lockTimeout, environment, all, tableLockTimeout);
  }

  /** Tells every listener; a listener's failure is logged and never stops the migration. */
  private void tell(java.util.function.Consumer<org.migrax.api.MigrationListener> event) {
    for (org.migrax.api.MigrationListener listener : listeners) {
      try {
        event.accept(listener);
      } catch (RuntimeException | LinkageError e) {
        Log.warn("Migration listener {} failed: {}", listener.getClass().getName(),
            e.getMessage());
      }
    }
  }

  /**
   * Whether a migration runs in this runner's environment: it has no {@code -- migrax:env}
   * line, or the line names the environment (ignoring case).
   *
   * @since 0.5.0
   */
  public boolean appliesHere(Migration migration) {
    List<String> environments = environments(migration);
    return environments.isEmpty() || (environment != null
        && environments.stream().anyMatch(environment::equalsIgnoreCase));
  }

  private static List<String> environments(Migration migration) {
    return migration.sql() == null ? List.of() : SqlScript.directiveValues(migration.sql(), "env");
  }

  /**
   * Run options.
   *
   * @param resume re-run a failed migration marked resume-safe
   * @param placeholders values for {@code ${name}} in SQL
   * @param target last versioned migration to apply, or null for all; repeatable migrations
   *     are skipped when a target is set (since 0.5.0)
   */
  public record Options(boolean resume, Map<String, String> placeholders, String target) {
    public Options {
      placeholders = placeholders == null ? Map.of() : Map.copyOf(placeholders);
    }

    public Options(boolean resume, Map<String, String> placeholders) {
      this(resume, placeholders, null);
    }

    public static Options defaults() {
      return new Options(false, Map.of());
    }

    /**
     * The same options, applying versioned migrations only up to and including {@code target}.
     *
     * @since 0.5.0
     */
    public Options withTarget(String target) {
      return new Options(resume, placeholders, target);
    }

    /** Whether a target is set and the migration comes after it (or is repeatable). */
    public boolean beyondTarget(Migration migration) {
      return target != null && (migration.kind() == Migration.Kind.REPEATABLE
          || compareMigrationFilenames(migration.version(), target) > 0);
    }
  }

  /** A row of {@code migrax_history}. */
  public record AppliedMigration(String version, String checksum, String appliedAt) {}

  /**
   * Orders by version: the leading number of {@code 0002_add_email.sql}, or the dotted version
   * of {@code V1.10__name.sql} / {@code V1_10__name.sql} (and of a baseline migration,
   * {@code B1_10__name.sql}); then by name.
   */
  public static int compareMigrationFilenames(String n1, String n2) {
    List<java.math.BigInteger> v1 = versionParts(n1);
    List<java.math.BigInteger> v2 = versionParts(n2);
    if (!v1.isEmpty() && !v2.isEmpty()) {
      int cmp = compareVersions(v1, v2);
      if (cmp != 0) {
        return cmp;
      }
    }
    return n1.compareTo(n2);
  }

  private static int compareVersions(List<java.math.BigInteger> v1,
                                     List<java.math.BigInteger> v2) {
    for (int i = 0; i < Math.max(v1.size(), v2.size()); i++) {
      java.math.BigInteger a = i < v1.size() ? v1.get(i) : java.math.BigInteger.ZERO;
      java.math.BigInteger b = i < v2.size() ? v2.get(i) : java.math.BigInteger.ZERO;
      int cmp = a.compareTo(b);
      if (cmp != 0) {
        return cmp;
      }
    }
    return 0;
  }

  /** Version numbers of a migration name, empty when it has none. */
  public static List<java.math.BigInteger> versionParts(String name) {
    List<java.math.BigInteger> parts = new ArrayList<>();
    int separator = name.indexOf("__");
    if (prefixedName(name) && separator > 1) {
      String version = name.substring(1, separator);
      if (version.matches("[0-9]+([._][0-9]+)*")) {
        for (String part : version.split("[._]")) {
          parts.add(new java.math.BigInteger(part));
        }
        return parts;
      }
    }
    var matcher = LEADING_NUMBER.matcher(name);
    if (matcher.find()) {
      parts.add(new java.math.BigInteger(matcher.group(1)));
    }
    return parts;
  }

  /** Names with a version after a V or B prefix: {@code V1_2__name.sql}, {@code B5__all.sql}. */
  private static final Pattern PREFIXED_VERSION =
      Pattern.compile("[vVbB][0-9]+(?:[._][0-9]+)*__.*");

  /** Baseline migrations: {@code B5__all.sql} holds the schema as of version 5. */
  private static final Pattern BASELINE_NAME = Pattern.compile("[bB][0-9]+(?:[._][0-9]+)*__.*");

  /** Whether the name starts with a V or B prefix (the version is checked by the caller). */
  private static boolean prefixedName(String name) {
    return !name.isEmpty() && "VvBb".indexOf(name.charAt(0)) >= 0;
  }

  /**
   * Versions each migration replaces: those of its {@code -- migrax:replaces} line, and for the
   * newest baseline migration ({@code B5__all.sql}) every V or B migration up to its version,
   * from the folder and from the history. A new database then runs only that file and the ones
   * after it; a database that ran the older files up to its version records it without running
   * it, even when those files were deleted since.
   *
   * @param recorded versions in the history, empty for a new database
   */
  static Map<String, List<String>> replacements(List<Migration> migrations,
                                                Set<String> recorded) {
    Map<String, List<String>> result = new HashMap<>();
    for (Migration migration : migrations) {
      List<String> explicit = migration.kind() == Migration.Kind.VERSIONED
          ? migration.replaces() : List.of();
      if (!explicit.isEmpty()) {
        result.put(migration.version(), explicit);
      }
    }
    Migration newest = newestBaseline(migrations);
    if (newest != null && !result.containsKey(newest.version())) {
      Set<String> covered = new java.util.TreeSet<>(MigrationRunner::compareMigrationFilenames);
      migrations.stream()
          .filter(m -> m != newest && m.kind() == Migration.Kind.VERSIONED)
          .map(Migration::version)
          .filter(version -> coveredBy(newest, version))
          .forEach(covered::add);
      recorded.stream()
          .filter(version -> !version.equals(newest.version()) && coveredBy(newest, version))
          .forEach(covered::add);
      if (!covered.isEmpty()) {
        result.put(newest.version(), List.copyOf(covered));
      }
    }
    return result;
  }

  /**
   * Versions that a squashed or baseline migration in {@code migrations} replaces, so they don't
   * count as files sharing a number.
   *
   * @since 0.20.0
   */
  public static Set<String> replacedVersions(List<Migration> migrations) {
    Set<String> replaced = new HashSet<>();
    replacements(migrations, Set.of()).values().forEach(replaced::addAll);
    return replaced;
  }

  /** The baseline migration with the highest version, or null. */
  private static Migration newestBaseline(List<Migration> migrations) {
    Migration newest = null;
    for (Migration migration : migrations) {
      if (migration.kind() == Migration.Kind.VERSIONED
          && BASELINE_NAME.matcher(migration.version()).matches()
          && (newest == null
              || compareMigrationFilenames(migration.version(), newest.version()) > 0)) {
        newest = migration;
      }
    }
    return newest;
  }

  /** Whether {@code version} is a V or B migration at or below the baseline's version. */
  private static boolean coveredBy(Migration baseline, String version) {
    return PREFIXED_VERSION.matcher(version).matches()
        && compareVersions(versionParts(version), versionParts(baseline.version())) <= 0;
  }

  /** Whether the migration is a baseline migration that replaces the older files by version. */
  private static boolean implicitBaseline(Migration migration) {
    return migration.replaces().isEmpty() && BASELINE_NAME.matcher(migration.version()).matches();
  }

  /**
   * Whether a version a squashed or baseline migration replaces is settled in this database:
   * applied, or its file is only for other environments ({@code -- migrax:env}) and never runs
   * here, so it doesn't count as missing.
   */
  private boolean settledHere(String version, Set<String> applied,
                              Map<String, Migration> byVersion) {
    Migration file = byVersion.get(version);
    return applied.contains(version) || file != null && !appliesHere(file);
  }

  /**
   * Whether a baseline migration that would be recorded without running is short of its
   * version: the newest migration it replaces (from the folder and the history) is below it.
   * The files after that one may have been deleted before this database ran them, and
   * recording the baseline would leave their changes out.
   */
  private static boolean shortOfBaseline(Migration baseline, List<String> replaces) {
    return implicitBaseline(baseline) && !replaces.isEmpty()
        && compareVersions(versionParts(newestOf(replaces)), versionParts(baseline.version())) < 0;
  }

  /** The newest of the given migration names, which must not be empty. */
  private static String newestOf(List<String> names) {
    return names.stream().max(MigrationRunner::compareMigrationFilenames).orElseThrow();
  }

  /** Why a baseline migration short of its version is not recorded, and what to do. */
  private static String shortOfBaselineMessage(Migration baseline, List<String> replaces) {
    String newest = newestOf(replaces);
    return "Baseline migration '" + baseline.version() + "' holds the schema up to its version,"
        + " but this database reaches only '" + newest + "'. If migration files after it were"
        + " deleted, restore them so they run here. If '" + newest + "' is the newest file the"
        + " baseline replaces, name the baseline after that file's version or add a"
        + " '-- migrax:replaces' line listing the files it replaces.";
  }

  /**
   * Whether a recorded migration whose file is gone is covered by the newest baseline
   * migration: the files a baseline migration replaces may be deleted.
   */
  private static boolean replacedByBaseline(List<Migration> migrations, String version) {
    Migration newest = newestBaseline(migrations);
    return newest != null && coveredBy(newest, version);
  }

  // ------------------------------------------------------------------ migrate

  public int migrate(Connection connection, List<Path> files) throws Exception {
    return migrate(connection, files, false);
  }

  public int migrate(Connection connection, List<Path> files, boolean resume) throws Exception {
    return migrateAll(connection, Migration.load(files), new Options(resume, Map.of()));
  }

  /**
   * Applies pending versioned migrations in order, then new or changed repeatable migrations,
   * running callbacks around them.
   *
   * @return the number of migrations applied
   */
  public int migrateAll(Connection connection, List<Migration> migrations, Options options)
      throws Exception {
    validateVersions(migrations);
    long started = System.nanoTime();
    int[] applied = {0};
    tell(org.migrax.api.MigrationListener::runStarted);
    try {
      migrateAll(connection, migrations, options, applied);
      java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - started);
      tell(listener -> listener.runFinished(applied[0], took, null));
      return applied[0];
    } catch (Exception e) {
      java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - started);
      tell(listener -> listener.runFinished(applied[0], took, e));
      throw e;
    }
  }

  private void migrateAll(Connection connection, List<Migration> migrations, Options options,
                          int[] applied) throws Exception {
    withTransactionAndLock(connection, () -> {
      ensureHistory(connection);
      ensureFailureTable(connection);
      Map<String, Migration> callbacks = callbacks(migrations);
      // Parse every script before running anything, so a broken file changes nothing.
      Map<String, List<String>> statements = parse(migrations, options, connection);
      Map<String, List<Precondition>> preconditions = preconditions(migrations);

      Map<String, AppliedMigration> history = readHistory(connection);
      verifyAppliedExist(connection, history, migrations, true);
      verifyAppliedChecksums(history, versioned(migrations));
      verifyFailedAttempts(connection, migrations, options.resume());

      TableLocks tableLocks = TableLocks.of(connection, tableLockTimeout());
      try {
        runSteps(connection, migrations, options, applied, callbacks, statements, preconditions,
            history, tableLocks);
      } catch (Throwable failure) {
        if (tableLocks != null) {
          tableLocks.restoreAfter(connection, failure);
        }
        throw failure;
      }
      if (tableLocks != null) {
        tableLocks.restore(connection);
      }
      return null;
    }, waited -> tell(listener -> listener.lockAcquired(waited)));
  }

  private void runSteps(Connection connection, List<Migration> migrations, Options options,
                        int[] applied, Map<String, Migration> callbacks,
                        Map<String, List<String>> statements,
                        Map<String, List<Precondition>> preconditions,
                        Map<String, AppliedMigration> history, TableLocks tableLocks)
      throws Exception {
    if (tableLocks != null) {
      tableLocks.limit(connection);
    }
    runCallback(connection, callbacks.get("beforeMigrate.sql"), statements);
    for (Step step : plan(migrations, history, options)) {
      if (step instanceof Apply apply) {
        Precondition unmet = unmet(connection, apply.migration(),
            preconditions.get(apply.migration().version()), options);
        if (unmet != null) {
          // An unmet 'else skip' condition: recorded, so it is not checked again.
          recordApplied(connection, apply.migration().version(),
              apply.migration().checksum(), apply.replaceHistory());
          connection.commit();
          Log.info("Skipped migration '{}': {} is not met; recorded as applied without "
              + "running it.", apply.migration().version(), unmet.describe());
          continue;
        }
        applyMigration(connection, apply.migration(), statements, callbacks, options.resume(),
            apply.replaceHistory(), tableLocks);
        applied[0]++;
      } else if (step instanceof Record record) {
        recordApplied(connection, record.version(), record.checksum(), false);
        connection.commit();
        if (record.note() != null) {
          Log.info(record.note());
        }
      }
    }
    if (tableLocks != null) {
      tableLocks.limit(connection);
    }
    runCallback(connection, callbacks.get("afterMigrate.sql"), statements);
  }

  /** The preconditions of every versioned and repeatable migration, read before anything runs. */
  private static Map<String, List<Precondition>> preconditions(List<Migration> migrations) {
    Map<String, List<Precondition>> preconditions = new HashMap<>();
    for (Migration migration : migrations) {
      if (migration.kind() != Migration.Kind.CALLBACK) {
        preconditions.put(migration.version(), Precondition.of(migration));
      }
    }
    return preconditions;
  }

  /**
   * The first unmet 'else skip' precondition of a migration, or null when all hold.
   *
   * @throws IllegalStateException when an 'else fail' precondition is not met
   */
  private static Precondition unmet(Connection connection, Migration migration,
                                    List<Precondition> preconditions, Options options)
      throws SQLException {
    if (preconditions == null || preconditions.isEmpty()) {
      return null;
    }
    Map<String, String> placeholders = placeholders(connection, options);
    for (Precondition precondition : preconditions) {
      boolean holds;
      try {
        holds = precondition.holds(connection, placeholders);
      } catch (SQLException e) {
        throw new SQLException("Checking '" + precondition.describe() + "' for migration '"
            + migration.version() + "' failed: " + e.getMessage(), e);
      }
      if (holds) {
        continue;
      }
      if (precondition.skip()) {
        return precondition;
      }
      throw new IllegalStateException("Migration '" + migration.version() + "' requires "
          + precondition.describe() + ", which is not met here. Nothing of it ran. Fix the "
          + "database, or add 'else skip' to the line to record the migration without "
          + "running it.");
    }
    return null;
  }

  /**
   * The SQL script that does what {@link #migrateAll} would do now, for a DBA to review and
   * run with the database's own tool. It reads the history and changes nothing. Java
   * migrations cannot be written as SQL: the script stops before the first one and says how
   * to go on.
   *
   * @since 0.5.0
   */
  public String script(Connection connection, List<Migration> migrations, Options options)
      throws Exception {
    return script(connection, migrations, options, java.util.Collections.singletonList(null),
        (c, schema) -> { });
  }

  /** Points a connection at a schema. */
  @FunctionalInterface
  public interface SchemaSwitch {
    void use(Connection connection, String schema) throws Exception;
  }

  /**
   * The script for several schemas, one section each, in the order given.
   *
   * @param schemas the schemas; a null entry is the connection's own schema
   * @param use points the connection at a schema before its part is read
   * @since 0.6.0
   */
  public String script(Connection connection, List<Migration> migrations, Options options,
                       List<String> schemas, SchemaSwitch use) throws Exception {
    validateVersions(migrations);
    List<MigrationScript.Part> parts = new ArrayList<>();
    for (String schema : schemas) {
      if (schema != null) {
        use.use(connection, schema);
      }
      boolean historyTable = historyTableExists(connection, "migrax_history");
      boolean failureTable = historyTableExists(connection, "migrax_failures");
      Map<String, AppliedMigration> history = historyTable ? readHistory(connection) : Map.of();
      verifyAppliedExist(connection, history, migrations, failureTable);
      verifyAppliedChecksums(history, versioned(migrations));
      if (failureTable) {
        verifyFailedAttempts(connection, migrations, false);
      }
      List<Step> plan = new ArrayList<>(plan(migrations, history, options));
      Map<String, List<Precondition>> preconditions = preconditions(migrations);
      String stoppedAt = null;
      String stoppedBecause = null;
      boolean first = true;
      for (int i = 0; i < plan.size(); i++) {
        if (!(plan.get(i) instanceof Apply apply)) {
          continue;
        }
        Migration migration = apply.migration();
        List<Precondition> required = preconditions.get(migration.version());
        if (migration.isJava()) {
          stoppedAt = migration.version();
          stoppedBecause = "a Java migration can't be written as SQL.";
          Log.warn("The script stops before Java migration '" + stoppedAt + "'"
              + (schema == null ? "" : " in schema " + schema) + ": Java migrations can't be "
              + "written as SQL. Run it with 'migrax migrate --to " + stoppedAt + "' after "
              + "the script.");
        } else if (!required.isEmpty() && !first) {
          // Its conditions depend on the migrations before it, which haven't run yet.
          stoppedAt = migration.version();
          stoppedBecause = "its preconditions can only be checked\n-- after the migrations "
              + "before it ran.";
          Log.warn("The script stops before '" + stoppedAt + "'"
              + (schema == null ? "" : " in schema " + schema) + ": its preconditions can "
              + "only be checked after the migrations before it ran. Run the script, then "
              + "write the next one with 'migrax migrate --sql'.");
        } else {
          Precondition unmet = unmet(connection, migration, required, options);
          if (unmet != null) {
            plan.set(i, new Skip(migration, unmet.describe(), apply.replaceHistory()));
          }
        }
        if (stoppedAt != null) {
          plan = plan.subList(0, i);
          break;
        }
        // A skipped migration changes nothing, so the next one can still be checked now.
        first = first && plan.get(i) instanceof Skip;
      }
      parts.add(new MigrationScript.Part(schema, plan,
          historyTable ? null : historyTableDdl(connection),
          failureTable ? null : failureTableDdl(connection), stoppedAt, stoppedBecause,
          history(connection),
          TargetSchema.named(connection) != null, parse(migrations, options, connection)));
    }
    Dialect dialect = dialect(connection);
    ScriptTool tool = dialect == null ? ScriptTool.GENERIC : dialect.scriptTool();
    String timestamp = dialect == null ? "CURRENT_TIMESTAMP"
        : dialect.scriptTimestamp(connection);
    return new MigrationScript(tool, timestamp).write(parts, callbacks(migrations));
  }

  /** One step of a migration run. */
  sealed interface Step permits Apply, Record, Skip {}

  /** Run a migration and record it; {@code replaceHistory} for a changed repeatable one. */
  record Apply(Migration migration, boolean replaceHistory) implements Step {}

  /** Record a migration as applied without running it (squashed migrations). */
  record Record(String version, String checksum, String note) implements Step {}

  /** Record a migration without running it: its 'else skip' precondition is not met. */
  record Skip(Migration migration, String unmet, boolean replaceHistory) implements Step {}

  /**
   * What a migration run does, in order. It depends only on the history and the migrations,
   * so 'migrate' runs it and 'migrate --sql' writes it out.
   */
  List<Step> plan(List<Migration> migrations, Map<String, AppliedMigration> history,
                  Options options) {
    List<Migration> versioned = versioned(migrations);
    List<Migration> repeatable = migrations.stream()
        .filter(m -> m.kind() == Migration.Kind.REPEATABLE)
        .sorted(Comparator.comparing(Migration::version)).toList();
    List<Step> plan = new ArrayList<>();
    // Squashed migrations: a database that applied none of the replaced migrations runs the
    // squashed file; one that applied some keeps applying the originals. Either way all of
    // them end up recorded.
    Map<String, List<String>> replacements = replacements(versioned, history.keySet());
    Map<String, Migration> squashOf = new HashMap<>();
    Map<String, Migration> byVersion = new HashMap<>();
    for (Migration migration : versioned) {
      byVersion.put(migration.version(), migration);
      replacements.getOrDefault(migration.version(), List.of())
          .forEach(replaced -> squashOf.put(replaced, migration));
    }
    Set<String> done = new HashSet<>(history.keySet());
    for (Migration migration : versioned) {
      if (done.contains(migration.version())) {
        Log.debug("Migration '{}' is already applied; skipping.", migration.version());
        continue;
      }
      if (options.beyondTarget(migration) || !appliesHere(migration)) {
        continue;
      }
      Migration squash = replacements.containsKey(migration.version()) ? migration
          : squashOf.get(migration.version());
      if (squash != null && squash != migration && options.beyondTarget(squash)) {
        // The squashed or baseline file is past the target: the originals up to it run.
        squash = null;
      }
      if (squash == null) {
        plan.add(new Apply(migration, false));
        done.add(migration.version());
        continue;
      }
      List<String> replaces = replacements.get(squash.version());
      boolean noneApplied = replaces.stream().noneMatch(done::contains);
      if (done.contains(squash.version())) {
        // The squash already ran here; the original file only needs recording.
        plan.add(new Record(migration.version(), migration.checksum(), null));
        done.add(migration.version());
      } else if (noneApplied) {
        plan.add(new Apply(squash, false));
        done.add(squash.version());
        for (String replaced : replaces) {
          Migration original = byVersion.get(replaced);
          plan.add(new Record(replaced,
              original == null ? squash.checksum() : original.checksum(), null));
          done.add(replaced);
        }
      } else if (migration != squash) {
        plan.add(new Apply(migration, false));
        done.add(migration.version());
      }
    }
    for (Migration migration : versioned) {
      List<String> replaces = replacements.getOrDefault(migration.version(), List.of());
      if (!replaces.isEmpty() && !done.contains(migration.version())
          && !options.beyondTarget(migration) && appliesHere(migration)) {
        List<String> missing = replaces.stream()
            .filter(r -> !settledHere(r, done, byVersion)).toList();
        if (!missing.isEmpty()) {
          throw new IllegalStateException("Squashed migration '" + migration.version()
              + "' replaces migrations that are only partly applied here and the files "
              + missing + " are gone. Restore them until every environment has applied "
              + "the squashed range.");
        }
        if (shortOfBaseline(migration, replaces)) {
          throw new IllegalStateException(shortOfBaselineMessage(migration, replaces));
        }
        plan.add(new Record(migration.version(), migration.checksum(), "Recorded '"
            + migration.version() + "' as applied: it replaces migrations already applied here."));
        done.add(migration.version());
      }
    }
    for (Migration migration : repeatable) {
      AppliedMigration previous = history.get(migration.version());
      if ((previous != null && previous.checksum().equals(migration.checksum()))
          || options.beyondTarget(migration) || !appliesHere(migration)) {
        continue;
      }
      plan.add(new Apply(migration, previous != null));
    }
    return plan;
  }

  private static List<Migration> versioned(List<Migration> migrations) {
    return migrations.stream().filter(m -> m.kind() == Migration.Kind.VERSIONED)
        .sorted(ORDER).toList();
  }

  private Map<String, Migration> callbacks(List<Migration> migrations) {
    Map<String, Migration> callbacks = new HashMap<>();
    migrations.stream().filter(m -> m.kind() == Migration.Kind.CALLBACK)
        .filter(this::appliesHere).forEach(m -> callbacks.put(m.version(), m));
    return callbacks;
  }

  /** Every SQL migration's statements, with the placeholders filled in for this connection. */
  private static Map<String, List<String>> parse(List<Migration> migrations, Options options,
                                                 Connection connection) throws SQLException {
    boolean backslashEscapes = backslashEscapes(connection);
    Map<String, String> placeholders = placeholders(connection, options);
    Map<String, List<String>> statements = new HashMap<>();
    for (Migration migration : migrations) {
      if (!migration.isJava()) {
        statements.put(migration.version(), SqlScript.split(
            SqlScript.substitute(migration.sql(), placeholders), backslashEscapes));
      }
    }
    return statements;
  }

  /**
   * The placeholders of the options, plus {@code ${migrax.schema}}: the schema the connection
   * migrates, unless the options set it themselves.
   */
  private static Map<String, String> placeholders(Connection connection, Options options) {
    String schema = TargetSchema.current(connection);
    if (schema == null || options.placeholders().containsKey(TargetSchema.PLACEHOLDER)) {
      return options.placeholders();
    }
    Map<String, String> placeholders = new HashMap<>(options.placeholders());
    placeholders.put(TargetSchema.PLACEHOLDER, schema);
    return placeholders;
  }

  private void applyMigration(Connection connection, Migration migration,
                              Map<String, List<String>> statements,
                              Map<String, Migration> callbacks, boolean resume,
                              boolean replaceHistory, TableLocks tableLocks) throws Exception {
    String version = migration.version();
    String checksum = migration.checksum();
    FailureRecord existingFailure = findFailure(connection, version);
    if (existingFailure != null) {
      checkResumable(migration, existingFailure, resume);
      setFailureState(connection, version, checksum, "RUNNING", existingFailure.rolledBack()
          ? "Running again; the earlier attempt was undone completely."
          : "Retry requested explicitly; migration is marked resume-safe.");
    } else {
      setFailureState(connection, version, checksum, "RUNNING", null);
    }
    connection.commit();

    Log.info("Applying migration '{}'...", version);
    long started = System.nanoTime();
    tell(listener -> listener.migrationStarted(version));
    try {
      // Again before each one: a migration may have changed it for itself.
      if (tableLocks != null && noTransaction(migration)) {
        tableLocks.lift(connection);
      } else if (tableLocks != null) {
        tableLocks.limit(connection);
      }
      execute(connection, callbacks.get("beforeEachMigrate.sql"), statements);
      if (migration.isJava()) {
        migration.java().migrate(connection);
      } else if (SqlScript.hasDirective(migration.sql(), "no-transaction")) {
        // CREATE INDEX CONCURRENTLY and similar statements cannot run in a transaction.
        connection.commit();
        connection.setAutoCommit(true);
        try {
          executeStatements(connection, statements.get(version));
        } finally {
          connection.setAutoCommit(false);
        }
      } else {
        executeStatements(connection, statements.get(version));
      }
      execute(connection, callbacks.get("afterEachMigrate.sql"), statements);
      recordApplied(connection, version, checksum, replaceHistory);
      deleteFailure(connection, version);
      connection.commit();
      Log.info("Successfully applied migration '{}'.", version);
      java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - started);
      tell(listener -> listener.migrationApplied(version, took));
    } catch (Exception e) {
      Log.error("Failed executing migration '{}': {}", version, e.getMessage());
      java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - started);
      tell(listener -> listener.migrationFailed(version, took, e));
      boolean rolledBack = false;
      try {
        connection.rollback();
        rolledBack = true;
      } catch (SQLException rollbackFailure) {
        e.addSuppressed(rollbackFailure);
      }
      // Waiting too long for a lock inside a transaction undid the whole migration, so a
      // plain rerun is safe. A migration that already has a failed record keeps it.
      if (existingFailure == null && tableLocks != null
          && tableLocks.undidAll(migration, ran(migration, statements, callbacks), e)) {
        boolean forgotten = false;
        try {
          deleteFailure(connection, version);
          connection.commit();
          forgotten = true;
        } catch (SQLException forgetFailure) {
          e.addSuppressed(forgetFailure);
        }
        if (forgotten) {
          throw tableLocks.timedOut("Migration '" + version + "'", "migrate", e);
        }
      }
      boolean undone = rolledBack
          && (existingFailure == null || existingFailure.rolledBack())
          && undidWhole(connection, migration, ran(migration, statements, callbacks));
      try {
        setFailureState(connection, version, checksum, undone ? ROLLED_BACK : "FAILED",
            failureMessage(e));
        connection.commit();
      } catch (Exception recordFailure) {
        e.addSuppressed(recordFailure);
      }
      if (undone) {
        throw new SQLException("Migration '" + version + "' failed and was not recorded as "
            + "applied. The database undid all of it, so nothing was changed: fix the migration "
            + "and run it again.", e);
      }
      throw new SQLException(
          "Migration '" + version + "' failed and was not recorded as applied. Some database "
              + "engines implicitly commit DDL; inspect the schema. Default retries are blocked. "
              + "Use the explicit repair goal or guarded resume only after verifying the database.",
          e);
    }
  }

  /**
   * Whether the database undid all of a failed migration ({@link TableLocks#rollsBackWhole}).
   * Then nothing of it is left, and it may run again as it is or after a fix.
   */
  private static boolean undidWhole(Connection connection, Migration migration,
                                    List<String> ran) {
    try {
      // From the connection, not the product name: a database reached through another one's
      // driver reports that one's name, though it may commit schema changes at once.
      return TableLocks.rollsBackWhole(Dialects.forConnection(connection).orElse(null),
          migration, ran);
    } catch (SQLException e) {
      return false;
    }
  }

  private static void checkResumable(Migration migration, FailureRecord failure, boolean resume) {
    String version = migration.version();
    if (failure.rolledBack()) {
      return; // Nothing of it was applied: it runs again, edited or not.
    }
    if (!failure.checksum().equals(migration.checksum())) {
      throw new IllegalStateException(
          "Failed migration '" + version + "' was edited after failure. Inspect the database "
              + "and use the explicit repair goal before changing or retrying this file.");
    }
    if (!resume) {
      throw new IllegalStateException(
          "Migration '" + version + "' has an incomplete/failed attempt. Inspect the database "
              + "and use repair, or request guarded resume if the migration is marked resume-safe.");
    }
    if (migration.isJava() || !SqlScript.hasDirective(migration.sql(), "resume-safe")) {
      throw new IllegalStateException(
          "Migration '" + version + "' is not marked with '-- migrax:resume-safe'. "
              + "Do not automatically replay arbitrary SQL after a partial failure.");
    }
  }

  private void runCallback(Connection connection, Migration callback,
                           Map<String, List<String>> statements) throws Exception {
    if (callback != null) {
      Log.debug("Running callback '{}'.", callback.version());
      execute(connection, callback, statements);
      connection.commit();
    }
  }

  /**
   * The statements sent for a migration, with its callbacks, as the database got them; null
   * when Java code ran, which may have done anything.
   */
  static List<String> ran(Migration migration, Map<String, List<String>> statements,
                          Map<String, Migration> callbacks) {
    List<String> sentAll = new ArrayList<>();
    for (Migration part : new Migration[] {callbacks.get("beforeEachMigrate.sql"), migration,
        callbacks.get("afterEachMigrate.sql")}) {
      if (part == null) {
        continue;
      }
      List<String> sent = part.isJava() ? null : statements.get(part.version());
      if (sent == null) {
        return null;
      }
      sentAll.addAll(sent);
    }
    return sentAll;
  }

  private static void execute(Connection connection, Migration migration,
                              Map<String, List<String>> statements) throws Exception {
    if (migration != null) {
      executeStatements(connection, statements.get(migration.version()));
    }
  }

  private static void executeStatements(Connection connection, List<String> commands)
      throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String command : commands) {
        statement.execute(command);
      }
    }
  }

  // ------------------------------------------------------------------ rollback

  /**
   * Reverts an applied migration with its rollback script (or {@link
   * org.migrax.api.JavaMigration#rollback}) and removes it from the history.
   *
   * @param version the applied migration to revert
   * @param rollback the rollback script, or the Java migration itself
   */
  public void rollback(Connection connection, String version, Migration rollback,
                       Options options) throws Exception {
    withTransactionAndLock(connection, () -> {
      ensureHistory(connection);
      ensureFailureTable(connection);
      if (!readHistory(connection).containsKey(version)) {
        throw new IllegalStateException("Migration '" + version + "' is not applied here.");
      }
      Log.info("Rolling back migration '{}'...", version);
      TableLocks tableLocks = TableLocks.of(connection, tableLockTimeout());
      try {
        if (tableLocks != null && !noTransaction(rollback)) {
          tableLocks.limit(connection);
        }
        revert(connection, version, rollback, options, tableLocks);
      } catch (Throwable failure) {
        if (tableLocks != null) {
          tableLocks.restoreAfter(connection, failure);
        }
        throw failure;
      }
      if (tableLocks != null) {
        tableLocks.restore(connection);
      }
      return null;
    });
  }

  private void revert(Connection connection, String version, Migration rollback,
                      Options options, TableLocks tableLocks) throws Exception {
    List<String> commands = null;
    try {
      if (rollback.isJava()) {
        rollback.java().rollback(connection);
      } else {
        commands = SqlScript.split(
            SqlScript.substitute(rollback.sql(), placeholders(connection, options)),
            backslashEscapes(connection));
        if (SqlScript.hasDirective(rollback.sql(), "no-transaction")) {
          connection.commit();
          connection.setAutoCommit(true);
          try {
            executeStatements(connection, commands);
          } finally {
            connection.setAutoCommit(false);
          }
        } else {
          executeStatements(connection, commands);
        }
      }
      try (PreparedStatement delete =
               connection.prepareStatement(
                   "DELETE FROM " + history(connection) + " WHERE version=?")) {
        delete.setString(1, version);
        delete.executeUpdate();
      }
      deleteFailure(connection, version);
      connection.commit();
      Log.info("Rolled back migration '{}'.", version);
    } catch (Exception e) {
      throw tableLocks != null && tableLocks.undidAll(rollback, commands, e)
          ? tableLocks.timedOut("Rolling back '" + version + "'", "rollback", e)
          : new SQLException("Rolling back '" + version + "' failed; it stays recorded as "
              + "applied. Some databases commit DDL immediately, so inspect the schema.", e);
    }
  }

  // ------------------------------------------------------------------ status

  /** Migration state reported by {@link #status(Connection, List)}. */
  public enum State {
    /** Applied and the file checksum still matches. */
    APPLIED,
    /** Not applied yet. */
    PENDING,
    /** A previous attempt failed or was interrupted; repair or guarded resume is required. */
    FAILED,
    /** Applied, but the file was edited afterwards. */
    CHANGED,
    /** A repeatable migration whose content changed; it runs again on the next migrate. */
    OUTDATED,
    /** Recorded in the database, but the file is missing from the migration folder. */
    MISSING,
    /**
     * Not applied, and marked for other environments ({@code -- migrax:env}); it does not run
     * here and is not pending.
     *
     * @since 0.5.0
     */
    SKIPPED
  }

  /** One row of migration status. */
  public record MigrationStatus(String version, State state, String detail) {}

  public List<MigrationStatus> status(Connection connection, List<Path> files) throws Exception {
    return statusOf(connection, Migration.load(files));
  }

  /**
   * Reports applied, pending, failed, changed and missing migrations without changing the
   * database. History tables that do not exist yet mean every migration is pending.
   */
  public List<MigrationStatus> statusOf(Connection connection, List<Migration> migrations)
      throws Exception {
    Map<String, AppliedMigration> history = historyTableExists(connection, "migrax_history")
        ? readHistory(connection) : Map.of();
    Map<String, String[]> failures = new HashMap<>();
    if (historyTableExists(connection, "migrax_failures")) {
      try (Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery(
               "SELECT version, failure_state, failure_message FROM " + failures(connection))) {
        while (result.next()) {
          failures.put(result.getString(1),
              new String[]{result.getString(2), result.getString(3)});
        }
      }
    }

    List<MigrationStatus> rows = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    List<Migration> ordered = new ArrayList<>(migrations.stream()
        .filter(m -> m.kind() == Migration.Kind.VERSIONED).sorted(ORDER).toList());
    migrations.stream().filter(m -> m.kind() == Migration.Kind.REPEATABLE)
        .sorted(Comparator.comparing(Migration::version)).forEach(ordered::add);
    Map<String, List<String>> replacements = replacements(migrations, history.keySet());
    Map<String, Migration> byVersion = new HashMap<>();
    ordered.forEach(m -> byVersion.put(m.version(), m));
    for (Migration migration : ordered) {
      String version = migration.version();
      seen.add(version);
      seen.addAll(replacements.getOrDefault(version, List.of()));
      AppliedMigration applied = history.get(version);
      String[] failure = failures.get(version);
      if (failure != null) {
        rows.add(new MigrationStatus(version, State.FAILED,
            failure[0].toLowerCase(Locale.ROOT) + (failure[1] == null ? "" : ": " + failure[1])));
      } else if (applied == null && !appliesHere(migration)) {
        rows.add(new MigrationStatus(version, State.SKIPPED,
            "only for " + String.join(", ", environments(migration))));
      } else if (applied == null) {
        List<String> replaces = replacements.getOrDefault(version, List.of());
        // As migrate: recorded only where one of them ran; with none, the baseline runs.
        boolean replaced = !replaces.isEmpty() && replaces.stream().anyMatch(history::containsKey)
            && replaces.stream().allMatch(r -> settledHere(r, history.keySet(), byVersion));
        if (replaced && shortOfBaseline(migration, replaces)) {
          rows.add(new MigrationStatus(version, State.PENDING, "this database reaches only "
              + newestOf(replaces)
              + ", below its version; migrate stops until the files after it are restored"));
          continue;
        }
        List<String> required = Precondition.of(migration).stream()
            .map(precondition -> "requires " + precondition.describe()
                + (precondition.skip() ? ", else skipped" : ""))
            .toList();
        rows.add(new MigrationStatus(version, State.PENDING,
            replaced ? "replaces applied migrations; will be recorded without running"
                : String.join("; ", required)));
      } else if (applied.checksum().equals(migration.checksum())) {
        rows.add(new MigrationStatus(version, State.APPLIED, "applied " + applied.appliedAt()));
      } else if (migration.kind() == Migration.Kind.REPEATABLE) {
        rows.add(new MigrationStatus(version, State.OUTDATED,
            "changed since it was applied " + applied.appliedAt() + "; runs again on migrate"));
      } else {
        rows.add(new MigrationStatus(version, State.CHANGED,
            "file changed after it was applied " + applied.appliedAt()));
      }
    }
    Set<String> recorded = new TreeSet<>(MigrationRunner::compareMigrationFilenames);
    recorded.addAll(history.keySet());
    recorded.addAll(failures.keySet());
    for (String version : recorded) {
      if (!seen.contains(version) && !version.startsWith("R__")
          && !replacedByBaseline(migrations, version)) {
        rows.add(new MigrationStatus(version, State.MISSING,
            "recorded in the database but the file is missing"));
      }
    }
    return List.copyOf(rows);
  }

  /** Applied migrations in version order; empty when the history table does not exist. */
  public List<AppliedMigration> applied(Connection connection) throws SQLException {
    if (!historyTableExists(connection, "migrax_history")) {
      return List.of();
    }
    List<AppliedMigration> rows = new ArrayList<>(readHistory(connection).values());
    rows.sort((a, b) -> compareMigrationFilenames(a.version(), b.version()));
    return rows;
  }

  /**
   * Records migrations as applied without running them, for adopting an existing database
   * (for example one managed by another migration tool).
   *
   * @return the number of migrations newly recorded
   */
  public int markApplied(Connection connection, List<Migration> migrations) throws Exception {
    return withTransactionAndLock(connection, () -> {
      ensureHistory(connection);
      ensureFailureTable(connection);
      Map<String, AppliedMigration> history = readHistory(connection);
      int recorded = 0;
      for (Migration migration : migrations) {
        if (!history.containsKey(migration.version())) {
          recordApplied(connection, migration.version(), migration.checksum(), false);
          recorded++;
        }
      }
      connection.commit();
      return recorded;
    });
  }

  // ------------------------------------------------------------------ repair

  public void repair(Connection connection, Path migrationFile, String action, boolean confirm)
      throws Exception {
    repair(connection, Migration.load(migrationFile), action, confirm);
  }

  public void repair(Connection connection, Migration migration, String action, boolean confirm)
      throws Exception {
    if (!confirm) {
      throw new IllegalArgumentException(
          "Repair changes migration history. Pass explicit confirmation after inspecting the database.");
    }
    String normalizedAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
    if (!normalizedAction.equals("applied") && !normalizedAction.equals("retry")) {
      throw new IllegalArgumentException("Repair action must be 'applied' or 'retry'.");
    }
    String version = migration.version();
    withTransactionAndLock(connection, () -> {
      ensureHistory(connection);
      ensureFailureTable(connection);
      FailureRecord failed = findFailure(connection, version);
      if (failed == null) {
        // An applied migration whose file was edited afterwards (a baseline completed by hand):
        // 'applied' says the database has what the file now says, so its checksum is kept.
        AppliedMigration applied = readHistory(connection).get(version);
        if (applied != null && normalizedAction.equals("applied")
            && !migration.checksum().equals(applied.checksum())) {
          try (PreparedStatement update = connection.prepareStatement(
              "UPDATE " + history(connection) + " SET checksum=? WHERE version=?")) {
            update.setString(1, migration.checksum());
            update.setString(2, version);
            update.executeUpdate();
          }
          connection.commit();
          return null;
        }
        throw new IllegalStateException(
            "No incomplete migration record exists for " + version + "; nothing to repair.");
      }
      // A retry of an attempt the database undid may run a fixed file; 'applied' still has to
      // name the file that was checked.
      boolean fixable = failed.rolledBack() && normalizedAction.equals("retry");
      if (!fixable && !failed.checksum().equals(migration.checksum())) {
        throw new IllegalStateException(
            "The migration checksum differs from the failed attempt. Restore the original file "
                + "before repairing migration history.");
      }
      if (normalizedAction.equals("applied")) {
        recordApplied(connection, version, migration.checksum(), true);
      }
      deleteFailure(connection, version);
      connection.commit();
      return null;
    });
  }

  /**
   * Removes a migration from the history, for a file that was deleted on purpose. Whatever the
   * migration changed stays in the database; only the record goes.
   *
   * @return {@code true} when the history had a record (applied or failed) for it
   */
  public boolean forget(Connection connection, String version, boolean confirm) throws Exception {
    if (!confirm) {
      throw new IllegalArgumentException(
          "Forgetting a migration changes migration history. Pass explicit confirmation.");
    }
    return withTransactionAndLock(connection, () -> {
      ensureHistory(connection);
      ensureFailureTable(connection);
      int removed;
      try (PreparedStatement delete =
               connection.prepareStatement(
                   "DELETE FROM " + history(connection) + " WHERE version=?")) {
        delete.setString(1, version);
        removed = delete.executeUpdate();
      }
      try (PreparedStatement delete =
               connection.prepareStatement(
                   "DELETE FROM " + failures(connection) + " WHERE version=?")) {
        delete.setString(1, version);
        removed += delete.executeUpdate();
      }
      connection.commit();
      return removed > 0;
    });
  }

  // ------------------------------------------------------------------ verification

  private static void validateVersions(List<Migration> migrations) {
    Set<String> versions = new HashSet<>();
    for (Migration migration : migrations) {
      String version = migration.version();
      if (!VALID_NAME.matcher(version).matches()) {
        throw new IllegalArgumentException("Invalid migration filename: " + version);
      }
      if (!versions.add(version.toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException("Duplicate migration filename: " + version);
      }
    }
  }

  private static void verifyAppliedExist(Connection connection,
                                         Map<String, AppliedMigration> history,
                                         List<Migration> migrations, boolean failureTable)
      throws SQLException {
    Set<String> available = new HashSet<>();
    for (Migration migration : migrations) {
      available.add(migration.version());
      available.addAll(migration.replaces());
    }
    Set<String> recorded = new LinkedHashSet<>(history.keySet());
    if (failureTable) {
      try (Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery(
               "SELECT version FROM " + failures(connection))) {
        while (result.next()) {
          recorded.add(result.getString(1));
        }
      }
    }
    List<String> missing = new ArrayList<>();
    for (String version : recorded) {
      // A deleted repeatable migration simply stops being re-applied.
      if (!available.contains(version) && !version.startsWith("R__")
          && !replacedByBaseline(migrations, version)) {
        missing.add(version);
      }
    }
    if (!missing.isEmpty()) {
      missing.sort(MigrationRunner::compareMigrationFilenames);
      throw new IllegalStateException(
          "Applied migration file(s) are missing from the configured migration location: "
              + String.join(", ", missing)
              + ". Restore the files from version control; applied migrations must not be deleted."
              + " If you deleted them on purpose, remove them from the history with: migrax repair "
              + String.join(" ", missing) + " --action forget --yes");
    }
  }

  private static void verifyAppliedChecksums(Map<String, AppliedMigration> history,
                                             List<Migration> versioned) {
    for (Migration migration : versioned) {
      AppliedMigration applied = history.get(migration.version());
      if (applied != null && !applied.checksum().equals(migration.checksum())) {
        throw new IllegalStateException(
            "Checksum changed for applied migration " + migration.version());
      }
    }
  }

  private static void verifyFailedAttempts(Connection connection, List<Migration> migrations,
                                           boolean resume) throws SQLException {
    Map<String, Migration> available = new HashMap<>();
    migrations.forEach(m -> available.put(m.version(), m));
    try (Statement statement = connection.createStatement();
         ResultSet result = statement.executeQuery(
             "SELECT version, checksum, failure_state FROM " + failures(connection))) {
      while (result.next()) {
        Migration migration = available.get(result.getString(1));
        if (migration != null) {
          checkResumable(migration, new FailureRecord(result.getString(2), result.getString(3)),
              resume);
        }
      }
    }
  }

  // ------------------------------------------------------------------ history tables

  private static Map<String, AppliedMigration> readHistory(Connection connection)
      throws SQLException {
    Map<String, AppliedMigration> history = new LinkedHashMap<>();
    try (Statement statement = connection.createStatement();
         ResultSet result = statement.executeQuery(
             "SELECT version, checksum, applied_at FROM " + history(connection))) {
      while (result.next()) {
        java.sql.Timestamp appliedAt = result.getTimestamp(3);
        history.put(result.getString(1), new AppliedMigration(result.getString(1),
            result.getString(2),
            appliedAt == null ? "" : appliedAt.toLocalDateTime().format(TIMESTAMP)));
      }
    }
    return history;
  }

  private static void recordApplied(Connection connection, String version, String checksum,
                                    boolean replace) throws SQLException {
    if (replace) {
      try (PreparedStatement delete =
               connection.prepareStatement(
                   "DELETE FROM " + history(connection) + " WHERE version=?")) {
        delete.setString(1, version);
        delete.executeUpdate();
      }
    }
    try (PreparedStatement insert = connection.prepareStatement(
        "INSERT INTO " + history(connection) + "(version,checksum,applied_at) "
            + "VALUES(?,?," + currentTimestamp(connection) + ")")) {
      insert.setString(1, version);
      insert.setString(2, checksum);
      insert.executeUpdate();
    }
  }

  private void ensureHistory(Connection connection) throws SQLException {
    if (!historyTableExists(connection, "migrax_history")) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(historyTableDdl(connection));
      }
    }
  }

  private void ensureFailureTable(Connection connection) throws SQLException {
    if (!historyTableExists(connection, "migrax_failures")) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(failureTableDdl(connection));
      }
    }
  }

  /** The history table's name in SQL, in the schema set with {@link TargetSchema#use}. */
  private static String history(Connection connection) {
    return TargetSchema.table(connection, "migrax_history");
  }

  /** The failure table's name in SQL, in the schema set with {@link TargetSchema#use}. */
  private static String failures(Connection connection) {
    return TargetSchema.table(connection, "migrax_failures");
  }

  private static String historyTableDdl(Connection connection) throws SQLException {
    return "CREATE TABLE " + history(connection) + " (version VARCHAR(255) PRIMARY KEY, "
        + "checksum VARCHAR(" + Migration.CHECKSUM_LENGTH + ") NOT NULL, "
        + "applied_at " + timestampType(connection) + " NOT NULL)";
  }

  private static String failureTableDdl(Connection connection) throws SQLException {
    return "CREATE TABLE " + failures(connection) + " (version VARCHAR(255) PRIMARY KEY, "
        + "checksum VARCHAR(" + Migration.CHECKSUM_LENGTH + ") NOT NULL, "
        + "failure_state VARCHAR(16) NOT NULL, attempt_count INTEGER NOT NULL, failure_message VARCHAR(2000), "
        + "updated_at " + timestampType(connection) + " NOT NULL)";
  }

  /**
   * Checks for a Migrax table in the connection's current catalog and schema. Looking only in
   * the current schema matters on PostgreSQL and SQL Server, where another schema may hold a
   * table with the same name; the unqualified CREATE TABLE also targets the current schema.
   */
  static boolean historyTableExists(Connection connection, String name) throws SQLException {
    DatabaseMetaData metadata = connection.getMetaData();
    String catalog = connection.getCatalog();
    String schema = currentSchema(connection);
    return tableExists(metadata, catalog, schema, name)
        || tableExists(metadata, catalog, schema, name.toUpperCase(Locale.ROOT));
  }

  private static String currentSchema(Connection connection) {
    String named = TargetSchema.named(connection);
    if (named != null) {
      return named;
    }
    try {
      String schema = connection.getSchema();
      return schema == null || schema.isBlank() ? null : schema;
    } catch (SQLException | AbstractMethodError | UnsupportedOperationException e) {
      return null;
    }
  }

  private static boolean tableExists(
      DatabaseMetaData metadata, String catalog, String schema, String name) throws SQLException {
    // JDBC reads both names as patterns: _ matches any character.
    try (ResultSet tables = metadata.getTables(catalog, schema, name, new String[]{"TABLE"})) {
      while (tables.next()) {
        String foundSchema = tables.getString("TABLE_SCHEM");
        if (name.equalsIgnoreCase(tables.getString("TABLE_NAME"))
            && (schema == null || foundSchema == null || schema.equalsIgnoreCase(foundSchema))) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * The dialect for the connection's product name, or null for a database no dialect handles.
   * The product name is enough for the facts asked here (backslash escapes, the history's
   * timestamp type): databases that report another one's name (CockroachDB, YugabyteDB, TiDB)
   * share them with it. A fact that can differ, such as transactional DDL, comes from
   * {@link Dialects#forConnection}.
   */
  private static Dialect dialect(Connection connection) throws SQLException {
    return Dialects.forProduct(connection.getMetaData().getDatabaseProductName()).orElse(null);
  }

  private static boolean backslashEscapes(Connection connection) throws SQLException {
    Dialect dialect = dialect(connection);
    return dialect != null && dialect.backslashEscapes(connection);
  }

  private static String timestampType(Connection connection) throws SQLException {
    Dialect dialect = dialect(connection);
    return dialect == null ? "TIMESTAMP" : dialect.historyTimestampType();
  }

  private static String currentTimestamp(Connection connection) throws SQLException {
    Dialect dialect = dialect(connection);
    return dialect == null ? "CURRENT_TIMESTAMP" : dialect.currentTimestamp();
  }

  private static FailureRecord findFailure(Connection connection, String version)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT checksum, failure_state FROM " + failures(connection) + " WHERE version=?")) {
      query.setString(1, version);
      try (ResultSet result = query.executeQuery()) {
        return result.next() ? new FailureRecord(result.getString(1), result.getString(2)) : null;
      }
    }
  }

  /** The database's own error, which 'status' shows to help choose a repair action. */
  static String failureMessage(Exception e) {
    String message = e.getClass().getSimpleName()
        + (e.getMessage() == null ? "" : ": " + e.getMessage().strip());
    return message.length() > 1000 ? message.substring(0, 997) + "..." : message;
  }

  private static void setFailureState(
      Connection connection, String version, String checksum, String state, String message)
      throws SQLException {
    try (PreparedStatement update = connection.prepareStatement(
        "UPDATE " + failures(connection) + " SET checksum=?, failure_state=?, "
            + "attempt_count=attempt_count+?, failure_message=?, "
            + "updated_at=" + currentTimestamp(connection) + " WHERE version=?")) {
      update.setString(1, checksum);
      update.setString(2, state);
      update.setInt(3, "RUNNING".equals(state) ? 1 : 0);
      update.setString(4, message);
      update.setString(5, version);
      if (update.executeUpdate() == 0) {
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO " + failures(connection) + "(version,checksum,failure_state,attempt_count,"
                + "failure_message,updated_at) VALUES(?,?,?,?,?,"
                + currentTimestamp(connection) + ")")) {
          insert.setString(1, version);
          insert.setString(2, checksum);
          insert.setString(3, state);
          insert.setInt(4, 1);
          insert.setString(5, message);
          insert.executeUpdate();
        }
      }
    }
  }

  private static void deleteFailure(Connection connection, String version) throws SQLException {
    try (PreparedStatement delete =
             connection.prepareStatement(
                 "DELETE FROM " + failures(connection) + " WHERE version=?")) {
      delete.setString(1, version);
      delete.executeUpdate();
    }
  }

  // ------------------------------------------------------------------ plumbing

  @FunctionalInterface
  private interface Work<T> {
    T run() throws Exception;
  }

  /** Runs work with auto-commit off and the migration lock held, restoring state afterwards. */
  private <T> T withTransactionAndLock(Connection connection, Work<T> work)
      throws Exception {
    return withTransactionAndLock(connection, work, waited -> { });
  }

  /**
   * @param locked hears how long taking the lock took
   */
  private <T> T withTransactionAndLock(Connection connection, Work<T> work,
                                       java.util.function.Consumer<java.time.Duration> locked)
      throws Exception {
    boolean oldAutoCommit = connection.getAutoCommit();
    Exception failure = null;
    try {
      connection.setAutoCommit(false);
      long waiting = System.nanoTime();
      try (AutoCloseable ignored = DatabaseMigrationLock.acquire(connection, lockTimeout)) {
        locked.accept(java.time.Duration.ofNanos(System.nanoTime() - waiting));
        return work.run();
      }
    } catch (Exception e) {
      failure = e;
      try {
        connection.rollback();
      } catch (SQLException rollbackFailure) {
        e.addSuppressed(rollbackFailure);
      }
      throw e;
    } finally {
      try {
        connection.setAutoCommit(oldAutoCommit);
      } catch (SQLException restoreFailure) {
        if (failure != null) {
          failure.addSuppressed(restoreFailure);
        } else {
          throw restoreFailure;
        }
      }
    }
  }

  private record FailureRecord(String checksum, String state) {
    boolean rolledBack() {
      return ROLLED_BACK.equals(state);
    }
  }

  private java.time.Duration tableLockTimeout() {
    return tableLockTimeout != null ? tableLockTimeout : TableLockTimeout.configured();
  }

  private static boolean noTransaction(Migration migration) {
    return !migration.isJava() && SqlScript.hasDirective(migration.sql(), "no-transaction");
  }
}
