package org.migrax.model;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.H2Dialect;
import org.migrax.dialect.PostgresDialect;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The application's own Hibernate dialect, set in its code: DHIS2 always runs its
 * DhisPostgresDialect, which writes jsonb where Hibernate's PostgreSQL dialect writes json.
 */
class ProjectDialectTest {
  private final ClassLoader loader = getClass().getClassLoader();

  @Test
  void takesTheOnlyDialectOfTheDatabaseInTheEntityPackages() {
    Map<String, String> settings = ModelExtractor.withProjectDialect(loader,
        "org.migrax.dialectfixtures.one", new H2Dialect(), "6.6.13.Final", Map.of("x", "y"));
    assertEquals(Map.of("x", "y", "hibernate.dialect",
        "org.migrax.dialectfixtures.one.ShopH2Dialect"), settings);
  }

  @Test
  void leavesTheSettingsAloneWhenItCantTellOrNeedNot() {
    Map<String, String> settings = Map.of();
    // Two candidates: no guess.
    assertSame(settings, ModelExtractor.withProjectDialect(loader,
        "org.migrax.dialectfixtures.two", new H2Dialect(), "6.6.13.Final", settings));
    // None for this database.
    assertSame(settings, ModelExtractor.withProjectDialect(loader,
        "org.migrax.dialectfixtures.one", new PostgresDialect(), "6.6.13.Final", settings));
    // The application names one.
    Map<String, String> named = Map.of("hibernate.dialect", "org.hibernate.dialect.H2Dialect");
    assertSame(named, ModelExtractor.withProjectDialect(loader,
        "org.migrax.dialectfixtures.one", new H2Dialect(), "6.6.13.Final", named));
  }
}
