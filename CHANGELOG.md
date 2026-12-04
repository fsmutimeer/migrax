# Changelog

All notable changes to Migrax are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org).

## [Unreleased]

## [0.21.0] - 2026-12-04

### Added

- `migrax import database` adopts a database that no migration tool built (made by hand, by
  the application's own SQL scripts or by Hibernate's `ddl-auto`): its current schema becomes
  the first migration, recorded as applied, and the snapshot keeps its differences from the
  entities, so the first `generate` doesn't try to rebuild it. Maven: `-Dmigrax.from=database`.
- `lint` rule MX022 warns about a column type the database doesn't have, such as MySQL's
  `longtext`, `datetime` or `tinyint`, or `binary`, on PostgreSQL, CockroachDB or YugabyteDB.
  It usually comes from an entity's `columnDefinition` and otherwise fails only when the
  migration runs.
- Entities mapped in `hbm.xml` files are read through Hibernate: the `<mapping>` entries of
  `hibernate.cfg.xml` and every `*.hbm.xml` file under the entity package, next to the annotated
  entities, with the `<property>` settings of `hibernate.cfg.xml` where the application's
  config has none. Before, such a project failed to read ("references an unknown entity").
- `migrax.exclude-entities` leaves entity classes out, for an application that maps one table
  with several entities and uses one of them (one per database, for example). Migrax warns when
  several unrelated entities map the same table.
- `--classpath @<file>` reads the classpath from a file: one path per line, or one line joined
  with the path separator.
- `migrax.extra-classpath` adds jars or class folders to the classpath Maven or Gradle resolves,
  for classes the build leaves out because the application server brings them. When Hibernate
  can't start because a class is missing, the warning names the class and this setting.
- `import database` and `import liquibase` name the functions, triggers, views and types the
  database has besides its tables on PostgreSQL and YugabyteDB: a new database built from the
  baseline would be without them.
- On the first `generate`, when the entity tables are in the database only under another
  spelling (`catalog` and `CATALOG`), Migrax stops (MXE121) and names the naming to set: the
  guessed naming would have created a second set of tables. Found on an application that sets
  up Hibernate itself inside Spring Boot. The same when the tables match but their columns are
  there under another spelling (`last_updated` and `lastupdated`): the migration would have
  dropped and re-added them.
- Generated columns (`GENERATED ALWAYS AS (...) STORED` or `VIRTUAL`) are read from PostgreSQL,
  YugabyteDB, MySQL and MariaDB and written back as generated columns. A baseline written by
  `import` or the first `generate` also creates the schema's own functions they call (and the
  functions those call), before the tables, on PostgreSQL. Before,
  the expression became a `DEFAULT`, which no database accepts, so the baseline failed on a new
  database.
- Without a `hibernate.dialect` setting, the entities are read with the project's own Hibernate
  dialect when its entity packages hold exactly one for the database (an application that sets
  it in code). Its column types can differ from Hibernate's: `jsonb` where Hibernate writes
  `json`.

### Security

- A generated column's expression from the snapshot or the database is refused (MXE120) when it
  could end the statement, like an index condition: it is written into migrations as it is.
- The check that refuses SQL in an index condition or key option that could end the statement
  (MXE120) also reads quotes the ways the statement splitter and the drivers do: backticks,
  brackets and backslash escapes, and refuses dollar quotes and lines such as `GO`. A planted
  snapshot could pass SQL through one reading that another ran.
- On Windows, a Maven or Gradle wrapper whose command line would hold `%` is not started:
  cmd.exe expands `%NAME%` even inside quotes. Migrax says to move the project or pass
  `--classpath`.

### Fixed

- In a Gradle project, a Gradle daemon started for Migrax stops after one idle minute. Before,
  it kept the build's memory (several GB for large projects) for up to three idle hours after
  Migrax ended. Runs within that minute still reuse it, and a daemon you already run (your IDE's)
  is reused and keeps its own timeout.
- Jmix projects: the database settings of Jmix's main data store (`main.datasource.url`,
  `username`, `password`, and the `MAIN_DATASOURCE_*` variables) are read, and `import
  liquibase` lists `main.liquibase.*` settings among what to remove. Before, Migrax found no
  database URL.
- On SQL Server, whose default collation compares names without regard to case, the first
  `generate` takes `CLIENT` in the database for the entities' `client`. Before, with entities
  read through EclipseLink (names in lower case), it planned to create every table again and
  drop the existing ones.
- Jmix projects: Jmix's own converters apply to the application's entities, so a `FileRef`
  attribute is a text column (`varchar`, as Jmix stores it) instead of `varbinary(max)`, and a
  `BigDecimal` without a precision is `decimal(19,2)`, as Jmix Studio writes it. Before, the
  application failed to save files on a database Migrax built, and prices lost their cents.
