package org.migrax.cli;

import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Stops the first generate when the guessed naming gives the entities' tables other names than
 * the database has: the migration would build a second set of tables next to the real ones.
 * Found on Shopizer, which sets up Hibernate itself (names as written, {@code CATALOG}) inside a
 * Spring Boot application, for which Migrax guessed Spring's names ({@code catalog}).
 */
final class NamingCheck {
  private NamingCheck() {}

  /**
   * Throws when no entity table is in the database under its name, but most are under another
   * spelling (case, underscores).
   *
   * @param current the entities, aligned with the database as the diff sees them
   * @param database the database's schema, the first generate's baseline
   */
  static void check(SchemaModel current, SchemaModel database, NamingStrategy naming) {
    if (current.tables().isEmpty() || database.tables().isEmpty()) {
      return;
    }
    Set<String> names = new HashSet<>();
    Map<String, String> loose = new HashMap<>();
    for (SchemaModel.Table table : database.tables()) {
      names.add(table.name());
      loose.putIfAbsent(loose(table.name()), table.name());
    }
    int similar = 0;
    String entityExample = null;
    String databaseExample = null;
    for (SchemaModel.Table table : current.tables()) {
      if (names.contains(table.name())) {
        // A table matches: the tables' naming fits, the rest are new tables. The columns may
        // still differ: DHIS2's hbm.xml names every table, but not most columns.
        checkColumns(current, database, naming);
        return;
      }
      String match = loose.get(loose(table.name()));
      if (match != null) {
        similar++;
        if (entityExample == null) {
          entityExample = table.name();
          databaseExample = match;
        }
      }
    }
    if (similar * 5 < current.tables().size() * 4) {
      return;
    }
    String suggested = suggestion(databaseExample);
    throw new UsageException(ErrorCode.NAMING_MISMATCH, "The entities name their tables "
        + "differently from the database: " + similar + " of " + current.tables().size()
        + " are there under another spelling (entities: " + entityExample + ", database: "
        + databaseExample + "). With the guessed naming '" + naming.id() + "', the first "
        + "migration would create a second set of tables.",
        "Set migrax.naming=" + suggested + " (or pass --naming " + suggested + ") and run "
            + "again. jpa keeps Hibernate's names as written, as in an application that sets "
            + "up Hibernate itself; spring and jpa-snake write snake_case.");
  }

  /**
   * Throws when at least 10 entity columns of tables the database has are missing under their
   * name, and most of the missing ones are there under another spelling: the migration would
   * drop and re-add them (DHIS2 with Spring's names: 433 columns such as last_updated for
   * lastupdated).
   */
  private static void checkColumns(SchemaModel current, SchemaModel database,
                                   NamingStrategy naming) {
    Map<String, SchemaModel.Table> tables = new HashMap<>();
    database.tables().forEach(table -> tables.put(table.name(), table));
    int missing = 0;
    int similar = 0;
    String entityExample = null;
    String databaseExample = null;
    for (SchemaModel.Table table : current.tables()) {
      SchemaModel.Table existing = tables.get(table.name());
      if (existing == null) {
        continue;
      }
      Set<String> exact = new HashSet<>();
      Map<String, String> loose = new HashMap<>();
      for (SchemaModel.Column column : existing.columns()) {
        exact.add(column.name().toLowerCase(Locale.ROOT));
        loose.putIfAbsent(loose(column.name()), column.name());
      }
      for (SchemaModel.Column column : table.columns()) {
        if (exact.contains(column.name().toLowerCase(Locale.ROOT))) {
          continue;
        }
        missing++;
        String match = loose.get(loose(column.name()));
        if (match != null) {
          similar++;
          if (entityExample == null) {
            entityExample = table.name() + "." + column.name();
            databaseExample = table.name() + "." + match;
          }
        }
      }
    }
    if (similar < 10 || similar * 5 < missing * 4) {
      return;
    }
    // Underscores in the database's name that the entities lack: snake_case; else as written.
    String databaseColumn = databaseExample.substring(databaseExample.lastIndexOf('.') + 1);
    String entityColumn = entityExample.substring(entityExample.lastIndexOf('.') + 1);
    String suggested = databaseColumn.contains("_") && !entityColumn.contains("_")
        ? "spring" : "jpa";
    throw new UsageException(ErrorCode.NAMING_MISMATCH, "The entities name their columns "
        + "differently from the database: " + similar + " columns of existing tables are there "
        + "under another spelling (entities: " + entityExample + ", database: "
        + databaseExample + "). With the guessed naming '" + naming.id() + "', the first "
        + "migration would drop and re-add them.",
        "Set migrax.naming=" + suggested + " (or pass --naming " + suggested + ") and run "
            + "again. jpa keeps Hibernate's names as written, as in an application that sets "
            + "up Hibernate itself; spring and jpa-snake write snake_case.");
  }

  /** Lower case without underscores, so CATALOG_ENTRY, catalog_entry and catalogEntry meet. */
  private static String loose(String name) {
    return name.replace("_", "").replace("\"", "").toLowerCase(Locale.ROOT);
  }

  /** jpa for names as written (capitals, camelCase), else Spring's snake_case. */
  private static String suggestion(String databaseName) {
    return databaseName.equals(databaseName.toLowerCase(Locale.ROOT)) ? "spring" : "jpa";
  }
}
