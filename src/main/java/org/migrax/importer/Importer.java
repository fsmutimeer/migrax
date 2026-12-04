package org.migrax.importer;

import org.migrax.dialect.Dialect;
import org.migrax.diff.DiffEngine;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationLoader;
import org.migrax.runner.MigrationRunner;
import org.migrax.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Adopts existing databases, managed by Flyway or Liquibase or built without a migration tool,
 * so a team can switch to Migrax with one command and without re-running anything.
 *
 * @since 0.1.0
 */
public final class Importer {
  private static final Pattern FLYWAY_VERSION = Pattern.compile("^[vVbB]([0-9]+(?:[._][0-9]+)*)__");

  private Importer() {}

  /** What an import did. */
  public record Report(int recorded, List<String> notes, Path createdFile) {
    public Report {
      notes = List.copyOf(notes);
    }
  }

  /**
   * Records Flyway's history without writing a baseline: the import before 0.20.1.
   *
   * @see #flyway(Connection, Dialect, Path, String, String, SchemaModel)
   */
  public static Report flyway(Connection connection, Path folder, String historyTable)
      throws Exception {
    return flyway(connection, null, folder, historyTable, null, null);
  }

  /**
   * Records every migration Flyway applied successfully as applied in Migrax's history. Flyway's
   * {@code V1__init.sql}, {@code B5__all.sql} and {@code R__views.sql} files keep working
   * unchanged: Migrax orders them by version and re-runs repeatable files when they change.
   *
   * <p>When the Flyway files create none or only some of the database's tables (Hibernate's
   * {@code ddl-auto} made them, and Flyway only changes them), it also writes the current
   * schema as a Flyway baseline migration,
   * {@code B<newest version>__migrax_baseline.sql}: a new database runs it instead of the files
   * up to that version. Also when Java migrations made the tables (DHIS2): Migrax can't run
   * Flyway's Java classes, so the baseline is how a new database gets them. Without a dialect,
   * no baseline is written.
   *
   * @param dialect the database's dialect, or null to write no baseline
   * @param schema the schema read, or null for the connection's default
   * @param entities the project's entity model, or null to read the tables only
   * @since 0.20.1
   */
  public static Report flyway(Connection connection, Dialect dialect, Path folder,
                              String historyTable, String schema, SchemaModel entities)
      throws Exception {
    String table = historyTable == null || historyTable.isBlank()
        ? "flyway_schema_history" : historyTable;
    List<String[]> rows = readFlyway(connection, table);
    List<Path> files = MigrationLoader.sqlFiles(folder);
    List<Migration> toRecord = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    String baseline = null;
    int javaMigrations = 0;
    List<String> skipped = new ArrayList<>();
    for (String[] row : rows) {
      String version = row[0];
      String type = row[1] == null ? "" : row[1].toUpperCase(Locale.ROOT);
      String script = row[2];
      // 'flyway baseline' leaves a BASELINE row without a file. A baseline migration
      // (B1_20_0__all.sql, SQL_BASELINE) is a file Flyway ran, recorded below like the others.
      if ("BASELINE".equals(type)) {
        baseline = version;
        continue;
      }
      if (type.startsWith("JDBC") || type.startsWith("SPRING_JDBC")) {
        javaMigrations++;
        String simpleName = script.substring(script.lastIndexOf('.') + 1);
        toRecord.add(new Migration(simpleName, Migration.Kind.VERSIONED, null,
            "java:" + script, null));
        continue;
      }
      String fileName = script.substring(Math.max(script.lastIndexOf('/'), script.lastIndexOf('\\')) + 1);
      Path file = folder.resolve(fileName);
      if (!Files.isRegularFile(file)) {
        notes.add("Skipped " + script + ": the file is not in " + folder + ".");
        skipped.add(fileName);
        continue;
      }
      toRecord.add(Migration.load(file));
    }
    refuseFilesInSubfolders(folder, skipped);
    if (baseline != null) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        Matcher matcher = FLYWAY_VERSION.matcher(name);
        if (matcher.find() && compareVersions(matcher.group(1), baseline) <= 0) {
          toRecord.add(Migration.load(file));
        }
      }
      notes.add("Flyway baseline " + baseline + ": files up to that version are recorded as "
          + "applied.");
    }
    String newest = baseline;
    for (Migration migration : toRecord) {
      Matcher matcher = FLYWAY_VERSION.matcher(migration.version());
      if (matcher.find() && (newest == null || compareVersions(matcher.group(1), newest) > 0)) {
        newest = matcher.group(1);
      }
    }
    // Decided before anything is recorded, so a refusal leaves no half-done import.
    List<String> missing = List.of();
    Path baselineFile = null;
    if (dialect != null && newest != null) {
      List<Pattern> created = createdTables(files);
      missing = DatabaseSchemaReader.read(connection, schema).tables().stream()
          .map(SchemaModel.Table::name)
          .filter(name -> !name.equalsIgnoreCase(table) && created.stream()
              .noneMatch(p -> p.matcher(name.toLowerCase(Locale.ROOT)).matches()))
          .sorted().toList();
      if (!missing.isEmpty()) {
        baselineFile = folder.resolve("B" + newest.replace('.', '_') + "__migrax_baseline.sql");
        if (Files.exists(baselineFile)) {
          throw new IllegalStateException("Migration already exists: " + baselineFile);
        }
      }
    }
    int recorded = new MigrationRunner().markApplied(connection, dedupe(toRecord));
    if (baselineFile == null) {
      // Run again (after 'migrax migrate'): the baseline an earlier import wrote still gets its
      // history snapshot with the snapshot saved now.
      Path earlier = files.stream()
          .filter(file -> file.getFileName().toString().endsWith("__migrax_baseline.sql"))
          .reduce((a, b) -> b).orElse(null);
      return new Report(recorded, notes, earlier);
    }
    writeBaseline(connection, dialect, baselineFile, schema, entities, "Baseline written by "
        + "the Flyway import on " + LocalDate.now() + ": the Flyway SQL files don't create the "
        + "tables.");
    recorded += new MigrationRunner().markApplied(connection,
        List.of(Migration.load(baselineFile)));
    int shown = Math.min(missing.size(), 5);
    notes.add("The Flyway files don't create " + missing.size() + " of the database's tables ("
        + Log.terminalText(String.join(", ", missing.subList(0, shown)))
        + (missing.size() > shown ? ", ..." : "") + "), "
        + (javaMigrations > 0 ? "so Java migrations (" + javaMigrations + " in the history) "
            + "or Hibernate's ddl-auto made them; Migrax doesn't run Flyway's Java classes. "
            : "as when Hibernate's ddl-auto made them. ")
        + "Wrote " + baselineFile.getFileName() + " with the current schema: a new database "
        + "runs it instead of the files up to version " + newest + ".");
    List<String> other = otherContent(files, newest);
    if (!other.isEmpty()) {
      notes.add("The baseline has the tables and the sequences the entities use, not what these "
          + "files also add (rows, views, functions, triggers, types, extensions, other "
          + "sequences): " + Log.terminalText(String.join(", ", other))
          + ". Put what a new database needs in a migration ('migrax new <name>').");
    }
    return new Report(recorded, notes, baselineFile);
  }

  /**
   * Refuses the import, before anything is recorded, when the Flyway files it misses are in
   * subfolders of the migration folder: Flyway reads subfolders (DHIS2 keeps 2.31/, 2.32/ ...),
   * Migrax only the folder itself, where rollback/ holds the rollback scripts.
   */
  private static void refuseFilesInSubfolders(Path folder, List<String> skipped)
      throws IOException {
    if (skipped.isEmpty() || !Files.isDirectory(folder)) {
      return;
    }
    Set<String> names = new HashSet<>(skipped);
    Path rollbacks = folder.resolve("rollback");
    List<Path> misplaced;
    try (Stream<Path> paths = Files.walk(folder)) {
      misplaced = paths.filter(path -> Files.isRegularFile(path)
          && !path.getParent().equals(folder) && !path.startsWith(rollbacks)
          && names.contains(path.getFileName().toString())).toList();
    }
    int found = misplaced.size();
    TreeSet<String> subfolders = new TreeSet<>();
    misplaced.forEach(path -> subfolders.add(
        folder.relativize(path.getParent()).toString().replace('\\', '/')));
    if (found == 0) {
      return;
    }
    List<String> shown = subfolders.stream().limit(5).toList();
    throw new IllegalStateException(found + " of the Flyway files are in subfolders of "
        + folder + " (" + Log.terminalText(String.join(", ", shown))
        + (subfolders.size() > shown.size() ? ", ..." : "") + "). Migrax reads migrations "
        + "only from the folder itself: move the files into it (their versions keep them "
        + "apart) and run the import again. Nothing was recorded.");
  }

  /** A table name part: quoted, or plain with Flyway placeholders such as ${schema}. */
  private static final String NAME_PART =
      "(?:\"[^\"]+\"|`[^`]+`|\\[[^\\]]+\\]|(?:\\$\\{[^}]*\\}|[\\w$])+)";
  private static final String NAME = NAME_PART + "(?:\\s*\\.\\s*" + NAME_PART + ")*";
  /** Statements after which a table of that name exists: created, or renamed to it. */
  private static final List<Pattern> TABLE_MADE = List.of(
      Pattern.compile("(?i)\\bCREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:(?:GLOBAL|LOCAL)\\s+)?"
          + "(?:(?:TEMPORARY|TEMP|UNLOGGED|VIRTUAL|CACHED|MEMORY|TEXT)\\s+)?TABLE\\s+"
          + "(?:IF\\s+NOT\\s+EXISTS\\s+)?(" + NAME + ")"),
      Pattern.compile("(?i)\\bALTER\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?(?:ONLY\\s+)?" + NAME
          + "\\s+RENAME\\s+TO\\s+(" + NAME + ")"),
      Pattern.compile("(?i)\\bRENAME\\s+TABLE\\s+" + NAME + "\\s+TO\\s+(" + NAME + ")"),
      // Oracle: RENAME a TO b, at the start of a statement.
      Pattern.compile("(?i)(?:^|;)\\s*RENAME\\s+" + NAME + "\\s+TO\\s+(" + NAME + ")"),
      Pattern.compile("(?i)\\bsp_rename\\s+N?'[^']+'\\s*,\\s*N?'([^']+)'(?!\\s*,\\s*N?'COLUMN')"));
  private static final Pattern NAME_PARTS = Pattern.compile(NAME_PART);
  /** Content a schema baseline doesn't carry: rows, and objects that aren't tables. */
  private static final Pattern OTHER_CONTENT = Pattern.compile("(?i)\\bINSERT\\s+INTO\\b"
      + "|\\bCREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:(?:MATERIALIZED|TEMP|TEMPORARY)\\s+)?"
      + "(?:VIEW|FUNCTION|PROCEDURE|TRIGGER|TYPE|EXTENSION|SEQUENCE)\\b");

  /**
   * The tables the migration files create or rename to, as patterns for a lower-case bare name:
   * a placeholder in a name matches anything.
   */
  static List<Pattern> createdTables(List<Path> files) {
    List<Pattern> created = new ArrayList<>();
    for (Path file : files) {
      String text = read(file);
      for (Pattern made : TABLE_MADE) {
        Matcher matcher = made.matcher(text);
        while (matcher.find()) {
          created.add(namePattern(matcher.group(1)));
        }
      }
    }
    return created;
  }

  /** The versioned files up to {@code newest} that add rows or objects other than tables. */
  private static List<String> otherContent(List<Path> files, String newest) {
    List<String> found = new ArrayList<>();
    for (Path file : files) {
      String name = file.getFileName().toString();
      Matcher version = FLYWAY_VERSION.matcher(name);
      if (version.find() && compareVersions(version.group(1), newest) <= 0
          && OTHER_CONTENT.matcher(read(file)).find()) {
        found.add(name);
      }
    }
    return found;
  }

  /** A file's text; bytes that aren't UTF-8 are replaced, never refused. */
  private static String read(Path file) {
    try {
      return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    } catch (IOException e) {
      return "";
    }
  }

  /** A table name without schema, quotes or case, as a pattern; ${...} matches anything. */
  private static Pattern namePattern(String name) {
    String last = name;
    Matcher parts = NAME_PARTS.matcher(name);
    while (parts.find()) {
      last = parts.group();
    }
    String bare = last.replaceAll("^[\"`\\[]|[\"`\\]]$", "").toLowerCase(Locale.ROOT);
    List<String> pieces = new ArrayList<>();
    for (String piece : bare.split("\\$\\{[^}]*\\}", -1)) {
      pieces.add(Pattern.quote(piece));
    }
    return Pattern.compile(String.join(".*", pieces));
  }

  /**
   * The migration tool whose history table the database has: "flyway", "liquibase", or null.
   *
   * @since 0.20.1
   */
  public static String managedBy(Connection connection) {
    // From the table list: no query fails (and gets logged) on the usual database without one.
    if (listedName(connection, "flyway_schema_history") != null) {
      return "flyway";
    }
    return liquibaseHistory(connection, null) != null ? "liquibase" : null;
  }

  /**
   * Liquibase's history table as the database lists it: the one named (--table), else
   * DATABASECHANGELOG, else a table with its columns under another name (OpenMRS renames it
   * liquibasechangelog); null when there is none.
   */
  static String liquibaseHistory(Connection connection, String requested) {
    if (requested != null && !requested.isBlank()) {
      String listed = listedName(connection, requested.trim());
      return listed != null ? listed : requested.trim();
    }
    String listed = listedName(connection, "databasechangelog");
    if (listed != null) {
      return listed;
    }
    try {
      java.sql.DatabaseMetaData metadata = connection.getMetaData();
      java.util.Set<String> tables = new java.util.HashSet<>();
      try (ResultSet result = metadata.getTables(connection.getCatalog(), connection.getSchema(),
          null, new String[] {"TABLE"})) {
        while (result.next()) {
          tables.add(result.getString("TABLE_NAME"));
        }
      }
      // One call for the columns of every table, not one per table.
      Map<String, java.util.Set<String>> columns = new java.util.TreeMap<>();
      try (ResultSet result = metadata.getColumns(connection.getCatalog(),
          connection.getSchema(), null, null)) {
        while (result.next()) {
          String table = result.getString("TABLE_NAME");
          if (tables.contains(table)) {
            columns.computeIfAbsent(table, name -> new java.util.HashSet<>())
                .add(result.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
          }
        }
      }
      for (Map.Entry<String, java.util.Set<String>> table : columns.entrySet()) {
        if (DatabaseSchemaReader.isLiquibaseHistory(table.getValue())) {
          return table.getKey();
        }
      }
    } catch (SQLException | AbstractMethodError e) {
      // No table list: only the usual name counts.
    }
    return null;
  }

  /**
   * Adopts a database that no migration tool built (by hand, or by the application's own SQL
   * scripts): writes its current schema as a baseline migration, so new databases are made the
   * same way, and records it as applied here.
   *
   * @param dialect the database's dialect
   * @param baselineName the migration's file name, with or without {@code .sql}
   * @param schema the schema read, or null for the connection's default
   * @param entities the project's entity model, or null to read the tables only
   * @since 0.20.1
   */
  public static Report database(Connection connection, Dialect dialect, Path folder,
                                String baselineName, String schema, SchemaModel entities)
      throws Exception {
    Path file = baselineFile(folder, baselineName);
    SchemaModel current = writeBaseline(connection, dialect, file, schema, entities,
        "Baseline imported from the database on " + LocalDate.now() + ".");
    int recorded = new MigrationRunner().markApplied(connection, List.of(Migration.load(file)));
    List<String> notes = new ArrayList<>();
    notes.add("Wrote " + file.getFileName() + " with " + current.tables().size()
        + " table(s) from the current schema.");
    otherObjectsNote(connection, dialect, schema).ifPresent(notes::add);
    return new Report(recorded, notes, file);
  }

  /**
   * What the database has that the baseline doesn't carry (functions, triggers, views...): a
   * new database built from the baseline would quietly be without them (SORMAS's history
   * triggers).
   */
  private static java.util.Optional<String> otherObjectsNote(Connection connection,
                                                             Dialect dialect, String schema) {
    if (dialect == null) {
      return java.util.Optional.empty();
    }
    Map<String, List<String>> objects = dialect.schemaCatalog().otherObjects(connection, schema);
    return objects.isEmpty() ? java.util.Optional.empty()
        : java.util.Optional.of(describe(objects));
  }

  /**
   * The note for the database's other objects, by kind: at most three names of each kind, the
   * kinds joined with "and".
   */
  static String describe(Map<String, List<String>> objects) {
    List<String> parts = new ArrayList<>();
    objects.forEach((kind, names) -> {
      int shown = Math.min(names.size(), 3);
      parts.add(names.size() + " " + kind + (names.size() == 1 ? "" : "s") + " ("
          + Log.terminalText(String.join(", ", names.subList(0, shown)))
          + (names.size() > shown ? ", ..." : "") + ")");
    });
    String listed = parts.size() == 1 ? parts.get(0)
        : String.join(", ", parts.subList(0, parts.size() - 1)) + " and "
            + parts.get(parts.size() - 1);
    return "The database also has " + listed + ". The baseline has the tables and the functions "
        + "their defaults, generated columns and checks call: a new database built from it would "
        + "be without the others. Put what it needs in a migration of its own ('migrax new "
        + "<name>').";
  }

  /**
   * Adopts a Liquibase-managed database: writes a baseline migration with the current schema
   * (so new environments can be created from it) and records it as applied here.
   */
  public static Report liquibase(Connection connection, Dialect dialect, Path folder,
                                 String baselineName, String schema) throws Exception {
    return liquibase(connection, dialect, folder, baselineName, schema, null);
  }

  /**
   * Like {@link #liquibase(Connection, Dialect, Path, String, String)}, reading the database as
   * the first {@code generate} does: with the entities, the baseline also has the sequences
   * (and their sizes) that the entities use.
   *
   * @param entities the project's entity model, or null to read the tables only
   * @since 0.2.0
   */
  public static Report liquibase(Connection connection, Dialect dialect, Path folder,
                                 String baselineName, String schema, SchemaModel entities)
      throws Exception {
    return liquibase(connection, dialect, folder, baselineName, schema, entities,
        java.util.Set.of());
  }

  /**
   * Like {@link #liquibase(Connection, Dialect, Path, String, String, SchemaModel)}, also
   * naming the tables that the project's changelogs add rows to and that have rows here: the
   * baseline has no rows, so a new database needs them from a migration of its own.
   *
   * @param changelogTables tables the changelogs' {@code loadData} or {@code insert} changes
   *     fill, as written there
   * @since 0.20.1
   */
  public static Report liquibase(Connection connection, Dialect dialect, Path folder,
                                 String baselineName, String schema, SchemaModel entities,
                                 java.util.Set<String> changelogTables) throws Exception {
    return liquibase(connection, dialect, folder, baselineName, schema, entities,
        changelogTables, null);
  }

  /**
   * Like {@link #liquibase(Connection, Dialect, Path, String, String, SchemaModel,
   * java.util.Set)}, with Liquibase's history table named.
   *
   * @param historyTable Liquibase's history table, or null for DATABASECHANGELOG or a table
   *     with its columns
   * @since 0.20.1
   */
  public static Report liquibase(Connection connection, Dialect dialect, Path folder,
                                 String baselineName, String schema, SchemaModel entities,
                                 java.util.Set<String> changelogTables, String historyTable)
      throws Exception {
    String history = liquibaseHistory(connection, historyTable);
    int changeSets = history == null ? -1 : count(connection, history);
    if (changeSets < 0) {
      throw new IllegalStateException(historyTable != null && !historyTable.isBlank()
          ? "No table " + historyTable + " found. Check --table, and --schema when the "
              + "history is in another schema."
          : "No DATABASECHANGELOG table found; this database does not look like it is managed "
              + "by Liquibase. If Liquibase's tables have other names, name the history table "
              + "with --table.");
    }
    Path file = baselineFile(folder, baselineName);
    SchemaModel current = writeBaseline(connection, dialect, file, schema, entities,
        "Baseline imported from Liquibase on " + LocalDate.now() + " (" + changeSets
            + " change sets).");
    int recorded = new MigrationRunner().markApplied(connection, List.of(Migration.load(file)));
    List<String> notes = new ArrayList<>();
    if (!history.equalsIgnoreCase("databasechangelog")) {
      notes.add("Read Liquibase's history table " + history + ".");
    }
    notes.add("Wrote " + file.getFileName() + " with " + current.tables().size()
        + " table(s) from the current schema.");
    java.util.Set<String> named = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    named.addAll(filledTables(connection, history));
    named.addAll(changelogTables);
    List<String> filled = named.stream().filter(table -> hasRows(connection, table)).toList();
    if (!filled.isEmpty()) {
      int shown = Math.min(filled.size(), 10);
      notes.add("Liquibase also added rows to " + String.join(", ", filled.subList(0, shown))
          + (filled.size() > shown ? " and " + (filled.size() - shown) + " more" : "")
          + " (loadData or insert). The baseline has the schema only, so a new database starts"
          + " without them: put the rows it needs in a migration ('migrax new <name>').");
    }
    otherObjectsNote(connection, dialect, schema).ifPresent(notes::add);
    return new Report(recorded, notes, file);
  }

  /** The baseline migration's file: {@code name}, with {@code .sql} added when missing. */
  private static Path baselineFile(Path folder, String name) {
    return folder.resolve(name.endsWith(".sql") ? name : name + ".sql");
  }

  /**
   * Writes the database's current schema to {@code file} as one migration, read as it is: new
   * databases are made from it, with the same defaults, foreign key actions, types, index
   * definitions, checks and comments.
   *
   * @return the schema written
   */
  private static SchemaModel writeBaseline(Connection connection, Dialect dialect, Path file,
                                           String schema, SchemaModel entities, String origin)
      throws Exception {
    // Without entities (they couldn't be read), an empty model: the same reading, with the
    // standalone sequence defaults.
    SchemaModel current = org.migrax.diff.DatabaseBaseline.readAsIs(connection, schema,
        entities == null ? SchemaModel.empty() : entities);
    if (Files.exists(file)) {
      throw new IllegalStateException("Migration already exists: " + file);
    }
    StringBuilder sql = new StringBuilder()
        .append("-- ").append(origin).append("\n")
        .append("-- Existing databases record this migration as applied without running it;\n")
        .append("-- new databases create the schema from it. Review the types before use.\n\n");
    // The schema's own functions that generated columns, defaults and checks call: a new
    // database needs them before the tables.
    for (String function : dialect.schemaCatalog().functionDefinitions(connection, schema,
        current)) {
      sql.append(function).append(";\n\n");
    }
    for (var operation : dialect.prepare(new DiffEngine().diff(SchemaModel.empty(), current),
        SchemaModel.empty(), current)) {
      sql.append(dialect.render(operation)).append(";\n");
    }
    Files.createDirectories(file.getParent());
    Files.writeString(file, sql);
    return current;
  }

  private static List<Migration> dedupe(List<Migration> migrations) {
    List<Migration> unique = new ArrayList<>();
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (Migration migration : migrations) {
      if (seen.add(migration.version())) {
        unique.add(migration);
      }
    }
    return unique;
  }

  private static List<String[]> readFlyway(Connection connection, String table)
      throws SQLException {
    SQLException first = null;
    // Flyway quotes its table and column names, which matters on H2 and Oracle.
    String quotedColumns = "SELECT \"version\", \"type\", \"script\", \"success\" FROM \""
        + table + "\" ORDER BY \"installed_rank\"";
    String plainColumns = "SELECT version, type, script, success FROM " + table
        + " ORDER BY installed_rank";
    for (String query : List.of(plainColumns, quotedColumns)) {
      List<String[]> rows = new ArrayList<>();
      try (Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery(query)) {
        while (result.next()) {
          if (result.getBoolean(4)) {
            rows.add(new String[]{result.getString(1), result.getString(2), result.getString(3)});
          }
        }
        return rows;
      } catch (SQLException e) {
        if (first == null) {
          first = e;
        }
        if (!connection.getAutoCommit()) {
          connection.rollback();
        }
      }
    }
    throw new SQLException("Could not read Flyway's " + table + " table: "
        + (first == null ? "" : first.getMessage()), first);
  }

  /** loadData, loadUpdateData and insert changes as DATABASECHANGELOG describes them. */
  private static final java.util.regex.Pattern ROWS_ADDED = java.util.regex.Pattern.compile(
      "(?:loadData|loadUpdateData|insert)\\s+tableName=([A-Za-z0-9_$.]{1,128})");

  /**
   * The tables Liquibase put rows into, read from the change set descriptions; empty when the
   * table can't be read. Rows that a change set wrote in plain SQL are not described there.
   */
  static List<String> filledTables(Connection connection, String history) {
    String listed = listedName(connection, history);
    List<String> spellings = listed != null ? List.of(listed, "\"" + listed + "\"")
        : List.of(history, history.toUpperCase(Locale.ROOT), "\"" + history + "\"");
    for (String name : spellings) {
      java.util.Set<String> tables = new java.util.TreeSet<>();
      try (Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery("SELECT DESCRIPTION FROM " + name)) {
        while (result.next()) {
          String description = result.getString(1);
          if (description != null) {
            java.util.regex.Matcher matcher = ROWS_ADDED.matcher(description);
            while (matcher.find()) {
              tables.add(matcher.group(1));
            }
          }
        }
        return List.copyOf(tables);
      } catch (SQLException e) {
        // Try the next spelling.
      }
    }
    return List.of();
  }

  /**
   * Whether the table has a row; false when it can't be read. Fetches one row at most, so a
   * large table isn't counted.
   */
  private static boolean hasRows(Connection connection, String table) {
    // A name, with its schema or not: never "..." from a changelog's comment or example.
    if (!table.matches("[\\w$]{1,128}(?:\\.[\\w$]{1,128})?")) {
      return false;
    }
    String listed = listedName(connection, table);
    if (listed == null && !table.contains(".") && listsTables(connection)) {
      // Not in the schema (a later change set dropped it): a query would only fail, and the
      // MariaDB driver logs every failed one (OpenMRS's active_list_type).
      return false;
    }
    List<String> spellings = listed != null ? List.of(listed, "\"" + listed + "\"")
        : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT));
    for (String name : spellings) {
      try (Statement statement = connection.createStatement()) {
        statement.setMaxRows(1);
        try (ResultSet result = statement.executeQuery("SELECT 1 FROM " + name)) {
          return result.next();
        }
      } catch (SQLException e) {
        // Try the next spelling.
      }
    }
    return false;
  }

  private static int count(Connection connection, String table) {
    // The name the database lists: a failed query for another spelling made the MariaDB
    // driver log a warning of its own (table names are case-sensitive there).
    String listed = listedName(connection, table);
    List<String> spellings = listed != null ? List.of(listed, "\"" + listed + "\"")
        : List.of(table, table.toUpperCase(Locale.ROOT), "\"" + table + "\"");
    for (String name : spellings) {
      try (Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + name)) {
        return result.next() ? result.getInt(1) : 0;
      } catch (SQLException e) {
        // Try the next spelling.
      }
    }
    return -1;
  }

  /** Whether the database lists the tables of the connection's schema. */
  private static boolean listsTables(Connection connection) {
    try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(),
        connection.getSchema(), null, new String[] {"TABLE"})) {
      return tables.next();
    } catch (SQLException | AbstractMethodError e) {
      return false;
    }
  }

  /** The table's name as the database lists it in the connection's schema, or null. */
  private static String listedName(Connection connection, String table) {
    try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(),
        connection.getSchema(), null, new String[] {"TABLE"})) {
      String found = null;
      while (tables.next()) {
        String name = tables.getString("TABLE_NAME");
        if (table.equals(name)) {
          return name;
        }
        if (found == null && table.equalsIgnoreCase(name)) {
          found = name;
        }
      }
      return found;
    } catch (SQLException | AbstractMethodError e) {
      // Fall back to trying the usual spellings.
    }
    return null;
  }

  /** Compares Flyway versions such as 1.10 and 1.2 numerically, part by part. */
  static int compareVersions(String a, String b) {
    String[] left = a.split("[._]");
    String[] right = b.split("[._]");
    for (int i = 0; i < Math.max(left.length, right.length); i++) {
      long x = i < left.length ? Long.parseLong(left[i]) : 0;
      long y = i < right.length ? Long.parseLong(right[i]) : 0;
      if (x != y) {
        return Long.compare(x, y);
      }
    }
    return 0;
  }
}
