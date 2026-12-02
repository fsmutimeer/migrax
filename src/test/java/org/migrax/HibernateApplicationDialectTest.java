package org.migrax;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The application's hibernate.dialect when it is for another database than the target. */
class HibernateApplicationDialectTest {

  private static String levelType(String target, Map<String, String> settings) throws Exception {
    SchemaModel.Table account = ModelExtractor.extract(
        Thread.currentThread().getContextClassLoader(), "org.migrax.hibernate.validated",
        NamingStrategy.SPRING, Dialects.byName(target), settings,
        ModelExtractor.Mode.HIBERNATE).model().table("account");
    return account.columns().stream().filter(c -> c.name().equals("level")).findFirst()
        .orElseThrow().sqlType().toLowerCase(Locale.ROOT);
  }

  @Test
  void anApplicationDialectForAnotherDatabaseDoesNotDecideTheTypes() throws Exception {
    // Found on Apache HertzBeat: the application names H2, the migrations are for PostgreSQL.
    assertEquals("smallint", levelType("postgresql",
        Map.of("hibernate.dialect", "org.hibernate.dialect.H2Dialect")));
    // Its own database's dialect stays in charge.
    assertEquals("tinyint", levelType("h2",
        Map.of("hibernate.dialect", "org.hibernate.dialect.H2Dialect")));
  }
}
