# Migrax

[![CI](https://github.com/fsmutimeer/migrax/actions/workflows/ci.yml/badge.svg)](https://github.com/fsmutimeer/migrax/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/fsmutimeer/migrax?sort=semver)](https://github.com/fsmutimeer/migrax/releases)
[![Docs](https://img.shields.io/badge/docs-migrax.org-e53935)](https://migrax.org/)
![Java 17+](https://img.shields.io/badge/java-17%2B-orange)
[![License: Apache 2.0](https://img.shields.io/badge/license-Apache%202.0-green)](LICENSE)

**Your entities change. Migrax writes the migration.**

Migrax reads your JPA entities, compares them with what your database looks like, and writes the
SQL migration for you, with a rollback script, linted for locking and data loss, and verified
against your own Hibernate, EclipseLink or OpenJPA mapping before it reaches production.

**[Documentation](https://migrax.org/)** ·
[Quick start](https://migrax.org/getting-started/quickstart/) ·
[CLI reference](https://migrax.org/reference/cli/) ·
[Changelog](CHANGELOG.md)

```console
$ migrax generate
Created src/main/resources/db/migration/0002_add_customers_phone.sql:
  - add column customers.phone
Rollback script written to src/main/resources/db/migration/rollback.
Review the SQL, then run 'migrax migrate'.

$ migrax migrate
Successfully applied migration '0002_add_customers_phone.sql'.
```

## Highlights

- **Migrations written for you.** Tables, columns, keys, indexes, join tables, element
  collections, sequences and inheritance, exactly as your Hibernate, EclipseLink or OpenJPA
  version maps them.
- **Asks before it loses data.** Likely renames are confirmed and kept as renames; drops need
  `--allow-destructive`.
- **Rollback included.** Every generated migration has a rollback script, and `verify` proves it
  works.
- **Checked before production.** `lint` finds statements that lock tables or break running
  instances, `verify` checks the result against your mapping, and `drift` catches manual changes.
- **Tested in your unit tests.** `@MigraxTest` (JUnit 5) migrates a test database and fails
  the tests when your migrations no longer match the entities.
- **Zero setup.** Run it in your service folder; it builds the project and reads the database
  settings your application already has.

## Supported

| | |
|---|---|
| Frameworks | Spring Boot, Quarkus, Micronaut 4 and 5, Helidon 4, Jakarta EE and plain Hibernate |
| Any language | Python, Node.js, Go, .NET, PHP, Ruby and others: Migrax applies hand-written SQL migrations ([how](https://migrax.org/frameworks/any-language/)) |
| JPA providers | Hibernate 4.0 to 7.4, EclipseLink 2.7 to 4.0, OpenJPA 3.2 and 4.1, each read through its own mapping |
| Without JPA | Spring Data JDBC 3.0 to 4.1, Micronaut Data 4 and 5, each read through its own mapping |
| Databases | PostgreSQL, CockroachDB, YugabyteDB, MySQL 8, MariaDB, TiDB, SQL Server, Oracle 12c+, H2, HSQLDB, Derby, SQLite |
| Works with | Supabase, Neon, AlloyDB Omni, Vitess (PlanetScale), Percona Server, PostgreSQL with TimescaleDB, PostGIS or pgvector |
| Ways to run | Command line, Maven plugin, Gradle plugin, at application startup, Java API, JUnit 5 extension, container image, GitHub Action |
| AI assistants | `migrax mcp` (Model Context Protocol server), `llms.txt` docs |

## Install

```bash
brew install fsmutimeer/migrax/migrax                                  # macOS and Linux (Homebrew)
scoop bucket add migrax https://github.com/fsmutimeer/scoop-migrax     # Windows (Scoop)
scoop install migrax
```

Or, with Java 17 or newer, download the ZIP from the
[Download page](https://migrax.org/download/) (or build with `mvn install`), extract
it, then run the installer from that folder:

```bash
sh install.sh                                           # macOS and Linux
powershell -ExecutionPolicy Bypass -File install.ps1    # Windows
```

Open a new terminal and check it with `migrax version`.

## Quick start

From your service folder (the one with `pom.xml` or `build.gradle`):

```bash
migrax doctor      # checks Java, build, entities and the database connection
migrax generate    # writes db/migration/0001_initial.sql and its rollback script
migrax migrate     # applies it
```

Then, every time you change an entity: `migrax generate` and `migrax migrate`.
Read the [full documentation](https://migrax.org/) for guides on every
framework, CI and production safety.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for building, testing, branch and commit conventions.
Versions follow [Semantic Versioning](https://semver.org); changes are listed in
[CHANGELOG.md](CHANGELOG.md).

## License

Migrax is released under the [Apache License 2.0](LICENSE). Releases up to 0.13.0 were published
under the MIT License and keep it.
