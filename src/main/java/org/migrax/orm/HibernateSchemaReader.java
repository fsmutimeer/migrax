package org.migrax.orm;

import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import org.migrax.util.Log;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.migrax.orm.HibernateMapping.call;
import static org.migrax.orm.HibernateMapping.constraintName;
import static org.migrax.orm.HibernateMapping.generatedName;
import static org.migrax.orm.HibernateMapping.logicalType;
import static org.migrax.orm.HibernateMapping.normalize;
import static org.migrax.orm.HibernateMapping.text;

import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.model.relational.Sequence;
import org.hibernate.boot.registry.BootstrapServiceRegistry;
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.mapping.Column;
import org.hibernate.mapping.Component;
import org.hibernate.mapping.ForeignKey;
import org.hibernate.mapping.Index;
import org.hibernate.mapping.PersistentClass;
import org.hibernate.mapping.Property;
import org.hibernate.mapping.Selectable;
import org.hibernate.mapping.SingleTableSubclass;
import org.hibernate.mapping.Table;
import org.hibernate.mapping.UniqueKey;

/**
 * Reads the schema from Hibernate 6's own mapping model, so names, types, join tables,
 * collection tables, inheritance and sequences are exactly what Hibernate expects. Hibernate is
 * booted without a database connection.
 *
 * <p>This class is loaded in a child class loader of the application's class loader, because
 * Hibernate is an application dependency rather than a Migrax dependency.
 */
public final class HibernateSchemaReader {
  /** Setting that keeps the check constraints Hibernate 6+ derives from enum columns. */
  public static final String ENUM_CHECKS = "migrax.enum-checks";

  /** Hibernate's own enum check, e.g. {@code status between 0 and 1} or {@code tier in (...)}. */
  private static final Pattern ENUM_CHECK = Pattern.compile(
      "(?is)\\(?\\s*[\"`\\[]?[A-Za-z0-9_$]+[\"`\\]]?\\s+(between\\s+-?\\d+\\s+and\\s+-?\\d+"
          + "|in\\s*\\(.*\\))\\s*\\)?");

  /** Whether enum checks are kept for this read. */
  private boolean enumChecks;

  /** Table name to the entity class that owns it, from the last read. */
  private final Map<String, String> entities = new LinkedHashMap<>();

  /** Discriminator columns: Hibernate 6+ checks their values; Migrax leaves that out. */
  private final java.util.Set<Column> discriminators =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

  /** List order columns: Hibernate 7 checks that they are not negative. */
  private final java.util.Set<Column> orderColumns =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

  private static final String CAMEL_CASE_TO_UNDERSCORES =
      "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy";

  /** Hibernate's version string, e.g. 6.6.13.Final. */
  public String version() {
    return org.hibernate.Version.getVersionString();
  }

  /**
   * Builds Hibernate's mapping for the given classes and converts it.
   *
   * @param classes entity and converter classes
   * @param settings Hibernate settings from the application configuration
   * @param naming naming strategy to use when the settings do not name one
   * @param dialect Migrax dialect of the target database
   */
  public SchemaModel read(List<Class<?>> classes, Map<String, String> settings,
                          NamingStrategy naming, Dialect dialect) {
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    StandardServiceRegistryBuilder builder = registryBuilder(loader, settings, naming, dialect);
    builder.applySetting("hibernate.boot.allow_jdbc_metadata_access", "false");
    builder.applySetting("hibernate.temp.use_jdbc_metadata_defaults", "false");
    // The server's version, when known: Hibernate's types depend on it (boolean on Oracle 23ai).
    dialect.serverSettings().forEach(builder::applySetting);
    StandardServiceRegistry registry = builder.build();
    try {
      Metadata metadata = sources(registry, classes, settings).buildMetadata();
      if (beanValidationApplies(loader, settings)) {
        applyBeanValidation(metadata);
      }
      enumChecks = "true".equalsIgnoreCase(settings.get(ENUM_CHECKS));
      readEntities(metadata);
      return convert(metadata, dialect);
    } finally {
      StandardServiceRegistryBuilder.destroy(registry);
    }
  }

  /**
   * The mapping sources: the annotated classes and the hbm.xml files Migrax found
   * ({@link ModelExtractor#HBM_MAPPINGS}).
   */
  static MetadataSources sources(StandardServiceRegistry registry, List<Class<?>> classes,
                                 Map<String, String> settings) {
    MetadataSources sources = new MetadataSources(registry);
    classes.forEach(sources::addAnnotatedClass);
    for (String resource : ModelExtractor.hbmMappings(settings)) {
      sources.addResource(resource);
    }
    return sources;
  }

