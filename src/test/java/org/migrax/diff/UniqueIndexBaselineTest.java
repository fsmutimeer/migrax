package org.migrax.diff;

import org.migrax.model.SchemaModel;
import org.migrax.ops.AddIndex;
import org.migrax.ops.AddUnique;
import org.migrax.ops.DropIndex;
import org.migrax.ops.DropUnique;
import org.migrax.ops.Operation;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The first generate on a database that has the entities' one-column unique index. Jmix CRM's
 * EclipseLink entities declare @Index(unique = true) on USER_.USERNAME; the database reader takes
 * such an index for the column's unique constraint, so the generate dropped the constraint and
 * added the same index again.
 */
class UniqueIndexBaselineTest {
  @Test
  void aUniqueIndexTheDatabaseHasIsNotAddedAgain() throws Exception {
    try (Connection connection = DriverManager.getConnection(
        "jdbc:h2:mem:unique_index_baseline;DB_CLOSE_DELAY=-1");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE users (id bigint NOT NULL, username varchar(255), "
          + "CONSTRAINT users_pkey PRIMARY KEY (id))");
      statement.execute("CREATE UNIQUE INDEX idx_users_username ON users (username)");
      SchemaModel entities = users(false,
          List.of(new SchemaModel.Index("idx_users_username", List.of("username"), true)));

      assertEquals(List.of(), indexChanges(connection, entities));
    }
  }

  @Test
  void aUniqueColumnStaysAColumnConstraint() throws Exception {
    try (Connection connection = DriverManager.getConnection(
        "jdbc:h2:mem:unique_column_baseline;DB_CLOSE_DELAY=-1");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE users (id bigint NOT NULL, username varchar(255), "
          + "CONSTRAINT users_pkey PRIMARY KEY (id), CONSTRAINT uk_users_username "
          + "UNIQUE (username))");
      SchemaModel entities = users(true, List.of());
      assertEquals(List.of(), indexChanges(connection, entities));
    }
  }

  @Test
  void anIndexTheDatabaseLacksIsStillAdded() throws Exception {
    try (Connection connection = DriverManager.getConnection(
        "jdbc:h2:mem:missing_unique_index;DB_CLOSE_DELAY=-1");
         Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE users (id bigint NOT NULL, username varchar(255), "
          + "CONSTRAINT users_pkey PRIMARY KEY (id))");
      SchemaModel entities = users(false,
          List.of(new SchemaModel.Index("idx_users_username", List.of("username"), true)));
      List<Operation> changes = indexChanges(connection, entities);
      assertEquals(1, changes.size(), changes.toString());
      assertTrue(changes.get(0) instanceof AddIndex, changes.toString());
    }
  }

  private static SchemaModel users(boolean uniqueColumn, List<SchemaModel.Index> indexes) {
    return new SchemaModel(List.of(new SchemaModel.Table("users",
        List.of(new SchemaModel.Column("id", "bigint", false, null, null, null, null, false),
            new SchemaModel.Column("username", "varchar", true, 255, null, null, null,
                uniqueColumn)),
        new SchemaModel.PrimaryKey(List.of("id")), indexes, List.of())));
  }

  private static List<Operation> indexChanges(Connection connection, SchemaModel entities)
      throws Exception {
    SchemaModel database = DatabaseBaseline.read(connection, null, entities);
    return new DiffEngine().diff(database, entities).stream()
        .filter(op -> op instanceof AddIndex || op instanceof DropIndex
            || op instanceof AddUnique || op instanceof DropUnique)
        .toList();
  }
}
