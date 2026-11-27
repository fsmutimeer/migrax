package org.migrax.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Migration files that share a number. */
class DuplicateMigrationsTest {
  @TempDir
  Path folder;

  @Test
  void aBaselineMigrationNextToTheFileOfItsVersionIsNoDuplicate() throws Exception {
    Files.writeString(folder.resolve("V1__a.sql"), "CREATE TABLE a (id INT);\n");
    Files.writeString(folder.resolve("V3__c.sql"), "CREATE TABLE c (id INT);\n");
    Files.writeString(folder.resolve("B3__all.sql"), "CREATE TABLE a (id INT);\n");
    assertEquals(Map.of(), DuplicateMigrations.find(folder));
  }

  @Test
  void twoFilesWithTheSameNumberAreDuplicates() throws Exception {
    Files.writeString(folder.resolve("0002_a.sql"), "CREATE TABLE a (id INT);\n");
    Files.writeString(folder.resolve("0002_b.sql"), "CREATE TABLE b (id INT);\n");
    assertEquals(Map.of("[2]", List.of("0002_a.sql", "0002_b.sql")),
        DuplicateMigrations.find(folder));
  }
}
