package org.migrax.importer;

import org.migrax.dialect.Dialect;
import org.migrax.diff.DiffEngine;
import org.migrax.model.SchemaModel;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationLoader;
import org.migrax.runner.MigrationRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adopts databases managed by Flyway or Liquibase, so a team can switch to Migrax with one
 * command and without re-running anything.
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
   * Records every migration Flyway applied successfully as applied in Migrax's history. Flyway's
   * {@code V1__init.sql}, {@code B5__all.sql} and {@code R__views.sql} files keep working
   * unchanged: Migrax orders them by version and re-runs repeatable files when they change.
   */
  public static Report flyway(Connection connection, Path folder, String historyTable)
      throws Exception {
    String table = historyTable == null || historyTable.isBlank()
        ? "flyway_schema_history" : historyTable;
    List<String[]> rows = readFlyway(connection, table);
    List<Path> files = MigrationLoader.sqlFiles(folder);
    List<Migration> toRecord = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    String baseline = null;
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
        String simpleName = script.substring(script.lastIndexOf('.') + 1);
        toRecord.add(new Migration(simpleName, Migration.Kind.VERSIONED, null,
            "java:" + script, null));
        continue;
      }
      String fileName = script.substring(Math.max(script.lastIndexOf('/'), script.lastIndexOf('\\')) + 1);
      Path file = folder.resolve(fileName);
      if (!Files.isRegularFile(file)) {
        notes.add("Skipped " + script + ": the file is not in " + folder + ".");
        continue;
      }
      toRecord.add(Migration.load(file));
    }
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
    int recorded = new MigrationRunner().markApplied(connection, dedupe(toRecord));
    return new Report(recorded, notes, null);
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
    int changeSets = count(connection, "databasechangelog");
    if (changeSets < 0) {
      throw new IllegalStateException("No DATABASECHANGELOG table found; this database does "
          + "not look like it is managed by Liquibase.");
    }
    // As it is: new databases are made from this baseline, with the same defaults, foreign key
    // actions, types and index definitions.
    SchemaModel current = entities == null ? DatabaseSchemaReader.readAsIs(connection, schema)
        : org.migrax.diff.DatabaseBaseline.readAsIs(connection, schema, entities);
    Path file = folder.resolve(baselineName.endsWith(".sql") ? baselineName : baselineName + ".sql");
    if (Files.exists(file)) {
      throw new IllegalStateException("Migration already exists: " + file);
    }
    StringBuilder sql = new StringBuilder()
        .append("-- Baseline imported from Liquibase on ").append(LocalDate.now())
        .append(" (").append(changeSets).append(" change sets).\n")
        .append("-- Existing databases record this migration as applied without running it;\n")
        .append("-- new databases create the schema from it. Review the types before use.\n\n");
    for (var operation : dialect.prepare(new DiffEngine().diff(SchemaModel.empty(), current),
        SchemaModel.empty(), current)) {
      sql.append(dialect.render(operation)).append(";\n");
    }
    Files.createDirectories(folder);
    Files.writeString(file, sql);
    int recorded = new MigrationRunner().markApplied(connection, List.of(Migration.load(file)));
    List<String> notes = new ArrayList<>();
    notes.add("Wrote " + file.getFileName() + " with " + current.tables().size()
        + " table(s) from the current schema.");
    java.util.Set<String> named = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    named.addAll(filledTables(connection));
    named.addAll(changelogTables);
    List<String> filled = named.stream().filter(table -> hasRows(connection, table)).toList();
    if (!filled.isEmpty()) {
      int shown = Math.min(filled.size(), 10);
      notes.add("Liquibase also added rows to " + String.join(", ", filled.subList(0, shown))
          + (filled.size() > shown ? " and " + (filled.size() - shown) + " more" : "")
          + " (loadData or insert). The baseline has the schema only, so a new database starts"
          + " without them: put the rows it needs in a migration ('migrax new <name>').");
    }
    return new Report(recorded, notes, file);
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
  static List<String> filledTables(Connection connection) {
    String listed = listedName(connection, "databasechangelog");
    List<String> spellings = listed != null ? List.of(listed, "\"" + listed + "\"")
        : List.of("databasechangelog", "DATABASECHANGELOG", "\"databasechangelog\"");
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
    if (!table.matches("[\\w$.]{1,128}")) {
      return false;
    }
    String listed = listedName(connection, table);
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
