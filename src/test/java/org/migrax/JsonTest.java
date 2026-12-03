package org.migrax;

import org.migrax.model.SchemaModel;
import org.migrax.util.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTest {
  @Test
  void knownDifferencesRoundTrip() {
    SchemaModel model = new SchemaModel(List.of(new SchemaModel.Table("t",
        List.of(new SchemaModel.Column("id", "integer", false, null, null, null, null,
            false)), null, List.of(), List.of())), List.of());
    List<List<String>> known = List.of(List.of("extra_table", "jobs", "table \"is\" extra"),
        List.of("nullability", "t.id", "expected nullable"));
    String json = Json.write(model, "postgresql", null, null, known);
    assertEquals(known, Json.knownDifferences(json));
    assertEquals(model, Json.parse(json));
    assertEquals(List.of(), Json.knownDifferences(Json.write(model, "postgresql")));
  }

  // DHIS2's organisationunit.path: GENERATED ALWAYS AS (ou_path_join(patharray)) STORED.
  @Test
  void generatedColumnsRoundTrip() {
    var path = new SchemaModel.Column("path", "varchar", false, null, null, null, null, false,
        false, null, "varchar", null, new SchemaModel.Generated("ou_path_join(patharray)", true));
    var plain = new SchemaModel.Column("name", "varchar", true, null, null, null, null, false);
    var schema = new SchemaModel(List.of(new SchemaModel.Table("organisationunit",
        List.of(path, plain), null, List.of(), List.of())));

    String json = Json.write(schema);
    assertEquals(1, json.split("\"generated\"", -1).length - 1, json);
    SchemaModel restored = Json.parse(json);
    assertEquals(path, restored.table("organisationunit").column("path"));
    assertEquals(null, restored.table("organisationunit").column("name").generated());

  }

  @Test
  void roundTripsPrimaryKeyConstraintName() {
    var schema = new SchemaModel(List.of(new SchemaModel.Table(
        "users",
        List.of(),
        new SchemaModel.PrimaryKey(List.of("id"), "users_custom_pk"),
        List.of(),
        List.of())));

    SchemaModel restored = Json.parse(Json.write(schema));

    assertEquals("users_custom_pk", restored.table("users").primaryKey().constraintName());
  }

  @Test
  void roundTripsIndexExpressionsAndConditionsAndLeavesPlainIndexesAsBefore() {
    var partial = new SchemaModel.Index("idx_named",
        List.of("id", "(lower(name))"), true, "name <> 'it''s'");
    var plain = new SchemaModel.Index("idx_plain", List.of("id"), false);
    var schema = new SchemaModel(List.of(new SchemaModel.Table(
        "users", List.of(), null, List.of(partial, plain), List.of())));

    String json = Json.write(schema);

    assertEquals(List.of(partial, plain), Json.parse(json).table("users").indexes());
    org.junit.jupiter.api.Assertions.assertTrue(
        json.contains("{\"name\":\"idx_plain\",\"columns\":[\"id\"],\"unique\":false}"), json);
  }

  @Test
  void roundTripsIndexDetailsAndForeignKeyActionsAndLeavesPlainOnesAsBefore() {
    var detailed = new SchemaModel.Index("idx_tags", List.of("tags", "born"), true, null,
        new SchemaModel.IndexDetails("gin", List.of("", "DESC"), List.of("note"), true, true));
    var cascading = new SchemaModel.ForeignKey("fk_a", List.of("p"), "parent", List.of("id"),
        "CASCADE", "SET NULL");
    var plainKey = new SchemaModel.ForeignKey("fk_b", List.of("q"), "parent", List.of("id"));
    var schema = new SchemaModel(List.of(new SchemaModel.Table(
        "child", List.of(), null, List.of(detailed), List.of(cascading, plainKey))));

    String json = Json.write(schema);

    var table = Json.parse(json).table("child");
    assertEquals(List.of(detailed), table.indexes());
    assertEquals(List.of(cascading, plainKey), table.foreignKeys());
    org.junit.jupiter.api.Assertions.assertTrue(json.contains("{\"name\":\"fk_b\",\"columns\":"
        + "[\"q\"],\"referencedTable\":\"parent\",\"referencedColumns\":[\"id\"]}"), json);
  }

  @Test
  void readsSnapshotsWithoutPrimaryKeyConstraintName() {
    String oldSnapshot = """
        {"tables":[{"name":"users","columns":[],"primaryKey":{"columns":["id"]},
        "indexes":[],"foreignKeys":[]}],"sequences":[]}
        """;

    SchemaModel restored = Json.parse(oldSnapshot);

    assertEquals(List.of("id"), restored.table("users").primaryKey().columns());
    assertNull(restored.table("users").primaryKey().constraintName());
  }

  @Test
  void throwsDescriptiveErrorOnMalformedOrTruncatedJson() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Json.parse(""));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Json.parse("{\"tables\":"));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Json.parse("{\"tables\": [}"));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Json.parse("{\"tables\": [{\"name\": \"unclosed"));
  }

  @Test
  void escapesCarriageReturnAndTabInSnapshotStrings() {
    var schema = new SchemaModel(List.of(new SchemaModel.Table(
        "special_table",
        List.of(new SchemaModel.Column(
            "col", "varchar", true, null, null, null, "'val\rwith\ttab'", false, false, null, "varchar")),
        null,
        List.of(),
        List.of())));

    String json = Json.write(schema);
    org.junit.jupiter.api.Assertions.assertTrue(json.contains("\\r"));
    org.junit.jupiter.api.Assertions.assertTrue(json.contains("\\t"));

    SchemaModel restored = Json.parse(json);
    assertEquals("'val\rwith\ttab'", restored.table("special_table").columns().get(0).defaultValue());
  }

  @Test
  void recordsTheServerVersionOnlyWhenKnown() throws Exception {
    java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("migrax-json");
    try {
      java.nio.file.Path oracle = dir.resolve("oracle.json");
      org.migrax.diff.SnapshotStore.save(oracle, SchemaModel.empty(), "oracle", null, "23.26");
      assertEquals("23.26", org.migrax.diff.SnapshotStore.server(oracle));
      assertEquals("oracle", org.migrax.diff.SnapshotStore.dialect(oracle));
      // Without a version the snapshot is written exactly as before.
      assertEquals(Json.write(SchemaModel.empty(), "postgresql", "spring"),
          Json.write(SchemaModel.empty(), "postgresql", "spring", null));
      java.nio.file.Path postgres = dir.resolve("postgres.json");
      org.migrax.diff.SnapshotStore.save(postgres, SchemaModel.empty(), "postgresql", null, null);
      assertNull(org.migrax.diff.SnapshotStore.server(postgres));
    } finally {
      try (var files = java.nio.file.Files.walk(dir)) {
        files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
