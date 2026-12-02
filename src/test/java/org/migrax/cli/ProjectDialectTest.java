package org.migrax.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;

/** Which dialect a URL whose driver reaches several databases stands for. */
class ProjectDialectTest {

  private static String chosen(String fromUrl, String recorded) {
    return Project.recordedOrUrl(Dialects.byName(fromUrl), Dialects.byName(recorded)).id();
  }

  @Test
  void theRecordedDialectWinsWithinTheUrlsFamilyEitherWay() {
    // hawkBit: the MariaDB driver against MySQL 8; the snapshot recorded the server's.
    assertEquals("mysql", chosen("mariadb", "mysql"));
    assertEquals("mariadb", chosen("mysql", "mariadb"));
    assertEquals("tidb", chosen("mysql", "tidb"));
    assertEquals("cockroachdb", chosen("postgresql", "cockroachdb"));
    // Another family: the URL decides.
    assertEquals("postgresql", chosen("postgresql", "mysql"));
  }
}
