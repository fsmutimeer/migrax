package org.migrax.cli;

import org.junit.jupiter.api.Test;
import org.migrax.diff.Renames;
import org.migrax.model.SchemaModel;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The helpers that carry index names over between two models keep a partial index's condition,
 * and never give a partial index the name of a plain one on the same columns (or the reverse).
 */
class PartialIndexNamesTest {
  private static final SchemaModel.Column EMAIL =
      new SchemaModel.Column("email", "varchar", true, 100, null, null, null, false);

  private static SchemaModel users(SchemaModel.Index... indexes) {
    return new SchemaModel(List.of(new SchemaModel.Table("users", List.of(EMAIL), null,
        List.of(indexes), List.of())));
  }

  private static SchemaModel.Index only(SchemaModel model) {
    return model.table("users").indexes().get(0);
  }

  @Test
  void constraintNamesComeOnlyFromAnIndexWithTheSameCondition() {
    var partial = new SchemaModel.Index("idx_new", List.of("email"), false, "email IS NOT NULL");
    var plainOld = new SchemaModel.Index("idx_old", List.of("email"), false);
    var partialOld = new SchemaModel.Index("idx_old_partial", List.of("email"), false,
        "email IS NOT NULL");

    assertEquals(partial, only(users(partial).withConstraintNamesFrom(users(plainOld))));
    assertEquals(partial.withName("idx_old_partial"),
        only(users(partial).withConstraintNamesFrom(users(partialOld))));
  }

  @Test
  void schemaFileNamesComeOnlyFromAnIndexWithTheSameCondition() {
    // ix_users_email is the name Migrax gives an unnamed index of a schema file.
    var partial = new SchemaModel.Index("ix_users_email", List.of("email"), false,
        "email IS NOT NULL");
    var plainOld = new SchemaModel.Index("idx_old", List.of("email"), false);
    var partialOld = new SchemaModel.Index("idx_old", List.of("email"), false,
        "email IS NOT NULL");

    assertEquals(partial, only(SchemaFile.withNamesFrom(users(partial), users(plainOld))));
    assertEquals(partial.withName("idx_old"),
        only(SchemaFile.withNamesFrom(users(partial), users(partialOld))));
  }

  @Test
  void includedColumnsAreRenamedAndDetailsDecideWhichNameIsTaken() {
    var covering = new SchemaModel.Index("idx_email", List.of("email"), false, null,
        new SchemaModel.IndexDetails(null, List.of("DESC"), List.of("email"), false));
    var renamed = Renames.applyColumns(users(covering),
        List.of(new Renames.ColumnRename("users", "email", "mail")));
    assertEquals(List.of("mail"), only(renamed).details().include());

    var plainOld = new SchemaModel.Index("idx_old", List.of("email"), false);
    var sameOld = covering.withName("idx_old_same");
    assertEquals(covering, only(users(covering).withConstraintNamesFrom(users(plainOld))));
    assertEquals(covering.withName("idx_old_same"),
        only(users(covering).withConstraintNamesFrom(users(sameOld))));
  }

  /** Only plain column entries are renamed; expressions and the condition stay as written. */
  @Test
  void aRenamedColumnKeepsTheConditionAndTheExpressions() {
    var index = new SchemaModel.Index("idx_email", List.of("email", "(lower(email))"), false,
        "email IS NOT NULL");

    var renamed = Renames.applyColumns(users(index),
        List.of(new Renames.ColumnRename("users", "email", "mail")));

    assertEquals(new SchemaModel.Index("idx_email", List.of("mail", "(lower(email))"), false,
        "email IS NOT NULL"), only(renamed));
  }
}
