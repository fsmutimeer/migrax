package org.migrax.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.model.SchemaModel;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The snapshot an import saves: the entities, as far as the database already has them. */
class AdoptedSnapshotTest {
  private static final Dialect POSTGRES = Dialects.byName("postgresql");

  private static SchemaModel.Column column(String name, boolean nullable, Integer length) {
    return new SchemaModel.Column(name, "varchar", nullable, length, null, null, null, false);
  }

  private static SchemaModel.Table table(String name, List<SchemaModel.Column> columns,
                                         SchemaModel.PrimaryKey key,
                                         List<SchemaModel.Index> indexes,
                                         List<SchemaModel.ForeignKey> foreignKeys) {
    return new SchemaModel.Table(name, columns, key, indexes, foreignKeys);
  }

  /** What the next generate writes after the import: operation name to count. */
  private static Map<String, Long> next(SchemaModel adopted, SchemaModel entities) {
    return new DiffEngine().diff(adopted, DatabaseBaseline.align(entities, adopted, POSTGRES))
        .stream().collect(Collectors.groupingBy(o -> o.getClass().getSimpleName(),
            Collectors.counting()));
  }

  @Test
  void onlyWhatTheDatabaseLacksIsLeftForGenerate() {
    SchemaModel entities = new SchemaModel(List.of(
        table("orders",
            List.of(column("id", false, 36), column("note", true, 255),
                column("customer_id", true, 36), column("added", true, 50)),
            new SchemaModel.PrimaryKey(List.of("note", "id"), "orders_pkey"),
            List.of(new SchemaModel.Index("idx_orders_note", List.of("note"), false),
                new SchemaModel.Index("idx_orders_added", List.of("added"), false),
                new SchemaModel.Index("idx_orders_lower", List.of("(lower(note))"), true),
                new SchemaModel.Index("uk_orders_note", List.of("note"), true)),
            List.of(new SchemaModel.ForeignKey("fk_orders_customer", List.of("customer_id"),
                    "customers", List.of("id")),
                new SchemaModel.ForeignKey("fk_orders_added", List.of("added"), "customers",
                    List.of("id")))),
        table("customers", List.of(column("id", false, 36)), null, List.of(), List.of())),
        List.of(new SchemaModel.Sequence("orders_seq", 1L, 50L),
            new SchemaModel.Sequence("customers_seq", 1L, 50L)));
    // The database: stricter and narrower columns, the key in another order, a hand-written
    // index, a legacy column and table, but no customers table, no added column, no index on
    // note and only one of the sequences.
    SchemaModel database = new SchemaModel(List.of(
        table("ORDERS",
            List.of(column("ID", false, 36), column("NOTE", false, 100),
                column("CUSTOMER_ID", false, 36), column("LEGACY", true, 10)),
            new SchemaModel.PrimaryKey(List.of("ID", "NOTE"), "orders_pkey"),
            List.of(new SchemaModel.Index("idx_hand", List.of("LEGACY"), false)), List.of()),
        table("jobs", List.of(column("id", false, null)), null, List.of(), List.of())),
        List.of(new SchemaModel.Sequence("ORDERS_SEQ", 1L, 50L)));

    SchemaModel adopted = DatabaseBaseline.adopted(database, entities, POSTGRES);

    assertEquals(List.of("orders"), adopted.tables().stream().map(SchemaModel.Table::name)
        .toList());
    SchemaModel.Table orders = adopted.tables().get(0);
    assertEquals(List.of("id", "note", "customer_id"), orders.columns().stream()
        .map(SchemaModel.Column::name).toList());
    assertTrue(orders.column("note").nullable(), "the entity's version is kept");
    assertEquals(List.of("note", "id"), orders.primaryKey().columns());
    assertEquals(List.of("idx_orders_lower", "uk_orders_note"), orders.indexes().stream()
        .map(SchemaModel.Index::name).toList());
    assertEquals(List.of(), orders.foreignKeys(), "both keys point at what the database lacks");
    assertEquals(List.of("orders_seq"), adopted.sequences().stream()
        .map(SchemaModel.Sequence::name).toList());

    assertEquals(Map.of("CreateTable", 1L, "AddColumn", 1L, "AddIndex", 2L,
        "AddForeignKey", 2L, "CreateSequence", 1L), next(adopted, entities));
  }

