package org.migrax.verify;

import org.junit.jupiter.api.Test;
import org.migrax.runner.Migration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tables migrations create, which drift leaves out. */
class MigrationTablesTest {

  @Test
  void readsCreatedTablesAndForgetsDroppedOnes() {
    Set<String> created = MigrationTables.created(List.of(
        Migration.ofSql("0001_init.sql", """
            CREATE TABLE IF NOT EXISTS public."Int_Lock" (lock_key char(36));
            create temporary table scratch (id int);
            -- CREATE TABLE commented_out (id int);
            /* CREATE TABLE also_commented (id int); */
            CREATE TABLE `audit` (id int);
            """),
        Migration.ofSql("0002_drop.sql", "DROP TABLE IF EXISTS scratch;\n")));
    assertEquals(Set.of("int_lock", "audit"), created);
  }

  @Test
  void leavesOutOnlyExtraTablesTheMigrationsCreated() {
    List<SchemaComparator.Difference> differences = List.of(
        new SchemaComparator.Difference("extra_table", "INT_LOCK", "extra"),
        new SchemaComparator.Difference("extra_table", "made_by_hand", "extra"),
        new SchemaComparator.Difference("missing_table", "int_lock", "missing"));
    assertEquals(List.of(differences.get(1), differences.get(2)),
        MigrationTables.without(differences, Set.of("int_lock")));
  }
}
