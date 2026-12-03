package org.migrax.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class ExcludeTablesTest {
  private static SchemaModel.Table table(String name, SchemaModel.ForeignKey... keys) {
    return new SchemaModel.Table(name, List.of(
        new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)),
        new SchemaModel.PrimaryKey(List.of("id")), List.of(), List.of(keys));
  }

  // DHIS2's SingleEvent.hbm.xml names both keys of singleevent_notes fk_singleevent_notes_eventid.
  @Test
  void aSecondForeignKeyWithTheSameNameGetsItsOwnName() {
    SchemaModel.ForeignKey toNote = new SchemaModel.ForeignKey("fk_singleevent_notes_eventid",
        List.of("noteid"), "note", List.of("noteid"), null, null);
    SchemaModel.ForeignKey toEvent = new SchemaModel.ForeignKey("fk_singleevent_notes_eventid",
        List.of("eventid"), "singleevent", List.of("eventid"), null, null);
    ModelExtractor.Result result = new ModelExtractor.Result(new SchemaModel(List.of(
        table("singleevent_notes", toNote, toEvent))), "test", Map.of());

    List<SchemaModel.ForeignKey> keys = ModelExtractor.uniqueForeignKeyNames(result).model()
        .table("singleevent_notes").foreignKeys();
    // The key on eventid keeps the name that spells out its column; the other gets its own.
    assertEquals(List.of("fk_singleevent_notes_noteid", "fk_singleevent_notes_eventid"),
        keys.stream().map(SchemaModel.ForeignKey::name).toList());
    assertEquals(List.of("eventid"), keys.get(1).columns());

    ModelExtractor.Result distinct = new ModelExtractor.Result(new SchemaModel(List.of(
        table("t", toNote))), "test", Map.of());
    assertSame(distinct, ModelExtractor.uniqueForeignKeyNames(distinct));
  }

  @Test
  void leavesOutTheTablesAndTheKeysThatPointAtThem() {
    SchemaModel.ForeignKey toFake = new SchemaModel.ForeignKey("fk_run_fake", List.of("fake_id"),
        "fake_for_static_compilation", List.of("id"), null, null);
    SchemaModel.ForeignKey toTarget = new SchemaModel.ForeignKey("fk_run_target",
        List.of("target_id"), "sp_target", List.of("id"), null, null);
    ModelExtractor.Result result = new ModelExtractor.Result(new SchemaModel(List.of(
        table("Fake_For_Static_Compilation"), table("sp_target"),
        table("sp_run", toFake, toTarget))), "test",
        Map.of("fake_for_static_compilation", "Fake", "sp_target", "Target"));

    ModelExtractor.Result kept =
        ModelExtractor.excludeTables(result, " FAKE_for_static_compilation , other ");
    assertEquals(List.of("sp_target", "sp_run"),
        kept.model().tables().stream().map(SchemaModel.Table::name).toList());
    assertEquals(List.of(toTarget), kept.model().table("sp_run").foreignKeys());
    assertEquals(Map.of("sp_target", "Target"), kept.entities());
    assertEquals("test", kept.source());

    // Without the setting the result is returned as it is.
    assertSame(result, ModelExtractor.excludeTables(result, null));
    assertSame(result, ModelExtractor.excludeTables(result, "  "));
  }
}
