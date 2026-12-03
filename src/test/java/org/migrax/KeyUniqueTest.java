package org.migrax;

import org.junit.jupiter.api.Test;
import org.migrax.diff.DiffEngine;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A unique constraint on the column that is the whole primary key (found on Shopizer). */
class KeyUniqueTest {

  private static SchemaModel read(ModelExtractor.Mode mode) throws Exception {
    return ModelExtractor.extract(Thread.currentThread().getContextClassLoader(),
        "org.migrax.hibernate.keyunique", NamingStrategy.SPRING, Dialects.byName("mysql"),
        Map.of(), mode).model();
  }

  @Test
  void theKeyColumnIsNotMadeUniqueAgain() throws Exception {
    for (ModelExtractor.Mode mode : List.of(ModelExtractor.Mode.HIBERNATE,
        ModelExtractor.Mode.ANNOTATIONS)) {
      SchemaModel.Table product = read(mode).table("product");
      assertFalse(product.column("product_id").unique(), mode.toString());
      assertTrue(product.column("sku").unique(), mode + ": other unique columns stay");
      assertTrue(product.indexes().stream().noneMatch(index -> index.unique()
          && index.columns().equals(List.of("product_id"))), mode + " " + product.indexes());
    }
  }

  @Test
  void anOlderSnapshotThatMarksTheKeyUniqueGivesNoChange() throws Exception {
    SchemaModel entities = read(ModelExtractor.Mode.HIBERNATE);
    SchemaModel.Table product = entities.table("product");
    List<SchemaModel.Column> columns = product.columns().stream()
        .map(c -> !c.name().equals("product_id") ? c : new SchemaModel.Column(c.name(),
            c.sqlType(), c.nullable(), c.length(), c.precision(), c.scale(), c.defaultValue(),
            true, c.identity(), c.sequenceName(), c.logicalType(), c.comment()))
        .toList();
    SchemaModel snapshot = new SchemaModel(List.of(new SchemaModel.Table(product.name(),
        columns, product.primaryKey(), product.indexes(), product.foreignKeys(),
        product.checks(), product.comment())), entities.sequences());
    assertEquals(List.of(), new DiffEngine().diff(snapshot, entities));
    assertEquals(List.of(), new DiffEngine().diff(entities, snapshot));
  }
}
