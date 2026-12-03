package org.migrax.model;

import java.util.*;

public record SchemaModel(List<Table> tables, List<Sequence> sequences) {
  public SchemaModel { tables=List.copyOf(tables); sequences=List.copyOf(sequences); }
  public SchemaModel(List<Table> tables){ this(tables, List.of()); }
  public static SchemaModel empty(){ return new SchemaModel(List.of(), List.of()); }
  public Table table(String name){ return tables.stream().filter(t->t.name().equals(name)).findFirst().orElse(null); }
  public Sequence sequence(String name){ return sequences.stream().filter(s->s.name().equals(name)).findFirst().orElse(null); }
  public SchemaModel withPrimaryKeyNamesFrom(SchemaModel metadata) {
    List<Table> namedTables = tables.stream().map(table -> {
      PrimaryKey key = table.primaryKey();
      if (key == null) {
        return table;
      }
      PrimaryKey source = metadata.table(table.name()) == null
          ? null
          : metadata.table(table.name()).primaryKey();
      boolean existingKey = source != null && key.columns().equals(source.columns());
      String constraintName = existingKey
          ? source.constraintName()
          : primaryKeyConstraintName(table.name());
      return new Table(table.name(), table.columns(),
          new PrimaryKey(key.columns(), constraintName), table.indexes(), table.foreignKeys(),
          table.checks(), table.comment());
    }).toList();
    return new SchemaModel(namedTables, sequences);
  }

  /**
   * This model with table and column names spelled as in {@code reference} where they differ
   * only in letter case. Used for a schema read from a database that folds unquoted names
   * (MySQL with lower_case_table_names, PostgreSQL, H2, Oracle): there {@code categories_seq} is
   * the table an entity maps as {@code categories_SEQ}. Names with more than one case-insensitive
   * match are left alone.
   */
  public SchemaModel withNameCaseFrom(SchemaModel reference) {
    Map<String, String> tableNames = new HashMap<>();
    for (Table table : tables) {
      String match = caseMatch(table.name(), tables.stream().map(Table::name).toList(),
          reference.tables().stream().map(Table::name).toList());
      if (match != null) {
        tableNames.put(table.name(), match);
      }
    }
    Map<String, Map<String, String>> columnNames = new HashMap<>();
    for (Table table : tables) {
      Table ref = reference.table(tableNames.getOrDefault(table.name(), table.name()));
      Map<String, String> renamed = new HashMap<>();
      if (ref != null) {
        List<String> own = table.columns().stream().map(Column::name).toList();
        List<String> theirs = ref.columns().stream().map(Column::name).toList();
        for (String column : own) {
          String match = caseMatch(column, own, theirs);
          if (match != null) {
            renamed.put(column, match);
          }
        }
      }
      columnNames.put(table.name(), renamed);
    }
    List<Table> result = new ArrayList<>();
    for (Table table : tables) {
      Map<String, String> cols = columnNames.get(table.name());
      java.util.function.Function<List<String>, List<String>> map =
          names -> names.stream().map(n -> cols.getOrDefault(n, n)).toList();
      List<Column> columns = table.columns().stream()
          .map(c -> !cols.containsKey(c.name()) ? c : new Column(cols.get(c.name()), c.sqlType(),
              c.nullable(), c.length(), c.precision(), c.scale(), c.defaultValue(), c.unique(),
              c.identity(), c.sequenceName(), c.logicalType(), c.comment(), c.generated()))
          .toList();
      PrimaryKey key = table.primaryKey() == null ? null
          : new PrimaryKey(map.apply(table.primaryKey().columns()),
              table.primaryKey().constraintName());
      List<Index> indexes = table.indexes().stream()
          .map(i -> i.withColumnNames(map::apply)).toList();
      List<ForeignKey> keys = table.foreignKeys().stream().map(k -> {
        Map<String, String> target = columnNames.getOrDefault(k.referencedTable(), Map.of());
        return k.withColumns(map.apply(k.columns()),
            tableNames.getOrDefault(k.referencedTable(), k.referencedTable()),
            k.referencedColumns().stream().map(n -> target.getOrDefault(n, n)).toList());
      }).toList();
      result.add(new Table(tableNames.getOrDefault(table.name(), table.name()), columns, key,
          indexes, keys, table.checks(), table.comment()));
    }
    return new SchemaModel(result, sequences);
  }

