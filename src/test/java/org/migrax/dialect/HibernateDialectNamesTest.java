package org.migrax.dialect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HibernateDialectNamesTest {

  @Test
  void aDialectClassNamesItsDatabaseWithoutVersionOrEngine() {
    assertEquals("postgresql",
        HibernateDialectNames.key("org.hibernate.dialect.PostgreSQL95Dialect"));
    assertEquals("postgresql",
        HibernateDialectNames.key("org.hibernate.dialect.PostgreSQLDialect"));
    assertEquals("mysql", HibernateDialectNames.key("org.hibernate.dialect.MySQL57InnoDBDialect"));
    assertEquals("derby", HibernateDialectNames.key("org.hibernate.dialect.DerbyTenSevenDialect"));
    assertEquals("oracle", HibernateDialectNames.key("org.hibernate.dialect.Oracle12cDialect"));
    assertEquals("sqlserver",
        HibernateDialectNames.key("org.hibernate.dialect.SQLServer2012Dialect"));
    assertEquals("h2", HibernateDialectNames.key("org.hibernate.dialect.H2Dialect"));
    assertEquals("h2",
        HibernateDialectNames.key("org.eclipse.persistence.platform.database.H2Platform"));
  }

  @Test
  void eachDatabaseUsesItsOwnAndItsFamilysHibernateDialects() {
    for (int major : new int[] {5, 6, 7}) {
      assertTrue(Dialects.byName("postgresql")
          .usesHibernateDialect("org.hibernate.dialect.PostgreSQL95Dialect", major));
      assertTrue(Dialects.byName("cockroachdb")
          .usesHibernateDialect("org.hibernate.dialect.PostgreSQLDialect", major));
      assertTrue(Dialects.byName("yugabytedb")
          .usesHibernateDialect("org.hibernate.dialect.PostgreSQLDialect", major));
      assertTrue(Dialects.byName("mariadb")
          .usesHibernateDialect("org.hibernate.dialect.MySQL8Dialect", major));
      assertTrue(Dialects.byName("mysql")
          .usesHibernateDialect("org.hibernate.dialect.MariaDBDialect", major));
      assertFalse(Dialects.byName("postgresql")
          .usesHibernateDialect("org.hibernate.dialect.H2Dialect", major));
      assertFalse(Dialects.byName("h2")
          .usesHibernateDialect("org.hibernate.dialect.MySQLDialect", major));
    }
  }
}
