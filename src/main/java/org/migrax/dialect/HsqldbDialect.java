package org.migrax.dialect;

import org.migrax.model.SchemaModel;
import org.migrax.ops.AlterColumn;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * HyperSQL (HSQLDB 2.7 and newer) dialect, in memory, in files or as a server. Its SQL is close
 * to the standard and to H2's; the migration lock is a row in {@code migrax_lock}, so it also
 * works across processes for a file or server database.
 *
 * @since 0.12.0
 */
public final class HsqldbDialect extends AbstractDialect {
  private static final Set<String> RESERVED = Set.of(
      "absolute", "action", "array", "asymmetric", "authorization", "both", "cast", "collate",
      "condition", "corresponding", "cube", "current_catalog", "current_path", "current_role",
      "current_schema", "cursor", "cycle", "day", "do", "domain", "dynamic", "each", "element",
      "escape", "every", "filter", "first", "free", "function", "global", "groups", "hour",
      "if", "interval", "key", "language", "large", "last", "lateral", "leading", "limit",
      "local", "localtime", "localtimestamp", "match", "member", "merge", "method", "minute",
      "module", "month", "new", "next", "no", "none", "normalize", "of", "offset", "old",
      "only", "open", "over", "overlaps", "partition", "position", "range", "read", "recursive",
      "ref", "release", "result", "return", "returns", "revoke", "rollback", "rollup", "row",
      "rows", "savepoint", "scope", "search", "second", "sensitive", "similar", "specific",
      "start", "static", "symmetric", "system", "system_user", "timezone_hour",
      "timezone_minute", "trailing", "translate", "treat", "trigger", "trim", "unknown", "value",
      "window", "within", "without", "year");

  @Override
  public String id() {
    return "hsqldb";
  }

  /** HSQLDB stores generated columns: no STORED or VIRTUAL keyword. */
  @Override
  protected String generatedColumn(String name, String type, SchemaModel.Generated generated) {
    return name + " " + type + " GENERATED ALWAYS AS (" + generated.expression() + ")";
  }

  @Override
  public List<String> hibernateDialects(int hibernateMajor) {
    return List.of("org.hibernate.dialect.HSQLDialect");
  }

  @Override
  public String eclipseLinkPlatform() {
    return "org.eclipse.persistence.platform.database.HSQLPlatform";
  }

  @Override
  public String openJpaDictionary() {
    return "hsql";
  }

  @Override
  public java.util.List<String> aliases() {
    return java.util.List.of("hsql", "hypersql");
  }

  /** The driver reports "HSQL Database Engine". */
  @Override
  public boolean acceptsProduct(String productName) {
    return productName.toLowerCase(Locale.ROOT).contains("hsql");
  }

  @Override
  protected Set<String> reservedWords() {
    return RESERVED;
  }

  /**
   * HyperSQL takes no sequence value as a column default ({@code GENERATED ... AS SEQUENCE}
   * is its own clause); Hibernate draws ids from the sequence itself.
   */
  @Override
  protected String sequenceDefault(String name) {
    return null;
  }

  @Override
  protected String logicalType(SchemaModel.Column c, String logical) {
    return switch (logical) {
      case "varchar", "nvarchar" -> "varchar(" + length(c) + ")";
      case "text", "clob", "json" -> "clob";
      case "varbinary" -> "varbinary(" + length(c) + ")";
      case "integer" -> "integer";
      case "bigint" -> "bigint";
      case "boolean" -> "boolean";
      case "decimal" -> numeric("numeric", c, "numeric(38,2)");
      case "double" -> "double precision";
      case "float" -> "real";
      case "uuid" -> "uuid";
      case "date" -> "date";
      case "time" -> "time";
      case "timestamp" -> "timestamp(6)";
      case "timestamptz" -> "timestamp(6) with time zone";
      case "blob" -> "blob";
      default -> null;
    };
  }

  @Override
  public NameCase unquotedNames() {
    return NameCase.UPPER;
  }

