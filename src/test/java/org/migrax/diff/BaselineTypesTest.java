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

  // DHIS2's minmaxdataelement: DEFAULT nextval('hibernate_sequence'), while the entity takes its
  // ids from that sequence through its generator and names none on the column.
  @Test
  void keepsTheSequenceDefaultWhenTheEntityNamesNoSequence() {
    SchemaModel database = new SchemaModel(List.of(new SchemaModel.Table("minmax", List.of(
        new SchemaModel.Column("id", "bigint", false, null, null, null, null, false, true,
            "hibernate_sequence", "bigint")), null, List.of(), List.of())));
    SchemaModel entities = new SchemaModel(List.of(new SchemaModel.Table("minmax", List.of(
        new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)), null,
        List.of(), List.of())), List.of(new SchemaModel.Sequence("hibernate_sequence", 1L, 1L)));

    SchemaModel.Column id = DatabaseBaseline.withSequenceDefaults(database, entities)
        .table("minmax").column("id");
    assertEquals("hibernate_sequence", id.sequenceName());
    assertEquals(false, id.identity());
  }

  // DHIS2's trackedentitychangelog: DEFAULT nextval('trackedentitychangelog_sequence'), a
  // sequence no column owns, which DHIS2's own SQL inserts rely on.
  @Test
  void aStandaloneSequenceDefaultStaysADefaultAndItsSequenceIsCreated() {
    SchemaModel database = new SchemaModel(List.of(new SchemaModel.Table("changelog", List.of(
        new SchemaModel.Column("id", "bigint", false, null, null, null, null, false, true,
            "changelog_sequence", "bigint"),
        new SchemaModel.Column("audit_id", "integer", false, null, null, null, null, false, true,
            "changelog_audit_id_seq", "integer")), null, List.of(), List.of())));
    SchemaModel prepared = DatabaseBaseline.withStandaloneSequences(database, java.util.Map.of(
        "changelog_sequence", new SchemaModel.Sequence("changelog_sequence", 1L, 5L)));

    SchemaModel.Column id = prepared.table("changelog").column("id");
    assertEquals(false, id.identity());
    assertEquals("changelog_sequence", id.sequenceName());
    // A serial column's own sequence (not in the map): still an identity column.
    assertEquals(true, prepared.table("changelog").column("audit_id").identity());
    assertEquals(List.of(new SchemaModel.Sequence("changelog_sequence", 1L, 5L)),
        prepared.sequences());
    // Databases that can't tell are left as they were.
    assertEquals(database, DatabaseBaseline.withStandaloneSequences(database, null));
    // A sequence the model already has is not added twice.
    SchemaModel withSequence = new SchemaModel(database.tables(),
        List.of(new SchemaModel.Sequence("CHANGELOG_SEQUENCE", 1L, 5L)));
    assertEquals(1, DatabaseBaseline.withStandaloneSequences(withSequence, java.util.Map.of(
        "changelog_sequence", new SchemaModel.Sequence("changelog_sequence", 1L, 5L)))
        .sequences().size());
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
