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

  private static SchemaModel table(String name, String... columns) {
    return new SchemaModel(List.of(new SchemaModel.Table(name, java.util.Arrays.stream(columns)
        .map(column -> new SchemaModel.Column(column, "varchar", true, null, null, null, null,
            false)).toList(), null, List.of(), List.of())));
  }

  @Test
  void stopsWhenTheColumnsAreThereUnderAnotherSpelling() {
    // DHIS2: hbm.xml names every table, so the tables match; Spring's names miss the columns.
    String[] spring = {"id", "last_updated", "created_by", "short_name", "value_type",
        "sort_order", "form_name", "public_access", "domain_type", "aggregation_type",
        "zero_is_significant", "field_mask"};
    String[] database = {"id", "lastupdated", "createdby", "shortname", "valuetype",
        "sortorder", "formname", "publicaccess", "domaintype", "aggregationtype",
        "zeroissignificant", "fieldmask"};
    UsageException error = assertThrows(UsageException.class, () -> NamingCheck.check(
        table("dataelement", spring), table("dataelement", database), NamingStrategy.SPRING));
    assertEquals(ErrorCode.NAMING_MISMATCH, error.code);
    assertTrue(error.getMessage().contains("entities: dataelement.last_updated, database: "
        + "dataelement.lastupdated"), error.getMessage());
    assertTrue(error.hint.contains("migrax.naming=jpa"), error.hint);
  }

  @Test
  void aFewNewColumnsAreNoNamingProblem() {
    assertDoesNotThrow(() -> NamingCheck.check(table("t", "id", "name", "new_one", "new_two"),
        table("t", "id", "name"), NamingStrategy.SPRING));
    // Fewer than 10 columns under another spelling: renames, not a naming.
    assertDoesNotThrow(() -> NamingCheck.check(table("t", "id", "last_updated"),
        table("t", "id", "lastupdated"), NamingStrategy.SPRING));
  }

  @Test
  void aDatabaseWithOtherTablesIsLeftAlone() {
    assertDoesNotThrow(() -> NamingCheck.check(tables("catalog", "product", "customer"),
        tables("legacy_orders", "PRODUCT"), NamingStrategy.SPRING));
    assertDoesNotThrow(() -> NamingCheck.check(tables("catalog"), tables(),
        NamingStrategy.SPRING));
  }
}
