package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.ops.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Base dialect implementation providing standard SQL generation for operations.
 *
 * <p>Identifiers are written unquoted, exactly as Hibernate writes them by default, so the
 * database folds their case the same way for both. Only reserved words and names that are not
 * plain identifiers are quoted.
 *
 * @since 0.1.0
 */
public abstract class AbstractDialect implements Dialect {
  private static final Pattern PLAIN_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  /** Words reserved by the SQL standard and by every supported database. */
  protected static final Set<String> COMMON_RESERVED_WORDS = Set.of(
      "all", "alter", "and", "any", "as", "asc", "between", "by", "case", "check", "column",
      "constraint", "create", "cross", "current_date", "current_time", "current_timestamp",
      "current_user", "default", "delete", "desc", "distinct", "drop", "else", "end", "except",
      "exists", "false", "fetch", "for", "foreign", "from", "full", "grant", "group", "having",
      "in", "inner", "insert", "intersect", "into", "is", "join", "left", "like", "natural",
      "not", "null", "on", "or", "order", "outer", "primary", "references", "right", "select",
      "session_user", "set", "some", "table", "then", "to", "true", "union", "unique", "update",
      "user", "using", "values", "when", "where", "with");

  @Override
  public String render(Operation o) {
    if (o instanceof CreateSequence x && x.sequence().inTable()) {
      SchemaModel.Sequence s = x.sequence();
      long start = (s.initialValue() == null ? 1L : s.initialValue()) - 1;
      return "INSERT INTO " + tableName(s.table()) + " (" + q(s.nameColumn()) + ", "
          + q(s.valueColumn()) + ") VALUES (" + text(s.name()) + ", " + start + ")";
    }
    if (o instanceof DropSequence x && x.sequence() != null && x.sequence().inTable()) {
      SchemaModel.Sequence s = x.sequence();
      return "DELETE FROM " + tableName(s.table()) + " WHERE " + q(s.nameColumn()) + " = "
          + text(s.name());
    }
    if (o instanceof CreateSequence x) return createSequence(x.sequence());
    if (o instanceof DropSequence x) return dropSequence(x.name());
    if (o instanceof CreateTable x) return createTable(x.table());
    if (o instanceof DropTable x) return "DROP TABLE " + tableName(x.table());
    if (o instanceof AddColumn x) return addColumn(x.table(), x.column());
    if (o instanceof DropColumn x) {
      return "ALTER TABLE " + tableName(x.table()) + " DROP COLUMN " + q(x.column());
    }
    if (o instanceof RenameColumn x) return renameColumn(x.table(), x.from(), x.to());
    if (o instanceof RenameTable x) return renameTable(x.from(), x.to());
    if (o instanceof AlterColumn x) return alterColumn(x);
    if (o instanceof AddPrimaryKey x) return addPrimaryKey(x.table(), x.key());
    if (o instanceof DropPrimaryKey x) return dropPrimaryKey(x.table(), x.constraintName());
    if (o instanceof AddIndex x && x.index().details().constraint()) {
      return "ALTER TABLE " + tableName(x.table()) + " ADD CONSTRAINT " + q(x.index().name())
          + " UNIQUE" + uniqueKeys(x.index());
    }
    if (o instanceof AddIndex x) {
      return "CREATE " + (x.index().unique() ? "UNIQUE " : "") + "INDEX " + q(x.index().name())
          + " ON " + tableName(x.table()) + " " + indexKeys(x.index());
    }
    if (o instanceof DropIndex x && x.constraint()) {
      return "ALTER TABLE " + tableName(x.table()) + " DROP CONSTRAINT " + q(x.name());
    }
    if (o instanceof DropIndex x) return dropIndex(x.table(), x.name());
    if (o instanceof AddForeignKey x) {
      return "ALTER TABLE " + tableName(x.table()) + " ADD CONSTRAINT " + q(x.fk().name())
          + " FOREIGN KEY (" + join(x.fk().columns()) + ") REFERENCES "
          + tableName(x.fk().referencedTable()) + " (" + join(x.fk().referencedColumns()) + ")"
          + foreignKeyActions(x.fk());
    }
    if (o instanceof DropForeignKey x) return dropForeignKey(x.table(), x.name());
    if (o instanceof RenameForeignKey x) {
      String rename = renameForeignKey(x.table(), x.from(), x.key().name());
      return rename != null ? rename
          : dropForeignKey(x.table(), x.from()) + ";\n"
              + render(new AddForeignKey(x.table(), x.key()));
    }
    if (o instanceof AddUnique x) {
      return "ALTER TABLE " + tableName(x.table()) + " ADD CONSTRAINT " + q(x.name())
          + " UNIQUE (" + q(x.column()) + ")";
    }
    if (o instanceof DropUnique x) return dropUnique(x.table(), x.name());
    if (o instanceof org.migrax.ops.AddCheck x) {
      return "ALTER TABLE " + tableName(x.table()) + " ADD " + check(x.check());
    }
    if (o instanceof org.migrax.ops.DropCheck x) return dropCheck(x.table(), x.name());
    if (o instanceof org.migrax.ops.SetComment x) {
      return x.column() == null ? tableComment(x.table(), x.comment())
          : columnComment(x.table(), x.column(), x.comment());
    }
    if (o instanceof RunSql x) return x.sql();
    throw new IllegalArgumentException("Unsupported operation " + o);
  }

