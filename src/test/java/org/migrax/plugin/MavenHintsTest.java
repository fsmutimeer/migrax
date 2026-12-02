package org.migrax.plugin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MavenHintsTest {

  @Test
  void rewritesCliHintsForMaven() {
    assertEquals("Review them, then run 'mvn migrax:generate -Dmigrax.allowDestructive=true'. "
            + "If a column or table was renamed, pass -Dmigrax.renames=t.old=new or "
            + "-Dmigrax.renameTables=old=new instead. Add -Dmigrax.keepData=true to keep "
            + "dropped data for a rollback.",
        AbstractMigraxMojo.mavenHints("Review them, then run 'migrax generate "
            + "--allow-destructive'. If a column or table was renamed, pass --rename t.old=new "
            + "or --rename-table old=new instead. Add --keep-data to keep dropped data for a "
            + "rollback."));
    // --keep-data is rewritten where a hint says to pass it, not in other messages.
    assertEquals("Use -Dmigrax.keepData=true with -Dmigrax.allowDestructive=true to keep "
            + "dropped data.",
        AbstractMigraxMojo.mavenHints("Use --keep-data with --allow-destructive to keep "
            + "dropped data."));
    assertEquals("--keep-data can't keep orders.note: no key.",
        AbstractMigraxMojo.mavenHints("--keep-data can't keep orders.note: no key."));
    // Commands without a Maven goal are left alone.
    assertEquals("Run 'migrax doctor'.", AbstractMigraxMojo.mavenHints("Run 'migrax doctor'."));
  }

  @Test
  void rewritesTheArgumentsOfAGoalHint() {
    assertEquals("drift checks leave them out ('mvn migrax:drift -Dmigrax.entities=true' lists "
            + "them).",
        AbstractMigraxMojo.mavenHints("drift checks leave them out ('migrax drift --entities' "
            + "lists them)."));
    assertEquals("Try 'mvn migrax:generate -Dmigrax.zeroDowntime=true' or "
            + "'mvn migrax:generate -Dmigrax.safe=true -Dmigrax.contract=true'.",
        AbstractMigraxMojo.mavenHints("Try 'migrax generate --zero-downtime' or "
            + "'migrax generate --safe --contract'."));
    assertEquals("Review 'mvn migrax:migrate -Dmigrax.sql=true', then run "
            + "'mvn migrax:migrate -Dmigrax.to=0003_orders.sql'.",
        AbstractMigraxMojo.mavenHints("Review 'migrax migrate --sql', then run "
            + "'migrax migrate --to 0003_orders.sql'."));
    assertEquals("Run 'mvn migrax:import -Dmigrax.from=liquibase' or "
            + "'mvn migrax:new -Dmigrax.name=<name>'.",
        AbstractMigraxMojo.mavenHints("Run 'migrax import liquibase' or 'migrax new <name>'."));
    assertEquals("Use 'mvn migrax:import -Dmigrax.from=database'.",
        AbstractMigraxMojo.mavenHints("Use 'migrax import database'."));
    assertEquals("Record them with 'mvn migrax:baseline -Dmigrax.version=<migration>'.",
        AbstractMigraxMojo.mavenHints("Record them with 'migrax baseline <migration>'."));
    assertEquals("Run 'mvn migrax:generate' first, or pass -Dmigrax.entities=true.",
        AbstractMigraxMojo.mavenHints("Run 'migrax generate' first, or pass --entities."));
    assertEquals("Back up the database, then rerun with -Dmigrax.confirm=true.",
        AbstractMigraxMojo.mavenHints("Back up the database, then rerun with --yes."));
    assertEquals("Rerun with -Dmigrax.confirm=true to confirm.",
        AbstractMigraxMojo.mavenHints("Rerun with --yes to confirm."));
    assertEquals("Check the schema, then rerun with -Dmigrax.confirm=true "
            + "(-Dmigrax.dryRun=true lists them).",
        AbstractMigraxMojo.mavenHints("Check the schema, then rerun with --yes (--dry-run lists "
            + "them)."));
    // The goal generate has no confirm property, so its --yes stays.
    assertEquals("If you deleted every migration on purpose, rerun with --yes.",
        AbstractMigraxMojo.mavenHints("If you deleted every migration on purpose, rerun with "
            + "--yes."));
    assertEquals("drop them with 'mvn migrax:backups -Dmigrax.drop=true' once you won't roll "
            + "back.",
        AbstractMigraxMojo.mavenHints("drop them with 'migrax backups --drop' once you won't "
            + "roll back."));
    // Only inside a goal hint: a flag in a plain sentence stays as it is.
    assertEquals("--sql prints the statements.",
        AbstractMigraxMojo.mavenHints("--sql prints the statements."));
  }
}