  /**
   * This model, read from a database, with the sequences of {@code entities} that already exist
   * there: as a real sequence (named in {@code existingSequences}, lower case), or as the
   * one-column {@code next_val} table that databases without sequences use (MySQL). Such a table
   * becomes the sequence. Other database sequences are left out on purpose, because many belong
   * to identity columns and must never be dropped.
   */
  public SchemaModel withSequencesFrom(SchemaModel entities, Set<String> existingSequences) {
    List<Table> keptTables = new ArrayList<>(tables);
    List<Sequence> found = new ArrayList<>(sequences);
    for (Sequence sequence : entities.sequences()) {
      if (found.stream().anyMatch(s -> s.name().equalsIgnoreCase(sequence.name()))) {
        continue;
      }
      Table emulated = keptTables.stream()
          .filter(t -> t.name().equalsIgnoreCase(sequence.name()) && t.columns().size() == 1
              && t.columns().get(0).name().equalsIgnoreCase("next_val"))
          .findFirst().orElse(null);
      if (emulated != null) {
        keptTables.remove(emulated);
        found.add(sequence);
      } else if (existingSequences.contains(sequence.name().toLowerCase(Locale.ROOT))) {
        found.add(sequence);
      }
    }
    return new SchemaModel(keptTables, found);
  }

  /**
   * The one name in {@code theirs} equal to {@code name} ignoring case, when {@code theirs} has no
   * exact match and both lists have exactly one such name; otherwise null.
   */
  private static String caseMatch(String name, List<String> own, List<String> theirs) {
    if (theirs.contains(name)) {
      return null;
    }
    // An exact name ("customers") is the database's customers.
    List<String> matches = theirs.stream()
        .filter(n -> bareName(n).equalsIgnoreCase(bareName(name))).toList();
    long ownMatches = own.stream()
        .filter(n -> bareName(n).equalsIgnoreCase(bareName(name))).count();
    return matches.size() == 1 && ownMatches == 1 ? matches.get(0) : null;
  }

  /** Length that matters for comparison: 255 when unset for sized types, null otherwise. */
  public static Integer effectiveLength(Column column) {
    String logical = column.logicalType() == null ? "" : column.logicalType();
    boolean sized = logical.equals("varchar") || logical.equals("nvarchar")
        || logical.equals("varbinary");
    if (!sized) {
      return null;
    }
    Integer length = column.length();
    return length != null ? length : Integer.valueOf(255);
  }

  /**
   * Keeps the existing column type from {@code previous} where Hibernate's schema validation
   * accepts it for the new mapping, so switching how entities are read does not create type
   * changes: a smaller integer type stored in a wider existing column, and an enum type stored
   * in an existing character column.
   */
  public SchemaModel withCompatibleTypesFrom(SchemaModel previous) {
    return withCompatibleTypesFrom(previous, (existing, wanted) -> false);
  }