  /**
   * Table name to the class name of the entity that owns it, from the last {@link #read}. A
   * single-table hierarchy maps to its root class.
   *
   * @since 0.18.0
   */
  public Map<String, String> entities() {
    return Map.copyOf(entities);
  }

  private void readEntities(Metadata metadata) {
    entities.clear();
    Map<String, List<PersistentClass>> roots = new LinkedHashMap<>();
    for (PersistentClass entity : metadata.getEntityBindings()) {
      Table table = entity.getTable();
      if (table == null || entity.getClassName() == null) {
        continue;
      }
      if (entity.getSuperclass() == null) {
        entities.put(table.getName(), entity.getClassName());
        // Only tables convert() writes: a @Subselect entity has no table name.
        if (table.getName() != null && table.isPhysicalTable() && table.getSubselect() == null
            && !table.isAbstractUnionTable()) {
          roots.computeIfAbsent(table.getName(), name -> new ArrayList<>()).add(entity);
        }
      } else {
        entities.putIfAbsent(table.getName(), entity.getClassName());
      }
    }
    roots.forEach((table, mapped) -> {
      String column = mapped.size() > 1 ? conflictingColumn(mapped) : null;
      if (column != null) {
        // Apereo CAS maps its ticket table once per database and picks one at runtime.
        List<String> classes = mapped.stream().map(PersistentClass::getClassName).toList();
        Log.warnOnce("entities on " + table, "Table {} is mapped by {} unrelated entities ({}), "
            + "which define column {} differently. Hibernate reads one table with the first "
            + "one's columns. If the application uses only one of them at a time, leave the "
            + "others out with migrax.exclude-entities=<class names>.", Log.terminalText(table),
            classes.size(), Log.terminalText(String.join(", ", classes)),
            Log.terminalText(column));
      }
    });
  }

  /**
   * A column that two of the entities define differently (type, length, nullability), or null.
   * Entities that share a table but split its columns (OpenMRS's User and LoginCredential on
   * users) are fine.
   */
  private static String conflictingColumn(List<PersistentClass> mapped) {
    Map<String, String> seen = new HashMap<>();
    for (PersistentClass entity : mapped) {
      List<Object> values = new ArrayList<>();
      if (entity.getIdentifier() != null) {
        values.add(entity.getIdentifier());
      }
      propertyClosure(entity).forEach(property -> values.add(property.getValue()));
      for (Object value : values) {
        for (Selectable selectable : selectables(value)) {
          if (selectable instanceof Column column) {
            String definition = call(column, "getSqlType") + "/" + call(column, "getLength")
                + "/" + column.isNullable();
            String before = seen.putIfAbsent(column.getName().toLowerCase(java.util.Locale.ROOT),
                definition);
            if (before != null && !before.equals(definition)) {
              return column.getName();
            }
          }
        }
      }
    }
    return null;
  }

  /** Service registry builder with Migrax's dialect and naming defaults and user settings. */
  static StandardServiceRegistryBuilder registryBuilder(ClassLoader loader,
                                                        Map<String, String> settings,
                                                        NamingStrategy naming, Dialect dialect) {
    BootstrapServiceRegistry bootstrap = new BootstrapServiceRegistryBuilder()
        .applyClassLoader(loader)
        .build();
    StandardServiceRegistryBuilder builder = new StandardServiceRegistryBuilder(bootstrap);
    Map<String, Object> config = new LinkedHashMap<>();
    int major = majorVersion(org.hibernate.Version.getVersionString());
    // Empty when the project's own hibernate.dialect setting applies.
    List<String> hibernateDialects = dialect.hibernateDialects(major);
    Object target = hibernateDialects.isEmpty() ? null : firstLoadable(loader, hibernateDialects);
    if (target != null) {
      config.put("hibernate.dialect", target);
    }
    if (naming.micronaut()) {
      config.put("hibernate.physical_naming_strategy", micronautPhysicalStrategy(loader));
      // Micronaut Data switches Hibernate to legacy id names (one hibernate_sequence).
      config.put("hibernate.id.db_structure_naming_strategy", "legacy");
    } else if (naming.snakeCase()) {
      config.put("hibernate.physical_naming_strategy", snakeCaseStrategy(loader));
    }
    if (naming.springJoinTables()) {
      config.put("hibernate.implicit_naming_strategy", springImplicitStrategy(loader));
    }
    config.putAll(settings);
    String own = settings.get("hibernate.dialect");
    if (target != null && own != null && namesAnotherDatabase(own, dialect, major)) {
      // An application that runs on several databases names one of them (often H2 for
      // development); the migrations are for the database Migrax works on.
      config.put("hibernate.dialect", target);
      // Reading the entities and validating them both get here: one warning is enough.
      Log.warnOnce("hibernate.dialect " + own + " " + dialect.id(), "Reading the entities with "
          + "{} for {}: the application's hibernate.dialect {} is for another database.", target,
          dialect.id(), Log.terminalText(own));
    }
    builder.applySettings(config);
    return builder;
  }

