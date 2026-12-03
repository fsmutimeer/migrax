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
        return; // One table matches: the naming fits, the rest are new tables.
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

  /** Lower case without underscores, so CATALOG_ENTRY, catalog_entry and catalogEntry meet. */
  private static String loose(String name) {
    return name.replace("_", "").replace("\"", "").toLowerCase(Locale.ROOT);
  }

  /** jpa for names as written (capitals, camelCase), else Spring's snake_case. */
  private static String suggestion(String databaseName) {
    return databaseName.equals(databaseName.toLowerCase(Locale.ROOT)) ? "spring" : "jpa";
  }
}
