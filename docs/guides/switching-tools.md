---
seo_title: "Switching from Flyway or Liquibase to Migrax"
description: "Move a project from Flyway or Liquibase to Migrax: import the existing migrations and history, then generate new migrations from your entities."
---
# Switching from Flyway or Liquibase

A project that already manages its database with Flyway or Liquibase can move to Migrax with
one command, without running anything again on the database. `migrax import` reads the other
tool's history and records it in Migrax's own history (`migrax_history`). A database that no
migration tool built is adopted the same way, with `migrax import database`.

## From Flyway

Flyway's files already live where Migrax looks for migrations
(`src/main/resources/db/migration`), and their names work unchanged: `V1__init.sql`,
`V2__add_email.sql` and repeatable `R__views.sql` files are ordered by their version.
Migrax reads the folder itself, not its subfolders: if your Flyway files are in subfolders
(`db/migration/1.0/`, `db/migration/2.0/`), move them into `db/migration` first. Their versions
keep them apart, and the import stops and names the subfolders if you forget.

```console
$ migrax import flyway
Recorded 12 migration(s) as applied.
Saved .migrax/snapshot.json: the entities, as far as the database has them.
Flyway is still in the project. Remove it so that only Migrax migrates at startup:
  pom.xml:41: dependency flyway-core: remove it
  pom.xml:45: dependency flyway-mysql: remove it
  src/main/resources/application.properties:6: spring.flyway.baseline-on-migrate: remove it
  src/main/resources/application.properties:7: spring.flyway.locations: use migrax.locations instead
Then run 'migrax generate'. The database has everything the entities map, so it should find no changes.
```

What it does:

- Every migration that Flyway applied successfully (`success` is true in
  `flyway_schema_history`) is recorded as applied, so `migrax migrate` doesn't run it again.
- Java migrations Flyway ran are recorded by their class name.
- A Flyway baseline (`baselineVersion`) is respected: files up to that version are recorded as
  applied too.
- Baseline migrations (`B5__all.sql`) keep working. A database Flyway created from one has it
  recorded as applied. On a new database, `migrax migrate` runs the newest baseline migration
  and the files after it, and records the older files without running them. On a database that
  ran the older files up to the baseline's version, the baseline migration is only recorded. You
  can delete the files it replaces once every database has run them: if a database's history
  stops below the baseline's version and the files after it are gone, `migrax migrate` stops
  and asks you to restore them. Name a baseline migration after the newest file it replaces
  (`B5__all.sql` after `V5__...`), or list the files it replaces in a line at its top:
  `-- migrax:replaces V1__init.sql,V2__users.sql`.
- When the Flyway files don't create the database's tables, because Hibernate's `ddl-auto`
  made them and Flyway only changes them (`baseline-on-migrate` with files that alter tables),
  or because Java migrations made them (Migrax doesn't run Flyway's Java classes), the import
  writes the current schema as a baseline migration named after the newest Flyway
  version, such as `B190__migrax_baseline.sql`, and records it as applied. A new database runs
  that file instead of the Flyway files, so it gets the tables (and the sequences the entities
  use and the ones column defaults take values from) as the database has them, including what the files changed in them, generated columns
  included, with the functions of your schema that they and the column defaults call. Rows and
  other objects the files add (views, other functions, triggers, other sequences) are not in
  it: the import names those files, so you can put what a new database needs in a migration of
  its own. Turn `ddl-auto` off (`none` or `validate`) once Migrax migrates.
- Failed Flyway migrations are not recorded; `migrax migrate` runs them like new files.
- A file Flyway applied that is no longer in the folder is skipped, with a note.

If the history table has another name, pass it with `--table` (for example
`--table my_schema_history`). Flyway's `{vendor}` placeholder in `spring.flyway.locations` has
no Migrax equivalent: give each database its own folder in `migrax.locations`, for example in
a profile per database.

## From Liquibase

Liquibase's changelogs are XML, YAML or SQL that Migrax doesn't run. Instead, the import writes
the database's current schema as one SQL migration, a baseline, and records it as applied:

```console
$ migrax import liquibase
Wrote 0001_liquibase_baseline.sql with 9 table(s) from the current schema.
Recorded 1 migration(s) as applied.
Saved .migrax/snapshot.json: the entities, as far as the database has them.
4 difference(s) between the entities and the database are recorded there; drift checks leave them out. 'migrax drift --entities' lists them.
Liquibase is still in the project. Remove it so that only Migrax migrates at startup:
  pom.xml:38: dependency liquibase-core: remove it
  src/main/resources/application.yml:9: spring.liquibase.change-log: remove it
Then run 'migrax generate'. The database has everything the entities map, so it should find no changes.
```