- With EclipseLink, a column also used as another mapping's join column, or named like a
  column of another table, takes its nullability from its own `@Column` or `@JoinColumn`.
  Before, it took that of whichever mapping EclipseLink met first, which changed from run to
  run, so `plan` could show changes that came and went (hawkBit's `sp_action.rollout_group`).
- With EclipseLink, a `columnDefinition` (`longtext`, `json`) is the column's type, and
  `nullable = false` next to it is kept. Before, such a column was read as `varchar(255)` and
  nullable (Fineract). A `columnDefinition` that is not a
  type (`"0"`) is ignored, and the column gets its Java type's column type.
- EclipseLink reads entities whose `@Convert` names a converter in another package. Before, it
  stopped with "The converter class ... was not found" and Migrax scanned the annotations
  instead.
- The first `generate` no longer drops a column's unique constraint to add the same one-column
  unique index again, when the entities declare it as `@Index(unique = true)` (EclipseLink).
- A package scan skips a class that can't be loaded when it only names EclipseLink's own
  `Converter` interface, instead of stopping (`--package io.jmix` stopped on Jmix's Oracle
  platform class). The error for a class that can't be loaded no longer repeats the package
  path.
- `doctor` says when EclipseLink or OpenJPA reads the entities, also when `migrax.extractor`
  chooses it in a project that has Hibernate too. Before, it said "entities are read by
  scanning JPA annotations", or that Hibernate read them. The `Naming:` line now follows
  "Project compiled" and is left out when EclipseLink or OpenJPA reads the entities, as their
  names don't depend on it. When the provider `migrax.extractor` asks for is missing, the check
  fails.
- Hibernate 5.5 and 5.6 built for `jakarta.persistence` (`hibernate-core-jakarta`) are read
  through Hibernate's own mapping. Before, Migrax expected `javax.persistence` from any
  Hibernate 5, fell back to scanning annotations and could not read the entities.
- Columns Hibernate 5 types `int4`, `int8`, `bool` or `float8` on PostgreSQL no longer show as
  changed in `plan`, `generate` and `drift` against a database that calls them `integer`,
  `bigint`, `boolean` or `double precision`.
- `import flyway` records Java migrations whose class name is longer than 59 characters, and so
  does `migrate` for Migrax's own Java migrations: a checksum longer than the history's 64
  characters is stored as its SHA-256. Before, the import failed ("value too long").
- `import flyway` stops before recording anything when the Flyway files are in subfolders of
  the migration folder, names them and says to move the files up; Migrax reads only the folder
  itself. Before, it skipped every such file. When Java migrations made the tables, it still
  writes the baseline (Migrax doesn't run Flyway's Java classes) and says so.
- Two foreign keys of one table with the same name in the mapping: the second one gets a name
  of its own (`fk_<table>_<columns>`), with a warning. Before, its `ADD CONSTRAINT` failed, and
  `plan` dropped and re-added the key every time.
- Without a build file or naming setting, the naming is Hibernate's own when Spring Boot is not
  on the classpath given with `--classpath`. Before, Spring's was assumed.
- The project's own logging no longer writes into the output of `--json` commands: it goes to
  stderr.
- In a Maven module whose sibling modules are not in the local repository, Migrax builds it
  from the build that lists it (`-pl <module> -am`) when resolving its dependencies fails.
  Before, it stopped with "Could not resolve dependencies". That build also works when a module
  uses another one's test jar (it runs to `test-compile` without compiling the tests).
- The annotation reader (used without Hibernate, or when Hibernate can't start) gives entities
  that extend a `@MappedSuperclass` their table: it took the mapped superclass for the root of a
  single-table hierarchy and left them out.
- The annotation reader names a foreign key that a `@MappedSuperclass` relationship gives
  several tables after each table's entity, so SQL Server no longer refuses the second one as a
  duplicate. Where such a table already had the key, the next `generate` renames it.
- The annotation reader makes no table for an entity read from a query (`@Subselect`,
  `@View`), as Hibernate's own mapping has none.
- `verify` no longer warns that it found no entities when they are mapped only in `hbm.xml`
  files under the entity package, without `hibernate.cfg.xml`.
- A baseline keeps a column's `DEFAULT nextval(...)` when an entity takes ids from that
  sequence through its id generator. Before, the default was left out, and inserts that rely on
  it failed on a database built from the baseline.
- An import baseline on PostgreSQL keeps a column's `DEFAULT nextval(...)` and creates the
  sequence when no column owns it (a sequence shared or made on its own, not a `serial`'s).
  Before, the column became an identity column with its own count, and the sequence was
  missing.
- `import liquibase` finds Liquibase's history table under another name (its
  `databaseChangeLogTableName` setting, such as `liquibasechangelog`) by its columns, or as
  `--table` names it, and leaves both of Liquibase's tables out of the baseline and of drift.
  The database driver's warnings about the missing usual table are gone too.
- `import liquibase` and `import database` no longer stop when the entities can't be read: they
  write the baseline from the database and save no snapshot, as `import flyway` did.
- On MySQL and MariaDB, an index named like its foreign key is kept when the primary key or
  another index already starts with the key's columns: the database made none itself then, so a
  migration created it. On a database where such an index is left over, the first `generate`
  or an import now sees it, and `generate` may propose dropping it.
- `@Id @Column(unique = true)` no longer adds a unique constraint on the primary key column;
  Hibernate leaves it out too. An older snapshot that has it gives no change.
- The entity package guess uses the package of the entities in the sources when the Maven
  groupId or Gradle group holds none of them, or the build names no group.
- `drift`, `report`, `environments` and the drift check at startup leave out a table that one of
  the SQL migrations creates and no entity maps (a table a library needs), instead of calling it
  a change made outside migrations.
- Reading a Gradle project works when its `gradle.properties` turns on the configuration cache
  or Isolated Projects.
- The Gradle plugin's tasks work with the configuration cache, with a classpath longer than
  a Windows command line may be, and in a module without Java sources.
- The first `generate` against a MySQL or MariaDB database that Hibernate built no longer wants
  to change every `Double` column: `double precision` and `double` are the same type.
- `doctor` no longer warns about a snapshot's naming when there is no snapshot, and SLF4J's "No
  SLF4J providers were found" lines from the project's classpath are no longer printed.
- On MySQL, MariaDB and TiDB, a backslash in a double-quoted string (`"a\"; b"`) no longer
  ends the string when Migrax splits a migration into statements.
- A migration file that isn't UTF-8 is reported by name, instead of "Input length = 1".
- Hibernate 4 projects also read the entities with the target database's dialect when the
  application's `hibernate.dialect` is for another database.
- Reading the entities with Hibernate used the application's `hibernate.dialect` even when it
  is for another database (an application that also runs on H2 names H2): PostgreSQL migrations
  got `tinyint` columns and failed. The target database's Hibernate dialect is used, with a
  warning.
- `@NotBlank` and `@NotEmpty` make a column NOT NULL on Hibernate 6.5 and later, as Hibernate
  itself does when it creates the tables; only `@NotNull` did.
- `import flyway` on a project where Hibernate's `ddl-auto` created the tables and Flyway only
  changed them writes the current schema as a baseline migration
  (`B<version>__migrax_baseline.sql`). Before, a new database had no migration that created
  the tables.
- The import's list of what is left of the old tool also covers the other modules of a
  multi-module build, and explains that Flyway's `{vendor}` in `locations` has no equivalent.
- On PostgreSQL, SQL Server, Oracle and the other databases that don't create an index for a
  foreign key themselves, an index named like its foreign key is read like any other index.
  The `import` baseline missed these indexes, so a new database had the foreign keys without
  them. `diff` now shows them, and the first `generate` without a snapshot treats one that no
  entity declares like any other index only the database has.
- The Liquibase import's baseline has the database's check constraints and comments, also
  those written by hand in changesets. It also names the tables that Liquibase's `loadData`
  and `insert` changes filled, since the baseline has no rows and a new database needs them.
- Where Liquibase or Flyway is turned off (`spring.liquibase.enabled: false`, Quarkus
  `migrate-at-start=false`), `import` now says to set `migrax.enabled` to false instead of
  removing the setting, which would have let Migrax migrate there.
- `drift` no longer reports a column as shorter when its entity gives the type in a
  `columnDefinition`, such as `varchar(30) default 'NONE'`; with `migrax.drift.check=fail`
  such an application didn't start. `drift --entities` no longer says someone changed the
  database outside migrations.
- `repair --action applied` records the new checksum of an applied migration whose file was
  changed on purpose, such as an imported baseline completed by hand. Before, startup stopped
  with "Checksum changed" and `repair` found nothing to repair.
- A failed migration that the database undid completely (PostgreSQL, CockroachDB, SQL
  Server, SQLite and Derby roll back schema changes) can be fixed and run again without
  `repair`; `status` shows it as `FAILED, rolled back`. H2, which keeps schema changes, is no
  longer taken to roll them back. `status` no longer prints "failed" twice for a failed
  migration.
- The baseline that `import liquibase` and `import database` write for H2 and HSQLDB no longer
  holds the names these databases make up for unnamed constraints (`CONSTRAINT_B`,
  `SYS_FK_10093`), which collided with the next made-up name when the baseline ran on a new
  database: the primary key is named after its table (`<table>_pkey`), the other constraints
  get names from their table and columns (or condition), unique in the whole schema. `diff`
  between two such databases no longer reports the made-up names either.
- On MySQL, MariaDB and TiDB the import's baseline keeps every column's declared type
  (`tinyint(1)`, `char(1)`, `text`, `int unsigned`) and the names of unique keys; it wrote
  `bit(1)`, `varchar(1)`, `longtext` and made-up key names before.
- A migration history table kept under another name (`schema_version`) is no longer taken for
  an application table: `import flyway` no longer records it as a difference.
- A `jdbc:mariadb:` URL that reaches a MySQL server (or a `jdbc:mysql:` URL that reaches
  MariaDB) uses the dialect the snapshot recorded, so `verify` starts the right scratch database.
- The Liquibase import no longer queries a table named `...` (a placeholder in a changelog's
  comment or example), which made the driver log SQL syntax errors.

## [0.20.0] - 2026-12-01

The first stable release since 0.19.0. It contains everything in the release candidates
0.20.0-rc.1 to 0.20.0-rc.5 (each in the [changelog](https://migrax.org/project/changelog/)),
plus the fixes in this section. The main changes since 0.19.0:

- `migrax.properties` can sit in the project folder; `lint` shows the safer SQL for each
  finding, writes SARIF (`--sarif`) and has the PostgreSQL rules MX020 and MX021;
  `status --check`, `init --json` and `report --json`; `generate --rebuild-snapshot` (MXE119).
- Entities are read through Hibernate 8's mapping; PostgreSQL extension objects (PostGIS,
  TimescaleDB, pgvector) are left alone; checked on Supabase, Neon, AlloyDB Omni, Vitess and
  Percona Server.
- Tested inside the builds of Keycloak, Apache Fineract, Eclipse hawkBit, Apache Syncope,
  ThingsBoard and Apache Ranger, with the fixes they needed: baseline migrations, multi-module
  builds, the Maven plugin before the first compile, OpenJPA table-per-class keys,
  PostgreSQL partitioned tables, and `migrax.exclude-tables` for tables that should never exist.
- Security: on Windows a project folder name can no longer run as a command, the command line
  leaves test dependencies out of the process that migrates, and SQL parts of indexes and keys
  get basic checks before they reach a migration (MXE120).

### Security
- On Windows, a project folder whose name holds `&` (or another character cmd.exe reads as a
  command separator, such as `R&D`) no longer runs part of the name as a command when Migrax
  calls Maven or Gradle (`mvnw.cmd`, `mvn.cmd`, `gradle.bat`). Migrax passes its own files to
  the build relative to the project folder, and quotes what cmd.exe would split.
- The command line no longer loads a Maven project's test dependencies (H2, Testcontainers and
  the like) into the process that migrates: it reads the compile, provided and runtime scopes.
  Before, every scope was included. If your JDBC driver is only a test dependency, make it a
  runtime one, or pass it with `--classpath` or the drivers folder (`MIGRAX_DRIVERS`).
- Index conditions, key options and methods, and foreign key actions get basic checks before
  they go into SQL, wherever they come from (`.migrax/snapshot.json`, the entities, the schema
  file, the database): a `;`, `--` or `/*` outside plain quotes, a method that isn't a name or
  an unknown action stops with MXE120. These checks catch mistakes, not every way to write SQL:
  like check expressions and column defaults, these parts are SQL of your project, so review
  changes to `.migrax/snapshot.json` as you review migration files.

### Fixed
- PostgreSQL: an index on a column whose name holds a double quote (`we"ird`) is read back
  correctly. Before, `import` and `diff` wrote that column quoted twice, so rebuilding the
  database from the baseline failed.
- A baseline migration (`B5__all.sql`) no longer stops `migrate` with "the files ... are gone"
  when a migration it replaces is only for other environments (`-- migrax:env dev`): that file
  never runs here, so the baseline is recorded as for the others.
- `clean` lists the partitions that live in another schema than their PostgreSQL partitioned
  table (`partition other.orders_2025 (of orders, in another schema)`), in `--dry-run` and
  before it asks; dropping the table drops them too. JSON: `partitionsInOtherSchemas`.

## [0.20.0-rc.5] - 2026-11-30

Release candidate for 0.20.0, for testing.

### Added
- `migrax.exclude-tables` (`MIGRAX_EXCLUDE_TABLES`): tables an entity maps that should never
  exist, left out with the foreign keys that point at them. For example hawkBit's
  `fake_for_static_compilation`, an entity only there for EclipseLink's build-time weaving.

### Fixed
- PostgreSQL: partitioned tables are read as tables, and their partitions are left out. Before,
  Migrax didn't see a partitioned table (the driver lists it apart) and read each partition as a
  table of its own: the first `generate` on an existing database offered to create the table
  again and to drop the partitions an application adds at run time, `drift` reported them, and
  `clean` missed the partitioned table. Its comments are read too, `-- migrax:require
  table-exists` and `table-missing` see it, and a foreign key that points at it is read once,
  without the copies PostgreSQL keeps for each partition.
  Found on ThingsBoard (`audit_log`, `notification` and five more).
- OpenJPA: a relation to a `TABLE_PER_CLASS` hierarchy gets one foreign key, to the root table,
  as OpenJPA creates it. Before, Migrax wrote one per table of the hierarchy, all with the same
  name, so `migrate` failed ("constraint already exists") and `check` then reported changes.
  Found on Apache Syncope.
- The command line resolves a Maven project's classpath with every dependency, also when the
  project defines a property maven-dependency-plugin reads as a filter, such as
  `excludeGroupIds`. Before, Eclipse hawkBit's `excludeGroupIds=org.eclipse` (for its license
  check) left out its own modules and EclipseLink, and `plan` stopped with "could not be loaded".
- Maven plugin goals that don't compile the project, such as `migrax:migrate`,
  `migrax:status` and `migrax:lint`, work in a project that hasn't been compiled yet. Before,
  they stopped with "Configured runtime classpath entry does not exist" for `target/classes`.
  They now say that Java migrations of the module aren't seen until it is compiled.
- Maven plugin: `migrax:import` and `migrax:drift` compile the project first, like
  `migrax:generate`. Before, `migrax:import` read the entities from old classes (or none), and
  saved the snapshot from them.
- Maven plugin: more hints give the Maven property instead of the command line option, such as
  `mvn migrax:drift -Dmigrax.entities=true`, `mvn migrax:migrate -Dmigrax.sql=true` and
  "rerun with `-Dmigrax.confirm=true`". Before, they said `--entities`, `--sql` or `--yes`,
  which Maven doesn't accept.
- Error MXE106 says "No JDBC driver on the runtime classpath accepts URL" instead of naming the
  "service runtime dependencies", and its hint says a dependency of the Maven plugin works too.
  The Maven plugin page shows how to add a driver to the plugin when the module doesn't depend
  on one.

## [0.20.0-rc.4] - 2026-11-29

Release candidate for 0.20.0, for testing.

### Added
- Checked on Neon (PostgreSQL 17). Migrations need the connection string without `-pooler`:
  Neon's pooler can lose the lock Migrax holds while it migrates.

### Fixed
- In a module of a multi-module Gradle or Maven build, Migrax runs the build with the wrapper
  at the build's root (`gradlew` next to `settings.gradle`, `mvnw` next to a `pom.xml` that
  lists the module). Before, it reported "Could not find gradle" unless Gradle was on the PATH.
  The search stops at the folder holding `.git` and never reaches the home folder. Found on
  Apache Fineract.
- `import liquibase` keeps a single-column unique key as a named index in the baseline when
  writing it as the column's unique constraint would give it another key's name
  (`uk_<table>_<column>`). Before, rebuilding Apache Fineract's database from the baseline
  failed with "Duplicate key name".
- On MariaDB, the driver no longer logs `Table 'databasechangelog' doesn't exist` during
  `import liquibase`.
- Entities are read through EclipseLink 5's own mapping. Before, EclipseLink 5.0 failed with a
  missing method and Migrax fell back to scanning annotations.
- The annotation scanner takes a collection's `targetEntity` over its element type, so
  `Set<Tag> tags` with `@ManyToMany(targetEntity = JpaTag.class)` maps to `JpaTag`. Before, it
  took the interface `Tag` and stopped.
- A class under the entity package that can't be loaded no longer stops the entity scan when it
  has no mapping annotation, such as a helper for an optional library that isn't on the
  classpath. An entity that can't be loaded still stops it, naming the class.
- On MySQL, the MariaDB driver no longer logs `Unknown table 'SEQUENCES' in
  information_schema` while Migrax looks for sequences.
- `import flyway` records a Flyway baseline migration (`B1_20_0__all.sql`) that Flyway ran.
  Before, it stayed pending, and the `migrate` that import suggests would have run it again on
  the live database. `migrate` understands `B<version>__name.sql` files: a new database runs
  the newest one and the files after it, and records the older files up to its version without
  running them; a database that ran those files up to its version only records it, also when
  they were deleted since. When a database's history stops below its version and the files
  after it are gone, `migrate` stops and asks to restore them. Found on Eclipse hawkBit 1.2.1.
- `verify` passes on a database adopted with `import` whose column types differ from the
  entities in ways it already had. Hibernate's schema validation knows nothing of the
  differences recorded at the adoption and stops at the first one, so after it reports a wrong
  column type `verify` now compares the schema structurally without those differences, and
  shows Hibernate's message as a warning (`verify --json`: `hibernateValidation`). Other
  validation failures still fail `verify`. Found on Keycloak 14 and 16 (Hibernate 5.3), whose
  changelog makes a column `smallint` where the entity maps `int`.
- Entities are now read through Hibernate's own mapping on Hibernate 5.0 to 5.3 with
  PostgreSQL or YugabyteDB, 5.0 to 5.3 with CockroachDB, 5.0 to 5.2 with MySQL or TiDB, and 5.0
  and 5.1 with MariaDB. Before, `migrax doctor` warned "Could not load requested class" and
  Migrax used annotation scanning, which misses the tables of `Map` element collections. Found
  on Keycloak 19 (Hibernate 5.3): 81 tables instead of 70.
- PostgreSQL and YugabyteDB: indexes on expressions (`(lower(email))`) and partial indexes
  (`... WHERE deleted_at IS NULL`) read from an existing database keep their expressions and
  conditions. Before, an expression was written as a quoted column name, so the baseline
  written by `import liquibase` or the first `generate` failed to run on an empty database,
  and a partial index lost its condition, also in `diff`, which then missed the difference.
- `import liquibase` writes a baseline that rebuilds the database as it is, and `diff` compares
  two databases as they are. Before, column defaults, foreign key actions
  (`ON DELETE CASCADE`) and the size of `smallint` columns were lost on every database; on
  PostgreSQL also unique constraints (made as unique indexes), the type of array, `char(n)`,
  `json`, `interval`, network and extension columns, `timestamp` precision, names with capital
  letters (made lower case), and an index's type (`gin`), operator classes, sort order,
  `INCLUDE` and `NULLS NOT DISTINCT`. A PostgreSQL enum column is now `text` instead of a
  `varchar` too long to create. Tested on a Keycloak 26.8.2 database: the rebuilt schema is
  identical. What a baseline still can't carry over is listed under Limitations.
