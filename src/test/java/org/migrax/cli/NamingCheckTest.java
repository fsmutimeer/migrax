package org.migrax.cli;

import org.junit.jupiter.api.Test;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The first generate against a database whose table names the guessed naming misses. */
class NamingCheckTest {

  private static SchemaModel tables(String... names) {
    return new SchemaModel(java.util.Arrays.stream(names).map(name -> new SchemaModel.Table(
        name, List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null,
            false)), null, List.of(), List.of())).toList());
  }

  @Test
  void stopsWhenEveryTableIsThereUnderAnotherSpelling() {
    // Shopizer: Spring's names for an application whose Hibernate keeps them as written.
    UsageException error = assertThrows(UsageException.class, () -> NamingCheck.check(
        tables("catalog", "catalog_entry", "product"),
        tables("CATALOG", "CATALOG_ENTRY", "PRODUCT", "SM_SEQUENCER"), NamingStrategy.SPRING));
    assertEquals(ErrorCode.NAMING_MISMATCH, error.code);
    assertTrue(error.getMessage().contains("entities: catalog, database: CATALOG"),
        error.getMessage());
    assertTrue(error.hint.contains("migrax.naming=jpa"), error.hint);
  }

  @Test
  void suggestsSnakeCaseForASnakeCaseDatabase() {
    UsageException error = assertThrows(UsageException.class, () -> NamingCheck.check(
        tables("orderLine", "customerAccount"), tables("order_line", "customer_account"),
        NamingStrategy.JPA));
    assertTrue(error.hint.contains("migrax.naming=spring"), error.hint);
  }

  @Test
  void oneMatchingTableIsEnough() {
    assertDoesNotThrow(() -> NamingCheck.check(tables("catalog", "catalog_entry", "product"),
        tables("catalog", "CATALOG_ENTRY", "PRODUCT"), NamingStrategy.SPRING));
  }

  @Test
  void aDatabaseWithOtherTablesIsLeftAlone() {
    assertDoesNotThrow(() -> NamingCheck.check(tables("catalog", "product", "customer"),
        tables("legacy_orders", "PRODUCT"), NamingStrategy.SPRING));
    assertDoesNotThrow(() -> NamingCheck.check(tables("catalog"), tables(),
        NamingStrategy.SPRING));
  }
}
