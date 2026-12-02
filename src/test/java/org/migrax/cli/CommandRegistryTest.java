package org.migrax.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Checks every registered command, so a new command can't ship with broken help. */
class CommandRegistryTest {
  private final CommandRegistry commands = CommandRegistry.standard();

  @Test
  void namesAndAliasesAreUniqueAndLowerCase() {
    Set<String> seen = new HashSet<>();
    for (Command command : commands.all()) {
      assertTrue(seen.add(command.name()), "duplicate name " + command.name());
      assertEquals(command.name().toLowerCase(), command.name());
      for (String alias : command.aliases()) {
        assertTrue(seen.add(alias), "duplicate alias " + alias);
      }
    }
  }

  @Test
  void everyCommandHasHelp() {
    for (Command command : commands.all()) {
      assertNotNull(command.group(), command.name());
      assertFalse(command.summary().isBlank(), command.name());
      assertTrue(command.usage().startsWith("migrax " + command.name()), command.name());
      assertFalse(command.description().isBlank(), command.name());
    }
  }

  @Test
  void listedOptionsAreKnownAndDocumented() {
    for (Command command : commands.all()) {
      for (String option : command.options()) {
        assertTrue(Options.VALUES.contains(option) || Options.FLAGS.contains(option),
            command.name() + " lists unknown option " + option);
        assertNotNull(Options.help(option), "no help text for " + option);
      }
    }
  }

  @Test
  void resolvesAliasesAndSuggestsTypos() {
    assertSame(commands.resolve("generate"), commands.resolve("MakeMigrations"));
    UsageException error = assertThrows(UsageException.class, () -> commands.resolve("generat"));
    assertTrue(error.hint.contains("Did you mean 'migrax generate'?"), error.hint);
  }

  /** The docs list every error code with the meaning the code gives it. */
  @org.junit.jupiter.api.Test
  void everyErrorCodeIsDocumented() throws Exception {
    String docs = java.nio.file.Files.readString(
        java.nio.file.Path.of("docs/reference/errors-and-json.md"));
    for (ErrorCode code : ErrorCode.values()) {
      org.junit.jupiter.api.Assertions.assertTrue(
          docs.contains("| " + code.code + " | " + code.title + " |"), code.code);
    }
  }

  /** A migration stopped by the table lock timeout is not reported as a failed migration. */
  @org.junit.jupiter.api.Test
  void tableLockTimeoutHasItsCode() {
    org.junit.jupiter.api.Assertions.assertEquals(ErrorCode.TABLE_BUSY, ErrorCode.of(
        new java.sql.SQLException("Migration '0002_a.sql' stopped waiting for a lock that "
            + "another session holds on a table (table lock timeout 5s), so that queries on "
            + "that table don't queue behind it. Nothing was changed.")));
  }

  /** A failed migration the database undid keeps the code of a failed migration. */
  @org.junit.jupiter.api.Test
  void anUndoneMigrationIsAFailedMigration() {
    org.junit.jupiter.api.Assertions.assertEquals(ErrorCode.MIGRATION_FAILED, ErrorCode.of(
        new java.sql.SQLException("Migration '0002_a.sql' failed and was not recorded as "
            + "applied. The database undid all of it, so nothing was changed: fix the migration "
            + "and run it again.")));
  }

  /** An unmet precondition and a mistyped require line get their own codes. */
  @org.junit.jupiter.api.Test
  void preconditionErrorsHaveCodes() {
    org.junit.jupiter.api.Assertions.assertEquals(ErrorCode.PRECONDITION_NOT_MET,
        ErrorCode.of(new IllegalStateException("Migration '0002_a.sql' requires table-exists "
            + "x, which is not met here. Nothing of it ran.")));
    org.junit.jupiter.api.Assertions.assertEquals(ErrorCode.USAGE, ErrorCode.of(
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> org.migrax.runner.Precondition.of(org.migrax.runner.Migration.ofSql(
                "0002_a.sql", "-- MIGRAX:REQUIRE table-there x\nSELECT 1;")))));
  }
}