  /**
   * Like {@link #withCompatibleTypesFrom(SchemaModel)}, and also keeps the existing type where
   * {@code sameSqlType} says both columns get the same SQL type in the target database, for
   * example {@code Instant} and {@code LocalDateTime} are both {@code datetime(6)} on MySQL.
   */
  public SchemaModel withCompatibleTypesFrom(
      SchemaModel previous, java.util.function.BiPredicate<Column, Column> sameSqlType) {
    List<Table> result = new ArrayList<>();
    for (Table table : tables) {
      Table old = previous.table(table.name());
      if (old == null) {
        result.add(table);
        continue;
      }
      List<Column> columns = new ArrayList<>();
      for (Column column : table.columns()) {
        Column existing = old.column(column.name());
        columns.add(existing != null
            && (compatibleType(existing, column) || sameSqlType.test(existing, column))
            ? new Column(column.name(), existing.sqlType(), column.nullable(), existing.length(),
                existing.precision(), existing.scale(), column.defaultValue(), column.unique(),
                column.identity(), column.sequenceName(), existing.logicalType(),
                column.comment(), existing.generated())
            : column);
      }
      result.add(new Table(table.name(), columns, table.primaryKey(), table.indexes(),
          table.foreignKeys(), table.checks(), table.comment()));
    }
    return new SchemaModel(result, sequences);
  }

  private static boolean compatibleType(Column existing, Column wanted) {
    int existingRank = integralRank(existing);
    int wantedRank = integralRank(wanted);
    if (existingRank > 0 && wantedRank > 0) {
      return existingRank >= wantedRank;
    }
    String wantedType = typeText(wanted);
    String existingLogical = existing.logicalType() == null ? "" : existing.logicalType();
    if (wantedType.startsWith("enum") && (existingLogical.equals("varchar")
        || existingLogical.equals("nvarchar"))) {
      return true;
    }
    return false;
  }

  private static String typeText(Column column) {
    String sql = column.sqlType() == null ? "" : column.sqlType();
    return sql.trim().toLowerCase(Locale.ROOT);
  }

  /** 1 tinyint, 2 smallint, 3 integer, 4 bigint; 0 for other types. */
  private static int integralRank(Column column) {
    String type = typeText(column).replace(" ", "");
    String logical = column.logicalType() == null ? "" : column.logicalType();
    if (type.equals("tinyint") || type.equals("number(3,0)")) return 1;
    if (type.equals("smallint") || type.equals("number(5,0)")) return 2;
    if (type.equals("bigint") || type.equals("number(19,0)")) return 4;
    if (type.equals("integer") || type.equals("int") || type.equals("number(10,0)")) return 3;
    if (logical.equals("bigint")) return 4;
    if (logical.equals("integer") && type.equals(logical)) return 3;
    return 0;
  }

  /**
   * Keeps the names of primary keys, foreign keys and indexes from {@code previous} when only
   * their names differ, so a naming change does not drop and recreate constraints.
   */
  public SchemaModel withConstraintNamesFrom(SchemaModel previous) {
    SchemaModel named = withPrimaryKeyNamesFrom(previous);
    List<Table> result = new ArrayList<>();
    for (Table table : named.tables()) {
      Table old = previous.table(table.name());
      if (old == null) {
        result.add(table);
        continue;
      }
      List<ForeignKey> keys = new ArrayList<>();
      for (ForeignKey key : table.foreignKeys()) {
        ForeignKey match = old.foreignKeys().stream()
            .filter(k -> k.name().equals(key.name())).findFirst()
            .or(() -> old.foreignKeys().stream()
                .filter(k -> k.columns().equals(key.columns())
                    && k.referencedTable().equals(key.referencedTable())
                    && k.referencedColumns().equals(key.referencedColumns()))
                .findFirst())
            .orElse(null);
        keys.add(match != null && match.columns().equals(key.columns())
            && match.referencedTable().equals(key.referencedTable())
            && match.referencedColumns().equals(key.referencedColumns())
            ? key.withName(match.name())
            : key);
      }
      List<Index> indexes = new ArrayList<>();
      for (Index index : table.indexes()) {
        Index match = old.indexes().stream().filter(index::sameAs).findFirst().orElse(null);
        boolean sameNameExists = old.indexes().stream().anyMatch(i -> i.name().equals(index.name()));
        indexes.add(match != null && !sameNameExists ? index.withName(match.name()) : index);
      }
      List<Check> checks = new ArrayList<>();
      for (Check check : table.checks()) {
        boolean sameName = old.checks().stream().anyMatch(c -> c.name().equals(check.name()));
        Check match = sameName || !hasGeneratedName(table.name(), check) ? null
            : old.checks().stream().filter(c -> c.expression().equals(check.expression())
                && table.checks().stream().noneMatch(t -> t.name().equals(c.name())))
                .findFirst().orElse(null);
        checks.add(match == null ? check : new Check(match.name(), check.expression()));
      }
      result.add(new Table(table.name(), table.columns(), table.primaryKey(), indexes, keys,
          checks, table.comment()));
    }
    return new SchemaModel(result, named.sequences());
  }