  /**
   * Whether a Hibernate dialect class belongs to another database than {@code dialect}: one
   * that another Migrax dialect uses and {@code dialect} doesn't. A class no Migrax dialect
   * uses (a project's own subclass) is left to the project.
   */
  static boolean namesAnotherDatabase(String hibernateDialect, Dialect dialect, int major) {
    return !dialect.usesHibernateDialect(hibernateDialect, major)
        && Dialects.NAMES.stream().map(Dialects::byName)
            .anyMatch(other -> other.usesHibernateDialect(hibernateDialect, major));
  }

  /** Micronaut Data's own strategy when the application has it, otherwise the same rule. */
  private static Object micronautPhysicalStrategy(ClassLoader loader) {
    String micronaut = "io.micronaut.data.hibernate.naming.DefaultPhysicalNamingStrategy";
    try {
      Class.forName(micronaut, false, loader);
      return micronaut;
    } catch (ClassNotFoundException | LinkageError e) {
      // An instance, because the application's class loader cannot see Migrax's adapters.
      return new MicronautLikePhysicalNamingStrategy();
    }
  }

  /** Hibernate's CamelCaseToUnderscoresNamingStrategy (5.5+), otherwise the same rule. */
  private static Object snakeCaseStrategy(ClassLoader loader) {
    try {
      Class.forName(CAMEL_CASE_TO_UNDERSCORES, false, loader);
      return CAMEL_CASE_TO_UNDERSCORES;
    } catch (ClassNotFoundException | LinkageError e) {
      return new SnakeCasePhysicalNamingStrategy();
    }
  }

  private static Object springImplicitStrategy(ClassLoader loader) {
    String spring = "org.springframework.boot.orm.jpa.hibernate.SpringImplicitNamingStrategy";
    try {
      Class.forName(spring, false, loader);
      return spring;
    } catch (ClassNotFoundException | LinkageError e) {
      // An instance, because the application's class loader cannot see Migrax's adapters.
      return new SpringLikeImplicitNamingStrategy();
    }
  }

  // ------------------------------------------------------------------ conversion

  /** Identity id columns for Hibernate versions without Column.isIdentity() (before 6.4). */
  private java.util.Set<Column> identityColumns = java.util.Set.of();

  private SchemaModel convert(Metadata metadata, Dialect dialect) {
    if (COLUMN_IS_IDENTITY == null) {
      identityColumns = identityColumns(metadata);
    }
    derivedCheckColumns(metadata);
    List<SchemaModel.Table> tables = new ArrayList<>();
    List<SchemaModel.Sequence> sequences = new ArrayList<>();
    boolean tableSequences = dialect.hibernateSequencesAreTables();
    for (Namespace namespace : metadata.getDatabase().getNamespaces()) {
      for (Table table : namespace.getTables()) {
        if (!table.isPhysicalTable() || isView(table) || table.getSubselect() != null
            || table.isAbstractUnionTable()) {
          continue;
        }
        // Without sequences (MySQL, SQLite), Hibernate maps them to one-column next_val tables.
        if (tableSequences && columns(table).size() == 1
            && "next_val".equalsIgnoreCase(columns(table).get(0).getName())) {
          sequences.add(new SchemaModel.Sequence(table.getName(), 1L, 50L));
          continue;
        }
        tables.add(convert(table, metadata, dialect));
      }
      for (Sequence sequence : namespace.getSequences()) {
        sequences.add(new SchemaModel.Sequence(sequence.getName().getSequenceName().getText(),
            (long) sequence.getInitialValue(), (long) sequence.getIncrementSize()));
      }
    }
    tables.sort(java.util.Comparator.comparing(SchemaModel.Table::name));
    return new SchemaModel(tables, sequences);
  }

