package org.migrax.diff;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;
import org.migrax.model.SchemaModel;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The first generate against a database that Hibernate built. */
class BaselineTypesTest {

  private static SchemaModel table(String sqlType, String logicalType) {
    return new SchemaModel(List.of(new SchemaModel.Table("review", List.of(
        new SchemaModel.Column("id", "bigint", false, null, null, null, null, false),
        new SchemaModel.Column("rating", sqlType, true, null, null, null, null, false, false,
            null, logicalType)), new SchemaModel.PrimaryKey(List.of("id"), "review_pkey"),
        List.of(), List.of())));
  }

  @Test
  void doublePrecisionIsTheDatabasesDouble() {
    // Found on Shopizer: Hibernate 5.4's MySQL dialect writes "double precision", which MySQL
    // reports as double; the first generate wanted to alter every Double column.
    SchemaModel database = table("double", "double");
    SchemaModel entities = table("double precision", "double");
    SchemaModel aligned = DatabaseBaseline.align(entities, database, Dialects.byName("mysql"));
    assertEquals(List.of(), new DiffEngine().diff(database, aligned));
  }
}