  /**
   * Whether an index entry is an expression rather than a column: it is written in parentheses
   * ({@code (lower(email))}), as an index definition may spell one.
   *
   * @since 0.20.0
   */
  public static boolean indexExpression(String entry) {
    return entry != null && entry.length() > 2 && entry.startsWith("(") && entry.endsWith(")");
  }

  /**
   * Whether a name must keep its exact letter case: it is written in double quotes
   * ({@code "customers"}), as SQL spells such a name. Dialects write it quoted, as it is. Only
   * readers that know the application sends the name quoted make such names (Spring Data JDBC,
   * where a written name's case differs from the case the database gives unquoted names).
   *
   * @since 0.17.0
   */
  public static boolean exactName(String name) {
    return name != null && name.length() > 2 && name.startsWith("\"") && name.endsWith("\"");
  }

  /**
   * The name without the quotes of an {@linkplain #exactName exact name}; other names as they
   * are.
   *
   * @since 0.17.0
   */
  public static String bareName(String name) {
    return exactName(name) ? name.substring(1, name.length() - 1) : name;
  }

  /** A name to build constraint names from: exact names in lower case without their quotes. */
  private static String plainName(String name) {
    return exactName(name) ? bareName(name).toLowerCase(Locale.ROOT) : name;
  }

  public static String primaryKeyConstraintName(String tableName) {
    tableName = plainName(tableName);
    String candidate = tableName + "_pkey";
    if (candidate.length() <= 30) {
      return candidate;
    }
    return candidate.substring(0, 21) + "_"
        + String.format(java.util.Locale.ROOT, "%08x", tableName.hashCode());
  }
  /** Shortens a constraint name to at most 30 characters (Oracle before 12.2) with a hash. */
  public static String boundedName(String candidate) {
    if (candidate.length() <= 30) {
      return candidate;
    }
    return candidate.substring(0, 21) + "_"
        + String.format(java.util.Locale.ROOT, "%08x", candidate.hashCode());
  }

  /**
   * The column that is the table's whole primary key, or null when the key has several columns
   * or there is none. A unique constraint on it adds nothing.
   *
   * @since 0.20.1
   */
  public static String soleKeyColumn(Table table) {
    return table.primaryKey() != null && table.primaryKey().columns().size() == 1
        ? table.primaryKey().columns().get(0) : null;
  }

  /** Stable name for a single-column unique constraint, at most 30 characters for Oracle. */
  public static String uniqueConstraintName(String tableName, String columnName) {
    tableName = plainName(tableName);
    columnName = plainName(columnName);
    String candidate = "uk_" + tableName + "_" + columnName;
    if (candidate.length() <= 30) {
      return candidate;
    }
    return candidate.substring(0, 21) + "_"
        + String.format(java.util.Locale.ROOT, "%08x", (tableName + "." + columnName).hashCode());
  }

  /**
   * A table.
   *
   * @param checks check constraints (since 0.5.0)
   * @param comment the table comment, or null (since 0.5.0)
   */
  public record Table(String name, List<Column> columns, PrimaryKey primaryKey, List<Index> indexes, List<ForeignKey> foreignKeys, List<Check> checks, String comment) {
    public Table { columns=List.copyOf(columns); indexes=List.copyOf(indexes); foreignKeys=List.copyOf(foreignKeys); checks = checks == null ? List.of() : List.copyOf(checks); comment = blankToNull(comment); }
    public Table(String name, List<Column> columns, PrimaryKey primaryKey, List<Index> indexes, List<ForeignKey> foreignKeys) { this(name, columns, primaryKey, indexes, foreignKeys, List.of(), null); }
    public Column column(String name){return columns.stream().filter(c->c.name().equals(name)).findFirst().orElse(null);}
  }