The baseline has the tables, keys, indexes and the sequences your entities use, as the
database has them: column defaults, what a foreign key does on delete or update
(`ON DELETE CASCADE`), and on PostgreSQL also the exact column types (arrays, `char(n)`,
`json`, network and extension types), unique constraints, names with capital letters, index
expressions, partial index conditions, index types (`gin`, `hash`), operator classes, sort
order and `INCLUDE` columns. Check constraints and comments come along too, also those
written by hand in the old tool's migrations. A new environment or `migrax verify` builds the
whole schema from it. The database the import ran on already has all of it and never runs the
file. What a baseline can't carry over (PostgreSQL enum types, for example) is listed in
[Limitations](../reference/limitations.md#reading-an-existing-database); `--name` chooses
another file name.

The baseline has no rows. When Liquibase's changes filled tables (`loadData`, `insert`), the
import names them; a new database needs those rows from a migration of its own (see
[Limitations](../reference/limitations.md#reading-an-existing-database)).

When Liquibase's tables have other names (its `databaseChangeLogTableName` setting), the import
finds the history table by its columns and says which one it read; `--table` names it. Both
tables stay out of the baseline.

## From a database without a migration tool

A database made by hand, by the application's own SQL scripts, or by Hibernate's schema
generation (Spring's `ddl-auto`) has no migration history. The import writes its current
schema as the first migration and records it as applied:

```console
$ migrax import database
Wrote 0001_database_baseline.sql with 118 table(s) from the current schema.
Recorded 1 migration(s) as applied.
Saved .migrax/snapshot.json: the entities, as far as the database has them.
Next: run 'migrax generate'. The database has everything the entities map, so it should find no changes.
```

A new database is then made from that file, with the tables no entity maps and the definitions
the entities describe differently. Without the import, the first `migrax generate` makes the
database match the entities instead, which can mean many changes on a database that grew on its
own. The import is refused when the project already has migrations (use
`migrax baseline <migration>` to record the ones the database has), when the database already
has Migrax's history, when it has no tables, and when it has Flyway's or Liquibase's history
table (use `migrax import flyway` or `migrax import liquibase`). A project that already has a
snapshot keeps it.

## The snapshot

When the project has entities, the import also saves Migrax's snapshot
(`.migrax/snapshot.json`): the entities, as far as the database already has them. From then
on `migrax generate` compares the entities with that snapshot, so:

- What the database has in its own way stays as it is: a stricter `NOT NULL`, a different
  column size or key order, indexes written by hand in the old tool's migrations, and tables
  or columns that no entity maps. The first `generate` doesn't drop, loosen or rebuild them.
- What the entities map and the database lacks (a table, a column, a sequence, an index that
  isn't unique) is left out of the snapshot, so the first `generate` writes it, with the
  foreign keys on it. Unique constraints, checks and foreign keys between tables the database
  already has are taken as the entities have them and never generated: they would have to hold
  for the data already there.
- Later entity changes become migrations as usual.

The differences between the entities and the database at the time of the import are saved in
the snapshot too. `migrax drift`, `migrax verify` and the drift check at startup leave them
out and report only new ones. `migrax drift --entities` lists all of them, for when you want to
bring the entities closer to the database. A project that already has a snapshot keeps it.

To read the entities, the import builds the project as `generate` does; `--no-build` skips
that. When Flyway files are still waiting to run, the import saves no snapshot yet: run
`migrax migrate`, then the import again.

## Afterwards

1. Remove the other tool, so that only Migrax migrates at startup. The import lists what is
   left: dependencies and build plugins in `pom.xml`, `build.gradle(.kts)` and
   `libs.versions.toml`, and settings in `application*.properties` / `.yml` (Spring Boot,
   Quarkus and Micronaut keys). For a setting that Migrax has too, it names the `migrax.*` key
   to use instead (`url`, `user`, `password`, `locations`, schemas, placeholders). A dependency
   that a parent POM or a shared build script adds is not in the list: check those by hand.
   A forgotten dependency keeps the old tool migrating at startup next to Migrax.
2. Run `migrax generate`. It writes only what the database lacks; usually it finds nothing.
   When the import could not read the entities (it says so), it saved no snapshot, and
   the first `generate` makes the database match the entities instead: review it for drops of
   what the database has in its own way, or fix the problem and run the import again.
3. Run `migrax verify` to check that the migrations build the schema your entities expect.

The other tool's history tables (`flyway_schema_history`, `DATABASECHANGELOG`,
`DATABASECHANGELOGLOCK`) stay in the database; Migrax ignores them. Drop them once you no
longer need them.

The import is safe to run again: migrations already in Migrax's history are not recorded twice.