  private SchemaModel.Table convert(Table table, Metadata metadata, Dialect dialect) {
    String name = table.getName();
    java.util.Set<String> uniqueColumns = new java.util.HashSet<>();
    List<SchemaModel.Index> indexes = new ArrayList<>();
    for (UniqueKey key : uniqueKeys(table)) {
      List<String> columns = key.getColumns().stream().map(Column::getName).toList();
      if (columns.size() == 1) {
        uniqueColumns.add(columns.get(0));
      } else {
        indexes.add(new SchemaModel.Index(
            constraintName(key.getName(), "uk_" + name + "_" + String.join("_", columns)),
            columns, true));
      }
    }
    for (Index index : indexes(table)) {
      List<String> columns = indexColumns(index).stream().map(Column::getName).toList();
      indexes.add(new SchemaModel.Index(
          constraintName(index.getName(), "idx_" + name + "_" + String.join("_", columns)),
          columns, isUnique(index)));
    }

    List<SchemaModel.Column> columns = new ArrayList<>();
    for (Column column : columns(table)) {
      columns.add(convert(column, metadata, dialect,
          column.isUnique() || uniqueColumns.contains(column.getName())));
    }
    columns.sort(java.util.Comparator.comparing(SchemaModel.Column::name));

    SchemaModel.PrimaryKey primaryKey = null;
    if (table.getPrimaryKey() != null && !table.getPrimaryKey().getColumns().isEmpty()) {
      String keyName = table.getPrimaryKey().getName();
      primaryKey = new SchemaModel.PrimaryKey(
          table.getPrimaryKey().getColumns().stream().map(Column::getName).toList(),
          keyName == null || generatedName(keyName)
              ? SchemaModel.primaryKeyConstraintName(name) : keyName);
    }

    List<SchemaModel.ForeignKey> keys = new ArrayList<>();
    for (ForeignKey key : foreignKeys(table)) {
      if (!key.isCreationEnabled() || key.getReferencedTable() == null) {
        continue;
      }
      Table target = key.getReferencedTable();
      List<String> keyColumns = key.getColumns().stream().map(Column::getName).toList();
      List<Column> referenced = key.isReferenceToPrimaryKey() && target.getPrimaryKey() != null
          ? target.getPrimaryKey().getColumns() : key.getReferencedColumns();
      keys.add(new SchemaModel.ForeignKey(
          constraintName(key.getName(),
              "fk_" + name + "_" + String.join("_", keyColumns) + "_" + target.getName()),
          keyColumns, target.getName(), referenced.stream().map(Column::getName).toList()));
    }
    keys.sort(java.util.Comparator.comparing(SchemaModel.ForeignKey::name));
    return new SchemaModel.Table(name, columns, primaryKey, indexes, keys, checks(table),
        text(call(table, "getComment")));
  }

  /**
   * Whether Hibernate derives a check that Migrax leaves out: an enum's values (unless
   * migrax.enum-checks=true), a discriminator's values, or a boolean stored as a number
   * (Oracle's {@code in (0,1)}).
   */
  private boolean skipsDerivedCheck(Column column) {
    if (discriminators.contains(column)) {
      return true;
    }
    Object type = column.getValue() == null ? null : call(column.getValue(), "getType");
    Object javaClass = type == null ? null : call(type, "getReturnedClass");
    return javaClass instanceof Class<?> c
        && (c.isEnum() && !enumChecks || c == Boolean.class || c == boolean.class);
  }

  /** Finds the discriminator and list order columns, whose checks Hibernate derives. */
  private void derivedCheckColumns(Metadata metadata) {
    discriminators.clear();
    orderColumns.clear();
    for (PersistentClass entity : metadata.getEntityBindings()) {
      Object discriminator = call(entity, "getDiscriminator");
      if (discriminator != null) {
        selectables(discriminator).stream().filter(Column.class::isInstance)
            .forEach(c -> discriminators.add((Column) c));
      }
    }
    for (Object collection : metadata.getCollectionBindings()) {
      Object index = call(collection, "getIndex");
      if (index != null) {
        selectables(index).stream().filter(Column.class::isInstance)
            .forEach(c -> orderColumns.add((Column) c));
      }
    }
  }

  /**
   * The table's check constraints, including column checks: Hibernate 6.2+ keeps named
   * {@code CheckConstraint}s (Table.getChecks, Column.getCheckConstraints), older versions
   * plain conditions (Table.getCheckConstraints, Column.getCheckConstraint; Hibernate 5 lists
   * a table's only through Table.getCheckConstraintsIterator).
   */
  private List<SchemaModel.Check> checks(Table table) {
    java.util.Map<String, SchemaModel.Check> checks = new java.util.LinkedHashMap<>();
    Object tableChecks = call(table, "getChecks");
    if (tableChecks == null) {
      tableChecks = call(table, "getCheckConstraints");
    }
    if (tableChecks == null) {
      tableChecks = call(table, "getCheckConstraintsIterator");
    }
    addChecks(checks, table.getName(), tableChecks, false);
    for (Column column : columns(table)) {
      if (orderColumns.contains(column)) {
        continue;
      }
      Object columnChecks = call(column, "getCheckConstraints");
      addChecks(checks, table.getName(),
          columnChecks != null ? columnChecks : call(column, "getCheckConstraint"),
          skipsDerivedCheck(column));
    }
    return new ArrayList<>(checks.values());
  }

