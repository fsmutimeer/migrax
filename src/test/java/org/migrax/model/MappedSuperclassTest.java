package org.migrax.model;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.PostgresDialect;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The annotation reader on SORMAS's patterns: every entity extends a mapped superclass, and a
 * few are read from a query (@Subselect). Before, it found 3 tables of SORMAS's 94 entities.
 */
class MappedSuperclassTest {
  @Test
  void entitiesUnderAMappedSuperclassHaveTablesAndQueryViewsHaveNone() throws Exception {
    ClassLoader loader = getClass().getClassLoader();
    ClassLoader previous = Thread.currentThread().getContextClassLoader();
    Thread.currentThread().setContextClassLoader(loader);
    SchemaModel model;
    try {
      model = ModelExtractor.extract(loader, "org.migrax.mappedfixtures", NamingStrategy.JPA,
          new PostgresDialect(), Map.of(), ModelExtractor.Mode.ANNOTATIONS).model();
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
    assertEquals(List.of("Car", "Circle", "ClientActivity", "Party", "ProfileActivity", "Shape",
        "Square", "Vehicle", "Visit"),
        model.tables().stream().map(SchemaModel.Table::name).sorted().toList());

    SchemaModel.Table visit = model.table("Visit");
    // The mapped superclass's fields, and no key to the query view.
    assertNotNull(visit.column("uuid"), visit.toString());
    assertNotNull(visit.column("place"), visit.toString());
    assertEquals(List.of("id"), visit.primaryKey().columns());
    assertTrue(visit.foreignKeys().isEmpty(), visit.toString());

    SchemaModel.Table car = model.table("Car");
    assertNotNull(car.column("power"), car.toString());
    assertEquals(List.of("Vehicle"), car.foreignKeys().stream()
        .map(SchemaModel.ForeignKey::referencedTable).toList());

    // The mapped superclass's relationship: one key per entity, each with its own name.
    assertEquals(List.of("fk_client_activity_vehicle_id_vehicle"),
        model.table("ClientActivity").foreignKeys().stream()
            .map(SchemaModel.ForeignKey::name).toList());
    assertEquals(List.of("fk_profile_activity_vehicle_id_vehicle"),
        model.table("ProfileActivity").foreignKeys().stream()
            .map(SchemaModel.ForeignKey::name).toList());

    // Single table: Person's columns are in Party's table, which has the key once.
    assertEquals(List.of("fk_party_vehicle_id_vehicle"), model.table("Party").foreignKeys()
        .stream().map(SchemaModel.ForeignKey::name).toList());
    assertNotNull(model.table("Party").column("name"), model.table("Party").toString());
    // Table per class: each child's table has the key under its own name.
    assertEquals(List.of("fk_circle_vehicle_id_vehicle"), model.table("Circle").foreignKeys()
        .stream().map(SchemaModel.ForeignKey::name).toList());
    assertEquals(List.of("fk_square_vehicle_id_vehicle"), model.table("Square").foreignKeys()
        .stream().map(SchemaModel.ForeignKey::name).toList());
  }
}
