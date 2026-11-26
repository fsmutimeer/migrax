---
seo_title: "Switching from Flyway or Liquibase to Migrax"
description: "Move a project from Flyway or Liquibase to Migrax: import the existing migrations and history, then generate new migrations from your entities."
---
# Switching from Flyway or Liquibase

A project that already manages its database with Flyway or Liquibase can move to Migrax with
one command, without running anything again on the database. `migrax import` reads the other
tool's history and records it in Migrax's own history (`migrax_history`).

## From Flyway

Flyway's files already live where Migrax looks for migrations
(`src/main/resources/db/migration`), and their names work unchanged: `V1__init.sql`,
`V2__add_email.sql` and repeatable `R__views.sql` files are ordered by their version.

```console
$ migrax import flyway
Recorded 12 migration(s) as applied.
Flyway is still in the project. Remove it so that only Migrax migrates at startup:
  pom.xml:41: dependency flyway-core: remove it
  pom.xml:45: dependency flyway-mysql: remove it
  src/main/resources/application.properties:6: spring.flyway.baseline-on-migrate: remove it
  src/main/resources/application.properties:7: spring.flyway.locations: use migrax.locations instead
Then run 'migrax generate'; its first run uses the current database as the baseline.
```

What it does:

- Every migration that Flyway applied successfully (`success` is true in
  `flyway_schema_history`) is recorded as applied, so `migrax migrate` doesn't run it again.
- Java migrations Flyway ran are recorded by their class name.
- A Flyway baseline (`baselineVersion`) is respected: files up to that version are recorded as
  applied too.
- Failed Flyway migrations are not recorded; `migrax migrate` runs them like new files.
- A file Flyway applied that is no longer in the folder is skipped, with a note.

If the history table has another name, pass it with `--table` (for example
`--table my_schema_history`).

## From Liquibase

Liquibase's changelogs are XML, YAML or SQL that Migrax doesn't run. Instead, the import writes
the database's current schema as one SQL migration, a baseline, and records it as applied:

```console
$ migrax import liquibase
Wrote 0001_liquibase_baseline.sql with 9 table(s) from the current schema.
Recorded 1 migration(s) as applied.
Liquibase is still in the project. Remove it so that only Migrax migrates at startup:
  pom.xml:38: dependency liquibase-core: remove it
  src/main/resources/application.yml:9: spring.liquibase.change-log: remove it
Then run 'migrax generate'; its first run uses the current database as the baseline.
```

The baseline has the tables, keys, indexes and the sequences your entities use, as the
database has them: column defaults, what a foreign key does on delete or update
(`ON DELETE CASCADE`), and on PostgreSQL also the exact column types (arrays, `char(n)`,
`json`, network and extension types), unique constraints, names with capital letters, index
expressions, partial index conditions, index types (`gin`, `hash`), operator classes, sort
order and `INCLUDE` columns. A new environment or `migrax verify` builds the whole schema from
it. The database the import ran on already has all of it and never runs the file. What a
baseline can't carry over (PostgreSQL enum types, for example) is listed in
[Limitations](../reference/limitations.md#reading-an-existing-database); `--name` chooses
another file name.

## Afterwards

1. Remove the other tool, so that only Migrax migrates at startup. The import lists what is
   left: dependencies and build plugins in `pom.xml`, `build.gradle(.kts)` and
   `libs.versions.toml`, and settings in `application*.properties` / `.yml` (Spring Boot,
   Quarkus and Micronaut keys). For a setting that Migrax has too, it names the `migrax.*` key
   to use instead (`url`, `user`, `password`, `locations`, schemas, placeholders). A dependency
   that a parent POM or a shared build script adds is not in the list: check those by hand.
   A forgotten dependency keeps the old tool migrating at startup next to Migrax.
2. Run `migrax generate`. With no snapshot yet, it compares the entities with the database and
   writes only what is really different; usually it finds nothing and saves the snapshot.
3. Run `migrax verify` to check that the migrations build the schema your entities expect.

The other tool's history tables (`flyway_schema_history`, `DATABASECHANGELOG`,
`DATABASECHANGELOGLOCK`) stay in the database; Migrax ignores them. Drop them once you no
longer need them.

The import is safe to run again: migrations already in Migrax's history are not recorded twice.