- `import liquibase` and `import flyway` save the snapshot: the entities, as far as the
  database already has them. Before, the first `generate` after an import made the database
  match the entities, so it dropped indexes written by hand in the old tool's migrations, and
  tables and columns no entity maps, loosened `NOT NULL` columns and changed column sizes (on
  a Keycloak 26.8.2 database, 435 changes). Now it writes only what the database lacks, and
  later entity changes. The differences the database had at the import are saved in the
  snapshot; `drift`, `verify`, `report`, `environments`, `Migrax.validate()` and the drift
  check at startup leave them out, and `drift --entities` lists them.
- `INCLUDE` columns of a PostgreSQL index were taken for key columns; drift checks and the
  first `generate` now leave them out.
- Oracle 21 and later: a column default that draws from a sequence
  (`"SHOP"."ORDERS_SEQ"."NEXTVAL"`) is left out like the other sequence defaults. Before, a
  schema file read from such a database kept it and wrote a default whose sequence the
  migration never creates.

## [0.20.0-rc.3] - 2026-11-26

Release candidate for 0.20.0, for testing.

### Added
- Tested on Supabase Postgres 17, AlloyDB Omni 17 and Vitess 24 (the engine behind
  PlanetScale), with the same checks as every other database. On Vitess,
  `generate --zero-downtime` can't be used: Vitess doesn't accept the triggers Migrax writes.
- Tested on PostgreSQL 17 with TimescaleDB, PostGIS or pgvector installed, and on Percona
  Server for MySQL 8.4.

### Fixed
- Check constraints read from an existing database or a schema file are listed in name
  order, so the SQL Migrax writes for them is the same on every run.
- PostgreSQL: tables, views and sequences that belong to an extension are left
  alone. Before, `clean` stopped with "cannot drop view ... because extension
  pg_stat_statements requires it", and the first `generate` on a PostGIS database offered to
  drop `spatial_ref_sys`.
- Hibernate 8 projects (tested with 8.0.0.CR1) are now read through Hibernate's own mapping.
  Before, Migrax warned that it could not read the mapping and fell back to scanning
  annotations, which can give a different schema (in our test, a sequence was missing).

## [0.20.0-rc.2] - 2026-11-21

Release candidate for 0.20.0, for testing.

### Added
- `status --check` also checks the entities against the snapshot in the same run, and
  `status --json --check` prints both results in one object: one command instead of two
  after each saved file.
- Lint findings carry the safer SQL with the statement's own names, ready to copy, for MX001,
  MX004, MX005, MX006, MX013, MX014 and MX020 (`Safe SQL` in the text output, `safeSql` in
  JSON), and the `line` where the statement starts.
- `migrax lint --sarif <file>` writes the findings as SARIF 2.1.0, so GitHub code scanning,
  Azure DevOps and others show them on the SQL line in a pull request. The GitHub Action writes
  it too (output `sarif`).
- PostgreSQL lint rules MX020 (`REINDEX`, `DROP INDEX`, `REFRESH MATERIALIZED VIEW` and
  `DETACH PARTITION` without `CONCURRENTLY`) and MX021 (`VACUUM FULL`, `CLUSTER`,
  `SET TABLESPACE`, `SET LOGGED`/`UNLOGGED`, which rewrite the table under an exclusive lock).
  MX008 also flags renamed views, materialized views, sequences and schemas, and MX012
  `DETACH PARTITION ... CONCURRENTLY` inside a transaction.
- `init --json` and `report --json`. `init` also says when the folder it ran in has no build
  file and the project folder above it was set up.
- `generate --rebuild-snapshot` moves `.migrax/snapshot.json` back to the history snapshot of
  the newest generated migration before the deleted ones, after one was deleted on purpose.
  With no migration file left at all (a wrong `--locations`, say) it asks for `--yes` before
  it removes the snapshot.

### Changed
- `generate` stops with MXE119 when a generated migration file was deleted after the snapshot
  moved on. Before, it reported "No changes detected" and the deleted changes were never
  written again.
- `rollback` says when the migration file itself is missing, and how to remove it from the
  history with `repair --action forget`, instead of only "No rollback script".
- `migrax help` describes `import` without naming other tools.

### Security
- More password forms are hidden in database URLs shown in messages, `doctor`, `status` and
  reports: misspelled or percent-encoded setting names (`paswd=`, `pasword=`, `%70assword=`,
  `auth=`), a password where the port should be when the `@host` is missing
  (`//root:password/shop`), Oracle URLs after a mistyped `jdbc:`, behind wrappers with `-` in
  their name, as `h2:oracle:`, and with the user and password quoted together. A driver that
  fails with a plain `Error` no longer shows a URL that may hold a password. Also hidden: an
  Oracle URL whose later password setting holds an `@`, and a URL typed without `//` and
  `@host` (`jdbc:postgresql:postgres:password/shop`), also when a `//` comes only later in it.
- `doctor` names a skipped non-JDBC `DATABASE_URL` only by a known scheme (`postgres://`,
  `mysql://`, ...); for any other text before `://` it says only that it is a URL.

### Fixed
- Reading a table whose name has `_` or `%` could also read the columns of a table the name
  matches as a pattern (`a_b` and `axb`).
- `verify` no longer warns that it found no entities when they are mapped in `orm.xml`.

## [0.20.0-rc.1] - 2026-11-20

Release candidate for 0.20.0, for testing.

### Added
- `migrax.properties` in the project folder: Migrax's own settings file (`migrax.url`,
  `migrax.user`, `migrax.locations` and every other `migrax.*` key), for projects without
  `application.properties`, such as Python, Node.js or Go services with hand-written SQL. It
  wins over the application's files and loses to environment variables and options. It also
  marks the project folder, so commands find it from a folder below, also inside a repository
  whose root has a `pom.xml`. Without a database URL in such a project, the error now points
  to `migrax.url in migrax.properties` instead of a Spring setting.

### Fixed
- A `DATABASE_URL` or `DB_URL` that is not a JDBC URL, as applications in other languages set
  it (`postgres://...`, `sqlite:///...`), made every command fail with "No JDBC driver accepts
  URL", even with `migrax.url` set. Migrax now skips such a value and reads the next setting;
  `doctor` and the "No database URL found" error say it was skipped. A JDBC URL in these
  variables works as before.

### Security
- A password in a JDBC URL setting named `passwd`, `pass`, `pw`, `psw`, `pswd`,
  `passphrase` or `credential(s)` (for example `jdbc:postgresql://db/shop?passwd=...`) was
  shown in `doctor`, `status` and error messages; only `password`, `pwd`, `secret`, `key` and
  `token` were masked. These names are masked now too, and a failed connection with such a URL
  hides the driver's message, as it already did for the others. If you used such a setting,
  consider changing the password: this output can end up in CI logs and saved reports.

## [0.19.0] - 2026-11-19