  /**
   * @param skipEnumChecks leave out the check Hibernate derives from an enum column's values
   *     (only with migrax.enum-checks=true are they generated)
   */
  private static void addChecks(java.util.Map<String, SchemaModel.Check> checks, String table,
                                Object found, boolean skipEnumChecks) {
    java.util.List<Object> all = new ArrayList<>();
    if (found instanceof java.util.Collection<?> collection) {
      all.addAll(collection);
    } else if (found instanceof java.util.Iterator<?> iterator) {
      iterator.forEachRemaining(all::add);
    } else if (found != null) {
      all.add(found);
    }
    for (Object check : all) {
      String condition = check instanceof String text ? text
          : text(call(check, "getConstraint"));
      if (condition == null || condition.isBlank()) {
        continue;
      }
      String expression = condition.strip();
      if (skipEnumChecks && ENUM_CHECK.matcher(expression).matches()) {
        continue;
      }
      String name = check instanceof String ? null : text(call(check, "getName"));
      SchemaModel.Check result = new SchemaModel.Check(name != null && !name.isBlank() ? name
          : SchemaModel.checkConstraintName(table, expression), expression);
      checks.putIfAbsent(result.name(), result);
    }
  }


  private SchemaModel.Column convert(Column column, Metadata metadata, Dialect dialect,
                                     boolean unique) {
    String hibernateType = sqlType(column, metadata);
    int code = sqlTypeCode(column, metadata);
    String logical = logicalType(code);
    // A @Lob mapped to varchar (Hibernate does this for @Lob String on CockroachDB, as
    // varchar(255)) is text: a large object must not be cut to 255 characters.
    if ("varchar".equals(logical) && column.getValue() != null
        && Boolean.TRUE.equals(call(column.getValue(), "isLob"))) {
      logical = "text";
      hibernateType = "text";
    }
    Integer length = null;
    Integer precision = null;
    Integer scale = null;
    if ("varchar".equals(logical) || "nvarchar".equals(logical) || "varbinary".equals(logical)) {
      // Long in Hibernate 6+, int (255 when unset) in Hibernate 5.
      Number size = (Number) call(column, "getLength");
      length = size == null || size.longValue() == 255L ? null
          : (int) Math.min(size.longValue(), Integer.MAX_VALUE);
    } else if ("decimal".equals(logical)) {
      precision = intValue(call(column, "getPrecision"));
      scale = intValue(call(column, "getScale"));
      if (precision != null && precision == 38 && scale != null && scale == 2) {
        precision = null;
        scale = null;
      }
    }
    String comment = text(call(column, "getComment"));
    SchemaModel.Column neutral = new SchemaModel.Column(column.getName(), logical,
        column.isNullable(), length, precision, scale, column.getDefaultValue(), unique,
        isIdentity(column), null, logical, comment);
    // Keep Migrax's portable logical type when it renders exactly as Hibernate would; otherwise
    // record Hibernate's SQL type as an explicit type.
    String rendered = null;
    try {
      rendered = dialect.columnType(neutral);
    } catch (RuntimeException ignored) {
      // Unmapped logical type: fall through to Hibernate's type.
    }
    if (rendered != null && normalize(rendered).equals(normalize(hibernateType))) {
      return neutral;
    }
    return new SchemaModel.Column(column.getName(), hibernateType, column.isNullable(), length,
        precision, scale, column.getDefaultValue(), unique, isIdentity(column), null, logical,
        comment);
  }




  // ------------------------------------------------------------------ bean validation