  /**
   * A generated (computed) column's expression, as the database reports it: PostgreSQL's
   * {@code GENERATED ALWAYS AS (expression) STORED}, MySQL's {@code VIRTUAL} or {@code STORED}
   * ones. Only read from databases; entities don't declare them.
   *
   * @param expression the SQL expression, without the outer parentheses
   * @param stored whether the value is stored (STORED, PERSISTED) rather than computed on read
   * @since 0.20.1
   */
  public record Generated(String expression, boolean stored) {
    public Generated { Objects.requireNonNull(expression, "expression"); }
  }

  /**
   * A column.
   *
   * @param comment the column comment, or null (since 0.5.0)
   * @param generated how the database computes the column, or null (since 0.20.1)
   */
  public record Column(String name, String sqlType, boolean nullable, Integer length, Integer precision, Integer scale, String defaultValue, boolean unique, boolean identity, String sequenceName, String logicalType, String comment, Generated generated) {
    public Column { comment = blankToNull(comment); }
    public Column(String name, String sqlType, boolean nullable, Integer length, Integer precision, Integer scale, String defaultValue, boolean unique, boolean identity, String sequenceName, String logicalType, String comment) { this(name, sqlType, nullable, length, precision, scale, defaultValue, unique, identity, sequenceName, logicalType, comment, null); }
    /** As before 0.20.1 for plain columns, so recorded schema readings stay as they were. */
    @Override public String toString() { return "Column[name=" + name + ", sqlType=" + sqlType + ", nullable=" + nullable + ", length=" + length + ", precision=" + precision + ", scale=" + scale + ", defaultValue=" + defaultValue + ", unique=" + unique + ", identity=" + identity + ", sequenceName=" + sequenceName + ", logicalType=" + logicalType + ", comment=" + comment + (generated == null ? "" : ", generated=" + generated) + "]"; }
    public Column(String name, String sqlType, boolean nullable, Integer length, Integer precision, Integer scale, String defaultValue, boolean unique, boolean identity, String sequenceName, String logicalType) { this(name, sqlType, nullable, length, precision, scale, defaultValue, unique, identity, sequenceName, logicalType, null); }
    public Column(String name,String sqlType,boolean nullable,Integer length,Integer precision,Integer scale,String defaultValue,boolean unique){this(name,sqlType,nullable,length,precision,scale,defaultValue,unique,false,null,sqlType);}
  }

  /**
   * A check constraint.
   *
   * @param name the constraint name
   * @param expression the SQL condition, without {@code CHECK} and the outer parentheses
   * @since 0.5.0
   */
  public record Check(String name, String expression) {}

  /**
   * The name Migrax gives a check constraint that has none: {@code ck_<table>_<hash>}, from
   * the table and the condition, at most 30 characters for Oracle. Changing the condition
   * changes the name, so the old constraint is dropped and the new one added.
   *
   * @since 0.5.0
   */
  public static String checkConstraintName(String table, String expression) {
    String hash = String.format(Locale.ROOT, "%08x",
        expression.strip().replaceAll("\\s+", " ").hashCode());
    String prefix = "ck_" + plainName(table);
    return (prefix.length() > 21 ? prefix.substring(0, 21) : prefix) + "_" + hash;
  }

  /** Type casts databases add when they store a condition: {@code ::numeric}, {@code :::INT8}. */
  private static final java.util.regex.Pattern CAST = java.util.regex.Pattern.compile(
      "(?i):{2,3}[a-z_][a-z0-9_]*(\\s+(varying|precision))?(\\([0-9, ]*\\))?(\\[\\])?");