  // ------------------------------------------------------------------ identifiers

  /**
   * Writes an identifier as Hibernate does: plain names unquoted, reserved words and other
   * names quoted.
   */
  @Override
  public String identifier(String identifier) {
    return q(identifier);
  }

  /**
   * A table's (or sequence's) name as written in generated SQL. The default is the bare
   * identifier; a dialect bound to a schema puts it in front.
   */
  @Override
  public String tableName(String table) {
    return q(table);
  }

  protected String q(String identifier) {
    if (SchemaModel.exactName(identifier)) {
      return quote(SchemaModel.bareName(identifier));
    }
    return needsQuoting(identifier) ? quote(identifier) : identifier;
  }

  protected boolean needsQuoting(String identifier) {
    return !PLAIN_IDENTIFIER.matcher(identifier).matches()
        || COMMON_RESERVED_WORDS.contains(identifier.toLowerCase(Locale.ROOT))
        || reservedWords().contains(identifier.toLowerCase(Locale.ROOT));
  }

  /** Extra reserved words for this database, in lower case. */
  protected Set<String> reservedWords() {
    return Set.of();
  }

  protected String join(List<String> values) {
    return values.stream().map(this::q).collect(Collectors.joining(", "));
  }

  /**
   * What an index covers, after {@code ON table}: its access method, its columns and expressions
   * in parentheses with their options, the columns it includes, and the condition of a partial
   * index. Only an index read exactly from a database has a method, options or included
   * columns, so they are written in the SQL of the database they came from.
   */
  protected String indexKeys(SchemaModel.Index index) {
    SchemaModel.IndexDetails details = index.details();
    List<String> entries = new ArrayList<>();
    for (int i = 0; i < index.columns().size(); i++) {
      String entry = index.columns().get(i);
      String option = details.keyOption(i);
      entries.add((SchemaModel.indexExpression(entry) ? entry : q(entry))
          + (option.isEmpty() ? "" : " " + option));
    }
    return (details.method() == null ? "" : "USING " + details.method() + " ")
        + "(" + String.join(", ", entries) + ")"
        + (details.include().isEmpty() ? "" : " INCLUDE (" + join(details.include()) + ")")
        + (details.nullsNotDistinct() ? " NULLS NOT DISTINCT" : "")
        + (index.where() == null ? "" : " WHERE " + index.where());
  }

  /**
   * What a unique constraint covers, after {@code UNIQUE}: whether nulls count as equal, its
   * columns and the columns its index includes.
   */
  protected String uniqueKeys(SchemaModel.Index index) {
    SchemaModel.IndexDetails details = index.details();
    return (details.nullsNotDistinct() ? " NULLS NOT DISTINCT" : "")
        + " (" + join(index.columns()) + ")"
        + (details.include().isEmpty() ? "" : " INCLUDE (" + join(details.include()) + ")");
  }

  /**
   * What deleting or changing a referenced row does, after {@code REFERENCES table (columns)};
   * empty for the database's default.
   */
  protected String foreignKeyActions(SchemaModel.ForeignKey key) {
    return (key.onDelete() == null ? "" : " ON DELETE " + key.onDelete())
        + (key.onUpdate() == null ? "" : " ON UPDATE " + key.onUpdate());
  }

  // ------------------------------------------------------------------ tables and columns