  @Override
  public String quote(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  /** HyperSQL changes type, nullability and default with separate statements. */
  @Override
  protected String alterColumn(AlterColumn change) {
    SchemaModel.Column after = change.after();
    String prefix = "ALTER TABLE " + tableName(change.table()) + " ALTER COLUMN "
        + q(after.name());
    List<String> statements = new ArrayList<>();
    if (change.typeChanged() || change.sizeChanged()) {
      statements.add(prefix + " SET DATA TYPE " + renderType(after));
    }
    if (change.nullabilityChanged()) {
      statements.add(prefix + (after.nullable() ? " SET NULL" : " SET NOT NULL"));
    }
    if (change.defaultChanged()) {
      statements.add(prefix + (after.defaultValue() == null || after.defaultValue().isBlank()
          ? " DROP DEFAULT" : " SET DEFAULT " + after.defaultValue()));
    }
    if (statements.isEmpty()) {
      statements.add(prefix + " SET DATA TYPE " + renderType(after));
    }
    return String.join(";\n", statements);
  }

  @Override
  protected String renameColumn(String table, String from, String to) {
    return "ALTER TABLE " + tableName(table) + " ALTER COLUMN " + q(from) + " RENAME TO "
        + q(to);
  }

  /** HyperSQL wants the query in parentheses and WITH DATA to copy the rows. */
  @Override
  public String copyTable(String target, String source, List<String> columns) {
    return "CREATE TABLE " + tableName(target) + " AS (SELECT "
        + String.join(", ", columns.stream().map(this::identifier).toList()) + " FROM "
        + tableName(source) + ") WITH DATA";
  }

  /** HyperSQL takes no NULL comment: an empty one removes it. */
  @Override
  protected String commentValue(String comment) {
    return comment == null ? "''" : super.commentValue(comment);
  }

  @Override
  protected String dropIndex(String table, String name) {
    return "DROP INDEX " + q(name);
  }

  @Override
  public boolean updatableViews() {
    return true;
  }

  /** DDL statements commit at once. */
  @Override
  public boolean transactionalDdl() {
    return false;
  }

  /** A row in {@code migrax_lock}: HyperSQL has no lock functions. */
  @Override
  public AutoCloseable acquireMigrationLock(Connection connection, String resource)
      throws SQLException {
    return TableMigrationLock.acquire(connection, resource, "timestamp");
  }

  @Override
  public ScratchSetup scratch() {
    return ScratchSetup.inMemory("jdbc:hsqldb:mem:{name}", "SA", "");
  }

  /** The schema and table HyperSQL puts before each column in a check: {@code PUBLIC.T.}. */
  private static final Pattern QUALIFIER = Pattern.compile(
      "\"?[A-Za-z_][A-Za-z0-9_$]*\"?\\.\"?[A-Za-z_][A-Za-z0-9_$]*\"?\\.(?=[\"A-Za-z_])");

  /** The names HyperSQL makes up for unnamed constraints and their indexes. */
  private static final Pattern MADE_UP = Pattern.compile("(?i)SYS_(?:PK|FK|CT|AC|IDX)_\\w+");

  /** Checks in {@code INFORMATION_SCHEMA}, comments in its {@code SYSTEM_COMMENTS}. */
  @Override
  public SchemaCatalog schemaCatalog() {
    return new SchemaCatalog() {
      /** HSQLDB backs every foreign key with an index named like the key. */
      @Override
      public boolean indexesForeignKeys() {
        return true;
      }

      /** Even when the primary key or another index covers the key's columns. */
      @Override
      public boolean indexesCoveredForeignKeys() {
        return true;
      }

      /** SYS_PK_10092, SYS_FK_10093, SYS_CT_10094, SYS_IDX_SYS_FK_10093_10097 and the like. */
      @Override
      public boolean generatedName(String name) {
        return name != null && MADE_UP.matcher(name).matches();
      }

      @Override
      public void readChecksAndComments(Connection connection, String catalog, String owner,
                                        List<String> tables, Details details) {
        String namespace = owner == null ? "CURRENT_SCHEMA" : "?";
        for (String[] row : query(connection, "SELECT tc.TABLE_NAME, tc.CONSTRAINT_NAME, "
            + "cc.CHECK_CLAUSE FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc JOIN "
            + "INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc ON cc.CONSTRAINT_SCHEMA = "
            + "tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME WHERE "
            + "tc.CONSTRAINT_TYPE = 'CHECK' AND tc.TABLE_SCHEMA = " + namespace, owner)) {
          // NOT NULL columns are checks of their own (SYS_CT_...: COLUMN IS NOT NULL).
          if (row[2] != null && !(row[1].startsWith("SYS_CT_")
              && row[2].toUpperCase(Locale.ROOT).endsWith(" IS NOT NULL"))) {
            // HyperSQL names every column with its schema and table: PUBLIC.CUSTOMER.BALANCE>=0.
            details.addCheck(row[0], row[1], QUALIFIER.matcher(row[2]).replaceAll(""));
          }
        }
        for (String[] row : query(connection, "SELECT OBJECT_NAME, COLUMN_NAME, COMMENT FROM "
            + "INFORMATION_SCHEMA.SYSTEM_COMMENTS WHERE OBJECT_TYPE IN ('TABLE', 'COLUMN') AND "
            + "OBJECT_SCHEMA = " + namespace, owner)) {
          details.addComment(row[0], row[1], row[2]);
        }
      }
    };
  }
}