  /**
   * Whether two check conditions are the same once written the way a database stores them:
   * databases add parentheses, quotes and type casts and change case ({@code balance >= 0}
   * comes back as {@code ((balance >= (0)::numeric))} or {@code ([balance]>=(0))}).
   *
   * @since 0.6.0
   */
  public static boolean sameCheckCondition(String a, String b) {
    return a != null && b != null && normalizedCondition(a).equals(normalizedCondition(b));
  }

  private static String normalizedCondition(String condition) {
    return CAST.matcher(condition).replaceAll("").toLowerCase(Locale.ROOT)
        .replace("!=", "<>").replaceAll("[\"`\\[\\]()\\s]", "");
  }

  /**
   * Whether two checks are the same constraint: the same name and condition, where spacing and
   * parentheses around the whole condition don't count. Databases store conditions their own
   * way ({@code (a >= 0)} comes back as {@code ((a >= 0))} on some), so two databases with the
   * same check can report it differently. Inner parentheses still count:
   * {@code (a or b) and c} is not {@code a or (b and c)}.
   *
   * @since 0.14.0
   */
  public static boolean sameCheck(Check a, Check b) {
    return a.name().equalsIgnoreCase(b.name())
        && unwrapped(a.expression()).equals(unwrapped(b.expression()));
  }

  private static String unwrapped(String condition) {
    String text = condition.strip().replaceAll("\\s+", " ")
        .replaceAll("\\s*([()])\\s*", "$1");
    while (text.startsWith("(") && text.endsWith(")") && wrapsAll(text)) {
      text = text.substring(1, text.length() - 1).strip();
    }
    return text;
  }

