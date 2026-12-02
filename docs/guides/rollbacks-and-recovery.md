---
seo_title: "Database migration rollbacks and recovery"
description: "Roll back migrations with their generated rollback scripts, keep dropped data in backup tables, and recover from a failed or interrupted migration."
---
# Rollbacks and recovery

## Rolling back

Every generated migration has a rollback script in `rollback/<same name>.sql`. To undo the newest
migration:

```console
$ migrax rollback --yes
Rolling back 1 migration(s), newest first:
  0006_create_categories_seq_and_more.sql
Rolled back migration '0006_create_categories_seq_and_more.sql'.
```

| Option | Effect |
|---|---|
| `--steps 3` | Roll back the three newest migrations |
| `--to 0004_add_index.sql` | Roll back everything after `0004_add_index.sql` |
| `--dry-run` | List what would be rolled back |
| `--yes` | Required: confirms the change. Back up first. |

The rolled-back migrations become pending again, so `migrax migrate` re-applies them.

!!! warning "Structure, not data"

    A rollback restores the **structure**: re-creating a dropped column brings the column back,
    not its values. The header of each rollback script says what cannot be restored:

    ```sql
    -- Rollback for 0006_create_categories_seq_and_more.sql. 'migrax rollback' runs it.
    -- Note: deletes data written to categories since the migration ran.
    ```

    To get the data back too, generate the migration with `--keep-data`.

### Keeping dropped data

```console
$ migrax generate --allow-destructive --keep-data
```

With `--keep-data`, a migration that drops data keeps it, and its rollback script puts it back.
Without it, `generate` asks in a terminal, and Enter keeps the data:

```console
$ migrax generate --allow-destructive
A rollback of this migration restores the structure of orders.notes, but not the data.
Keep the dropped data in backup tables so a rollback can restore it? [Y/n]
```

In CI, in scripts and with `--no-input` or `--json` it doesn't ask: it writes the migration
without backups and prints a warning, so pass `--keep-data` there when you want the data kept. `migrax rollback` also prints, before it runs, each
change whose data its scripts can't bring back.

Answer `n` when you drop the data on purpose, for example a column of personal data or
passwords you no longer want to store. Kept data stays in a backup table in every database
the migration runs on, until you drop it with `migrax backups --drop`.

How the data is kept:

- A dropped table is renamed to `migrax_backup_<migration>_<table>` instead. The rollback
  renames it back, with its rows, keys and indexes.
- A dropped column, or a column whose type change loses data, is first copied with the table's
  primary key into `migrax_backup_<migration>_<table>_<column>`. The rollback adds the column
  back and fills it row by row.
- A table without a primary key works the same way with a unique key whose columns are all
  NOT NULL. Without either, Migrax copies the column with all the other columns of the row and
  finds each row again by those values (empty values match each other). `generate` warns about
  it: rows that are the same in every other column get one value back for all of them, which
  only matters if they had different values in the dropped column. Columns that the same
  migration changes, and long text, binary and JSON columns, aren't used to match rows.

```sql
-- Rollback for 0007_drop_notes.sql. 'migrax rollback' runs it.
-- Restores the values of orders.notes from migrax_backup_0007_orders_notes.
```

The backup tables stay until you drop them; `migrax drift` and `migrax generate` leave them
alone. List them with `migrax backups`, and once you are sure you won't roll a migration back,
drop its backups with `migrax backups --drop 0007 --yes` (or `--drop` for all of them).
Rows written after the migration ran have no backup: a restored NOT NULL column can't be filled
for them, and the rollback stops there.

Hand-written migrations from `migrax new` get an empty rollback script for you to fill in. Java
migrations roll back through `JavaMigration.rollback(Connection)`.

`migrax verify` proves the rollback scripts work: it rolls every migration back on a
throwaway database and applies them again ([Production safety](production-safety.md)).

## When a migration fails