  @Test
  void aKeyOnAColumnTheDatabaseLacksIsChangedOnlyWhenTheDatabaseKeyCanBeKept() {
    SchemaModel entities = new SchemaModel(List.of(table("items",
        List.of(column("id", false, 36), column("region", false, 10)),
        new SchemaModel.PrimaryKey(List.of("id", "region"), "items_pkey"), List.of(),
        List.of())), List.of());
    SchemaModel withId = new SchemaModel(List.of(table("items",
        List.of(column("id", false, 36)), new SchemaModel.PrimaryKey(List.of("id"),
            "items_pkey"), List.of(), List.of())), List.of());
    // The database key uses a column the snapshot has: generate adds region to the key.
    SchemaModel adopted = DatabaseBaseline.adopted(withId, entities, POSTGRES);
    assertEquals(List.of("id"), adopted.tables().get(0).primaryKey().columns());
    assertEquals(Map.of("AddColumn", 1L, "DropPrimaryKey", 1L, "AddPrimaryKey", 1L),
        next(adopted, entities));

    // The database key is on a column no entity maps: it stays, only the column is added.
    SchemaModel legacy = new SchemaModel(List.of(table("items",
        List.of(column("id", false, 36), column("legacy_id", false, 36)),
        new SchemaModel.PrimaryKey(List.of("legacy_id"), "items_pkey"), List.of(),
        List.of())), List.of());
    adopted = DatabaseBaseline.adopted(legacy, entities, POSTGRES);
    assertEquals(List.of("id", "region"), adopted.tables().get(0).primaryKey().columns());
    assertEquals(Map.of("AddColumn", 1L), next(adopted, entities));
  }

  @Test
  void aForeignKeyToAColumnTheDatabaseLacksIsGenerated() {
    SchemaModel entities = new SchemaModel(List.of(
        table("lines", List.of(column("id", false, 36), column("order_code", true, 20)), null,
            List.of(), List.of(new SchemaModel.ForeignKey("fk_lines_order",
                List.of("order_code"), "orders", List.of("code")))),
        table("orders", List.of(column("id", false, 36), column("code", false, 20)), null,
            List.of(new SchemaModel.Index("uk_orders_code", List.of("code"), true)),
            List.of())), List.of());
    SchemaModel database = new SchemaModel(List.of(
        table("lines", List.of(column("id", false, 36), column("order_code", true, 20)), null,
            List.of(), List.of()),
        table("orders", List.of(column("id", false, 36)), null, List.of(), List.of())),
        List.of());
    SchemaModel adopted = DatabaseBaseline.adopted(database, entities, POSTGRES);
    assertEquals(List.of(), adopted.table("lines").foreignKeys());
    assertEquals(Map.of("AddColumn", 1L, "AddIndex", 1L, "AddForeignKey", 1L),
        next(adopted, entities));
  }

  @Test
  void knownDifferencesStayWhenTheSnapshotIsSavedAgain(@TempDir Path dir) throws Exception {
    SchemaModel model = new SchemaModel(List.of(table("t", List.of(column("id", false, 36)),
        null, List.of(), List.of())), List.of());
    List<List<String>> known = List.of(List.of("extra_table", "jobs", "table is extra"));
    Path file = dir.resolve("snapshot.json");
    SnapshotStore.save(file, model, "postgresql", null, null, known);
    SnapshotStore.save(file, SchemaModel.empty(), "postgresql", "default", "17");
    assertEquals(known, SnapshotStore.knownDifferences(file));
    assertEquals(SchemaModel.empty(), SnapshotStore.load(file));
    assertEquals(List.of(), SnapshotStore.knownDifferences(dir.resolve("missing.json")));
    java.nio.file.Files.writeString(file, "<<<<<<< HEAD\n");
    assertEquals(List.of(), SnapshotStore.knownDifferences(file), "a broken file has none");
  }
}
