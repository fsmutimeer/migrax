package org.migrax;

import org.migrax.diff.DiffEngine;
import org.migrax.model.SchemaModel;
import org.migrax.ops.AddColumn;
import org.migrax.ops.AddForeignKey;
import org.migrax.ops.DropColumn;
import org.migrax.ops.DropForeignKey;
import org.migrax.ops.AlterColumn;
import org.migrax.ops.RenameForeignKey;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiffEngineTest {
  @Test
  void detectsColumnAddAndTypeChange() {
    var old = new SchemaModel(List.of(new SchemaModel.Table(
        "users",
        List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)),
        null,
        List.of(),
        List.of())));
    var now = new SchemaModel(List.of(new SchemaModel.Table(
        "users",
        List.of(
            new SchemaModel.Column("id", "bigint", false, null, null, null, null, false),
            new SchemaModel.Column("name", "varchar(255)", true, 255, null, null, null, false)),
        null,
        List.of(),
        List.of())));

    var operations = new DiffEngine().diff(old, now);

    assertEquals(1, operations.size());
    assertInstanceOf(AddColumn.class, operations.get(0));
  }

  // Hibernate 5's PostgreSQL dialects name the standard types int4, int8, bool and float8; the
  // database reader says integer, bigint, boolean and double (DHIS2: 199 int4 columns changed).
  @Test
  void typeAliasesOfTheLogicalTypeAreNoChange() {
    var database = new SchemaModel(List.of(new SchemaModel.Table("t", List.of(
        new SchemaModel.Column("a", "integer", false, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("b", "bigint", false, null, null, null, null, false, false, null,
            "bigint"),
        new SchemaModel.Column("c", "boolean", true, null, null, null, null, false, false, null,
            "boolean"),
        new SchemaModel.Column("d", "double", true, null, null, null, null, false, false, null,
            "double"),
        new SchemaModel.Column("e", "integer", true, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("f", "integer", true, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("g", "double", true, null, null, null, null, false, false, null,
            "double")),
        null, List.of(), List.of())));
    var entities = new SchemaModel(List.of(new SchemaModel.Table("t", List.of(
        new SchemaModel.Column("a", "int4", false, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("b", "int8", false, null, null, null, null, false, false, null,
            "bigint"),
        new SchemaModel.Column("c", "bool", true, null, null, null, null, false, false, null,
            "boolean"),
        new SchemaModel.Column("d", "float8", true, null, null, null, null, false, false, null,
            "double"),
        new SchemaModel.Column("e", "int2", true, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("f", "INT", true, null, null, null, null, false, false, null,
            "integer"),
        new SchemaModel.Column("g", "double  precision", true, null, null, null, null, false,
            false, null, "double")),
        null, List.of(), List.of())));

    var operations = new DiffEngine().diff(database, entities);

    // int2 is smallint, narrower than the logical integer: still a change.
    assertEquals(1, operations.size());
    assertEquals("e", ((AlterColumn) operations.get(0)).after().name());
  }

  // Databases that commit each DDL statement keep the old column when an add or alter fails.
  @Test
  void dropsColumnsAfterAddingAndChangingTheOthers() {
    var id = new SchemaModel.Column("id", "bigint", false, null, null, null, null, false);
    var full = new SchemaModel.Column("full_name", "varchar(200)", false, 200, null, null, null,
        false);
    var firstNullable = new SchemaModel.Column("first_name", "varchar(100)", true, 100, null,
        null, null, false);
    var first = new SchemaModel.Column("first_name", "varchar(100)", false, 100, null, null,
        null, false);
    var last = new SchemaModel.Column("last_name", "varchar(100)", false, 100, null, null, null,
        false);
    var old = new SchemaModel(List.of(new SchemaModel.Table("customer",
        List.of(id, full, firstNullable), null, List.of(), List.of())));
    var now = new SchemaModel(List.of(new SchemaModel.Table("customer",
        List.of(id, first, last), null, List.of(), List.of())));

    var operations = new DiffEngine().diff(old, now);

    assertEquals(List.of(AlterColumn.class, AddColumn.class, DropColumn.class),
        operations.stream().map(Object::getClass).toList());
  }

  // Unquoted names fold, so ADD COLUMN email fails while Email still exists.
  @Test
  void dropsAColumnFirstWhenOnlyTheLetterCaseOfItsNameChanges() {
    var operations = new DiffEngine().diff(
        oneColumn(new SchemaModel.Column("Email", "varchar", true, 100, null, null, null, false)),
        oneColumn(new SchemaModel.Column("email", "varchar", true, 100, null, null, null, false)));

    assertEquals(List.of(DropColumn.class, AddColumn.class),
        operations.stream().map(Object::getClass).toList());
  }

  // SQL Server, Oracle and Derby allow one identity column per table.
  @Test
  void dropsAnIdentityColumnFirstWhenAnotherOneReplacesIt() {
    var operations = new DiffEngine().diff(
        oneColumn(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false,
            true, null, "bigint")),
        oneColumn(new SchemaModel.Column("customer_id", "bigint", false, null, null, null, null,
            false, true, null, "bigint")));

    assertEquals(List.of(DropColumn.class, AddColumn.class),
        operations.stream().map(Object::getClass).toList());
  }

  private static SchemaModel oneColumn(SchemaModel.Column column) {
    return new SchemaModel(List.of(new SchemaModel.Table("customer", List.of(column), null,
        List.of(), List.of())));
  }

  @Test
  void detectsDefaultChangesButIgnoresWhitespace() {
    var before = column("varchar", "varchar", 255, "'legacy default'");
    var after = column("varchar", "varchar", 255, "'new default'");
    var operations = diffColumn(before, after);
    assertEquals(1, operations.size());
    assertTrue(((org.migrax.ops.AlterColumn) operations.get(0)).defaultChanged());

    assertTrue(diffColumn(before, column("varchar", "varchar", 255, " 'legacy default' "))
        .isEmpty());
  }

  @Test
  void detectsSemanticColumnTypeChanges() {
    var before = column("varchar", "varchar", 255, null);
    var after = column("integer", "integer", null, null);

    var operations = diffColumn(before, after);

    assertEquals(1, operations.size());
    assertInstanceOf(AlterColumn.class, operations.get(0));
  }

  @Test
  void detectsChangesToExplicitSqlColumnTypes() {
    var before = column("json", "jsonb", null, null);
    var after = column("json", "json", null, null);

    var operations = diffColumn(before, after);

    assertEquals(1, operations.size());
    assertInstanceOf(AlterColumn.class, operations.get(0));
  }

  private static SchemaModel.Column column(
      String logicalType, String sqlType, Integer length, String defaultValue) {
    return new SchemaModel.Column(
        "value", sqlType, true, length, null, null, defaultValue,
        false, false, null, logicalType);
  }

  private static List<org.migrax.ops.Operation> diffColumn(
      SchemaModel.Column before, SchemaModel.Column after) {
    var oldSchema = new SchemaModel(List.of(new SchemaModel.Table(
        "records", List.of(before), null, List.of(), List.of())));
    var newSchema = new SchemaModel(List.of(new SchemaModel.Table(
        "records", List.of(after), null, List.of(), List.of())));
    return new DiffEngine().diff(oldSchema, newSchema);
  }

  @Test
  void replacesChangedForeignKeyBeforeDroppingItsOldColumn() {
    var oldKey = new SchemaModel.ForeignKey(
        "fk_order_customer", List.of("customer_id"), "customers", List.of("id"));
    var changedKey = new SchemaModel.ForeignKey(
        "fk_order_customer", List.of("customer_ref"), "accounts", List.of("id"));
    var old = new SchemaModel(List.of(
        new SchemaModel.Table(
            "orders",
            List.of(new SchemaModel.Column("customer_id", "bigint", false, null, null, null, null, false)),
            null,
            List.of(),
            List.of(oldKey)),
        new SchemaModel.Table(
            "customers",
            List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)),
            null,
            List.of(),
            List.of())));
    var now = new SchemaModel(List.of(
        new SchemaModel.Table(
            "orders",
            List.of(new SchemaModel.Column("customer_ref", "bigint", false, null, null, null, null, false)),
            null,
            List.of(),
            List.of(changedKey)),
        new SchemaModel.Table(
            "accounts",
            List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)),
            null,
            List.of(),
            List.of())));

    var operations = new DiffEngine().diff(old, now);

    int dropForeignKey = indexOf(operations, DropForeignKey.class);
    int dropColumn = indexOf(operations, DropColumn.class);
    assertTrue(dropForeignKey < dropColumn);
    assertInstanceOf(AddForeignKey.class, operations.get(operations.size() - 1));
  }

  @Test
  void foreignKeyThatOnlyGetsANewNameIsNotDestructive() {
    var operations = new DiffEngine().diff(
        ordersWith(new SchemaModel.ForeignKey(
            "fk_orders_customer_id", List.of("customer_id"), "customers", List.of("id"))),
        ordersWith(new SchemaModel.ForeignKey(
            "fk_purchase_orders_customer_id", List.of("customer_id"), "customers",
            List.of("id"))));

    assertEquals(1, operations.size());
    var rename = (RenameForeignKey) operations.get(0);
    assertEquals("fk_orders_customer_id", rename.from());
    assertEquals("fk_purchase_orders_customer_id", rename.key().name());
    assertFalse(rename.destructive());
  }

  @Test
  void aUniqueKeyIsAddedBeforeTheForeignKeyThatReferencesIt() {
    var code = new SchemaModel.Column("code", "varchar", false, 10, null, null, null, false);
    var ref = new SchemaModel.Column("ref", "varchar", true, 10, null, null, null, false);
    // "a" sorts before "b", so a's key would otherwise come before b's unique constraint.
    var a = new SchemaModel.Table("a", List.of(ref), null, List.of(),
        List.of(new SchemaModel.ForeignKey("fk_a_ref", List.of("ref"), "b", List.of("code"))));
    var b = new SchemaModel.Table("b", List.of(code), null, List.of(new SchemaModel.Index(
        "b_code_key", List.of("code"), true, null,
        new SchemaModel.IndexDetails(null, List.of(), List.of(), false, true))), List.of());

    var operations = new DiffEngine().diff(SchemaModel.empty(),
        new SchemaModel(List.of(a, b)));

    assertTrue(indexOf(operations, org.migrax.ops.AddIndex.class)
        < indexOf(operations, AddForeignKey.class), operations.toString());
  }

  @Test
  void aUniqueConstraintIsDroppedAsAConstraint() {
    var id = new SchemaModel.Column("id", "bigint", false, null, null, null, null, false);
    var constraint = new SchemaModel.Index("uq_code", List.of("id"), true, null,
        new SchemaModel.IndexDetails(null, List.of(), List.of(), false, true));
    var before = new SchemaModel(List.of(new SchemaModel.Table("t", List.of(id), null,
        List.of(constraint), List.of())));
    var without = new SchemaModel(List.of(new SchemaModel.Table("t", List.of(id), null,
        List.of(), List.of())));
    var plain = new SchemaModel(List.of(new SchemaModel.Table("t", List.of(id), null,
        List.of(new SchemaModel.Index("uq_code", List.of("id"), true)), List.of())));

    var dropped = new DiffEngine().diff(before, without);
    assertEquals(List.of(new org.migrax.ops.DropIndex("t", "uq_code", true)), dropped);
    var changed = new DiffEngine().diff(before, plain);
    assertEquals(new org.migrax.ops.DropIndex("t", "uq_code", true), changed.get(0));
    assertInstanceOf(org.migrax.ops.AddIndex.class, changed.get(1));
  }

  @Test
  void aForeignKeyWhoseActionChangesIsMadeAgainNotRenamed() {
    var plain = new SchemaModel.ForeignKey(
        "fk_orders_customer_id", List.of("customer_id"), "customers", List.of("id"));
    var cascading = new SchemaModel.ForeignKey("fk_orders_customer_id", List.of("customer_id"),
        "customers", List.of("id"), "CASCADE", null);

    var sameName = new DiffEngine().diff(ordersWith(plain), ordersWith(cascading));
    assertEquals(List.of(DropForeignKey.class, AddForeignKey.class),
        sameName.stream().map(Object::getClass).toList());
    assertEquals(cascading, ((AddForeignKey) sameName.get(1)).fk());

    var newName = new DiffEngine().diff(ordersWith(plain),
        ordersWith(cascading.withName("fk_purchase_orders_customer_id")));
    assertFalse(newName.stream().anyMatch(RenameForeignKey.class::isInstance), newName.toString());
  }

  @Test
  void foreignKeyWithANewNameAndANewTargetStaysDestructive() {
    var operations = new DiffEngine().diff(
        ordersWith(new SchemaModel.ForeignKey(
            "fk_orders_customer_id", List.of("customer_id"), "customers", List.of("id"))),
        ordersWith(new SchemaModel.ForeignKey(
            "fk_purchase_orders_customer_id", List.of("customer_id"), "customers",
            List.of("code"))));

    assertTrue(operations.get(indexOf(operations, DropForeignKey.class)).destructive());
    assertEquals(-1, indexOf(operations, RenameForeignKey.class));
  }

  @Test
  void foreignKeyThatIsRemovedStaysDestructive() {
    var operations = new DiffEngine().diff(
        ordersWith(new SchemaModel.ForeignKey(
            "fk_orders_customer_id", List.of("customer_id"), "customers", List.of("id"))),
        ordersWith());

    assertEquals(1, operations.size());
    assertTrue(operations.get(0).destructive());
  }

  @Test
  void aKeyNameThatStillBelongsToAnotherKeyIsNoRename() {
    // fk_y moves from column code_id to customer_id, and fk_x (customer_id) goes: renaming
    // fk_x to fk_y would clash with the old fk_y, so this is a drop and a changed key.
    var codeId = new SchemaModel.Column("code_id", "bigint", false, null, null, null, null,
        false);
    var before = new SchemaModel(List.of(new SchemaModel.Table("purchase_orders",
        List.of(codeId), null, List.of(), List.of(
            new SchemaModel.ForeignKey("fk_x", List.of("customer_id"), "customers",
                List.of("id")),
            new SchemaModel.ForeignKey("fk_y", List.of("code_id"), "customers",
                List.of("id"))))));
    var after = new SchemaModel(List.of(new SchemaModel.Table("purchase_orders",
        List.of(codeId), null, List.of(), List.of(
            new SchemaModel.ForeignKey("fk_y", List.of("customer_id"), "customers",
                List.of("id"))))));

    var operations = new DiffEngine().diff(before, after);

    assertEquals(-1, indexOf(operations, RenameForeignKey.class));
    assertInstanceOf(AddForeignKey.class, operations.get(operations.size() - 1));
  }

  @Test
  void aKeyWhoseColumnChangesTooIsDroppedFirst() {
    // Most databases refuse to change a column a key uses: drop the key, change, add it back.
    var before = ordersWith(new SchemaModel.ForeignKey(
        "fk_orders_customer_id", List.of("customer_id"), "customers", List.of("id")));
    var wider = new SchemaModel.Column("customer_id", "numeric(20)", false, null, 20, 0, null,
        false);
    var after = new SchemaModel(List.of(before.table("customers"),
        new SchemaModel.Table("purchase_orders", List.of(wider), null, List.of(),
            List.of(new SchemaModel.ForeignKey("fk_purchase_orders_customer_id",
                List.of("customer_id"), "customers", List.of("id"))))));

    var operations = new DiffEngine().diff(before, after);

    assertEquals(-1, indexOf(operations, RenameForeignKey.class));
    assertEquals(0, indexOf(operations, DropForeignKey.class));
    assertInstanceOf(AddForeignKey.class, operations.get(operations.size() - 1));
  }

  @Test
  void renamesThatHandANameOnAreDropsAndAdds() {
    // a's key goes z -> x while b's key goes x -> y: run table by table, the first rename
    // would find x still taken.
    var before = new SchemaModel(List.of(customers(), keyed("a", "z"), keyed("b", "x")));
    var after = new SchemaModel(List.of(customers(), keyed("a", "x"), keyed("b", "y")));

    var operations = new DiffEngine().diff(before, after);

    assertEquals(-1, indexOf(operations, RenameForeignKey.class));
    assertEquals(2, operations.stream().filter(DropForeignKey.class::isInstance).count());
  }

  private static SchemaModel.Table customers() {
    return new SchemaModel.Table("customers",
        List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false)),
        null, List.of(), List.of());
  }

  private static SchemaModel.Table keyed(String table, String key) {
    return new SchemaModel.Table(table,
        List.of(new SchemaModel.Column("customer_id", "bigint", false, null, null, null, null,
            false)),
        null, List.of(), List.of(new SchemaModel.ForeignKey(key, List.of("customer_id"),
            "customers", List.of("id"))));
  }

  /** customers(id, code) and purchase_orders(customer_id) with the given foreign keys. */
  private static SchemaModel ordersWith(SchemaModel.ForeignKey... keys) {
    var id = new SchemaModel.Column("id", "bigint", false, null, null, null, null, false);
    var code = new SchemaModel.Column("code", "bigint", false, null, null, null, null, false);
    var customerId = new SchemaModel.Column("customer_id", "bigint", false, null, null, null,
        null, false);
    return new SchemaModel(List.of(
        new SchemaModel.Table("customers", List.of(id, code), null, List.of(), List.of()),
        new SchemaModel.Table("purchase_orders", List.of(customerId), null, List.of(),
            List.of(keys))));
  }

  private static int indexOf(List<?> operations, Class<?> operationType) {
    for (int i = 0; i < operations.size(); i++) {
      if (operationType.isInstance(operations.get(i))) {
        return i;
      }
    }
    return -1;
  }
}