A failed migration is recorded in `migrax_failures`. When the database undid all of it
(PostgreSQL, CockroachDB, SQL Server, SQLite and Derby roll back schema changes, unless the
migration has `-- migrax:no-transaction`), `status` shows it as `FAILED, rolled back` and
nothing needs repairing: fix the file and run `migrate` again, or restart the application.
Otherwise `migrate` stops until you decide what happened:

```console
$ migrax status
  [X] 0005_fix_naming.sql                      applied 2026-10-08 11:04:45
  [!] 0006_create_categories_seq_and_more.sql  FAILED: SQLSyntaxErrorException: Table 'categories_seq' already exists
6 applied, 1 failed.
Some migrations need attention. See 'migrax help repair'.
```

The message is the database's own error. Look at the database, then tell Migrax which case
you are in:

=== "The statements took effect"

    Every statement in the migration is in the database (for example, you finished it by hand):

    ```console
    $ migrax repair 0006_create_categories_seq_and_more.sql --action applied --yes
    ```

=== "You restored the database"

    You undid the partial changes, or nothing was applied; run it again:

    ```console
    $ migrax repair 0006_create_categories_seq_and_more.sql --action retry --yes
    $ migrax migrate
    ```

Keep a record of every repair. Never edit an applied migration or delete history rows by hand.
The one exception is a file you complete on purpose, such as an imported baseline: after the
edit, `migrax repair <file> --action applied --yes` records its new checksum on each database
that already has it.

### Migrations that are safe to re-run

A migration that starts with `-- migrax:resume-safe` can be re-run after a failure with
`migrax migrate --resume`, without a repair. Only mark migrations whose statements can run
twice (for example `CREATE TABLE IF NOT EXISTS`, idempotent updates).

## A migration file went missing

`status` reports applied migrations whose file is gone, and `migrate` stops:

```console
$ migrax migrate
error[MXE105]: Applied migration file(s) are missing from the configured migration location: 0001_initial.sql. Restore the files from version control; applied migrations must not be deleted. If you deleted them on purpose, remove them from the history with: migrax repair 0001_initial.sql --action forget --yes
```

**Deleted by accident?** Restore the file from git (`git show <commit>:<path>`), unchanged. This
is the right fix in almost every project: other environments and new databases still need it.

**Deleted on purpose**, for example to start a test database over? Remove the migrations from
the history:

```console
$ migrax repair 0001_initial.sql 0002_add_email.sql --action forget --yes
Removed 0001_initial.sql from the migration history.
Removed 0002_add_email.sql from the migration history.
The database keeps the changes these migrations made. Run 'migrax status' to check the history.
```

The tables and columns those migrations created stay in the database; only the record goes.
Migrax refuses to forget a migration whose file still exists, because `migrate` would run it
again.

!!! tip "Starting over with the current database as the baseline"

    To make the current database the starting point, forget the deleted migrations, delete
    `.migrax/snapshot.json` and the `.migrax/history` folder, and run `migrax generate`: with no
    snapshot, it compares the entities with the database. It writes the current tables to
    `0001_baseline.sql` (recorded as applied, not run) and what is really different to a second
    migration. Review that migration before running `migrax migrate`.

    From then on the migrations start at the current database. On other databases that still
    have the old history, the baseline would try to create tables that exist, so for shared
    environments restore the deleted files instead.

## Starting a development database over

`migrax clean` drops every table, view and sequence in the database, the migration history
included, so `migrax migrate` can build it again from the migrations:

```console
$ migrax clean --dry-run
Would drop from database shop at jdbc:postgresql://localhost:5432/shop:
  table    customers
  table    migrax_history
  ...
$ migrax clean --yes
Dropped 5 table(s), 2 sequence(s) from database shop at jdbc:postgresql://localhost:5432/shop.
Run 'migrax migrate' to rebuild the schema from the migrations.
$ migrax migrate
```

All data is gone afterwards, so use it only on development and test databases. On servers
where it must never run, set `MIGRAX_CLEAN_DISABLED=true`: `clean` then refuses.