  /**
   * Hibernate turns some Bean Validation constraints into DDL when a validator is present:
   * {@code @NotNull} makes a column NOT NULL, {@code @Size(max)} sets the length and
   * {@code @Digits} the precision and scale.
   */
  private static boolean beanValidationApplies(ClassLoader loader, Map<String, String> settings) {
    String mode = settings.getOrDefault("jakarta.persistence.validation.mode",
        settings.getOrDefault("javax.persistence.validation.mode", "auto"));
    if ("none".equalsIgnoreCase(mode) || "false".equalsIgnoreCase(
        settings.getOrDefault("hibernate.validator.apply_to_ddl", "true"))) {
      return false;
    }
    try {
      Class.forName("org.hibernate.validator.HibernateValidator", false, loader);
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /**
   * Calls {@code Column.getSqlTypeCode(...)} reflectively: its parameter is
   * {@code engine.spi.Mapping} in Hibernate 6 and {@code type.MappingContext} in Hibernate 7,
   * and Metadata implements whichever the running Hibernate has.
   */
  private static int sqlTypeCode(Column column, Metadata metadata) {
    for (java.lang.reflect.Method method : Column.class.getMethods()) {
      if (method.getName().equals("getSqlTypeCode") && method.getParameterCount() == 1
          && method.getParameterTypes()[0].isInstance(metadata)) {
        try {
          return (Integer) method.invoke(column, metadata);
        } catch (java.lang.reflect.InvocationTargetException e) {
          if (e.getCause() instanceof RuntimeException runtime) {
            throw runtime;
          }
          throw new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
          throw new IllegalStateException(e);
        }
      }
    }
    throw new IllegalStateException("This Hibernate version has no Column.getSqlTypeCode for "
        + metadata.getClass().getName());
  }

  private static void applyBeanValidation(Metadata metadata) {
    for (PersistentClass entity : metadata.getEntityBindings()) {
      if (entity instanceof SingleTableSubclass || entity.getMappedClass() == null) {
        continue;
      }
      for (Property property : propertyClosure(entity)) {
        apply(entity.getMappedClass(), property);
      }
    }
  }

  private static void apply(Class<?> owner, Property property) {
    if (property.getValue() instanceof Component component) {
      Class<?> type = component.getComponentClass();
      if (type != null) {
        for (Property nested : properties(component)) {
          apply(type, nested);
        }
      }
      return;
    }
    Field field = field(owner, property.getName());
    if (field == null) {
      return;
    }
    Map<String, Annotation> constraints = new HashMap<>();
    for (Annotation annotation : field.getAnnotations()) {
      String type = annotation.annotationType().getName();
      if (type.startsWith("jakarta.validation.constraints.")
          || type.startsWith("javax.validation.constraints.")) {
        constraints.put(annotation.annotationType().getSimpleName(), annotation);
      }
    }
    if (constraints.isEmpty()) {
      return;
    }
    for (Selectable selectable : selectables(property.getValue())) {
      if (!(selectable instanceof Column column)) {
        continue;
      }
      if (constraints.containsKey("NotNull") || (BLANK_MAKES_NOT_NULL
          && (constraints.containsKey("NotBlank") || constraints.containsKey("NotEmpty")))) {
        column.setNullable(false);
      }
      Annotation size = constraints.get("Size");
      if (size != null) {
        Object max = value(size, "max");
        Number current = (Number) call(column, "getLength");
        if (max instanceof Integer limit && limit < Integer.MAX_VALUE
            && (current == null || current.longValue() == 255L)) {
          setNumber(column, "setLength", limit);
        }
      }
      Annotation digits = constraints.get("Digits");
      if (digits != null && value(digits, "integer") instanceof Integer integer
          && value(digits, "fraction") instanceof Integer fraction) {
        setNumber(column, "setPrecision", integer + fraction);
        setNumber(column, "setScale", fraction);
      }
    }
  }

  // ------------------------------------------------ Hibernate 5.x and 6.0 - 6.2 compatibility
  // Migrax compiles against Hibernate 6.6. Members that arrived later than Hibernate 5 are
  // reached through their earlier equivalents (mostly iterators instead of lists).

  /** Table.getColumns() exists from 6.2; before that, getColumnIterator(). */
  @SuppressWarnings("unchecked")
  private static List<Column> columns(Table table) {
    Object columns = call(table, "getColumns");
    if (columns instanceof java.util.Collection<?> collection) {
      return new ArrayList<>((java.util.Collection<Column>) collection);
    }
    List<Column> result = new ArrayList<>();
    ((java.util.Iterator<Column>) call(table, "getColumnIterator")).forEachRemaining(result::add);
    return result;
  }

  /** Table.getUniqueKeys() is public from 6.0; Hibernate 5 has getUniqueKeyIterator(). */
  @SuppressWarnings("unchecked")
  private static List<UniqueKey> uniqueKeys(Table table) {
    Object keys = call(table, "getUniqueKeys");
    if (keys instanceof Map<?, ?> byName) {
      return new ArrayList<>((java.util.Collection<UniqueKey>) byName.values());
    }
    List<UniqueKey> result = new ArrayList<>();
    ((java.util.Iterator<UniqueKey>) call(table, "getUniqueKeyIterator"))
        .forEachRemaining(result::add);
    return result;
  }

  /** Value.getSelectables() exists from 6.0; Hibernate 5 has getColumnIterator(). */
  @SuppressWarnings("unchecked")
  private static List<Selectable> selectables(Object value) {
    Object selectables = call(value, "getSelectables");
    if (selectables instanceof List<?> list) {
      return (List<Selectable>) list;
    }
    List<Selectable> result = new ArrayList<>();
    ((java.util.Iterator<Selectable>) call(value, "getColumnIterator"))
        .forEachRemaining(result::add);
    return result;
  }

  /**
   * PersistentClass.getPropertyClosure() returns a List from 6.0 and an Iterator before
   * (Hibernate 5, also getPropertyClosureIterator()). Found on OpenMRS (Hibernate 5.6 with
   * Hibernate Validator), whose entities could not be read at all.
   */
  @SuppressWarnings("unchecked")
  static List<Property> propertyClosure(PersistentClass entity) {
    Object closure = call(entity, "getPropertyClosure");
    if (closure instanceof List<?> list) {
      return (List<Property>) list;
    }
    List<Property> result = new ArrayList<>();
    java.util.Iterator<Property> iterator = closure instanceof java.util.Iterator<?>
        ? (java.util.Iterator<Property>) closure
        : (java.util.Iterator<Property>) call(entity, "getPropertyClosureIterator");
    iterator.forEachRemaining(result::add);
    return result;
  }

  /** Component.getProperties() exists from 6.0; Hibernate 5 has getPropertyIterator(). */
  @SuppressWarnings("unchecked")
  private static List<Property> properties(Component component) {
    Object properties = call(component, "getProperties");
    if (properties instanceof List<?> list) {
      return (List<Property>) list;
    }
    List<Property> result = new ArrayList<>();
    ((java.util.Iterator<Property>) call(component, "getPropertyIterator"))
        .forEachRemaining(result::add);
    return result;
  }

  private static Integer intValue(Object number) {
    return number == null ? null : ((Number) number).intValue();
  }

  /** Calls a one-argument numeric setter whose parameter is int, long, Integer or Long. */
  private static void setNumber(Object target, String setter, int value) {
    for (java.lang.reflect.Method method : target.getClass().getMethods()) {
      if (method.getName().equals(setter) && method.getParameterCount() == 1) {
        Class<?> type = method.getParameterTypes()[0];
        Object argument = type == long.class || type == Long.class ? (Object) (long) value
            : type == int.class || type == Integer.class ? (Object) value : null;
        if (argument != null) {
          try {
            method.invoke(target, argument);
            return;
          } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
          }
        }
      }
    }
  }

  /** Table.isView() exists from Hibernate 6.3; earlier versions have no views in mappings. */
  private static boolean isView(Table table) {
    Object view = call(table, "isView");
    return Boolean.TRUE.equals(view);
  }

  /** Table.getIndexes() exists from 6.2; before that, getIndexIterator(). */
  @SuppressWarnings("unchecked")
  private static List<Index> indexes(Table table) {
    Object map = call(table, "getIndexes");
    if (map instanceof Map<?, ?> byName) {
      return new ArrayList<>((java.util.Collection<Index>) byName.values());
    }
    List<Index> indexes = new ArrayList<>();
    ((java.util.Iterator<Index>) call(table, "getIndexIterator")).forEachRemaining(indexes::add);
    return indexes;
  }

  /** Table.getForeignKeys() is a map up to Hibernate 7 and a collection from Hibernate 8. */
  @SuppressWarnings("unchecked")
  private static List<ForeignKey> foreignKeys(Table table) {
    Object keys = call(table, "getForeignKeys");
    if (keys instanceof Map<?, ?> byKey) {
      keys = byKey.values();
    }
    return new ArrayList<>((java.util.Collection<ForeignKey>) keys);
  }

  /**
   * Index.getColumns() exists from 6.2 to 7.x, getSelectables() from 8 (columns only, like
   * getColumns()); before 6.2, getColumnIterator().
   */
  @SuppressWarnings("unchecked")
  private static List<Column> indexColumns(Index index) {
    Object columns = call(index, "getColumns");
    if (columns instanceof List<?> list) {
      return (List<Column>) list;
    }
    List<Column> result = new ArrayList<>();
    if (call(index, "getSelectables") instanceof List<?> selectables) {
      for (Object selectable : selectables) {
        if (selectable instanceof Column column) {
          result.add(column);
        }
      }
      return result;
    }
    ((java.util.Iterator<Column>) call(index, "getColumnIterator")).forEachRemaining(result::add);
    return result;
  }

  /** Index.isUnique() exists from 6.3; before, unique constraints are only UniqueKeys. */
  private static boolean isUnique(Index index) {
    return Boolean.TRUE.equals(call(index, "isUnique"));
  }

  /**
   * Column.getSqlType(Metadata) exists from 6.1; 6.0 takes (TypeConfiguration, Dialect,
   * Mapping) and Hibernate 5 (Dialect, Mapping).
   */
  private static String sqlType(Column column, Metadata metadata) {
    Object type = call(column, "getSqlType", metadata);
    if (type != null) {
      return (String) type;
    }
    Object database = metadata.getDatabase();
    Object dialect = call(database, "getDialect");
    Object typeConfiguration = call(database, "getTypeConfiguration");
    if (typeConfiguration != null) {
      type = call(column, "getSqlType", typeConfiguration, dialect, metadata);
    }
    return type != null ? (String) type : (String) call(column, "getSqlType", dialect, metadata);
  }


  /** Column.isIdentity() exists from Hibernate 6.4 on; null before. */
  private static final java.lang.reflect.Method COLUMN_IS_IDENTITY = isIdentityMethod();

  /** Hibernate 6.5 and later also make @NotBlank and @NotEmpty columns NOT NULL. */
  private static final boolean BLANK_MAKES_NOT_NULL =
      atLeast(org.hibernate.Version.getVersionString(), 6, 5);

  private static java.lang.reflect.Method isIdentityMethod() {
    try {
      return Column.class.getMethod("isIdentity");
    } catch (NoSuchMethodException e) {
      return null;
    }
  }

  private boolean isIdentity(Column column) {
    if (COLUMN_IS_IDENTITY == null) {
      return identityColumns.contains(column);
    }
    try {
      return (Boolean) COLUMN_IS_IDENTITY.invoke(column);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Id columns of entities whose id is {@code @GeneratedValue(strategy = IDENTITY)}. */
  private static java.util.Set<Column> identityColumns(Metadata metadata) {
    // By reference: Hibernate's Column.equals compares names, so every "id" would match.
    java.util.Set<Column> columns =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (PersistentClass entity : metadata.getEntityBindings()) {
      Property id = entity.getIdentifierProperty();
      if (id == null || entity.getMappedClass() == null || entity.getIdentifier() == null) {
        continue;
      }
      if (identityGenerated(entity.getMappedClass(), id.getName())) {
        for (Selectable selectable : selectables(entity.getIdentifier())) {
          if (selectable instanceof Column column) {
            columns.add(column);
          }
        }
      }
    }
    return columns;
  }

  private static boolean identityGenerated(Class<?> owner, String property) {
    List<java.lang.reflect.AnnotatedElement> places = new ArrayList<>();
    Field field = field(owner, property);
    if (field != null) {
      places.add(field);
    }
    String getter = "get" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
    for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
      try {
        places.add(c.getDeclaredMethod(getter));
      } catch (NoSuchMethodException ignored) {
        // Field access, or declared in a superclass.
      }
    }
    for (java.lang.reflect.AnnotatedElement place : places) {
      for (Annotation annotation : place.getAnnotations()) {
        if (annotation.annotationType().getName().endsWith("persistence.GeneratedValue")
            && "IDENTITY".equals(String.valueOf(value(annotation, "strategy")))) {
          return true;
        }
      }
    }
    return false;
  }

  private static Field field(Class<?> type, String name) {
    for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
      try {
        return c.getDeclaredField(name);
      } catch (NoSuchFieldException ignored) {
        // Try the superclass.
      }
    }
    return null;
  }

  private static Object value(Annotation annotation, String attribute) {
    try {
      return annotation.annotationType().getMethod(attribute).invoke(annotation);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** The first of the class names that loads, else the last one. */
  static String firstLoadable(ClassLoader loader, List<String> names) {
    for (String name : names.subList(0, names.size() - 1)) {
      if (loads(loader, name)) {
        return name;
      }
    }
    return names.get(names.size() - 1);
  }

  /** Whether the version is at least {@code major.minor}: false when it has no such numbers. */
  static boolean atLeast(String version, int major, int minor) {
    java.util.regex.Matcher matcher = Pattern.compile("^(\\d{1,9})\\.(\\d{1,9})")
        .matcher(version == null ? "" : version);
    if (!matcher.find()) {
      return false;
    }
    int foundMajor = Integer.parseInt(matcher.group(1));
    return foundMajor > major || foundMajor == major && Integer.parseInt(matcher.group(2)) >= minor;
  }

  /** 7 for "7.1.0.Final"; 0 when the version doesn't start with a number. */
  static int majorVersion(String version) {
    java.util.regex.Matcher matcher = Pattern.compile("^(\\d{1,9})")
        .matcher(version == null ? "" : version);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  private static boolean loads(ClassLoader loader, String name) {
    try {
      Class.forName(name, false, loader);
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }
}
