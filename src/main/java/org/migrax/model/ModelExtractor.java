package org.migrax.model;

import org.migrax.dialect.Dialect;
import org.migrax.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Reads the entity model of an application.
 *
 * <p>With Hibernate 6 on the application classpath, Migrax asks Hibernate itself for its mapping
 * (exact names, types, collection tables and inheritance). Otherwise, or when that fails in
 * {@link Mode#AUTO}, it scans JPA annotations with {@link JpaExtractor}.
 *
 * @since 0.1.0
 */
public final class ModelExtractor {
  /**
   * The reader setting naming tables the entities map that Migrax leaves out, comma-separated
   * (since 0.20.0).
   */
  public static final String EXCLUDE_TABLES = "migrax.exclude-tables";
  /**
   * The reader setting Migrax fills itself with the hbm.xml mapping resources Hibernate reads
   * next to the annotated classes, comma-separated (since 0.20.1).
   */
  public static final String HBM_MAPPINGS = "migrax.hbm-mappings";
  private static final String ADAPTER_PACKAGE = "org.migrax.orm.";
  private static final String READER = "org.migrax.orm.HibernateSchemaReader";
  /** Hibernate 4 builds its mapping with Configuration, not Metadata. */
  private static final String HIBERNATE4_READER = "org.migrax.orm.Hibernate4SchemaReader";
  private static final String ECLIPSELINK_READER = "org.migrax.orm.EclipseLinkSchemaReader";
  /** The reader setting that tells the EclipseLink reader the project is a Jmix application. */
  private static final String JMIX = "migrax.jmix";
  private static final String OPENJPA_READER = "org.migrax.orm.OpenJpaSchemaReader";
  private static final String SPRING_DATA_JDBC_READER =
      "org.migrax.orm.SpringDataJdbcSchemaReader";
  private static final String MICRONAUT_DATA_READER =
      "org.migrax.orm.MicronautDataSchemaReader";
  /** Annotation packages of other stores: their repositories' types are not JDBC aggregates. */
  private static final List<String> OTHER_STORES = List.of("jakarta.persistence.",
      "javax.persistence.", "org.springframework.data.mongodb.",
      "org.springframework.data.redis.", "org.springframework.data.neo4j.",
      "org.springframework.data.cassandra.", "org.springframework.data.elasticsearch.",
      "org.springframework.data.couchbase.");

  /** How entities are read. */
  public enum Mode {
    /**
     * Hibernate's mapping when Hibernate is available, else EclipseLink's or OpenJPA's when the
     * project has one of them, else annotation scanning.
     */
    AUTO,
    /** Hibernate's mapping only; fails if Hibernate 4 or newer is unavailable. */
    HIBERNATE,
    /** EclipseLink's mapping only; fails if EclipseLink is unavailable (since 0.6.0). */
    ECLIPSELINK,
    /** OpenJPA's mapping only; fails if OpenJPA is unavailable (since 0.6.0). */
    OPENJPA,
    /**
     * Spring Data JDBC's mapping only; fails if Spring Data JDBC is unavailable (since 0.17.0).
     */
    SPRING_DATA_JDBC,
    /**
     * Micronaut Data's mapping only; fails if Micronaut Data is unavailable (since 0.17.0).
     */
    MICRONAUT_DATA,
    /** JPA annotation scanning only. */
    ANNOTATIONS;

    public static Mode parse(String value) {
      if (value == null || value.isBlank()) {
        return AUTO;
      }
      return switch (value.trim().toLowerCase(Locale.ROOT)) {
        case "auto" -> AUTO;
        case "hibernate" -> HIBERNATE;
        case "eclipselink" -> ECLIPSELINK;
        case "openjpa" -> OPENJPA;
        case "spring-data-jdbc" -> SPRING_DATA_JDBC;
        case "micronaut-data" -> MICRONAUT_DATA;
        case "annotations", "annotation", "reflection" -> ANNOTATIONS;
        default -> throw new IllegalArgumentException(
            "Unknown extractor '" + value + "'. Use auto, hibernate, eclipselink, openjpa, "
                + "spring-data-jdbc, micronaut-data or annotations.");
      };
    }
  }

  /**
   * The model, a description of how it was read, and the entity class that owns each table
   * (table name to class name; empty when the reader does not tell).
   */
  public record Result(SchemaModel model, String source, Map<String, String> entities) {
    public Result {
      entities = entities == null ? Map.of() : Map.copyOf(entities);
    }

    public Result(SchemaModel model, String source) {
      this(model, source, Map.of());
    }
  }

  private ModelExtractor() {}

  /**
   * Reads the entities under {@code basePackage}.
   *
   * @param loader class loader with the application classes and dependencies
   * @param hibernateSettings Hibernate settings from the application configuration, and
   *     Migrax's own reader settings ({@code migrax.enum-checks}, {@link #EXCLUDE_TABLES})
   */
  public static Result extract(ClassLoader loader, String basePackage, NamingStrategy naming,
                               Dialect dialect, Map<String, String> hibernateSettings, Mode mode)
      throws Exception {
    return excludeTables(uniqueForeignKeyNames(withoutKeyUniques(
            read(loader, basePackage, naming, dialect, hibernateSettings, mode))),
        hibernateSettings == null ? null : hibernateSettings.get(EXCLUDE_TABLES));
  }

  /**
   * Leaves out a unique constraint on a column that is the whole primary key
   * ({@code @Id @Column(unique = true)}, found on 32 Shopizer entities): the key is unique
   * already, and Hibernate's own DDL leaves it out too.
   */
  static Result withoutKeyUniques(Result result) {
    List<SchemaModel.Table> tables = new ArrayList<>();
    boolean changed = false;
    for (SchemaModel.Table table : result.model().tables()) {
      String key = SchemaModel.soleKeyColumn(table);
      SchemaModel.Column column = key == null ? null : table.column(key);
      if (column == null || !column.unique()) {
        tables.add(table);
        continue;
      }
      changed = true;
      List<SchemaModel.Column> columns = table.columns().stream()
          .map(c -> c != column ? c : new SchemaModel.Column(c.name(), c.sqlType(),
              c.nullable(), c.length(), c.precision(), c.scale(), c.defaultValue(), false,
              c.identity(), c.sequenceName(), c.logicalType(), c.comment(), c.generated()))
          .toList();
      tables.add(new SchemaModel.Table(table.name(), columns, table.primaryKey(),
          table.indexes(), table.foreignKeys(), table.checks(), table.comment()));
    }
    return changed ? new Result(new SchemaModel(tables, result.model().sequences()),
        result.source(), result.entities()) : result;
  }

  /**
   * Gives a foreign key whose name another key of its table already has a name of its own
   * ({@code fk_<table>_<columns>}). A table can hold one constraint per name: DHIS2's
   * SingleEvent.hbm.xml names two keys fk_singleevent_notes_eventid, so the second
   * {@code ADD CONSTRAINT} failed and plan dropped and re-added the key on every run.
   *
   * @since 0.20.1
   */
  static Result uniqueForeignKeyNames(Result result) {
    List<SchemaModel.Table> tables = new ArrayList<>();
    boolean changed = false;
    for (SchemaModel.Table table : result.model().tables()) {
      Set<String> taken = new HashSet<>();
      table.foreignKeys().forEach(key -> {
        if (key.name() != null) {
          taken.add(key.name().toLowerCase(Locale.ROOT));
        }
      });
      // Which key keeps a shared name: the first whose columns the name spells out
      // (fk_singleevent_notes_eventid is the key on eventid), else the first.
      Map<String, SchemaModel.ForeignKey> keeper = new HashMap<>();
      for (SchemaModel.ForeignKey key : table.foreignKeys()) {
        if (key.name() == null) {
          continue;
        }
        String name = key.name().toLowerCase(Locale.ROOT);
        SchemaModel.ForeignKey current = keeper.get(name);
        if (current == null || !spellsOut(name, current) && spellsOut(name, key)) {
          keeper.put(name, key);
        }
      }
      List<SchemaModel.ForeignKey> keys = new ArrayList<>();
      for (SchemaModel.ForeignKey key : table.foreignKeys()) {
        if (key.name() == null || keeper.get(key.name().toLowerCase(Locale.ROOT)) == key) {
          keys.add(key);
          continue;
        }
        String base = SchemaModel.boundedName(("fk_" + table.name() + "_"
            + String.join("_", key.columns())).toLowerCase(Locale.ROOT));
        String name = base;
        for (int n = 2; taken.contains(name.toLowerCase(Locale.ROOT)); n++) {
          name = SchemaModel.boundedName(base + "_" + n);
        }
        taken.add(name.toLowerCase(Locale.ROOT));
        Log.warnOnce("duplicate foreign key " + table.name() + "." + key.name(), "Two foreign "
            + "keys of table {} are named {}: the one on ({}) is named {} instead, as a table "
            + "holds one constraint per name. Give it its own name in the mapping to choose.",
            Log.terminalText(table.name()), Log.terminalText(key.name()),
            Log.terminalText(String.join(", ", key.columns())), name);
        keys.add(new SchemaModel.ForeignKey(name, key.columns(), key.referencedTable(),
            key.referencedColumns(), key.onDelete(), key.onUpdate()));
        changed = true;
      }
      tables.add(keys.equals(table.foreignKeys()) ? table
          : new SchemaModel.Table(table.name(), table.columns(), table.primaryKey(),
              table.indexes(), keys, table.checks(), table.comment()));
    }
    return changed ? new Result(new SchemaModel(tables, result.model().sequences()),
        result.source(), result.entities()) : result;
  }

  private static boolean spellsOut(String name, SchemaModel.ForeignKey key) {
    return key.columns().stream()
        .allMatch(column -> name.contains(column.toLowerCase(Locale.ROOT)));
  }

  /**
   * The entity packages without the entity classes named in {@code setting}
   * ({@code migrax.exclude-entities}, comma-separated class names), in the form
   * {@link org.migrax.util.ClassScanner} takes: {@code com.shop,!com.shop.LegacyOrder}.
   *
   * @since 0.20.1
   */
  public static String withoutEntities(String packages, String setting) {
    if (packages == null || setting == null || setting.isBlank()) {
      return packages;
    }
    StringBuilder result = new StringBuilder(packages);
    for (String name : setting.split(",")) {
      if (!name.isBlank()) {
        result.append(",!").append(name.trim());
      }
    }
    return result.toString();
  }

  /**
   * Leaves out the tables named in {@code setting} (comma-separated, any case), and the foreign
   * keys that point at them: tables an entity maps that should never exist, such as hawkBit's
   * fake_for_static_compilation, an entity only there for EclipseLink's weaving.
   */
  static Result excludeTables(Result result, String setting) {
    if (setting == null || setting.isBlank()) {
      return result;
    }
    Set<String> excluded = new HashSet<>();
    for (String name : setting.split(",")) {
      if (!name.isBlank()) {
        excluded.add(name.trim().toLowerCase(Locale.ROOT));
      }
    }
    Predicate<String> isExcluded = name -> name != null
        && excluded.contains(name.toLowerCase(Locale.ROOT));
    List<SchemaModel.Table> tables = new ArrayList<>();
    for (SchemaModel.Table table : result.model().tables()) {
      if (isExcluded.test(table.name())) {
        continue;
      }
      List<SchemaModel.ForeignKey> keys = table.foreignKeys().stream()
          .filter(key -> !isExcluded.test(key.referencedTable())).toList();
      tables.add(keys.size() == table.foreignKeys().size() ? table
          : new SchemaModel.Table(table.name(), table.columns(), table.primaryKey(),
              table.indexes(), keys, table.checks(), table.comment()));
    }
    Map<String, String> entities = new LinkedHashMap<>();
    result.entities().forEach((name, entity) -> {
      if (!isExcluded.test(name)) {
        entities.put(name, entity);
      }
    });
    return new Result(new SchemaModel(tables, result.model().sequences()), result.source(),
        entities);
  }

  private static Result read(ClassLoader loader, String basePackage, NamingStrategy naming,
                             Dialect dialect, Map<String, String> hibernateSettings, Mode mode)
      throws Exception {
    Thread thread = Thread.currentThread();
    ClassLoader previous = thread.getContextClassLoader();
    thread.setContextClassLoader(loader);
    try {
      if (readsSpringDataJdbc(loader, basePackage, mode)) {
        return readSpringDataJdbc(loader, basePackage, dialect, hibernateSettings);
      }
      if (readsMicronautData(loader, basePackage, mode)) {
        return readMicronautData(loader, basePackage, dialect, hibernateSettings);
      }
      Mode provider = jpaProvider(loader, mode);
      if (provider != null) {
        boolean eclipseLink = provider == Mode.ECLIPSELINK;
        String product = eclipseLink ? "EclipseLink" : "OpenJPA";
        String version = providerVersion(loader, provider);
        if (version == null) {
          throw new IllegalStateException(product + " is not on the project classpath.");
        }
        try {
          return new Result(readWithProvider(eclipseLink ? ECLIPSELINK_READER : OPENJPA_READER,
              loader, basePackage, dialect, hibernateSettings),
              product + " " + version + " mapping");
        } catch (Exception | LinkageError e) {
          if (mode == provider) {
            throw new IllegalStateException(product + " could not read the entity mapping: "
                + rootMessage(e), e);
          }
          Log.warn(product + " could not read the entity mapping ({}); scanning JPA "
              + "annotations instead. Use --extractor " + product.toLowerCase(Locale.ROOT)
              + " to see the full error.", rootMessage(e));
        }
      } else if (mode != Mode.ANNOTATIONS) {
        String version = hibernateVersion(loader);
        boolean usable = readsMapping(version)
            && (mode == Mode.HIBERNATE || matchingEntities(loader, basePackage, version));
        if (usable) {
          try {
            return readWithHibernate(loader, basePackage, naming, dialect, hibernateSettings,
                "Hibernate " + version + " mapping");
          } catch (Exception | LinkageError e) {
            if (mode == Mode.HIBERNATE) {
              throw new IllegalStateException("Hibernate could not read the entity mapping: "
                  + explain(e, version), e);
            }
            Log.warn("Hibernate could not read the entity mapping ({}); scanning JPA "
                + "annotations instead. Use --extractor hibernate to see the full error.",
                explain(e, version));
          }
        } else if (mode == Mode.HIBERNATE) {
          throw new IllegalStateException("Hibernate 4 or newer is not on the project "
              + "classpath" + (version == null ? "" : " (found " + version + ")") + ".");
        }
      }
      boolean enumChecks = hibernateSettings != null && "true".equalsIgnoreCase(
          hibernateSettings.get("migrax.enum-checks"));
      JpaExtractor.Extraction scanned =
          new JpaExtractor(naming, enumChecks).extractWithEntities(basePackage);
      return new Result(scanned.model(), "JPA annotations", scanned.entities());
    } finally {
      thread.setContextClassLoader(previous);
    }
  }

  /**
   * True when Migrax can read this Hibernate version's own mapping: 4.0 and newer. Earlier
   * versions are read by scanning annotations.
   */
  public static boolean readsMapping(String version) {
    return version != null && (version.matches("^[6-9]\\..*")
        || version.matches("^5\\.\\d+\\..*") || version.matches("^4\\.\\d+\\..*"));
  }

  /** The persistence API this Hibernate maps: javax up to Hibernate 5, jakarta after. */
  public static String persistencePackage(String version) {
    return version != null && (version.startsWith("5.") || version.startsWith("4."))
        ? "javax.persistence" : "jakarta.persistence";
  }

  /**
   * The persistence API the Hibernate on the class loader maps. By version, except for the
   * jakarta builds of Hibernate 5.5 and 5.6 (hibernate-core-jakarta, used by DHIS2), whose
   * persistence provider implements jakarta.persistence.
   *
   * @since 0.20.1
   */
  public static String persistencePackage(ClassLoader loader, String version) {
    String byVersion = persistencePackage(version);
    if (!byVersion.startsWith("javax") || loader == null) {
      return byVersion;
    }
    try {
      Class<?> provider = Class.forName("org.hibernate.jpa.HibernatePersistenceProvider", false,
          loader);
      for (Class<?> type : provider.getInterfaces()) {
        if (type.getName().equals("jakarta.persistence.spi.PersistenceProvider")) {
          return "jakarta.persistence";
        }
      }
    } catch (ClassNotFoundException | LinkageError e) {
      // No provider class to ask: the version decides.
    }
    return byVersion;
  }

  /** True when every entity uses the persistence API that the Hibernate on the loader maps. */
  public static boolean matchingEntities(ClassLoader loader, String basePackage, String version)
      throws Exception {
    String entity = persistencePackage(loader, version) + ".Entity";
    for (Class<?> type : JpaExtractor.scanEntities(loader, basePackage)) {
      boolean matches = false;
      for (java.lang.annotation.Annotation annotation : type.getAnnotations()) {
        matches |= annotation.annotationType().getName().equals(entity);
      }
      if (!matches) {
        return false;
      }
    }
    return true;
  }

  /** True when every entity uses jakarta.persistence, which Hibernate 6 requires. */
  public static boolean jakartaEntities(ClassLoader loader, String basePackage) throws Exception {
    return matchingEntities(loader, basePackage, "6");
  }

  /**
   * The JPA provider whose own mapping is read: the one {@code mode} names, or in
   * {@link Mode#AUTO} without a Hibernate Migrax reads, the project's EclipseLink, else its
   * OpenJPA. Null for Hibernate or the annotation scan.
   *
   * @return {@link Mode#ECLIPSELINK}, {@link Mode#OPENJPA} or null
   * @since 0.20.1
   */
  public static Mode jpaProvider(ClassLoader loader, Mode mode) {
    if (mode == Mode.ECLIPSELINK || mode == Mode.OPENJPA) {
      return mode;
    }
    if (mode != Mode.AUTO || readsMapping(hibernateVersion(loader))) {
      return null;
    }
    return eclipseLinkVersion(loader) != null ? Mode.ECLIPSELINK
        : openJpaVersion(loader) != null ? Mode.OPENJPA : null;
  }

  /**
   * The version of the JPA provider {@link #jpaProvider} chose, or null when it is absent or
   * none was chosen.
   *
   * @since 0.20.1
   */
  public static String providerVersion(ClassLoader loader, Mode provider) {
    return provider == Mode.ECLIPSELINK ? eclipseLinkVersion(loader)
        : provider == Mode.OPENJPA ? openJpaVersion(loader) : null;
  }

  /**
   * EclipseLink's version on the class loader, or null when EclipseLink is absent.
   *
   * @since 0.6.0
   */
  public static String eclipseLinkVersion(ClassLoader loader) {
    try {
      Class<?> version = Class.forName("org.eclipse.persistence.Version", true, loader);
      return String.valueOf(version.getMethod("getVersion").invoke(null));
    } catch (ReflectiveOperationException | LinkageError e) {
      return null;
    }
  }

  /**
   * OpenJPA's version on the class loader, or null when OpenJPA is absent.
   *
   * @since 0.6.0
   */
  public static String openJpaVersion(ClassLoader loader) {
    try {
      Class<?> version = Class.forName("org.apache.openjpa.conf.OpenJPAVersion", true, loader);
      return String.valueOf(version.getField("VERSION_NUMBER").get(null));
    } catch (ReflectiveOperationException | LinkageError e) {
      return null;
    }
  }

  /** Reads the entities with an adapter for the project's EclipseLink or OpenJPA. */
  private static SchemaModel readWithProvider(String adapter, ClassLoader loader,
                                              String basePackage, Dialect dialect,
                                              Map<String, String> settings) throws Exception {
    Set<Class<?>> classes = new LinkedHashSet<>(JpaExtractor.scanEntities(loader, basePackage));
    classes.addAll(JpaExtractor.scanAnnotated(loader, basePackage, "Embeddable"));
    classes.addAll(JpaExtractor.scanAnnotated(loader, basePackage, "MappedSuperclass"));
    classes.addAll(JpaExtractor.scanAnnotated(loader, basePackage, "Converter"));
    boolean jmix = adapter.equals(ECLIPSELINK_READER) && !classes.isEmpty()
        && JmixProject.present(loader);
    if (!jmix) {
      return readWithAdapter(adapter, loader, new ArrayList<>(classes), dialect, settings);
    }
    // Jmix: its converters (FileRef stored as text) apply to the application's entities, and a
    // BigDecimal without a precision is decimal(19,2), as Jmix Studio writes it.
    classes.addAll(JmixProject.converters(loader, basePackage));
    Map<String, String> jmixSettings = settings == null ? new HashMap<>()
        : new HashMap<>(settings);
    jmixSettings.put(JMIX, "true");
    return readWithAdapter(adapter, loader, new ArrayList<>(classes), dialect, jmixSettings);
  }

  /**
   * Whether the entities are read through Spring Data JDBC: with {@link Mode#SPRING_DATA_JDBC},
   * or in {@link Mode#AUTO} when Spring Data JDBC is on the classpath and the package has
   * aggregates but no JPA entities.
   *
   * @since 0.17.0
   */
  public static boolean readsSpringDataJdbc(ClassLoader loader, String basePackage, Mode mode)
      throws Exception {
    return mode == Mode.SPRING_DATA_JDBC || mode == Mode.AUTO
        && springDataJdbcVersion(loader) != null
        && JpaExtractor.scanEntities(loader, basePackage).isEmpty()
        && !springDataJdbcAggregates(loader, basePackage).isEmpty();
  }

  /**
   * Whether the entities are read through Micronaut Data: with {@link Mode#MICRONAUT_DATA}, or
   * in {@link Mode#AUTO} when Micronaut Data is on the classpath and the package has
   * {@code @MappedEntity} classes but no JPA entities.
   *
   * @since 0.17.0
   */
  public static boolean readsMicronautData(ClassLoader loader, String basePackage, Mode mode)
      throws Exception {
    return mode == Mode.MICRONAUT_DATA || mode == Mode.AUTO
        && micronautDataVersion(loader) != null
        && JpaExtractor.scanEntities(loader, basePackage).isEmpty()
        && !JpaExtractor.scanAnnotated(loader, basePackage, "MappedEntity").isEmpty();
  }

  /**
   * Micronaut Data's version on the class loader ("" when its jar doesn't say), or null when it
   * is absent.
   *
   * @since 0.17.0
   */
  public static String micronautDataVersion(ClassLoader loader) {
    try {
      Class<?> entity = Class.forName(
          "io.micronaut.data.model.runtime.RuntimePersistentEntity", false, loader);
      String version = entity.getPackage().getImplementationVersion();
      return version == null ? "" : version;
    } catch (ClassNotFoundException | LinkageError e) {
      return null;
    }
  }

  /** Reads Micronaut Data's {@code @MappedEntity} classes. */
  private static Result readMicronautData(ClassLoader loader, String basePackage,
                                          Dialect dialect, Map<String, String> settings)
      throws Exception {
    String version = micronautDataVersion(loader);
    if (version == null) {
      throw new IllegalStateException("Micronaut Data is not on the project classpath.");
    }
    List<Class<?>> entities = JpaExtractor.scanAnnotated(loader, basePackage, "MappedEntity");
    try {
      return new Result(readWithAdapter(MICRONAUT_DATA_READER, loader, entities, dialect,
          settings), ("Micronaut Data " + version).trim() + " mapping");
    } catch (Exception | LinkageError e) {
      String message = rootMessage(e);
      if (message.contains("introspection")) {
        message += ". Micronaut Data reads its mapping from what its annotation processor "
            + "compiled: build the project with micronaut-data-processor";
      }
      throw new IllegalStateException("Micronaut Data could not read the entity mapping: "
          + message, e);
    }
  }

  /** Reads Spring Data JDBC's aggregates. */
  private static Result readSpringDataJdbc(ClassLoader loader, String basePackage,
                                           Dialect dialect, Map<String, String> settings)
      throws Exception {
    String version = springDataJdbcVersion(loader);
    if (version == null) {
      throw new IllegalStateException("Spring Data JDBC is not on the project classpath.");
    }
    List<Class<?>> roots = springDataJdbcAggregates(loader, basePackage);
    try {
      return new Result(readWithAdapter(SPRING_DATA_JDBC_READER, loader, roots, dialect,
          settings), ("Spring Data JDBC " + version).trim() + " mapping");
    } catch (Exception | LinkageError e) {
      throw new IllegalStateException("Spring Data JDBC could not read the entity mapping: "
          + rootMessage(e), e);
    }
  }

  /**
   * Spring Data JDBC's version on the class loader ("" when its jar doesn't say), or null when
   * it is absent.
   *
   * @since 0.17.0
   */
  public static String springDataJdbcVersion(ClassLoader loader) {
    try {
      Class<?> context = Class.forName(
          "org.springframework.data.jdbc.core.mapping.JdbcMappingContext", false, loader);
      String version = context.getPackage().getImplementationVersion();
      return version == null ? "" : version;
    } catch (ClassNotFoundException | LinkageError e) {
      return null;
    }
  }

  /**
   * The aggregate roots under {@code basePackage}: classes with Spring Data's relational
   * {@code @Table}, and the types of repository interfaces (Spring Data JDBC needs no
   * annotation). Types annotated for another store (JPA, MongoDB, ...) are left out.
   */
  @SuppressWarnings("unchecked")
  private static List<Class<?>> springDataJdbcAggregates(ClassLoader loader, String basePackage)
      throws Exception {
    Class<? extends java.lang.annotation.Annotation> table =
        (Class<? extends java.lang.annotation.Annotation>) Class.forName(
            "org.springframework.data.relational.core.mapping.Table", false, loader);
    Class<?> repository = Class.forName("org.springframework.data.repository.Repository",
        false, loader);
    java.util.Set<Class<?>> roots = new java.util.TreeSet<>(
        java.util.Comparator.comparing(Class::getName));
    for (Class<?> type : org.migrax.util.ClassScanner.scanMapped(loader, basePackage,
        c -> c.isAnnotationPresent(table) || c.isInterface() && repository.isAssignableFrom(c))) {
      Class<?> root = type.isInterface() ? domainType(type, repository) : type;
      if (root != null && !root.isInterface() && !otherStore(root)) {
        roots.add(root);
      }
    }
    return new ArrayList<>(roots);
  }

  /** The aggregate type {@code T} of a repository interface, or null when it is generic. */
  private static Class<?> domainType(Class<?> type, Class<?> repository) {
    for (java.lang.reflect.Type parent : type.getGenericInterfaces()) {
      if (parent instanceof java.lang.reflect.ParameterizedType generic
          && generic.getRawType() instanceof Class<?> raw && repository.isAssignableFrom(raw)
          && generic.getActualTypeArguments().length > 0) {
        return generic.getActualTypeArguments()[0] instanceof Class<?> domain ? domain : null;
      }
      if (parent instanceof Class<?> raw && repository.isAssignableFrom(raw)) {
        Class<?> domain = domainType(raw, repository);
        if (domain != null) {
          return domain;
        }
      }
    }
    return null;
  }

  private static boolean otherStore(Class<?> type) {
    for (java.lang.annotation.Annotation annotation : type.getAnnotations()) {
      String name = annotation.annotationType().getName();
      if (OTHER_STORES.stream().anyMatch(name::startsWith)) {
        return true;
      }
    }
    return false;
  }

  /** Runs a Migrax adapter, loaded against the application's library, on the classes. */
  private static SchemaModel readWithAdapter(String adapter, ClassLoader loader,
                                             List<Class<?>> classes, Dialect dialect,
                                             Map<String, String> settings) throws Exception {
    if (classes.isEmpty()) {
      return SchemaModel.empty();
    }
    Class<?> reader = new AdapterClassLoader(loader).loadClass(adapter);
    try {
      return (SchemaModel) reader.getMethod("read", List.class, Map.class, Dialect.class)
          .invoke(reader.getConstructor().newInstance(), classes,
              settings == null ? Map.of() : settings, dialect);
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw e.getCause() instanceof Exception cause ? cause : e;
    }
  }

  /** The reader's table-to-entity map; empty when the reader has none (Hibernate 4). */
  @SuppressWarnings("unchecked")
  private static Map<String, String> entities(Class<?> reader, Object instance)
      throws ReflectiveOperationException {
    java.lang.reflect.Method method;
    try {
      method = reader.getMethod("entities");
    } catch (NoSuchMethodException e) {
      return Map.of();
    }
    return (Map<String, String>) method.invoke(instance);
  }

  /** Hibernate's version on the class loader, or null when Hibernate is absent. */
  public static String hibernateVersion(ClassLoader loader) {
    try {
      Class<?> version = Class.forName("org.hibernate.Version", true, loader);
      return String.valueOf(version.getMethod("getVersionString").invoke(null));
    } catch (ReflectiveOperationException | LinkageError e) {
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  private static Result readWithHibernate(ClassLoader loader, String basePackage,
                                          NamingStrategy naming, Dialect dialect,
                                          Map<String, String> settings, String source)
      throws Exception {
    List<Class<?>> classes = new ArrayList<>(JpaExtractor.scanEntities(loader, basePackage));
    HibernateMappingFiles files = HibernateMappingFiles.find(loader, basePackage);
    if (classes.isEmpty() && files.isEmpty()) {
      return new Result(SchemaModel.empty(), source);
    }
    String version = hibernateVersion(loader);
    if (!matchingEntities(loader, basePackage, version)) {
      // Hibernate 4 and 5 map only javax.persistence entities, Hibernate 6+ only jakarta ones.
      throw new IllegalStateException("Not every entity uses "
          + persistencePackage(loader, version) + ", which Hibernate " + version + " requires.");
    }
    classes.addAll(JpaExtractor.scanAnnotated(loader, basePackage, "Converter"));
    addListed(classes, files, loader);
    ClassLoader adapterLoader = new AdapterClassLoader(loader);
    Class<?> reader = adapterLoader.loadClass(version.startsWith("4.") ? HIBERNATE4_READER
        : READER);
    Object instance = reader.getConstructor().newInstance();
    try {
      SchemaModel model = (SchemaModel) reader.getMethod("read", List.class, Map.class,
          NamingStrategy.class, Dialect.class).invoke(instance, classes,
          withProjectDialect(loader, basePackage, dialect, version,
              withMappingFiles(settings, files)), naming, dialect);
      return new Result(model, source, entities(reader, instance));
    } catch (java.lang.reflect.InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Exception exception) {
        throw exception;
      }
      throw (Error) cause;
    }
  }

  /** Adds the classes hibernate.cfg.xml lists that the package scan did not find. */
  private static void addListed(List<Class<?>> classes, HibernateMappingFiles files,
                                ClassLoader loader) {
    for (String name : files.classes()) {
      if (classes.stream().noneMatch(type -> type.getName().equals(name))) {
        try {
          classes.add(Class.forName(name, false, loader));
        } catch (ClassNotFoundException | LinkageError e) {
          throw new IllegalStateException("Could not load class '" + name + "', which "
              + HibernateMappingFiles.CONFIG + " maps.", e);
        }
      }
    }
  }

  /**
   * Whether the project maps entities in hbm.xml files under the entity package, or lists them
   * in hibernate.cfg.xml, which the annotation scan doesn't see.
   *
   * @since 0.20.1
   */
  public static boolean hasHbmMappings(ClassLoader loader, String basePackage) {
    try {
      return !HibernateMappingFiles.find(loader, basePackage).isEmpty();
    } catch (Exception e) {
      Log.debug("Could not look for hbm.xml mappings: {}", e.toString());
      return false;
    }
  }

  /**
   * The hbm.xml resources in the reader settings ({@link #HBM_MAPPINGS}), in order.
   *
   * @since 0.20.1
   */
  public static List<String> hbmMappings(Map<String, String> settings) {
    String value = settings == null ? null : settings.get(HBM_MAPPINGS);
    if (value == null || value.isBlank()) {
      return List.of();
    }
    return java.util.Arrays.stream(value.split(",")).map(String::trim)
        .filter(name -> !name.isEmpty()).toList();
  }

  /**
   * The settings with the hbm.xml resources for the Hibernate reader, and hibernate.cfg.xml's
   * settings where the application config has none.
   */
  private static Map<String, String> withMappingFiles(Map<String, String> settings,
                                                      HibernateMappingFiles files) {
    if (files.resources().isEmpty() && files.properties().isEmpty()) {
      return settings == null ? Map.of() : settings;
    }
    Map<String, String> all = settings == null ? new HashMap<>() : new HashMap<>(settings);
    files.properties().forEach((key, value) -> {
      if (all.putIfAbsent(key, value) == null) {
        Log.debug("Hibernate setting {} from {}", key, HibernateMappingFiles.CONFIG);
      }
    });
    if (!files.resources().isEmpty()) {
      all.put(HBM_MAPPINGS, String.join(",", files.resources()));
    }
    return all;
  }

  /**
   * The settings with the project's own Hibernate dialect when the application sets it in code
   * rather than in its configuration: DHIS2 always runs DhisPostgresDialect, which maps JSON
   * objects to jsonb where Hibernate's PostgreSQL dialect writes json. Taken only when no
   * hibernate.dialect is set and exactly one public Dialect subclass in the entity packages
   * extends a Hibernate dialect of the target database.
   */
  static Map<String, String> withProjectDialect(ClassLoader loader, String basePackage,
                                                Dialect dialect, String version,
                                                Map<String, String> settings) {
    if (settings.containsKey("hibernate.dialect") || dialect == null || basePackage == null) {
      return settings;
    }
    int major = version.matches("\\d+\\..*")
        ? Integer.parseInt(version.substring(0, version.indexOf('.'))) : 6;
    List<Class<?>> found;
    try {
      Class<?> base = Class.forName("org.hibernate.dialect.Dialect", false, loader);
      found = org.migrax.util.ClassScanner.scanMapped(loader, basePackage, type ->
          type.getSimpleName().endsWith("Dialect") && base.isAssignableFrom(type)
              && java.lang.reflect.Modifier.isPublic(type.getModifiers())
              && !java.lang.reflect.Modifier.isAbstract(type.getModifiers())
              && extendsDialectOf(type, dialect, major));
    } catch (Exception | LinkageError e) {
      Log.debug("Looked for the project's own Hibernate dialect: {}", e.toString());
      return settings;
    }
    if (found.size() != 1) {
      return settings;
    }
    String name = found.get(0).getName();
    Log.infoOnce("project dialect " + name, "Reading the entities with the project's own "
        + "Hibernate dialect {}. Set hibernate.dialect in migrax.properties to use another.",
        Log.terminalText(name));
    Map<String, String> all = new HashMap<>(settings);
    all.put("hibernate.dialect", name);
    return all;
  }

  private static boolean extendsDialectOf(Class<?> type, Dialect dialect, int major) {
    for (Class<?> parent = type.getSuperclass(); parent != null;
         parent = parent.getSuperclass()) {
      if (dialect.usesHibernateDialect(parent.getName(), major)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Starts the application's Hibernate against a database with schema validation.
   *
   * @return null when Hibernate accepts the schema, otherwise Hibernate's error
   * @throws IllegalStateException when Hibernate 6 is not on the class loader
   */
  public static String validateWithHibernate(ClassLoader loader, String basePackage,
                                             NamingStrategy naming, Dialect dialect,
                                             Map<String, String> settings, String url,
                                             String user, String password) throws Exception {
    String version = hibernateVersion(loader);
    if (!readsMapping(version)) {
      throw new IllegalStateException("Hibernate 4 or newer is not on the project classpath.");
    }
    Thread thread = Thread.currentThread();
    ClassLoader previous = thread.getContextClassLoader();
    thread.setContextClassLoader(loader);
    HibernateConnectionLog.hold();
    try {
      List<Class<?>> classes = new ArrayList<>(JpaExtractor.scanEntities(loader, basePackage));
      classes.addAll(JpaExtractor.scanAnnotated(loader, basePackage, "Converter"));
      HibernateMappingFiles files = HibernateMappingFiles.find(loader, basePackage);
      addListed(classes, files, loader);
      Class<?> validator = new AdapterClassLoader(loader).loadClass(version.startsWith("4.")
          ? HIBERNATE4_READER : "org.migrax.orm.HibernateSchemaValidator");
      Object instance = validator.getConstructor().newInstance();
      return (String) validator.getMethod("validate", List.class, Map.class,
          NamingStrategy.class, Dialect.class, String.class, String.class, String.class)
          .invoke(instance, classes, withProjectDialect(loader, basePackage, dialect, version,
              withMappingFiles(settings, files)), naming, dialect,
              url, user, password);
    } finally {
      HibernateConnectionLog.release();
      thread.setContextClassLoader(previous);
    }
  }

  /**
   * Whether Hibernate failed because a class it needs is missing from the project, such as
   * JAXB for Hibernate 5.0 to 5.2 on Java 11 and newer.
   *
   * @since 0.6.0
   */
  public static boolean missingClass(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof NoClassDefFoundError || cause instanceof ClassNotFoundException) {
        return true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return false;
  }

  /**
   * Hibernate's error in a sentence, with what to do when JAXB is missing.
   *
   * @since 0.6.0
   */
  public static String explain(Throwable error, String version) {
    String message = rootMessage(error);
    if (message.contains("javax.xml.bind") || message.contains("javax/xml/bind")) {
      return message + ". Hibernate " + version + " needs JAXB, which Java 11 and newer don't "
          + "include: add javax.xml.bind:jaxb-api and org.glassfish.jaxb:jaxb-runtime to the "
          + "project";
    }
    String missing = missingClassName(error);
    if (missing != null) {
      // SORMAS leaves classmate out of hibernate-core: its application server brings it.
      return "class " + missing + " is missing from the project's classpath (an application "
          + "server may bring it): add the jar that holds it with migrax.extra-classpath";
    }
    return message;
  }

  /**
   * The class the first NoClassDefFoundError or ClassNotFoundException in the chain names, or
   * null: the root cause may be another error ("Could not initialize class ...").
   */
  private static String missingClassName(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if ((cause instanceof NoClassDefFoundError || cause instanceof ClassNotFoundException)
          && cause.getMessage() != null
          && cause.getMessage().matches("[\\w$./]+")) {
        return cause.getMessage().replace('/', '.');
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return null;
  }

  private static String rootMessage(Throwable error) {
    Throwable root = error;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    String message = root.getMessage();
    return message == null ? root.getClass().getSimpleName() : message;
  }

  /**
   * Loads Migrax's Hibernate adapter classes from Migrax's own jar, but resolves everything
   * else (Hibernate, the entities) through the application's class loader.
   */
  private static final class AdapterClassLoader extends ClassLoader {
    AdapterClassLoader(ClassLoader parent) {
      super(parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith(ADAPTER_PACKAGE)) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          String resource = name.replace('.', '/') + ".class";
          try (InputStream in = ModelExtractor.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
              throw new ClassNotFoundException(name);
            }
            byte[] bytes = in.readAllBytes();
            loaded = defineClass(name, bytes, 0, bytes.length);
          } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
          }
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }
  }
}