The first stable release since 0.17.1. It contains everything in the release candidates
0.17.2-rc.1 to 0.19.0-rc.4 (each in the [changelog](https://migrax.org/project/changelog/)),
plus the fixes in this section. The main changes
since 0.17.1:

- `generate`, `check` and `plan` no longer wait for Maven or Gradle after an entity edit.
- PostgreSQL: a migration waits at most 5 seconds for a table that another session has
  locked (MXE117, `--table-lock-timeout`), so queries on that table don't queue behind it.
- `generate` asks whether to keep the data it drops, so a rollback can restore it; `rollback`
  warns about data its scripts can't bring back.
- `verify` starts its throwaway database in the version of yours.
- New lint rule MX018 (transaction control in a migration); `import` lists what still ties
  the project to the old tool; JSON output for `status`, `generate`, `plan` and `check`.
- Security: passwords stay hidden in more URLs and messages, the MCP server only reads files
  of the project, and the container image has the fixed Java (CVE-2026-114938), `apt`
  (CVE-2026-109518) and newer JDBC drivers.

### Security

- Migrax refuses table, column and constraint names with a line break or another control
  character (MXE118), whether they come from the entities, the schema file, the database
  (the first `generate`) or `.migrax/snapshot.json`. A line break in a name ended a comment
  line in the rollback script, and the rest of the name ran as SQL on `rollback`. Messages,
  errors, `plan`/`check`/`diff` reports, lint findings and `drift` show such characters as
  text (an escape character as `\u001b`) instead of sending them to the terminal.
- MySQL, MariaDB and TiDB: a backslash in a table or column comment, a table-generator
  sequence name or a text default of a schema file (read back through a MySQL or TiDB
  database) is now written as `\\`. These databases read `\'` as a quote inside the string, so a comment such
  as `x\'; DROP TABLE t; -- ` ended the string early and the rest ran as SQL, and a comment
  ending in `\` (`C:\temp\`) broke the migration.
- On PostgreSQL, a migration with a `COMMIT` hidden behind an `E'...'` string ending in `\'`,
  or after a name ending in `$$` (including a name with non-ASCII letters), was reported as
  MXE117 "Nothing was changed" when it then waited too long for a table lock, although the
  statements before the `COMMIT` were committed. It is now recorded as failed.
- `import` no longer shows values written in Groovy slashy strings (`/.../`, `$/.../$`) or
  triple-quoted strings, and shows a quoted `group:artifact` only where it is a dependency;
  elsewhere it says `flyway coordinate` or `liquibase coordinate`.

## [0.19.0-rc.4] - 2026-11-19

Release candidate for 0.19.0, for testing.

### Changed

- `generate --allow-destructive` without `--keep-data` now says which dropped tables and
  columns a rollback would bring back without their data. In a terminal it asks whether to keep
  that data in backup tables, and Enter keeps it; in CI, scripts and with `--no-input` it
  prints a warning and writes the migration as before. `generate --json` lists them in
  `dataNotKept`. When `generate` stops at drops (MXE108), its hint mentions `--keep-data`.
- `rollback` prints, before it runs, each change whose data its scripts can't bring back.

### Security

- The amd64 container image runs Java 21.0.13.1, which fixes CVE-2026-114938 (a memory
  overflow in Java's Base64 decoder on x86-64). The arm64 image is not affected.

## [0.19.0-rc.3] - 2026-11-18

Release candidate for 0.19.0, for testing.

### Added

- `lint` warns (MX018) about `BEGIN`, `START TRANSACTION`, `COMMIT` or `ROLLBACK` (and
  `END` on PostgreSQL and SQLite) written in a migration. Migrax already runs each migration in
  one transaction and records it there: after a `COMMIT`, a later failure can leave the first
  statements applied and the migration not recorded, and a `ROLLBACK` undoes them while the
  migration is still recorded as applied. Blocks, procedure bodies, savepoints and migrations
  marked `-- migrax:no-transaction` are not affected.
- `migrax import flyway|liquibase` now lists what still ties the project to the old tool:
  its dependencies and build plugins (Maven, Gradle, version catalog) and its settings in
  `application*.properties` / `.yml`, each with file and line, and the `migrax.*` key that
  replaces a setting where there is one. A forgotten dependency would keep the old tool
  migrating at startup next to Migrax. Setting values are never printed.
- `status --json` names each migration's `file`, relative to the project folder, so editors
  and scripts open the right file when two modules have a migration with the same name.
- `generate --json` prints one result object: the changes (with `destructive`), the possible
  renames with the option and value that keep the data, the files created, the contract
  migrations waiting in `.migrax/pending/`, and the columns `--keep-data` can't keep. It never
  asks questions. When it stops at drops (MXE108), the error object still lists the changes and
  renames. Editors no longer have to read the text output.

### Changed

- PostgreSQL: a migration now waits at most 5 seconds for a lock that another session holds,
  instead of waiting without end while every other query on that table waits behind it. A
  migration that runs in a transaction (with no `COMMIT` or `ROLLBACK` of its own) and stops
  this way changed nothing, is not recorded as failed (error MXE117), and runs again with the
  next `migrate`. Change the limit with
  `--table-lock-timeout`, `MIGRAX_TABLE_LOCK_TIMEOUT` or `migrax.table-lock-timeout`; `0`
  waits without end as before. One migration can set its own with `SET lock_timeout` in its
  file. Migrations marked `-- migrax:no-transaction` (such as `CREATE INDEX CONCURRENTLY`)
  keep the connection's own value. `rollback` uses the same limit.
- `migrax-junit` now depends on JUnit 5.14.4 (was 5.11.4).

### Fixed

- A `--lock-timeout` or `migrax.lock-timeout` too large to count now stops with a clear
  "too long" error instead of a Java message.

### Security

- Container image: SQLite driver 3.47.1.0 to 3.54.1.0 (its bundled SQLite versions have known
  vulnerabilities) and SQL Server driver 13.6.1 to 13.6.2.

## [0.19.0-rc.2] - 2026-11-06

Release candidate for 0.19.0, for testing.

### Fixed

- Security: the container image upgrades `apt` and `libapt-pkg7.0` to fix CVE-2026-109518,
  which the base image still had.

## [0.19.0-rc.1] - 2026-11-05

Release candidate for 0.19.0, for testing.

### Fixed

- `lint` on SQL Server and Oracle now reports MX015 (info) for a `CREATE INDEX` on an existing
  table without `ONLINE`. Before, the rule never reported anything.
- `--schema` or `--schemas` on a database without schemas now names that database in the
  error and tells you to remove the option.
- Oracle: `drift` and the first `generate` no longer fail with ORA-20000 when the
  schema has a table with a quoted mixed-case name. Reading the schema also no longer makes
  Oracle gather fresh table statistics.
- H2, Derby, HSQLDB and Oracle: a schema named in lower case (`migrax.schema=app`) finds the
  schema created without quotes (stored as `APP`) instead of no tables. On every database, a
  schema name whose case differs from exactly one existing schema now finds that schema.
- MySQL, MariaDB and TiDB: reading a schema by name through the Java API
  (`DatabaseSchemaReader.read(connection, "other")`) reads that database instead of the
  connection's default one.
- Oracle: `clean --schema` lists and drops the sequences of the named schema instead of the
  login user's own.
- Security: the MCP tool `show_migration` only reads files in the migration folders. Before,
  it printed any file the user could read, such as `.env` or `application.properties`, so
  database passwords could reach the AI client. A link to a file outside those folders is
  refused too. `migrax sql` has a new `--migrations-only` option for the same limit.
- `clean --schema` and `backups --schema` use one schema name for listing and dropping. When
  two Oracle schemas differed only in case, they could list one and drop the tables of the
  other; they now stop with an error. Both also find a schema by a name that differs only in
  case, as the other commands do.
- Security: every MCP tool refuses to run when a migration or rollback script links outside the
  migration folders. Before, `verify` could show the linked file's content in a database error.
- `--schema` no longer reads `_` and `%` as wildcards: `tenant_1` could also list the tables of
  `tenantx1`, so a preview showed the wrong tables and a real run could stop halfway.
- `--schemas` finds the history table of the schema it names, not of one that matches `_`.
- `clean --schemas` checks every schema before it drops anything.
- `migrate --sql` quotes a schema name that needs it, so it stays one name in the script. On
  PostgreSQL a mixed-case name keeps its case, as it does when Migrax runs the migration itself.
- Security: a password no longer appears when the driver can't parse the URL. MySQL's error
  quoted the URL's user and password, and PostgreSQL's driver logged them to the error output.
  When the URL may hold a password, the driver's message is now always hidden, because a driver
  can quote any piece of it. An `@` in a URL setting counts, as in `?user=me@server`, since it
  can't be told from a password. Set the user and password separately from the URL to see the
  message. The error still gives its code and SQL state.
- Security: more passwords in a URL are hidden in output. Everything after a `password=` value
  or other secret setting is now hidden too, because a password can hold the `;` or `&` that
  ends a setting: `jdbc:mysql://db/shop?password=x&ssl=true` shows as
  `jdbc:mysql://db/shop?password=***`. A password stays hidden when the user name has an `@` or
  `/` (`//me@server:password@host`), in an Oracle URL with no host, in a URL with a mistyped
  `//` or a `/` typed for the `:`, and behind a wrapper driver. So a URL like
  `//db/shop?user=me@corp.com` shows less than before. `clean` names the database it is about
  to empty, since the URL may not show it.
- `verify` warns when it found no entities, instead of only saying the schema matches them.
- Security: `verify --verbose` no longer prints a password in the URL through Hibernate's log
  (when Hibernate logs through java.util.logging, as it does in the CLI).
- Security: through MCP, a schema file must be a `.sql` file in the project. Before,
  `migrax.schema-file=.env` could show that file's content in a database error.
- A JDBC URL with an empty user name (`jdbc:mysql://:password@db`), or an unquoted Oracle
  password containing `@`, no longer shows the password in output.
- Values of settings ending in `token` in a JDBC URL (for example SQL Server's `accessToken=`)
  are hidden in output, like a password.

## [0.18.0-rc.2] - 2026-11-02

Release candidate for 0.18.0, for testing.

### Changed

- `generate`, `check`, `plan` and the other commands that read entities no longer wait for
  Maven or Gradle after you edit an entity: Migrax compiles the project's Java sources itself
  with the JDK's compiler (in a typical Hibernate project, `generate` after an edit went from
  about 9 seconds to about 4). The classes go to `.migrax/classes`; the project's own
  `target/classes` or `build/classes` is never written. The build tool still runs when a build
  file changed, a source file was deleted, the project has Kotlin sources or annotation
  processors such as Lombok, the code doesn't compile, the project was built outside Migrax
  since, or Migrax runs on a JRE without a compiler. Set `MIGRAX_QUICK_COMPILE=false` to
  always use the build tool.

### Fixed

- `--json` output (and the MCP server's replies) writes characters outside ASCII as `\u`
  escapes, so an entity, table or column name like `Kündé` arrives intact when the output is
  piped on Windows. Before, Windows wrote those characters in its own code page, which is not
  valid UTF-8, and JSON readers such as the IntelliJ plugin got garbled names.
- The `--rename` and `--rename-table` hints put a name in single quotes when it has
  characters a shell would interpret, so pasting the hint into a POSIX shell (or PowerShell)
  can't run part of a name as a command.

## [0.18.0-rc.1] - 2026-10-31

First release candidate for 0.18.0, for testing: it includes everything in 0.17.2-rc.3, adds
the entity class to the JSON of `plan` and `check`, and makes `generate` ask about the most
likely rename first. It is not on Maven Central: use the CLI from the Download page or the
container image `ghcr.io/fsmutimeer/migrax:0.18.0-rc.1`.

### Added

- `plan --json` and `check --json` name the entity class and the column of each change
  (`entity`, `column`), so an editor can point at the class that needs a migration. `check
  --json` also lists each change as an object in `operations`; `changes` stays as it was.
  `entity` is filled when the entities are read with Hibernate 5 or newer or by annotation
  scanning, and is null for the other readers for now, and for join, collection and secondary
  tables.

### Fixed

- When a column disappears and several new columns of the same type appear, `generate` now
  asks about the most similar one first (`name` -> `full_name` before `name` -> `country`)
  and, after a "no", asks about the next one. Before, it asked only about the first new column
  in the table, and the "Possible rename" hint printed without a terminal pointed at that one
  too. At most three questions are asked per column, and Migrax stops asking when the input
  ends (Ctrl-D).
- The container image is built on a newer `eclipse-temurin:21-jre`, which fixes
  CVE-2026-111497 in the operating system's Brotli library (`libbrotli1`).

## [0.17.2-rc.3] - 2026-10-28

Third release candidate for 0.17.2, for testing: fixes the last two findings of the security
review of rc.2. It is not on Maven Central: use the CLI from the Download page or the container
image `ghcr.io/fsmutimeer/migrax:0.17.2-rc.3`.

### Fixed

- A password with a raw `@` in a `//user:password@host` URL is now hidden whole, and so is the
  second password of a multi-host URL (`//u1:p1@h1,u2:p2@h2`). Before, the part after the first
  `@` showed in `doctor`, `status`, connection errors and the other places that print the URL.
- Hiding the password in a very long, unusual JDBC URL no longer takes seconds (26 seconds
  measured for a 160 KB URL, 11 seconds for a 150 KB Oracle one; now under 30 milliseconds).

## [0.17.2-rc.2] - 2026-10-28

Second release candidate for 0.17.2, for testing: fixes from the security review of rc.1. It is
not on Maven Central: use the CLI from the Download page or the container image
`ghcr.io/fsmutimeer/migrax:0.17.2-rc.2`.

### Changed

- The throwaway database that `verify` and a schema file start in Docker is now reachable only
  from your own machine (port published on 127.0.0.1). Before, other machines on the same
  network could connect to it while it ran, with its fixed password.
- To pick the version of its throwaway PostgreSQL, MySQL or MariaDB database, `verify` connects once
  to the database configured for the project (URL from the environment or the application's config)
  when you give neither `--url` nor `--image`. It only reads the server's version, and it moves on
  to the version recorded in the snapshot, or the default image, when the server can't be reached.
- When the configured database doesn't answer, `verify` now waits at most 10 seconds while
  asking it which database and version it is, instead of the driver's default (21 to 36 seconds
  measured on MySQL). A connect timeout in the JDBC URL is kept. Other commands still wait as
  long as the driver does, so a slow server is never taken for another database.

### Fixed

- The database password was shown in plain text when the JDBC URL carried it:
  - `clean` printed the URL as it was, with any password in it.
  - `diff`, `environments` and the MCP server's `environments` tool (which sends it to the AI
    assistant), as well as `doctor`, `status`, `init`, the `report` HTML file, `@MigraxTest`
    and connection error messages, missed some forms: Oracle's `user/password@host` (also
    quoted), a SQL Server password in braces that contains `;`, and a password containing
    `@` in a URL with a port.

  These are now shown as `***`, as are MySQL's `password1=` to `password3=`, SQL Server's
  `pwd=`, `keyStoreSecret=` and `aadSecurePrincipalSecret=`, and an SQLCipher `key=` in a
  SQLite URL. Such output often
  ends up in CI logs and kept reports: if you used these URL forms, consider changing the
  password.
- `new` and `generate` numbered the next migration wrongly after a migration with a number above
  2147483647, such as `4294967297_x.sql`: the number wrapped around, so the new file could get
  a small number and run before the others, and a numbered file that long made `generate` stop
  with an error. They now count on from any number, also from date-style ones such as
  `V20261027120000__x.sql`. The refusal of Java migrations numbered above 1073741823 in
  0.17.2-rc.1 is gone too: such a number is simply followed.
- With several databases, `migrax new --java --database <name>` and the CLI's Java migrations
  for that database used the package `db.migration` of the default database. They now use
  `db.<name>`, as the startup integrations and the documentation do. If you keep that
  database's Java migrations in `db.migration`, set `migrax.databases.<name>.java-package`.
- The Java migration package (`--java-package`, `migrax.java-package`) is refused when it
  contains invisible characters such as control characters, which Java allows in names but
  which hide in folder names.
- `verify` stopped with `error[MXE000]: For input string: ...` when the server version recorded
  in `.migrax/snapshot.json` was a number too large to read, for example in a hand-edited
  snapshot. It now ignores that version and uses the default image.

## [0.17.2-rc.1] - 2026-10-27

Release candidate for 0.17.2, for testing: Java migration numbering, the order of column drops,
verify in the server's version and the Quarkus startup metrics. It is not on Maven Central: use
the CLI from the Download page or the container image `ghcr.io/fsmutimeer/migrax:0.17.2-rc.1`.

### Changed

- `verify` starts its throwaway PostgreSQL, MySQL or MariaDB container in the version of your
  database server when Migrax can reach it, as reading a schema file already did, so the
  migrations are proven on the version they will run on. Before, it always used its default
  image (`postgres:16-alpine` for PostgreSQL). `--image` still picks another one.
- `generate` and `diff` now drop columns after adding and changing the table's other columns.
  MySQL, MariaDB, Oracle and H2 commit each schema change at once, so when a later statement
  of a migration failed, for example making a new column NOT NULL while it still has empty
  rows, the old column and its data were already gone. Now the migration stops while they are
  still there. The order of the summary lines changes the same way, and so can the name of
  the generated file.

### Fixed

- `generate` gave its file the number of a Java migration written with `migrax new --java`
  when that number was the highest one, because it counted only SQL files. Both migrations
  then ran in an order nobody chose (the SQL file first). Java migrations now count, and
  `generate`, `check` and `doctor` report a SQL file and a Java migration that share a number,
  with how to fix it: rename the one that is not applied yet. A project that already has such
  a pair fails `check` (exit code 1) until then, unless both are applied in its database.
- `migrax new --java` refuses a `--java-package` or `migrax.java-package` that is not a Java
  package name. A value such as `/tmp/x` or `..x` made it write the class outside the project.
  With a comma list of packages, the class goes into the first one.
- Quarkus: the `migrax.migrations.applied` and `migrax.migrations.failed` counters and the
  `migrax.run` timer of the migrations at startup could stay at 0 in the application's
  registries (Prometheus, OTLP, ...), depending on the order in which Quarkus ran its startup
  steps. They now always count the startup run.

## [0.17.1] - 2026-10-25

### Added

- Every GitHub release lists the libraries it contains in `migrax-<version>-sbom.cdx.json`
  (CycloneDX), and each of its files has a signed record of the workflow run that built it:
  `gh attestation verify <file> -R fsmutimeer/migrax` checks it. The container image carries
  its own software list and build record in the registry. See Download > Check your
  download.

### Fixed

- Renaming a table no longer needs `--allow-destructive`. Hibernate's foreign key names
  contain the table name, so `generate --rename-table` (or answering "yes" to "Did you
  rename table ...?") dropped the old key and added it again under its new name, and the drop
  was counted as a destructive change. A foreign key that comes back unchanged under a new
  name in the same migration is no longer destructive; one that is really removed or changed
  still is. It is listed as "rename foreign key ..." (`"kind": "rename_foreign_key"` in
  `plan --json` and `diff --json`). On PostgreSQL, CockroachDB, YugabyteDB and H2 the
  migration renames the key (`RENAME CONSTRAINT`); other databases drop it and add it again,
  which checks every row.
- SQLite: the rollback of a table rename lost the other changes to that table (a renamed
  foreign key, a changed column). SQLite makes them by rebuilding the table, and the rollback
  looked the table up under the name it gives back only afterwards, so the rebuild was left
  out without a word. It is now rebuilt under that name, and a table that can't be found stops
  `migrax generate` with an error instead.
- Oracle: making a NUMBER column smaller (fewer decimals or fewer digits before the point,
  `bigint` to `integer` included) failed with ORA-01440 once the table had rows, in a
  migration or in the rollback of one that made it larger. Oracle allows that only on an
  empty column, so the change now goes through a new column: first a check that every value
  fits unchanged (a value with too many digits or decimals stops the migration with a message
  saying how many, before the column is changed, and so does an index, constraint or column
  grant made by hand that dropping the column would remove), then the new column is added, a
  trigger keeps it up to date while the application goes on writing, the values are copied
  and checked once more, the old column is dropped (writes fail for a moment there) and the
  new one gets its name, default, NOT NULL and comment. The table is rewritten and the column
  moves to its end; the migration account needs `CREATE TRIGGER`. Columns in a key, index,
  unique constraint or check, and identity columns, keep the plain change, which Oracle
  still refuses once they have values (see Reference > Limitations).

### Security

- Container image: newer JDBC drivers without known vulnerabilities. PostgreSQL 42.7.5 to
  42.7.14 (could fall back to weaker authentication despite `channelBinding=require`, and a
  server could make it spend CPU on SCRAM), MariaDB 3.5.1 to 3.5.11 (could send the password
  in clear text to a server in the middle), SQL Server 12.8.1 to 13.6.1 (did not check some
  input from the server well enough). URLs with `encrypt` and `trustServerCertificate` work
  as before (tested on SQL Server 2022). The CLI download bundles no drivers and is not affected.
- Container image: the base images are pinned to exact versions, so every build of a release
  ships the same thing, and `/usr/bin/pebble`, a program of the base image that Migrax never
  runs and that scanners report, is removed.
- The published POMs no longer name library versions with known vulnerabilities
  (Micrometer, OpenTelemetry, Spring Boot). Migrax never bundled them: your application keeps
  its own versions, and the framework versions Migrax works with are unchanged.
- The GitHub Action (`uses: fsmutimeer/migrax@...`) runs the actions it uses at exact
  commits instead of version tags, so a moved or compromised tag can't change what runs in
  your workflow.

## [0.17.0] - 2026-10-22

### Added

- Spring Data JDBC: projects without JPA that use Spring Data JDBC (3.0 to 4.1, Spring Boot 3.0
  to 4.1) get `generate`, `check`, `verify`, `drift` and the startup migration like JPA
  projects. Migrax reads Spring Data JDBC's own mapping, without a database: aggregate roots
  are the classes with `@Table` and the types of repositories, and their child tables get the
  back-reference and key columns Spring Data JDBC names (`@MappedCollection`), with a foreign
  key to the parent. Found by itself when the project has no JPA entities, or chosen with
  `--extractor spring-data-jdbc`. Names written in `@Table` or `@Column` keep their letter case
  where an unquoted name would get another one (lower case on H2, Oracle, HSQLDB and Derby,
  capitals on PostgreSQL), as Spring Data JDBC sends them quoted. See Reference >
  Entity readers.
- Micronaut Data JDBC and R2DBC: projects with `@MappedEntity` entities (Micronaut Data 4 and
  5) get `generate`, `check`, `verify` and `drift` like JPA projects. Migrax reads the mapping
  Micronaut's annotation processor compiled, without a database, and follows Micronaut Data's
  rules for names, join tables, embedded values and generated ids (identity, sequences, UUIDs).
  Found by itself when the project has no JPA entities, or chosen with
  `--extractor micronaut-data`. Micronaut 5 projects need Migrax running on Java 25; Migrax
  names the Java a project needs when it can't load its classes. See Reference > Entity
  readers.
- `migrax environments`: every environment's migrations side by side, read-only. For each
  `migrax.environments.<name>.url` (dev, staging, production, ...) it shows how many migrations
  are applied and pending, the last one applied and whether the schema drifted from the
  snapshot; `-- migrax:env` migrations count only where they run. All databases are asked at
  once with `--timeout`, so one that doesn't answer only marks its own row. Exit code 1 when an
  environment can't be reached or a migration failed, changed or is missing there, 2 on drift;
  `--json` for dashboards. Error `MXE116` when none is configured. See Guides > Comparing
  databases.
- Migrations from a SQL file instead of entities: with `migrax.schema-file=db/schema.sql`
  (`--schema-file`, `MIGRAX_SCHEMA_FILE`, or `migrax.databases.<name>.schema-file`), a project
  without JPA entities keeps its tables as they should be in one SQL file, and `generate`
  writes the migration and its rollback script from the changes, with rename questions, lint
  and `--zero-downtime` as for entities. `plan`, `check`, `verify` and `doctor` read the file
  too. Migrax reads it by applying it to a throwaway database (in memory, Docker, or an empty
  one given with `--scratch-url`) and keeps what it read in `.migrax/schema-model.json`, so
  `check` in CI needs no Docker while the file is unchanged. A statement that fails is named
  with its line (error `MXE115`). On PostgreSQL, MySQL and MariaDB the throwaway database runs
  the server's own version, so a file written by `pg_dump --schema-only` or
  `mysqldump --no-data` applies as it is. See Guides > SQL migrations for any language and
  Guides > Schema file from your ORM (SQLAlchemy, Drizzle, and any ORM through a dump).

### Fixed

- `migrax clean` drops tables and sequences whose names keep their letter case: names with
  capitals on PostgreSQL, or lower-case names created in quotes on H2 and Oracle. Before, it
  stopped with "table does not exist".
- The Spring Boot starter now works on Spring Boot 4. Spring Boot 4 moved the classes the
  starter was ordered against, so it didn't run at all: no migrations at startup, and a JPA
  application with `ddl-auto=validate` failed with a missing table. The `migrax` health
  component works with Spring Boot 4's Actuator too.
- `migrax-micronaut` now works on Micronaut 4.0 to 4.9. Before, those versions skipped it
  without an error: no migrations at startup, and the application failed on a missing table.
  Micronaut 4.10 and 5 work as before.

## [0.16.0] - 2026-10-19

### Added

- Drift at startup: `migrax.drift.check=warn` or `fail` makes the application compare the
  database with the schema its migrations produce when it starts, in the Spring Boot, Quarkus,
  Micronaut, Helidon and Jakarta EE integrations (`migrax.databases.<name>.drift.check` per
  database). `warn` logs every difference, `fail` stops the start; the default is `off`. The
  build puts `.migrax/snapshot.json` into the application: the Quarkus extension (also native)
  and the Gradle plugin do it by themselves, Maven with the new goal `migrax:package-snapshot`.
  See Guides > Production safety > Drift at startup.

### Changed

- `history` and `pending` can't be names of further databases (`migrax.databases.<name>`): the
  `migrax` command keeps the default database's files in `.migrax/history/` and
  `.migrax/pending/`, next to each further database's `.migrax/<name>/`.
- `migrax-integrations` and `migrax-quarkus-parent` are no longer published to Maven Central:
  they only group modules for the build, and no published artifact refers to them.

## [0.15.0] - 2026-10-19

### Added

- Several databases per application: a block `migrax.databases.<name>.*` (data source,
  folders, Java package, schemas, placeholders) migrates a further database at startup, in the
  Spring Boot, Quarkus (also native), Micronaut, Helidon and Jakarta EE integrations. Health
  checks report every database. See Guides > Several databases.
- `--database <name>` on every command that works on a project (and `-Dmigrax.database` for
  the Maven goals, `MIGRAX_DATABASE`): the command works on that database, with its own
  connection, folders, entity package (`migrax.databases.<name>.package`) and snapshot in
  `.migrax/<name>/`. The default database no longer reads the entities of another database's
  package.

### Changed

- Every metric has the tag `database` (`default`, or the name of a further database), and
  spans the attribute `migrax.database`. Queries without the tag keep working.
- A migration folder without a prefix (`migrax.locations=db/sql`, `--locations db/sql`) is now
  a classpath folder (under `src/main/resources`) for the `migrax` command and the Maven and
  Gradle goals too, the same as when the application migrates at startup. Before, the command
  looked for it in the project folder. Write `filesystem:db/sql` for a folder outside the
  resources; absolute paths are unchanged.

## [0.14.0] - 2026-10-18

### Added

- `migrax.migrate-at-startup=false` in the Spring Boot, Quarkus, Micronaut, Helidon and Jakarta
  EE integrations: the application starts without migrating, for teams whose pipeline or DBA
  runs the migrations, and logs what is pending; the health check keeps reporting.
- Gauge `migrax.migrations.pending` (`migrax_migrations_pending`): how many migrations wait to
  run, in the same integrations when the application has Micrometer. Off with
  `migrax.metrics.enabled=false`. See Guides > Metrics and tracing.
- `migrax diff <source-url>`: compares the schema of another database of the same kind (for
  example staging) with the project's database and lists the changes that would make it match;
  `--sql` prints them as a script, `--json` for tools, exit code 2 when they differ. Also
  `mvn migrax:diff`. See Guides > Comparing databases.
- GitLab CI and Bitbucket Pipelines templates: `check`, lint of new or changed migrations, the
  HTML report as an artifact, and a comment on the merge or pull request (updated on each
  pipeline). See Guides > Continuous integration.
- Published on Maven Central: the library and Maven plugin `org.migrax:migrax`, the framework
  integrations, `migrax-junit` and the Gradle plugin `org.migrax`, with sources, javadoc and
  signatures. Builds no longer need to install Migrax from the source first.

### Changed

- Migrax is now licensed under the Apache License 2.0 (with a `NOTICE` file). Releases up to
  0.13.0 keep the MIT License they were published with.

### Fixed

- `generate` no longer drops and re-adds a check constraint whose condition differs only in
  spacing or in parentheses around the whole condition (databases store conditions their own
  way, for example Derby).
- Check conditions read from MySQL keep valid SQL quotes (MySQL reports `''` as `\'\'`), and
  MySQL, MariaDB and TiDB primary keys are no longer named `PRIMARY` when Migrax writes them
  back.

## [0.13.0] - 2026-10-16

### Added

- Metrics and tracing of migrations at startup: Micrometer metrics (`migrax.run`,
  `migrax.migration`, `migrax.migrations.applied`/`failed`, `migrax.lock.wait`) and
  OpenTelemetry spans (`migrax migrate` with a `migrax migration` span each), recorded by the
  Spring Boot, Quarkus, Micronaut, Helidon and Jakarta EE integrations when the application has
  a `MeterRegistry` or an `OpenTelemetry`. Turn them off with `migrax.metrics.enabled=false` or
  `migrax.tracing.enabled=false`. `MigrationListener` beans hear every run too, and the Java API
  takes listeners with `listener(...)`. See Guides > Metrics and tracing.
- Preconditions: a `-- migrax:require` line makes a migration check the database before it
  runs (`table-exists`, `table-missing`, `column-exists`, `column-missing`, or `sql <query>`).
  An unmet condition stops the run (MXE114), or with `else skip` records the migration without
  running it. `status` and `migrate --dry-run` show the conditions of pending migrations;
  `migrate --sql` checks them for the first migration and stops before later ones.

## [0.12.0] - 2026-10-16

Four more databases: YugabyteDB, TiDB, HSQLDB and Apache Derby.

### Added

- YugabyteDB (2024.2 and newer), the 9th database: dialect `yugabytedb`, reached with the
  PostgreSQL driver (recognized from the server) or YugabyteDB's own driver. It writes
  PostgreSQL's SQL; the migration lock is PostgreSQL's advisory lock from 2025.1 on and a row
  in `migrax_lock` before. `verify` starts a throwaway YugabyteDB container, and
  `--zero-downtime` works as on PostgreSQL.
- TiDB (7.5 and newer), the 10th database: dialect `tidb`, reached with the MySQL driver and
  recognized from the server. It writes MySQL's SQL; check constraints need
  `tidb_enable_check_constraint` (`migrax doctor` warns when it is off), `--keep-data` backs up
  with `CREATE TABLE ... LIKE`, and `--zero-downtime` can't split renames (no triggers or
  writable views). `verify` starts a throwaway TiDB container.
- HSQLDB (HyperSQL 2.7 and newer), the 11th database: dialect `hsqldb`, recognized from
  `jdbc:hsqldb:` URLs. The migration lock is a row in `migrax_lock`, so it also holds across
  processes for file and server databases; `verify` replays the migrations in memory.
- Apache Derby (10.16 and newer), the 12th database: dialect `derby`, recognized from
  `jdbc:derby:` URLs. Type changes Derby can't make in place rebuild the column, comments are
  left out (Derby keeps none), and `verify` replays the migrations in memory.

## [0.11.0] - 2026-10-16

Zero-downtime changes and an HTML report.

### Added

- `generate --zero-downtime` splits a change so the old and the new application version can
  use the database at the same time: an expand migration for this release (new columns still
  nullable, a renamed column copied and kept equal to the old one by a trigger, a renamed
  table's old name kept as a view, wider types) and a contract migration for the next release
  (drops, NOT NULL, narrower types, new constraints). The contract migration waits in
  `.migrax/pending/` until `generate --contract` adds it to the migration folder. Column
  renames need PostgreSQL, MySQL, MariaDB or Oracle; table renames also work on SQL Server.
  See Guides > Zero-downtime changes.
- `migrax report` (and `mvn migrax:report`) writes one HTML page for reviews and CI
  artifacts: the schema with a diagram, entity changes without a migration, every migration
  with its status and lint findings, and drift. The GitHub Action uploads it as the artifact
  `migrax-report` and links it from its pull request comment (`report: false` turns it off).

### Changed

- Lint rules MX007 (drops) and MX008 (renames) name `generate --zero-downtime` as the fix.

## [0.10.0] - 2026-10-16

A Java API, and a JUnit 5 extension that checks migrations against the entities.

### Added

- A Java API, `org.migrax.api.Migrax`: `Migrax.configure().dataSource(ds).load()`, then
  `migrate()`, `status()`, `rollback(steps)`, `rollbackTo(version)`, `validate()` (do the
  entities match the database?) and `testRollbacks()`. The startup integrations run on it.
- `migrax-junit`, a JUnit 5 extension: `@MigraxTest` migrates a test database (H2, a
  `DataSource` or a Testcontainers container) before the tests and fails them when the
  entities don't match the migrated schema. With `rollbacks = true` it also tests every
  rollback script. See Guides > Java API and JUnit tests.

## [0.9.0] - 2026-10-15

Every rollback script tested on its own, and Oracle 23ai support.

### Changed

- `verify` tests every rollback script on its own: it rolls the migration back, applies it
  again and checks that the schema is the same, and it names the script when that fails.
  Before, it only checked the end result, which missed a script that left something behind
  when an older script removed it anyway (an index on a table dropped later).

### Fixed

- On Oracle 23ai, `boolean` fields become `boolean` columns, as Hibernate expects there,
  instead of `number(1,0)`. Migrax asks the database for its version and records it in the
  snapshot for commands that run without a connection. Older Oracle versions keep
  `number(1,0)`.
- `verify` without `--url` works on Oracle: the throwaway container's port was never
  published, so it could not connect. It now starts Oracle Free 23ai for a 23ai project and
  Oracle XE 21 otherwise, with its own user instead of `system`.
- `verify` on Oracle no longer reports Hibernate's temporary tables (`hte_...`) as left
  behind after rolling everything back: schema validation doesn't create them anymore.
- With Oracle's JDBC driver 23, a failed connection no longer prints the driver's trace (a
  stack trace with the `PATH` and Java settings) to the console; `--verbose` still shows it.

## [0.8.0] - 2026-10-15

Hibernate 4.0 and 4.1 read through their own mapping, and installs with Homebrew and Scoop.

### Added

- Hibernate 4.0 and 4.1 projects are read through Hibernate's own mapping, like 4.2 and newer,
  and `verify` has them validate the schema. Both versions are tested on every change.
- Install with Homebrew on macOS and Linux (`brew install fsmutimeer/migrax/migrax`) or with
  Scoop on Windows (`scoop bucket add migrax https://github.com/fsmutimeer/scoop-migrax`, then
  `scoop install migrax`). Every stable release updates both.

### Changed

- The Migrax GitHub Action uses `actions/setup-java@v6` and `actions/github-script@v8`, which
  run on Node 24, so workflows that use it no longer show Node 20 deprecation warnings.

## [0.7.0] - 2026-10-15

The 0.7 release removes three more limitations: `--schemas` works on SQL Server, `--keep-data`
keeps data of tables without a primary key, and Hibernate 4.2 and 4.3 are read through their
own mapping.

### Added

- `--schemas` works on SQL Server. SQL Server can't switch a connection to another schema, so
  Migrax names the schema instead: each schema gets its own `migrax_history`, and in a project
  that sets `migrax.schemas`, `generate` writes every table as `${migrax.schema}.<table>`.
  `migrate`, `status`, `rollback`, `migrate --sql`, `clean` and the startup integrations all
  work per schema.
- `${migrax.schema}`: a built-in placeholder for the schema a migration runs in, on every
  database.
- Lint rule MX017: on SQL Server with `migrax.schemas`, a table without its schema in front.
- `generate --keep-data` keeps dropped and narrowed columns of tables without a primary key.
  It finds the rows again by a unique key whose columns are NOT NULL, or else by all their other
  columns; `generate` warns in that case, because rows that are the same in every other column
  get one value back for all of them.
- Hibernate 4.2 and 4.3 are read through their own mapping, like Hibernate 5 and newer, and
  `verify` has them validate the schema. Spring Boot 1's `spring.jpa.hibernate.naming-strategy`
  is read too. Older versions are still read from their annotations.

## [0.6.1] - 2026-10-14

### Fixed

- Oracle packages, package and type bodies, and anonymous blocks (`BEGIN ... END;`,
  `DECLARE ... BEGIN ... END;`) no longer need a line with only `/` after them: Migrax finds
  where they end, as it already did for procedures, functions and triggers.
- PostgreSQL and CockroachDB: a `migrate --sql` script run with psql recorded `applied_at` in
  the server's time zone, so `migrax status` could show it hours before the migrations Migrax
  applied itself. The script now records the time in the same zone as Migrax.
- `verify`: when a migration fails on the throwaway database, the error says that the migration
  fails on an empty database and what to check. It used to give the advice for a real database
  (inspect it, repair, resume), which doesn't apply there.

## [0.6.0] - 2026-10-14

The 0.6 release removes most of Migrax's limitations: EclipseLink and OpenJPA are read through
their own mapping like Hibernate (now from 5.0), Quarkus migrates before Hibernate and in native
executables, Jakarta EE servers migrate their own data sources, and `--keep-data` rollbacks
restore dropped data.

### Added

- Quarkus: `migrax-quarkus` is now a Quarkus extension. It applies the migrations before
  Hibernate starts, so `quarkus.hibernate-orm.schema-management.strategy=validate` works, and it
  runs in native executables. The dependency stays the same; Quarkus fetches the new
  `migrax-quarkus-deployment` artifact itself. The readiness check is added only when the
  application has the health extension, so the build warning about `HealthCheck` is gone.
  Migrations are listed when the application is built: set `migrax.locations` before the build.
- `generate --keep-data` keeps the data a migration drops, and its rollback script restores it:
  a dropped table is renamed to a `migrax_backup_*` table and renamed back, and a dropped or
  narrowed column is copied there with the table's primary key and filled again row by row.
  The new `migrax backups` command lists the backup tables and drops them (`--drop`, `--yes`).
  Tested on all 8 databases.
- OpenJPA: projects that use OpenJPA (Apache TomEE's JPA provider) are read through OpenJPA's
  own mapping too: its names, the indexes it puts on foreign keys, identity columns, sequences
  and `OPENJPA_SEQUENCE_TABLE`. Tested with OpenJPA 3.2 and 4.1, and on PostgreSQL and MySQL;
  `--extractor openjpa` forces it.
- EclipseLink: projects that use EclipseLink are read through EclipseLink's own mapping, as
  Hibernate projects are through Hibernate's: its names, its join and collection tables, and
  its id strategies, including the `SEQUENCE` table and rows a plain `@GeneratedValue` needs.
  Before, they were read with Hibernate's rules and EclipseLink failed at runtime. Tested with
  EclipseLink 2.7, 3.0 and 4.0, and on PostgreSQL and MySQL. `--extractor eclipselink` forces
  it. The database reader also recognizes H2's `BINARY LARGE OBJECT` and `CHARACTER LARGE
  OBJECT` columns, which made the first `generate` change `@Lob` columns on H2.
- Jakarta EE: the new `migrax-jakarta-ee` integration applies the migrations when the
  application starts on the server, to the data source `persistence.xml` names as the server
  provides it (or `migrax.datasource`), so the connection isn't configured twice. Tested on
  WildFly and Payara. Migrations and Java migrations are also found in WildFly's virtual file
  system.
- Hibernate 5.0 to 5.3 are read through their own mapping and validate the schema in
  `verify`, like 5.4 and newer, instead of annotation scanning. 5.0 to 5.2 need JAXB in the
  project on Java 11 and newer; without it Migrax falls back as before and says what is
  missing. The Hibernate compatibility tests now cover 19 versions.
- SQL Server migrations can repeat a batch with `GO 5`, as in SQL Server's own tools.
- `migrate --sql` works with `--schemas`: the script has a section per schema that switches to
  it first. When a Java migration is pending, the script now stops before it and says how to
  go on, instead of refusing to write anything.
- CockroachDB: a migration that changes a column type in a way CockroachDB can't do in place
  (anything but widening) turns on CockroachDB's setting for it and runs outside a
  transaction, as CockroachDB requires. Before, such migrations failed until edited by hand.
- `migrax doctor` warns when the entities declare check constraints and the server is MySQL
  before 8.0.16, which accepts them without enforcing them.
- Procedures, functions and triggers no longer need `GO`, `DELIMITER` or `/` lines: Migrax ends
  the statement with the `END` that closes the body's first `BEGIN`. Scripts with those lines
  work as before. New lint rule MX016 warns when a body has an unmatched `BEGIN` and so takes
  in the statements after it.

### Fixed

- The first `generate` on an existing database saw a fixed-length `BINARY(n)` column as
  `varbinary` and wrote a change for it, for example for the `binary(255)` columns Hibernate 5
  writes on H2. The database reader now keeps the column's real type.
- On a database Hibernate created, an `@Check` without a name was added a second time by the
  first `generate`, because the database had given the existing check a name of its own.
  Migrax now recognizes the check by its condition and keeps the database's name.

## [0.5.0] - 2026-10-14

The 0.5 release: check constraints and comments in generated migrations, stored procedures and
triggers in SQL migrations, and more control over what `migrate` runs and where.

### Added

- `generate` writes check constraints and comments: Hibernate's `@Check`, `@Checks` and
  `@Comment`, and the `check` and `comment` attributes of Jakarta Persistence 3.2's `@Table`
  and `@Column`, on all 8 databases (SQLite keeps no comments). A changed condition drops the
  old check and adds the new one, and `--safe` adds checks on PostgreSQL and CockroachDB
  without blocking writes. The checks Hibernate 6+ derives from enum columns are generated only
  with `migrax.enum-checks=true`. Projects that already use these annotations get them in their
  next generated migration; remove any that a hand-written migration added before.
- `migrate --sql` (Maven: `-Dmigrax.sql=true`) prints one SQL script with everything `migrate`
  would do, for a DBA to review and run with `psql`, `mysql`, `sqlcmd` or `sqlplus`: the
  pending migrations, the history rows Migrax records, transactions where the database has
  them, and each tool's end markers. Nothing changes until the script runs.
- Migrations for some environments only: a `-- migrax:env dev,test` line makes a migration
  run only where `--env`, `MIGRAX_ENV` or `migrax.env` names one of them. Elsewhere `status`
  shows it as skipped (`[-]`, state `SKIPPED` in `--json`), and health checks don't count it
  as pending.
- Several migration folders: `--locations`, `MIGRAX_LOCATIONS` and `migrax.locations` take a
  comma-separated list (CLI, Maven, Gradle and the startup integrations). Files run in version
  order across all folders; new files go into the first one.
- `migrax baseline <migration> --yes` (Maven: `migrax:baseline`) adopts a database whose
  tables already exist: it records the migrations up to the named one as applied without
  running them, so `migrate` only runs the later ones.
- `migrate --to <migration>` (Maven: `-Dmigrax.to=...`) applies versioned migrations only up
  to and including the named one, for staged rollouts. The name can be the file name, its
  start, or the version number (`--to 5`). Repeatable migrations wait for the next migrate
  without `--to`.
- Migrations can contain stored procedures, functions and triggers: a line with only `GO` ends
  a SQL Server batch, `DELIMITER` lines change the MySQL/MariaDB delimiter, and a line with only
  `/` ends an Oracle PL/SQL block (also usable for SQLite triggers). `-- migrax:no-split` sends
  a whole file as one statement. `migrate`, `rollback`, `lint` and `verify` all split this way.
- Guides > Without Java entities: how to apply hand-written SQL migrations with Migrax in
  projects without JPA entities (Python, Node.js, other languages): drivers, connection
  settings, the container image and rollback scripts.

### Changed

- The documentation moved to https://migrax.org/; the old address
  https://docs-migrax.github.io/ redirects there. The site has a new black, white and yellow
  look.

### Fixed

- `migrax doctor` no longer fails in projects without Java, such as the container image or a
  Python or Node.js project with hand-written migrations: when there is no `pom.xml`,
  `build.gradle` or entity package but there are migrations, it checks only the migrations
  and the database. Without migrations it still reports the missing build file, so a Java
  project opened in the wrong folder is still caught.

## [0.4.0] - 2026-10-11

The 0.4 release: Migrax moves to `org.migrax`. Nothing else changes in how it works; see
below for the one-line upgrade.

### Changed

- Migrax now lives under `org.migrax` (the project's domain is migrax.org): the Maven
  groupId, the Gradle plugin ID and the Java packages all change from `io.migrax` to
  `org.migrax`. Commands, options, configuration keys, environment variables, migration files,
  the snapshot and the database tables are unchanged. The migration lock has a new name too,
  so a 0.3 and a 0.4 instance don't wait for each other: during the upgrade, make sure only
  one of them runs migrations against a database at a time.

  To upgrade, replace `io.migrax` with `org.migrax` in your build:

  - Maven: `<groupId>org.migrax</groupId>` for the plugin and the integrations.
  - Gradle: `plugins { id("org.migrax") version "..." }` and `org.migrax:...` dependencies.
  - Java migrations: `import org.migrax.api.JavaMigration;`.
  - Logging configuration: the logger is now `org.migrax`.

## [0.3.0] - 2026-10-11

The 0.3 release: Migrax in containers and Kubernetes, machine-readable output, and AI
assistants. It contains everything in the release candidates 0.3.0-rc.1 to 0.3.0-rc.3; the
changelog lists each of their changes in detail.

### Added

- `migrax mcp`: a Model Context Protocol server for AI assistants (Claude Code, Codex CLI,
  Gemini CLI, GitHub Copilot in VS Code, Cursor, ...). Its tools only read; `--allow-generate`
  also lets it write migration files. It never changes a database.
- The documentation as plain text for AI assistants: `llms.txt` and `llms-full.txt`.
- Container image `ghcr.io/fsmutimeer/migrax` (amd64 and arm64) with the common JDBC drivers,
  and Guides > Containers and Kubernetes with tested example manifests.
- `--lock-timeout <time>`: wait for the migration lock instead of failing, for instances that
  start together.
- Database secrets from files (`MIGRAX_DATABASE_PASSWORD_FILE`, `--password-file`, ...) and
  JDBC drivers without a project (`MIGRAX_DRIVERS` or the installation's `drivers` folder).
- `--json` on every command, with failures as JSON too, and stable error codes (`MXE...`)
  listed in Reference > Errors and JSON output.
- Health checks in the Spring Boot, Quarkus, Micronaut and Helidon integrations.

### Changed

- Error lines start with `error[<code>]:` instead of `error:`.
- Guides > Using Migrax with AI assistants: setup for Codex CLI, Gemini CLI, GitHub Copilot in
  VS Code and Cursor, how to start `migrax mcp` through `cmd` on Windows for clients that can't
  run `.cmd` scripts, and why the ChatGPT app can't use a local MCP server.

## [0.3.0-rc.3] - 2026-10-10

Third release candidate for 0.3.0, for testing. It contains everything in 0.3.0-rc.2 and
these changes: Migrax for AI assistants.

### Added

- `migrax mcp`: a Model Context Protocol server, so AI assistants such as Claude Code can call
  status, check, plan, lint, drift, doctor, verify and show_migration as tools. It never
  changes a database; `--allow-generate` also lets it write migration files. Guide: Guides >
  Using Migrax with AI assistants, with instructions to copy into a project's `AGENTS.md` or
  `CLAUDE.md`.
- The documentation as plain text for AI assistants: `llms.txt` and `llms-full.txt` on the
  docs site.

## [0.3.0-rc.2] - 2026-10-10

Second release candidate for 0.3.0, for testing. It contains everything in 0.3.0-rc.1 and
these changes: machine-readable results and errors, and health checks.

### Added

- `--json` for `migrate`, `rollback`, `repair`, `clean`, `doctor`, `new`, `squash` and `merge`:
  one result object with `ok` and `exitCode` on standard output, progress on standard error.
  With `--json`, a failure is also a JSON object.
- Stable error codes (`error[MXE104]: ...`), listed in Reference > Errors and JSON output.
- Health checks in the startup integrations: a `migrax` health indicator for Spring Boot
  Actuator and Micronaut, and a readiness check for Quarkus and Helidon; UP when every
  migration is applied and none failed, was edited or is missing. Each is active only when the
  application has the framework's health module.

### Changed

- Error lines start with `error[<code>]:` instead of `error:`.

## [0.3.0-rc.1] - 2026-10-10

First release candidate for 0.3.0, for testing: running Migrax in containers and Kubernetes.

### Added

- Container image `ghcr.io/fsmutimeer/migrax:<version>` (amd64 and arm64) with Migrax and the
  PostgreSQL, MariaDB, SQL Server, SQLite and H2 drivers, for running migrations without a
  Java project. Guide: Guides > Containers and Kubernetes, with example manifests (Job, init
  container, Helm hook, nightly drift CronJob) tested on a local Kubernetes cluster.
- `--lock-timeout <time>` (`MIGRAX_LOCK_TIMEOUT`, `migrax.lock-timeout` in the startup
  integrations): wait while another process holds the migration lock instead of failing, for
  instances that start together.
- Database secrets from files: `MIGRAX_DATABASE_PASSWORD_FILE` (and `_USER_FILE`, `_URL_FILE`)
  and `--password-file`, for Kubernetes and Docker secrets.
- JDBC drivers without a project: every jar in `MIGRAX_DRIVERS` or the installation's
  `drivers` folder is available, after the project's own dependencies.

## [0.2.0] - 2026-10-10

The 0.2 release: two more databases, a command to start a development database over, and the
fixes from 0.1.1 to 0.1.4. It contains everything in the release candidates 0.2.0-rc.1 to
0.2.0-rc.6; the changelog lists each of their changes in detail.

### Added

- CockroachDB support (`cockroachdb`), through the PostgreSQL driver: Migrax recognizes the
  server by itself, and `verify` starts a throwaway CockroachDB in Docker.
- SQLite support (`sqlite`, SQLite 3.35 and newer): changes SQLite can't make in place
  rebuild the table with its rows; `verify` runs on a temporary SQLite file.
- `migrax clean` (and `mvn migrax:clean`) drops every table, view and sequence so `migrate`
  can rebuild a development database; `MIGRAX_CLEAN_DISABLED=true` turns it off.
- `migrax repair <migration>... --action forget --yes` removes applied migrations whose files
  were deleted on purpose.
- The first `generate` against a database that already has tables also writes those tables
  to `0001_baseline.sql`, so an empty database can be built from the migrations.
- Documentation for `migrax import flyway|liquibase` (Guides > Switching from Flyway or
  Liquibase), and a Download page with every release's files and SHA-256 checksums.
- MIT license.

### Changed

- `migrax doctor` checks locking by taking and releasing the migration lock.
- Each database's support, including its migration lock, is one class found with
  `java.util.ServiceLoader`; the CLI is one class per command. Commands and output are
  unchanged.

### Fixed

- The first `generate` against an existing database no longer finds changes that aren't real,
  on every supported database and with both ways of reading entities.
- No JVM crash with Java 21 and Hibernate 7.3 or newer.
- `migrax import liquibase` includes the entities' sequences in its baseline.

## [0.2.0-rc.6] - 2026-10-10

Sixth release candidate for 0.2.0, for testing. It contains everything in 0.2.0-rc.5 and
these changes.

### Added

- CockroachDB support (`cockroachdb`), through the PostgreSQL driver: Migrax recognizes the
  server, writes CockroachDB's types, takes its migration lock as a row in `migrax_lock`, and
  `verify` starts a throwaway CockroachDB in Docker. Tested with the real-database suite and
  Hibernate's schema validation.
- SQLite support (`sqlite`, SQLite 3.35 and newer): changes SQLite can't make in place, such
  as a column's type or a new foreign key, rebuild the table with its rows, and a rebuild that
  breaks a foreign key fails before it commits. `verify` runs on a temporary SQLite file.
- `migrax clean` (and `mvn migrax:clean`): drops every table, view and sequence, the migration
  history included, so `migrate` can rebuild a development database. It asks first (or needs
  `--yes`), `--dry-run` lists what it would drop, and `MIGRAX_CLEAN_DISABLED=true` turns it off.
- Documentation for `migrax import flyway|liquibase`, with a guide for switching an existing
  project (Guides > Switching from Flyway or Liquibase).

### Fixed

- `migrax import liquibase` left the entities' sequences out of the baseline, so a database
  built from it failed Hibernate's validation; it now reads the database as the first
  `generate` does.
- Hibernate's mapping of a `@Lob String` as `varchar(255)` (CockroachDB) is read as text, so
  long values aren't cut off.
- Hibernate's bulk-update helper tables (`HTE_<table>`) are no longer seen as user tables.

## [0.2.0-rc.5] - 2026-10-10

Fifth release candidate for 0.2.0, for testing. It contains everything in 0.2.0-rc.4 and
these fixes (also released for 0.1 as 0.1.4).

### Fixed

- The first `generate` against a database that already has tables wrote only the differences,
  so an empty database couldn't be built from the migrations and `migrax verify` failed on the
  first one ("table doesn't exist"). It now also writes those tables to `0001_baseline.sql`
  and records it as applied in that database without running it; the changes follow as
  `0002_...`. Projects that already have migrations are not changed.
- H2: the first `generate` against an existing database wanted to drop the indexes H2 creates
  for foreign keys (named like `fk_..._INDEX_8`) and refused as destructive. They are now
  recognized as part of the foreign key, as on MySQL and MariaDB.

## [0.2.0-rc.4] - 2026-10-09

Fourth release candidate for 0.2.0, for testing. It contains everything in 0.2.0-rc.3 and
these fixes (also released for 0.1 as 0.1.3).

### Fixed

- More changes that weren't real in the first `generate` against an existing database, found
  by a new test that runs it on MySQL (also with Windows-style lower-case table names),
  MariaDB, PostgreSQL, SQL Server and Oracle, reading entities both through Hibernate and by
  annotation scanning:
  - PostgreSQL: ids that take their value from a sequence were seen as identity columns, and
    the identity was dropped;
  - SQL Server: `varchar(max)` and `varbinary(max)` columns were altered to themselves;
  - MySQL: UUID columns (`binary(16)`) were altered to themselves; UUID columns are now kept
    as they are, whether stored natively or as binary;
  - `numeric` and `decimal` are treated as the same type.

## [0.2.0-rc.3] - 2026-10-09

Third release candidate for 0.2.0, for testing. It contains everything in 0.2.0-rc.2 and
these changes (also released for 0.1 as 0.1.2).

### Added

- `migrax repair <migration>... --action forget --yes` removes applied migrations whose files
  were deleted on purpose from the history; the database keeps their changes. The "files are
  missing" error now shows the exact command.

### Fixed

- The first `generate` of a project, which compares the entities with the live database, no
  longer writes changes that aren't real:
  - tables whose names differ only in letter case (`categories_seq` in the database,
    `categories_SEQ` in the entity) on databases that fold names, such as MySQL on Windows,
    PostgreSQL, H2 and Oracle; this produced a `CREATE` and a `DROP` of the same table;
  - the index MySQL and MariaDB create for each foreign key, which was dropped;
  - sequences that already exist, which were created again: real sequences, and the
    `next_val` tables MySQL uses instead (sequences the entities don't use, such as those of
    identity columns, are never touched);
  - columns whose types the database stores the same way, such as an `Instant` field on MySQL
    (`datetime(6)` either way).
- `migrate` with an empty migration folder now reports applied migrations whose files were
  deleted, instead of saying there is nothing to migrate.
- On Windows, every command printed the path of the old class-data archive
  (`...\migrax\cache\migrax-java21.jsa`) and left the file in place: Java creates it read-only.
  The launcher now removes it silently.

## [0.2.0-rc.2] - 2026-10-09

Second release candidate for 0.2.0, for testing. It contains everything in 0.2.0-rc.1 and
this fix.

### Fixed

- Migrax crashed (a JVM crash, not an error message) when reading Hibernate 7.3 or newer entities
  on Java 21. A Java 21 bug (JDK-8391430) breaks the class-data archive the launcher keeps to
  start faster, so the launcher now keeps it only on Java 25 and newer, and removes archives
  that earlier versions left behind.

## [0.2.0-rc.1] - 2026-10-09

Release candidate for 0.2.0, for testing.

### Added

- MIT license.
- Download page on the documentation site, hosting every release's files with SHA-256
  checksums, updated automatically after each release.
- Database dialects are found with `java.util.ServiceLoader`
  (`META-INF/services/io.migrax.dialect.Dialect`), and each dialect brings its own migration
  lock, so a new database needs no change to existing code.

### Changed

- `migrax doctor` checks locking by taking and releasing the migration lock, so a missing
  permission (for example EXECUTE on DBMS_LOCK on Oracle) shows up before `migrate`.
- The CLI is split into one class per command; the commands and their output are unchanged.
  `CONTRIBUTING.md` explains how to add a command or a database.
- The Download page lists pre-releases in their own section, for testing.

## [0.1.4] - 2026-10-10

### Fixed

- The first `generate` against a database that already has tables wrote only the differences,
  so an empty database couldn't be built from the migrations and `migrax verify` failed on the
  first one ("table doesn't exist"). It now also writes those tables to `0001_baseline.sql`
  and records it as applied in that database without running it; the changes follow as
  `0002_...`. Projects that already have migrations are not changed.
- H2: the first `generate` against an existing database wanted to drop the indexes H2 creates
  for foreign keys (named like `fk_..._INDEX_8`) and refused as destructive. They are now
  recognized as part of the foreign key, as on MySQL and MariaDB.

## [0.1.3] - 2026-10-09

### Fixed

- More changes that weren't real in the first `generate` against an existing database, found
  by a new test that runs it on MySQL (also with Windows-style lower-case table names),
  MariaDB, PostgreSQL, SQL Server and Oracle, reading entities both through Hibernate and by
  annotation scanning:
  - PostgreSQL: ids that take their value from a sequence were seen as identity columns, and
    the identity was dropped;
  - SQL Server: `varchar(max)` and `varbinary(max)` columns were altered to themselves;
  - MySQL: UUID columns (`binary(16)`) were altered to themselves; UUID columns are now kept
    as they are, whether stored natively or as binary;
  - `numeric` and `decimal` are treated as the same type.

## [0.1.2] - 2026-10-09

### Added

- MIT license.
- Download page on the documentation site, hosting every release's files with SHA-256
  checksums.
- `migrax repair <migration>... --action forget --yes` removes applied migrations whose files
  were deleted on purpose from the history; the database keeps their changes. The "files are
  missing" error now shows the exact command.

### Fixed

- The first `generate` of a project, which compares the entities with the live database, no
  longer writes changes that aren't real:
  - tables whose names differ only in letter case (`categories_seq` in the database,
    `categories_SEQ` in the entity) on databases that fold names, such as MySQL on Windows,
    PostgreSQL, H2 and Oracle; this produced a `CREATE` and a `DROP` of the same table;
  - the index MySQL and MariaDB create for each foreign key, which was dropped;
  - sequences that already exist, which were created again: real sequences, and the
    `next_val` tables MySQL uses instead (sequences the entities don't use, such as those of
    identity columns, are never touched);
  - columns whose types the database stores the same way, such as an `Instant` field on MySQL
    (`datetime(6)` either way).
- `migrate` with an empty migration folder now reports applied migrations whose files were
  deleted, instead of saying there is nothing to migrate.
- On Windows, every command printed the path of the old class-data archive
  (`...\migrax\cache\migrax-java21.jsa`) and left the file in place: Java creates it read-only.
  The launcher now removes it silently.

## [0.1.1] - 2026-10-09

### Fixed

- The `migrax` command crashed (a JVM crash, not an error message) when reading Hibernate 7.3 or
  newer entities on Java 21. A Java 21 bug (JDK-8391430) breaks the class-data archive the
  launcher keeps to start faster, so the launcher now keeps it only on Java 25 and newer, and
  removes archives that 0.1.0 left behind. The Maven plugin and the framework integrations were
  not affected.

## [0.1.0] - 2026-10-08

First release.

### Added

- **Generated migrations.** `migrax generate` compares JPA entities with a committed snapshot
  and writes a numbered SQL migration with a rollback script. `plan` previews it.
- **Hibernate's own mapping.** With Hibernate 5.4 to 7.4 in the project, entities are read
  through that Hibernate version, so names, types, join tables, element collections,
  inheritance and sequences match exactly. Annotation scanning covers projects without it.
- **Safe changes.** Rename detection with a confirmation prompt or `--rename`; drops only with
  `--allow-destructive`; `generate --safe` for non-blocking PostgreSQL indexes and constraints.
- **Runner.** `migrate`, `status`, `rollback`, `repair`; checksums of applied migrations,
  database locks, failure tracking, repeatable migrations, callbacks, placeholders, Java
  migrations and multi-tenant schemas.
- **Checks.** `check` for CI, `lint` with 15 rules for locking and data-loss risks, `verify`
  (migrations on a throwaway database validated by your Hibernate version, with rollback
  round trips) and `drift` (manual changes in the live database, including narrowed columns).
- **Team workflow.** `merge` for migrations two branches numbered the same, `squash`, and `new`
  for hand-written SQL or Java migrations.
- **Frameworks.** Configuration, naming and profile detection for Spring Boot, Quarkus,
  Micronaut 4 and 5 (including Micronaut Data naming), Helidon MP and SE, and Jakarta EE /
  plain Hibernate.
- **Integrations.** Startup migration for Spring Boot, Quarkus, Micronaut and Helidon; Maven
  and Gradle plugins; a GitHub Action that checks, lints and comments the planned SQL.
- **Databases.** PostgreSQL, MySQL 8, MariaDB, SQL Server, Oracle 12c+ and H2.
- **Diagnostics.** `doctor` checks the setup and explains risky Hibernate schema settings with
  the file, line and exact fix.
- **Command line.** Installers for Windows, macOS and Linux; works from any service folder
  without configuration.

[Unreleased]: https://github.com/fsmutimeer/migrax/compare/v0.21.0...HEAD
[0.21.0]: https://github.com/fsmutimeer/migrax/compare/v0.20.0...v0.21.0
[0.20.0]: https://github.com/fsmutimeer/migrax/compare/v0.19.0...v0.20.0
[0.20.0-rc.5]: https://github.com/fsmutimeer/migrax/compare/v0.20.0-rc.4...v0.20.0-rc.5
[0.20.0-rc.4]: https://github.com/fsmutimeer/migrax/compare/v0.20.0-rc.3...v0.20.0-rc.4
[0.20.0-rc.3]: https://github.com/fsmutimeer/migrax/compare/v0.20.0-rc.2...v0.20.0-rc.3
[0.20.0-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.20.0-rc.1...v0.20.0-rc.2
[0.20.0-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.19.0...v0.20.0-rc.1
[0.19.0]: https://github.com/fsmutimeer/migrax/compare/v0.17.1...v0.19.0
[0.19.0-rc.4]: https://github.com/fsmutimeer/migrax/compare/v0.19.0-rc.3...v0.19.0-rc.4
[0.19.0-rc.3]: https://github.com/fsmutimeer/migrax/compare/v0.19.0-rc.2...v0.19.0-rc.3
[0.19.0-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.19.0-rc.1...v0.19.0-rc.2
[0.19.0-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.18.0-rc.2...v0.19.0-rc.1
[0.18.0-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.18.0-rc.1...v0.18.0-rc.2
[0.18.0-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.17.2-rc.3...v0.18.0-rc.1
[0.17.2-rc.3]: https://github.com/fsmutimeer/migrax/compare/v0.17.2-rc.2...v0.17.2-rc.3
[0.17.2-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.17.2-rc.1...v0.17.2-rc.2
[0.17.2-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.17.1...v0.17.2-rc.1
[0.17.1]: https://github.com/fsmutimeer/migrax/compare/v0.17.0...v0.17.1
[0.17.0]: https://github.com/fsmutimeer/migrax/compare/v0.16.0...v0.17.0
[0.16.0]: https://github.com/fsmutimeer/migrax/compare/v0.15.0...v0.16.0
[0.15.0]: https://github.com/fsmutimeer/migrax/compare/v0.14.0...v0.15.0
[0.14.0]: https://github.com/fsmutimeer/migrax/compare/v0.13.0...v0.14.0
[0.13.0]: https://github.com/fsmutimeer/migrax/compare/v0.12.0...v0.13.0
[0.12.0]: https://github.com/fsmutimeer/migrax/compare/v0.11.0...v0.12.0
[0.11.0]: https://github.com/fsmutimeer/migrax/compare/v0.10.0...v0.11.0
[0.10.0]: https://github.com/fsmutimeer/migrax/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/fsmutimeer/migrax/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/fsmutimeer/migrax/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/fsmutimeer/migrax/compare/v0.6.1...v0.7.0
[0.6.1]: https://github.com/fsmutimeer/migrax/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/fsmutimeer/migrax/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/fsmutimeer/migrax/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/fsmutimeer/migrax/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/fsmutimeer/migrax/compare/v0.2.0...v0.3.0
[0.3.0-rc.3]: https://github.com/fsmutimeer/migrax/compare/v0.3.0-rc.2...v0.3.0-rc.3
[0.3.0-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.3.0-rc.1...v0.3.0-rc.2
[0.3.0-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.2.0...v0.3.0-rc.1
[0.2.0]: https://github.com/fsmutimeer/migrax/compare/v0.1.0...v0.2.0
[0.2.0-rc.6]: https://github.com/fsmutimeer/migrax/compare/v0.2.0-rc.5...v0.2.0-rc.6
[0.2.0-rc.5]: https://github.com/fsmutimeer/migrax/compare/v0.2.0-rc.4...v0.2.0-rc.5
[0.2.0-rc.4]: https://github.com/fsmutimeer/migrax/compare/v0.2.0-rc.3...v0.2.0-rc.4
[0.2.0-rc.3]: https://github.com/fsmutimeer/migrax/compare/v0.2.0-rc.2...v0.2.0-rc.3
[0.2.0-rc.2]: https://github.com/fsmutimeer/migrax/compare/v0.2.0-rc.1...v0.2.0-rc.2
[0.2.0-rc.1]: https://github.com/fsmutimeer/migrax/compare/v0.1.0...v0.2.0-rc.1
[0.1.4]: https://github.com/fsmutimeer/migrax/compare/v0.1.3...v0.1.4
[0.1.3]: https://github.com/fsmutimeer/migrax/compare/v0.1.2...v0.1.3
[0.1.2]: https://github.com/fsmutimeer/migrax/compare/v0.1.1...v0.1.2
[0.1.1]: https://github.com/fsmutimeer/migrax/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/fsmutimeer/migrax/releases/tag/v0.1.0