  /** Whether the first parenthesis closes at the very end. */
  private static boolean wrapsAll(String text) {
    int depth = 0;
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch == '\'') {
        quoted = !quoted;
      } else if (!quoted && ch == '(') {
        depth++;
      } else if (!quoted && ch == ')' && --depth == 0 && i < text.length() - 1) {
        return false;
      }
    }
    return true;
  }

  /** Whether a check has the name Migrax gives a check without one. */
  public static boolean hasGeneratedName(String table, Check check) {
    return check.name().equals(checkConstraintName(table, check.expression()));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
  public record PrimaryKey(List<String> columns, String constraintName){
    public PrimaryKey { columns = List.copyOf(columns); }
    public PrimaryKey(List<String> columns) { this(columns, null); }
  }
  /**
   * An index. An entry of {@code columns} in parentheses is an expression the database indexes
   * instead of a column ({@code (lower(email))}); dialects write it as it is.
   *
   * @param where the condition of a partial index, as the database writes it, or null for an
   *     index on every row (since 0.20.0)
   */
  public record Index(String name, List<String> columns, boolean unique, String where,
                      IndexDetails details) {
    public Index {
      columns = List.copyOf(columns);
      details = details == null ? IndexDetails.NONE : details;
    }

    public Index(String name, List<String> columns, boolean unique) {
      this(name, columns, unique, null, IndexDetails.NONE);
    }

    public Index(String name, List<String> columns, boolean unique, String where) {
      this(name, columns, unique, where, IndexDetails.NONE);
    }

    /** This index under another name. */
    public Index withName(String newName) {
      return new Index(newName, columns, unique, where, details);
    }

    /** This index with its columns, also the included ones, renamed by {@code rename}. */
    public Index withColumnNames(java.util.function.UnaryOperator<List<String>> rename) {
      return new Index(name, rename.apply(columns), unique, where,
          details.withInclude(rename.apply(details.include())));
    }

    /** Whether the other index covers the same rows and keys, whatever its name. */
    public boolean sameAs(Index other) {
      return columns.equals(other.columns) && unique == other.unique
          && Objects.equals(where, other.where) && details.equals(other.details);
    }
  }

  /**
   * What an index read exactly from a database has beyond its keys (PostgreSQL): the access
   * method, per key the options written after it, the columns it only carries, and whether two
   * nulls count as equal for a unique index.
   *
   * @param method the access method ({@code gin}, {@code gist}), or null for the default one
   * @param keyOptions per entry of the index's columns, the text after it ({@code DESC},
   *     {@code gin_trgm_ops}, {@code COLLATE "C"}), or empty for none; an empty list when no
   *     entry has any
   * @param include the columns in {@code INCLUDE (...)}
   * @param nullsNotDistinct whether the index is {@code NULLS NOT DISTINCT}
   * @param constraint whether the unique index belongs to a unique constraint, so it is made and
   *     dropped as the constraint
   * @since 0.20.0
   */
  public record IndexDetails(String method, List<String> keyOptions, List<String> include,
                             boolean nullsNotDistinct, boolean constraint) {
    public static final IndexDetails NONE =
        new IndexDetails(null, List.of(), List.of(), false, false);

    public IndexDetails {
      keyOptions = keyOptions.stream().allMatch(String::isEmpty) ? List.of()
          : List.copyOf(keyOptions);
      include = List.copyOf(include);
    }

    public IndexDetails(String method, List<String> keyOptions, List<String> include,
                        boolean nullsNotDistinct) {
      this(method, keyOptions, include, nullsNotDistinct, false);
    }

    /** These details with other included columns. */
    public IndexDetails withInclude(List<String> columns) {
      return new IndexDetails(method, keyOptions, columns, nullsNotDistinct, constraint);
    }

    /** The options written after the key at {@code position} (0-based), or empty. */
    public String keyOption(int position) {
      return position < keyOptions.size() ? keyOptions.get(position) : "";
    }
  }

  /**
   * A foreign key.
   *
   * @param onDelete what deleting a referenced row does ({@code CASCADE}, {@code SET NULL},
   *     {@code SET DEFAULT}), or null for the database's default (refuse); only read from a
   *     database exactly (since 0.20.0)
   * @param onUpdate the same for changing a referenced key (since 0.20.0)
   */
  public record ForeignKey(String name, List<String> columns, String referencedTable,
                           List<String> referencedColumns, String onDelete, String onUpdate) {
    public ForeignKey {
      columns = List.copyOf(columns);
      referencedColumns = List.copyOf(referencedColumns);
    }

    public ForeignKey(String name, List<String> columns, String referencedTable,
                      List<String> referencedColumns) {
      this(name, columns, referencedTable, referencedColumns, null, null);
    }

    /** This key under another name. */
    public ForeignKey withName(String newName) {
      return new ForeignKey(newName, columns, referencedTable, referencedColumns, onDelete,
          onUpdate);
    }

    /** This key on other columns or referencing other ones, keeping its actions. */
    public ForeignKey withColumns(List<String> newColumns, String newReferencedTable,
                                  List<String> newReferencedColumns) {
      return new ForeignKey(name, newColumns, newReferencedTable, newReferencedColumns,
          onDelete, onUpdate);
    }
  }
  /**
   * A sequence. A database sequence by default; with {@code table}, a row in a table that
   * holds the next values of several sequences, one row each (EclipseLink's table sequencing:
   * the name in {@code nameColumn}, the counter in {@code valueColumn}). The table itself is
   * one of the model's tables.
   *
   * @param table the table holding the sequence's row, or null for a database sequence
   *     (since 0.6.0)
   * @param nameColumn the table's column with the sequence name (since 0.6.0)
   * @param valueColumn the table's column with the last value handed out (since 0.6.0)
   */
  public record Sequence(String name, Long initialValue, Long allocationSize, String table,
                         String nameColumn, String valueColumn) {
    public Sequence(String name, Long initialValue, Long allocationSize) {
      this(name, initialValue, allocationSize, null, null, null);
    }

    /** Whether the sequence is a row in a table rather than a database sequence. */
    public boolean inTable() {
      return table != null;
    }
  }
}
