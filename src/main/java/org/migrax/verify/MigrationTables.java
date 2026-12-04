package org.migrax.verify;

import org.migrax.runner.Migration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tables the migrations create themselves, such as a table a library needs that no entity maps
 * (Spring Integration's INT_LOCK in Apereo CAS, written by hand in a migration). They are not in
 * the snapshot, which follows the entities, yet they are no drift: a migration made them.
 *
 * @since 0.21.0
 */
public final class MigrationTables {
  private static final String NAME = "((?:[`\"\\[]?[\\w$]+[`\"\\]]?\\.)?[`\"\\[]?[\\w$]+[`\"\\]]?)";
  private static final Pattern STATEMENT = Pattern.compile("(?i)\\b(create)\\s+(?:(?:global|local)"
      + "\\s+)?(?:(?:temporary|temp)\\s+)?table\\s+(?:if\\s+not\\s+exists\\s+)?" + NAME
      + "|\\b(drop)\\s+table\\s+(?:if\\s+exists\\s+)?" + NAME);

  private MigrationTables() {}

  /**
   * The tables the SQL migrations create and don't drop again, in the order given, lower case
   * and without schema or quotes.
   */
  public static Set<String> created(Collection<Migration> migrations) {
    Set<String> tables = new LinkedHashSet<>();
    for (Migration migration : migrations) {
      if (migration.sql() == null) {
        continue;
      }
      Matcher matcher = STATEMENT.matcher(withoutComments(migration.sql()));
      while (matcher.find()) {
        if (matcher.group(1) != null) {
          tables.add(plain(matcher.group(2)));
        } else {
          tables.remove(plain(matcher.group(4)));
        }
      }
    }
    return tables;
  }

  /** The differences without the extra tables that migrations created. */
  public static List<SchemaComparator.Difference> without(
      List<SchemaComparator.Difference> differences, Set<String> created) {
    if (created.isEmpty()) {
      return differences;
    }
    List<SchemaComparator.Difference> kept = new ArrayList<>();
    for (SchemaComparator.Difference difference : differences) {
      if (!difference.kind().equals("extra_table")
          || !created.contains(plain(difference.object()))) {
        kept.add(difference);
      }
    }
    return kept;
  }

  /** {@code schema."Name"} as {@code name}. */
  static String plain(String name) {
    String last = name.substring(name.lastIndexOf('.') + 1);
    return last.replaceAll("[`\"\\[\\]]", "").toLowerCase(Locale.ROOT);
  }

  private static String withoutComments(String sql) {
    return sql.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", " ");
  }
}