  protected String createTable(SchemaModel.Table t) {
    List<String> parts = new ArrayList<>();
    for (SchemaModel.Column column : t.columns()) {
      parts.add(column(column));
    }
    if (t.primaryKey() != null) {
      String name = t.primaryKey().constraintName() == null || t.primaryKey().constraintName().isBlank()
          ? SchemaModel.primaryKeyConstraintName(t.name())
          : t.primaryKey().constraintName();
      parts.add("CONSTRAINT " + q(name) + " PRIMARY KEY (" + join(t.primaryKey().columns()) + ")");
    }
    for (SchemaModel.Column column : t.columns()) {
      if (column.unique()) {
        parts.add("CONSTRAINT " + q(SchemaModel.uniqueConstraintName(t.name(), column.name()))
            + " UNIQUE (" + q(column.name()) + ")");
      }
    }
    for (SchemaModel.Check check : t.checks()) {
      parts.add(check(check));
    }
    return "CREATE TABLE " + tableName(t.name()) + " (" + String.join(", ", parts) + ")";
  }

  /** {@code CONSTRAINT name CHECK (condition)}. */
  protected String check(SchemaModel.Check check) {
    return "CONSTRAINT " + q(check.name()) + " CHECK (" + check.expression() + ")";
  }

  protected String dropCheck(String table, String name) {
    return "ALTER TABLE " + tableName(table) + " DROP CONSTRAINT " + q(name);
  }

  /** Sets the table comment; a null comment removes it. */
  protected String tableComment(String table, String comment) {
    return "COMMENT ON TABLE " + tableName(table) + " IS " + commentValue(comment);
  }

  /** Sets a column comment; a null comment removes it. */
  protected String columnComment(String table, SchemaModel.Column column, String comment) {
    return "COMMENT ON COLUMN " + tableName(table) + "." + q(column.name()) + " IS "
        + commentValue(comment);
  }

  /** A comment as a SQL value: a string literal, or NULL to remove it. */
  protected String commentValue(String comment) {
    return comment == null ? "NULL" : text(comment);
  }

  /** A SQL string literal. */
  protected static String literal(String value) {
    return "'" + value.replace("'", "''") + "'";
  }

  /**
   * Text from the model (a comment, a sequence name) as a string literal for this database.
   * Where a backslash escapes the next character ({@link #backslashEscapes()}), it is doubled
   * too: there {@code 'x\'} doesn't end the string, so the rest of the text would run as SQL.
   */
  private String text(String value) {
    return literal(backslashEscapes() ? value.replace("\\", "\\\\") : value);
  }

  protected String addColumn(String table, SchemaModel.Column column) {
    return "ALTER TABLE " + tableName(table) + " ADD COLUMN " + column(column);
  }

  /**
   * Column definition without UNIQUE: unique columns get a named constraint so that it can be
   * dropped later.
   */
  protected String column(SchemaModel.Column c) {
    if (c.generated() != null) {
      // Computed by the database: no default (DHIS2's organisationunit.path, read before
      // 0.20.1 as DEFAULT ou_path_join(patharray), which no database accepts).
      return generatedColumn(q(c.name()), renderType(c), c.generated())
          + (c.nullable() ? "" : " NOT NULL");
    }
    String type = c.identity() ? identityType(c) : renderType(c);
    // An identity column gets its values itself; the sequence a database reports behind it
    // (CockroachDB reports nextval(...) as its default) must not become a second default.
    String d = c.defaultValue() != null
        ? " DEFAULT " + c.defaultValue()
        : (!c.identity() && c.sequenceName() != null && sequenceDefault(c.sequenceName()) != null
            ? " DEFAULT " + sequenceDefault(c.sequenceName()) : "");
    return q(c.name()) + " " + type + d + (c.nullable() ? "" : " NOT NULL");
  }

  /**
   * A generated column: PostgreSQL, MySQL, MariaDB and SQLite spelling. Databases with another
   * form override it.
   *
   * @since 0.20.1
   */
  protected String generatedColumn(String name, String type, SchemaModel.Generated generated) {
    return name + " " + type + " GENERATED ALWAYS AS (" + generated.expression() + ")"
        + (generated.stored() ? " STORED" : " VIRTUAL");
  }

  @Override
  public String columnType(SchemaModel.Column column) {
    return renderType(column);
  }

  protected String identityType(SchemaModel.Column c) {
    return renderType(c) + " GENERATED BY DEFAULT AS IDENTITY";
  }

