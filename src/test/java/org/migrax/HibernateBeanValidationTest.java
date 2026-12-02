package org.migrax;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entities read through Hibernate as Hibernate itself would create their tables. */
class HibernateBeanValidationTest {

  private static SchemaModel.Table read(Map<String, String> settings) throws Exception {
    return ModelExtractor.extract(Thread.currentThread().getContextClassLoader(),
        "org.migrax.hibernate.validated", NamingStrategy.SPRING, Dialects.byName("postgresql"),
        settings, ModelExtractor.Mode.HIBERNATE).model().table("account");
  }

  private static SchemaModel.Column column(SchemaModel.Table table, String name) {
    return table.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
  }

  @Test
  void notNullNotBlankAndNotEmptyMakeColumnsNotNull() throws Exception {
    SchemaModel.Table account = read(Map.of());

    assertFalse(column(account, "name").nullable(), "@NotBlank");
    assertFalse(column(account, "owner").nullable(), "@NotNull");
    assertFalse(column(account, "tags").nullable(), "@NotEmpty");
    assertTrue(column(account, "note").nullable());
  }

  @Test
  void validationModeNoneLeavesThemNullable() throws Exception {
    SchemaModel.Table account = read(Map.of("jakarta.persistence.validation.mode", "none"));

    assertTrue(column(account, "name").nullable());
    assertTrue(column(account, "owner").nullable());
  }
}
