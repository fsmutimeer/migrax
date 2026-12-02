package org.migrax.orm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;

class HibernateMajorVersionTest {

  @Test
  void majorVersionOfHibernateVersionStrings() {
    assertEquals(4, HibernateSchemaReader.majorVersion("4.3.11.Final"));
    assertEquals(5, HibernateSchemaReader.majorVersion("5.6.15.Final"));
    assertEquals(7, HibernateSchemaReader.majorVersion("7.1.0.Final"));
    assertEquals(10, HibernateSchemaReader.majorVersion("10.0.0-SNAPSHOT"));
    assertEquals(0, HibernateSchemaReader.majorVersion("x"));
    assertEquals(0, HibernateSchemaReader.majorVersion(null));
  }

  /** @NotBlank and @NotEmpty make columns NOT NULL from Hibernate 6.5 on. */
  @Test
  void atLeastComparesMajorAndMinor() {
    assertFalse(HibernateSchemaReader.atLeast("6.4.10.Final", 6, 5));
    assertTrue(HibernateSchemaReader.atLeast("6.5.0.Final", 6, 5));
    assertTrue(HibernateSchemaReader.atLeast("7.0.0.Final", 6, 5));
    assertFalse(HibernateSchemaReader.atLeast("5.6.15.Final", 6, 5));
    assertFalse(HibernateSchemaReader.atLeast(null, 6, 5));
    assertFalse(HibernateSchemaReader.atLeast("x", 6, 5));
  }

  @Test
  void anApplicationDialectIsReplacedOnlyWhenItIsForAnotherDatabase() {
    for (int major : new int[] {5, 6, 7}) {
      // Another database: H2 for PostgreSQL, PostgreSQL for H2.
      assertTrue(HibernateSchemaReader.namesAnotherDatabase("org.hibernate.dialect.H2Dialect",
          Dialects.byName("postgresql"), major));
      assertTrue(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.PostgreSQLDialect", Dialects.byName("h2"), major));
      // The same database under another version, and compatible ones.
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.PostgreSQL95Dialect", Dialects.byName("postgresql"), major));
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.MySQL57InnoDBDialect", Dialects.byName("mysql"), major));
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.MySQLDialect", Dialects.byName("mariadb"), major));
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.PostgreSQLDialect", Dialects.byName("cockroachdb"), major));
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.Oracle12cDialect", Dialects.byName("oracle"), major));
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "org.hibernate.dialect.SQLServer2012Dialect", Dialects.byName("sqlserver"), major));
      // A project's own subclass is left to the project.
      assertFalse(HibernateSchemaReader.namesAnotherDatabase(
          "com.example.TenantAwareDialect", Dialects.byName("postgresql"), major));
    }
  }
}