  /**
   * SQL type of a column: an explicit {@code columnDefinition} is used as written, otherwise
   * the logical type is mapped by {@link #logicalType(SchemaModel.Column, String)}.
   */
  protected String renderType(SchemaModel.Column c) {
    if (c.sqlType() != null && !c.sqlType().equalsIgnoreCase(c.logicalType())) {
      return c.sqlType();
    }
    String logical = c.logicalType() != null ? c.logicalType() : c.sqlType();
    String sql = logical == null ? null : logicalType(c, logical.toLowerCase(Locale.ROOT));
    if (sql == null && c.sqlType() != null && !c.sqlType().isBlank()) {
      // Older snapshots may hold a database type such as VARCHAR(100) as the logical type.
      return c.sqlType();
    }
    if (sql == null) {
      throw new IllegalArgumentException("Column '" + c.name() + "' has type '" + logical
          + "', which the " + id() + " dialect does not map. Set "
          + "@Column(columnDefinition = \"<sql type>\") on the field.");
    }
    return sql;
  }

  /** Maps a logical type to this database's SQL type, or returns null if unsupported. */
  protected abstract String logicalType(SchemaModel.Column c, String logical);

  protected static int length(SchemaModel.Column c) {
    return c.length() == null ? 255 : c.length();
  }

  protected static String numeric(String name, SchemaModel.Column c, String unsized) {
    return c.precision() != null
        ? name + "(" + c.precision() + "," + (c.scale() == null ? 0 : c.scale()) + ")"
        : unsized;
  }

  // ------------------------------------------------------------------ alter

  protected String alterColumn(AlterColumn change) {
    return alterColumn(change.table(), change.before(), change.after());
  }

  protected String alterColumn(String table, SchemaModel.Column before, SchemaModel.Column after) {
    return "ALTER TABLE " + tableName(table) + " ALTER COLUMN " + q(after.name()) + " TYPE "
        + renderType(after);
  }

  protected String renameTable(String from, String to) {
    return "ALTER TABLE " + tableName(from) + " RENAME TO " + q(to);
  }

  protected String renameColumn(String table, String from, String to) {
    return "ALTER TABLE " + tableName(table) + " RENAME COLUMN " + q(from) + " TO " + q(to);
  }

  // ------------------------------------------------------------------ keys and indexes

  protected String addPrimaryKey(String table, SchemaModel.PrimaryKey key) {
    String name = key.constraintName() == null || key.constraintName().isBlank()
        ? SchemaModel.primaryKeyConstraintName(table)
        : key.constraintName();
    return "ALTER TABLE " + tableName(table) + " ADD CONSTRAINT " + q(name)
        + " PRIMARY KEY (" + join(key.columns()) + ")";
  }

  protected String dropPrimaryKey(String table, String constraintName) {
    if (constraintName == null || constraintName.isBlank()) {
      throw new IllegalStateException(
          "Cannot drop the primary key on '" + table
              + "' because its constraint name is unavailable in the schema snapshot.");
    }
    return "ALTER TABLE " + tableName(table) + " DROP CONSTRAINT " + q(constraintName);
  }

  protected String dropForeignKey(String table, String name) {
    return "ALTER TABLE " + tableName(table) + " DROP CONSTRAINT " + q(name);
  }

  protected String dropUnique(String table, String name) {
    return "ALTER TABLE " + tableName(table) + " DROP CONSTRAINT " + q(name);
  }

  protected String dropIndex(String table, String name) {
    return "DROP INDEX " + q(name);
  }

  // ------------------------------------------------------------------ sequences

  /** Column default that draws from a sequence, or null when the database has none. */
  protected String sequenceDefault(String name) {
    return "nextval('" + name + "')";
  }

  protected String createSequence(SchemaModel.Sequence s) {
    return "CREATE SEQUENCE " + tableName(s.name()) + " START WITH " + s.initialValue()
        + " INCREMENT BY " + s.allocationSize();
  }

  protected String dropSequence(String name) {
    return "DROP SEQUENCE " + tableName(name);
  }

  /** A numeric lock id derived from a lock name, for databases whose locks take numbers. */
  protected static long lockKey(String resource) {
    try {
      byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
          .digest(resource.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.nio.ByteBuffer.wrap(hash).getLong();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable.", e);
    }
  }
}
