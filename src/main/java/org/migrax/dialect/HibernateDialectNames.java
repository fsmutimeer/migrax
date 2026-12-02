package org.migrax.dialect;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/** The database a Hibernate dialect class is for, from its name. */
final class HibernateDialectNames {

  private HibernateDialectNames() {}

  /**
   * The database a dialect class name stands for: {@code PostgreSQL95Dialect},
   * {@code PostgreSQLDialect} and {@code PostgreSQLPlatform} all give {@code postgresql}.
   */
  static String key(String className) {
    // MySQL57InnoDBDialect and DerbyTenSevenDialect name a storage engine or a release in
    // words, where other dialects use digits; both still mean MySQL and Derby.
    String name = className.substring(className.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
        .replaceAll("dialect$|platform$", "").replace("innodb", "").replace("tenseven", "");
    String stem = name.replaceAll("\\d+[a-z]?$", "");
    return stem.length() < 3 ? name : stem;
  }

  /** Whether the class is for the same database as one of {@code classes}. */
  static boolean matches(String className, Collection<String> classes) {
    String key = key(className);
    return classes.stream().map(HibernateDialectNames::key).anyMatch(key::equals);
  }

  /** Whether the class is for one of the databases named by {@code keys}. */
  static boolean named(String className, Set<String> keys) {
    return keys.contains(key(className));
  }
}
