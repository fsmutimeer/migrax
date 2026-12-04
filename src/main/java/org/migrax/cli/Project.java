package org.migrax.cli;

import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;
import org.migrax.diff.SnapshotStore;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.plugin.DatabaseSchemaReader;
import org.migrax.plugin.ProjectDatabaseConfig;
import org.migrax.plugin.RuntimeJdbc;
import org.migrax.runner.Databases;
import org.migrax.runner.Migration;
import org.migrax.runner.MigrationLoader;
import org.migrax.runner.MigrationRunner;
import org.migrax.runner.TargetSchema;
import org.migrax.util.Log;
import org.migrax.verify.ScratchDatabase;

import java.io.File;
import java.io.PrintStream;
import java.math.BigInteger;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything a command needs to know about the project: folders, configuration, the
 * application class loader, the dialect and database connections.
 */
final class Project implements AutoCloseable {
  private static final Pattern H2_RELATIVE_FILE =
      Pattern.compile("(?i)^(jdbc:h2:(?:file:)?)(\\.{1,2}[/\\\\].*)$");

  private final Args args;
  private final PrintStream err;
  private final Path root;
  /** The further database the command works on, or null for the default database. */
  private final String database;
  private Map<String, String> config;
  private ProjectDatabaseConfig.Credentials credentials;
  private URLClassLoader loader;
  private boolean compiled;

  Project(Args args, PrintStream err) throws Exception {
    this.args = args;
    this.err = err;
    Path start = Path.of(args.option("--dir", "."));
    if (!Files.exists(start)) {
      throw new UsageException("Project folder does not exist: " + start, null);
    }
    this.root = ProjectContext.findRoot(start);
    String name = args.option("--database");
    if (blank(name)) {
      name = System.getProperty("migrax.database");
    }
    if (blank(name)) {
      name = System.getenv("MIGRAX_DATABASE");
    }
    try {
      this.database = blank(name) || name.trim().equals(Databases.DEFAULT) ? null
          : Databases.checkName(name.trim());
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage(),
          "Pass the name of a migrax.databases.<name> block, or leave --database out.");
    }
  }

  Path root() {
    return root;
  }

  Path resources() {
    return root.resolve("src/main/resources");
  }

  /** The further database the command works on ({@code --database}), or null. */
  String database() {
    return database;
  }

  /**
   * Migrax's own files for the database: {@code .migrax}, or {@code .migrax/<name>} for a
   * further database.
   */
  Path state() {
    Path state = root.resolve(".migrax");
    return database == null ? state : state.resolve(database);
  }

  Path snapshot() {
    return database == null ? SnapshotStore.projectSnapshot(root)
        : state().resolve("snapshot.json");
  }

  /** The model recorded after a generated migration, e.g. for squashing. */
  Path historySnapshot(String migrationName) {
    return SnapshotStore.historySnapshotIn(state(), migrationName);
  }

  /**
   * The application config. For a further database, its block takes the place of the default
   * database's own settings ({@link Databases#settings}).
   */
  Map<String, String> config() throws Exception {
    if (config == null) {
      Map<String, String> settings = ProjectDatabaseConfig.settings(resources());
      if (database != null) {
        List<String> names = databaseNames(settings);
        if (!names.contains(database)
            && ProjectDatabaseConfig.databaseSetting(settings, database, "url") == null) {
          throw new UsageException("No database named '" + database + "'.", names.isEmpty()
              ? "Configure it with migrax.databases." + database + ".* settings, or leave"
                  + " --database out."
              : "Configured: " + String.join(", ", names) + ".");
        }
        settings = Databases.settings(database, settings);
      }
      config = settings;
    }
    return config;
  }

  /** The further databases in the settings. */
  private static List<String> databaseNames(Map<String, String> settings) {
    try {
      return Databases.names(settings);
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage(), null);
    }
  }

  /** Settings that belong to one database and never come from the default database's. */
  private static final List<String> OWN =
      List.of("locations", "schemas", "java-package", "package", "schema-file");

  /**
   * A Migrax setting from the command line option, -D, MIGRAX_* or application config. For a
   * further database, its own -D, MIGRAX_DATABASES_* or block first; settings that belong to
   * one database stop there.
   */
  String setting(String option, String key) throws Exception {
    String value = option == null ? null : args.option(option);
    if (value != null && !value.isBlank()) {
      return value;
    }
    if (database != null) {
      config();
      value = ProjectDatabaseConfig.databaseSetting(
          ProjectDatabaseConfig.settings(resources()), database, key);
      if (value != null || OWN.contains(key)) {
        return value;
      }
    }
    return ProjectDatabaseConfig.migraxSetting(config(), key);
  }

  /** The database settings given as options, which win over every other setting. */
  private Map<String, String> overrides() {
    return Map.of(
        "url", args.option("--url", ""),
        "user", args.option("--user", ""),
        "password", args.option("--password", ""),
        "password-file", args.option("--password-file", ""),
        "locations", args.option("--locations", ""));
  }

  /**
   * DATABASE_URL or DB_URL when the main database's URL lookup passed over it for not holding a
   * JDBC URL (postgres://..., as other languages set it); null otherwise and for --database.
   */
  String skippedUrlVariable() throws Exception {
    return database == null
        ? ProjectDatabaseConfig.skippedUrlVariable(resources(), overrides())
        : null;
  }

  ProjectDatabaseConfig.Credentials credentials() throws Exception {
    if (credentials == null) {
      Map<String, String> overrides = overrides();
      ProjectDatabaseConfig.Credentials loaded;
      if (database == null) {
        loaded = ProjectDatabaseConfig.load(resources(), overrides);
      } else {
        config();
        loaded = ProjectDatabaseConfig.loadDatabase(resources(), database, overrides);
      }
      credentials = new ProjectDatabaseConfig.Credentials(
          resolveRelativeDatabasePath(loaded.url(), root),
          loaded.user(), loaded.password(), loaded.locations());
    }
    return credentials;
  }

  ProjectDatabaseConfig.Credentials requireUrl() throws Exception {
    if (blank(credentials().url())) {
      if (database != null) {
        throw new UsageException(ErrorCode.NO_DATABASE_URL,
            "No URL found for database '" + database + "'.",
            "Set migrax.databases." + database + ".url, set MIGRAX_DATABASES_"
                + database.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_")
                + "_URL, or pass --url.");
      }
      String skipped = skippedUrlVariable();
      throw new UsageException(ErrorCode.NO_DATABASE_URL, "No database URL found.",
          (skipped == null ? "" : skipped + " is set but is not a JDBC URL, so Migrax skips it. ")
              + "Set " + urlSetting() + ", set MIGRAX_DATABASE_URL, or pass --url.");
    }
    return credentials();
  }

  ProjectDatabaseConfig.Framework framework() throws Exception {
    return ProjectDatabaseConfig.detectFramework(config(), root);
  }

  /**
   * The detected framework's database URL setting, e.g. datasources.default.url; for a project
   * without a framework or a Maven or Gradle build (Python, Node.js, Go), Migrax's own file.
   */
  String urlSetting() throws Exception {
    ProjectDatabaseConfig.Framework framework = framework();
    if (framework == ProjectDatabaseConfig.Framework.UNKNOWN
        && ProjectBuild.detect(root) == ProjectBuild.Tool.NONE) {
      return "migrax.url in migrax.properties";
    }
    return ProjectDatabaseConfig.urlSetting(framework);
  }

  boolean hasUrl() throws Exception {
    return !blank(credentials().url());
  }

  /** The first migration folder: new migrations are written there. */
  Path migrations() throws Exception {
    return migrationFolders().get(0);
  }

  /** Every migration folder ({@code --locations a,b}); migrations are read from all of them. */
  List<Path> migrationFolders() throws Exception {
    return ProjectDatabaseConfig.resolveMigrationDirectories(
        credentials().locations(), root, resources());
  }

  /** The migration folders for messages, separated by commas. */
  String displayMigrations() throws Exception {
    return String.join(", ", migrationFolders().stream().map(this::display).toList());
  }

  /**
   * SQL files of every migration folder in version order. Two folders holding a file with the
   * same name is an error: both would be recorded under that name.
   */
  List<Path> migrationFiles() throws Exception {
    if (args.flag("--migrations-only")) {
      MigrationFiles.requireInFolders(this);
    }
    List<Path> files = MigrationLoader.sqlFiles(migrationFolders());
    Map<String, Path> seen = new java.util.HashMap<>();
    for (Path file : files) {
      String name = String.valueOf(file.getFileName());
      Path other = seen.putIfAbsent(name, file);
      if (other != null) {
        throw new UsageException("Two migration folders contain " + name + ": "
            + display(other) + " and " + display(file) + ".",
            "Migration file names must be unique across all folders. Rename one of them.");
      }
    }
    return files;
  }

  /** The migration file with this name, from whichever folder holds it, or null. */
  Path migrationFile(String name) throws Exception {
    for (Path folder : migrationFolders()) {
      if (Files.isRegularFile(folder.resolve(name))) {
        return folder.resolve(name);
      }
    }
    return null;
  }

  /** The folder that holds a migration, or the first folder when none does. */
  Path folderOf(String version) throws Exception {
    Path file = migrationFile(version);
    return file == null ? migrations() : file.getParent();
  }

  /** The rollback script of a migration, next to the migration file; null when missing. */
  Path rollbackScript(String version) throws Exception {
    return MigrationLoader.rollbackScript(folderOf(version), version);
  }

  /**
   * The next migration number after the highest one in any migration folder or among the Java
   * migrations: a generated file must not take the number of a Java migration.
   */
  BigInteger nextNumber() throws Exception {
    List<Path> files = new ArrayList<>(MigrationLoader.sqlFiles(migrationFolders()));
    files.addAll(javaMigrationSources());
    return MigrationFiles.nextNumber(files);
  }

  /** Whether no migration folder has a numbered SQL migration yet. */
  boolean noSqlMigrations() throws Exception {
    for (Path file : MigrationLoader.sqlFiles(migrationFolders())) {
      BigInteger number = MigrationFiles.number(file);
      if (number != null && number.signum() > 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * The folder of the Java migrations' sources: src/main/java plus {@link #javaSourcePackage}.
   * Null when that is not a package name: a path such as /tmp/x or ..x would leave the project.
   */
  Path javaMigrationFolder() throws Exception {
    String name = javaSourcePackage();
    return name == null ? null : root.resolve("src/main/java").resolve(name.replace('.', '/'));
  }

  /** Java migration sources ({@code V<number>__<Name>.java}) in {@link #javaMigrationFolder}. */
  List<Path> javaMigrationSources() throws Exception {
    Path folder = javaMigrationFolder();
    if (folder == null || !Files.isDirectory(folder)) {
      return List.of();
    }
    try (var files = Files.list(folder)) {
      return files.filter(MigrationFiles::isJavaMigration).sorted().toList();
    }
  }

  String packageName() throws Exception {
    String name = packageNameOrNull();
    if (blank(name)) {
      throw new UsageException("Entity package is unknown.", database == null
          ? "Pass --package <name> or set MIGRAX_PACKAGE (for Maven projects the groupId is used)."
          : "Set migrax.databases." + database + ".package or pass --package <name>.");
    }
    return name;
  }

  /**
   * The entity package: --package, then for a further database its own package setting, for
   * the default database MIGRAX_PACKAGE or the build's group.
   */
  String packageNameOrNull() throws Exception {
    return database == null ? ProjectContext.packageName(root, args.option("--package"))
        : setting("--package", "package");
  }

  /**
   * The packages to read entities from, as {@link org.migrax.util.ClassScanner} takes them: the
   * entity package, and for the default database without the packages of further databases
   * inside it ({@code com.shop,!com.shop.billing}).
   */
  String entityPackages() throws Exception {
    String name = packageName();
    String excludedEntities = setting(null, "exclude-entities");
    if (database != null) {
      return ModelExtractor.withoutEntities(name, excludedEntities);
    }
    Map<String, String> settings = config();
    StringBuilder packages = new StringBuilder(name);
    for (String other : databaseNames(settings)) {
      String own = ProjectDatabaseConfig.databaseSetting(settings, other, "package");
      if (!blank(own) && own.trim().startsWith(name + ".")) {
        packages.append(",!").append(own.trim());
      }
    }
    return ModelExtractor.withoutEntities(packages.toString(), excludedEntities);
  }

  NamingStrategy naming() throws Exception {
    String recorded = SnapshotStore.naming(snapshot());
    NamingStrategy naming = ProjectDatabaseConfig.namingStrategy(resources(), root,
        args.option("--naming"), recorded, recorded == null && Files.exists(snapshot()));
    return recorded == null && !Files.exists(snapshot()) && plainHibernate(naming)
        ? NamingStrategy.JPA : naming;
  }

  /**
   * Whether Spring's names are only the guess for a framework Migrax can't tell (no build file,
   * --classpath) and Spring Boot is not on that classpath: Hibernate then keeps its own names
   * (DHIS2: plain Spring and its own entity manager).
   */
  private boolean plainHibernate(NamingStrategy guessed) throws Exception {
    return guessed.equals(NamingStrategy.SPRING) && !namingConfigured()
        && ProjectContext.explicitClasspath(args.raw) != null
        && framework() == ProjectDatabaseConfig.Framework.UNKNOWN
        && !DoctorCommand.loadable(loader(false), "org.springframework.boot.SpringApplication");
  }

  /** Whether the naming is set (option, setting, Hibernate config) rather than guessed. */
  boolean namingConfigured() throws Exception {
    return ProjectDatabaseConfig.namingConfigured(resources(), args.option("--naming"));
  }

  /** What the framework would use for a new project; differs from naming() after upgrades. */
  NamingStrategy frameworkNaming() throws Exception {
    NamingStrategy naming = ProjectDatabaseConfig.namingStrategy(resources(), root, null, null,
        false);
    return plainHibernate(naming) ? NamingStrategy.JPA : naming;
  }

  ModelExtractor.Mode extractorMode() throws Exception {
    return ModelExtractor.Mode.parse(setting("--extractor", "extractor"));
  }

  /** Hibernate settings plus Migrax's own reader settings (enum-checks, exclude-tables). */
  private Map<String, String> readerSettings() throws Exception {
    Map<String, String> settings = new java.util.LinkedHashMap<>(hibernateSettings());
    String enumChecks = setting(null, "enum-checks");
    if (enumChecks != null) {
      settings.put("migrax.enum-checks", enumChecks.trim());
    }
    String excluded = setting(null, "exclude-tables");
    if (excluded != null) {
      settings.put(ModelExtractor.EXCLUDE_TABLES, excluded.trim());
    }
    return settings;
  }

  Map<String, String> hibernateSettings() throws Exception {
    return ProjectDatabaseConfig.hibernateSettings(config());
  }

  String javaPackage() throws Exception {
    String value = setting("--java-package", "java-package");
    if (!blank(value)) {
      return value;
    }
    // A further database keeps its Java migrations apart, as at startup (Databases).
    return database == null ? MigrationLoader.DEFAULT_JAVA_PACKAGE : "db." + database;
  }

  /**
   * The package of the Java migrations' sources: the first one of the Java package setting,
   * which the migration loader takes as a comma list. Null when it is not a package name.
   */
  String javaSourcePackage() throws Exception {
    String first = javaPackage().split(",")[0].trim();
    for (String part : first.split("\\.", -1)) {
      // Ignorable characters (controls, format marks) are valid Java but invisible in a path.
      if (part.isEmpty() || !Character.isJavaIdentifierStart(part.codePointAt(0))
          || !part.codePoints().skip(1).allMatch(Character::isJavaIdentifierPart)
          || part.codePoints().anyMatch(Character::isIdentifierIgnorable)) {
        return null;
      }
    }
    return first;
  }

  /** Schemas for multi-tenant runs, or an empty list for the connection's default schema. */
  List<String> schemas() throws Exception {
    String value = setting("--schemas", "schemas");
    List<String> schemas = new ArrayList<>();
    if (!blank(value)) {
      for (String schema : value.split(",")) {
        if (!schema.isBlank()) {
          schemas.add(schema.trim());
        }
      }
    }
    return schemas;
  }

  /**
   * The dialect migrations are generated with. SQL Server can't switch schemas, so when the
   * migrations run once per schema ({@link #schemas()}) every table names its schema with the
   * {@code ${migrax.schema}} placeholder.
   */
  Dialect generating(Dialect dialect) throws Exception {
    return !dialect.switchesSchemas() && !schemas().isEmpty()
        ? dialect.inSchema("${" + TargetSchema.PLACEHOLDER + "}") : dialect;
  }

  /** The schemas a command runs for: {@link #schemas()}, or one null for the default schema. */
  List<String> schemasOrDefault() throws Exception {
    List<String> schemas = schemas();
    List<String> result = new ArrayList<>();
    if (schemas.isEmpty()) {
      result.add(null);
    } else {
      result.addAll(schemas);
    }
    return result;
  }

  /** The naming id to record in the snapshot, or null for a custom combination. */
  String recordedNaming() throws Exception {
    String id = naming().id();
    try {
      NamingStrategy.parse(id);
      return id;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** The environment for {@code -- migrax:env} migrations: --env, MIGRAX_ENV or migrax.env. */
  String environment() throws Exception {
    return setting("--env", "env");
  }

  /** How long to wait for the migration lock: --lock-timeout, then MIGRAX_LOCK_TIMEOUT. */
  java.time.Duration lockTimeout() {
    String value = args.option("--lock-timeout");
    try {
      return blank(value) ? org.migrax.runner.DatabaseMigrationLock.configuredTimeout()
          : org.migrax.runner.DatabaseMigrationLock.parseTimeout(value);
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage(), "For example --lock-timeout 2m.");
    }
  }

  /**
   * How long a migration statement waits for a lock on a table: --table-lock-timeout, then
   * MIGRAX_TABLE_LOCK_TIMEOUT or migrax.table-lock-timeout, else 5 seconds.
   */
  java.time.Duration tableLockTimeout() throws Exception {
    String value = setting("--table-lock-timeout", "table-lock-timeout");
    try {
      return blank(value) ? org.migrax.runner.TableLockTimeout.DEFAULT
          : org.migrax.runner.TableLockTimeout.parse(value);
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage(), "For example --table-lock-timeout 30s.");
    }
  }

  MigrationRunner.Options runOptions() throws Exception {
    return new MigrationRunner.Options(args.flag("--resume"), database == null
        ? ProjectDatabaseConfig.placeholders(config())
        : ProjectDatabaseConfig.databasePlaceholders(
            ProjectDatabaseConfig.settings(resources()), database));
  }

  /**
   * The dialect: --dialect, then the database URL (for PostgreSQL URLs, also whether the server
   * is CockroachDB), then the snapshot's recorded dialect.
   *
   * @param allowDefault fall back to PostgreSQL with a note instead of failing
   */
  Dialect dialect(boolean allowDefault, PrintStream out) throws Exception {
    return forServer(chooseDialect(allowDefault, out));
  }

  /**
   * The dialect for the server's version when its SQL depends on it (Oracle 23ai has a boolean
   * type): the configured server's, or else the one recorded in the snapshot; otherwise the
   * dialect as it is.
   */
  private Dialect forServer(Dialect dialect) throws Exception {
    if (!dialect.dependsOnServerVersion()) {
      return dialect;
    }
    int[] version = serverVersion(dialect);
    return version.length == 2 ? dialect.forServer(version[0], version[1]) : dialect;
  }

  /**
   * Starts a throwaway database: {@code image} when given, else one of the configured server's
   * own version when it is known (its SQL may use what older versions don't have), else the
   * dialect's default.
   */
  ScratchDatabase startScratch(Dialect dialect, String image, ClassLoader loader)
      throws Exception {
    String chosen = scratchImage(dialect, image);
    if (chosen != null && blank(image)) {
      try {
        return ScratchDatabase.start(dialect.id(), chosen, loader);
      } catch (java.io.IOException e) {
        Log.warn("Could not start {}, so Migrax uses its default image: {}", chosen,
            Errors.describe(e));
      }
    }
    return ScratchDatabase.start(dialect.id(), blank(image) ? dialect.scratchImage() : image,
        loader);
  }

  /**
   * The image {@link #startScratch} tries first: {@code image} when given, else the server's own
   * version's when the engine has such images and the version is known, else null (the
   * default). Only then is the server asked, so an SQLite or H2 file is never opened for it.
   */
  String scratchImage(Dialect dialect, String image) throws Exception {
    if (!blank(image)) {
      return image;
    }
    return dialect.scratchImage() == null && ScratchDatabase.hasVersionImages(dialect.id())
        ? serverImage(dialect) : null;
  }

  /** The throwaway database image of the configured server's version, or null if unknown. */
  String serverImage(Dialect dialect) throws Exception {
    int[] version = serverVersion(dialect);
    return version.length == 2
        ? ScratchDatabase.imageFor(dialect.id(), version[0], version[1]) : null;
  }

  /**
   * The server's major and minor version: the configured server's, asked once, or else the one
   * recorded in the snapshot; empty when neither is known.
   */
  private int[] serverVersion(Dialect dialect) throws Exception {
    if (serverVersion == null) {
      serverVersion = askServerVersion(dialect);
      if (serverVersion.length == 0 && dialect.id().equals(SnapshotStore.dialect(snapshot()))) {
        serverVersion = parseVersion(SnapshotStore.server(snapshot()));
      }
    }
    return serverVersion;
  }

  private int[] askServerVersion(Dialect dialect) throws Exception {
    if (serverUnreachable || !hasUrl() || !dialect.acceptsUrl(credentials().url())) {
      return new int[0];
    }
    try (Connection connection = connectBriefly()) {
      return versionOf(connection);
    } catch (Exception e) {
      Log.debug("Could not ask the database for its version: {}", e.getMessage());
      serverUnreachable = true;
      return new int[0];
    }
  }

  /**
   * A connection for asking the server which database and version it is. When the command can
   * do without the server ({@link #serverOptional}), it waits for it briefly: verify only uses
   * the answer to pick a dialect and an image. Other commands wait as long as the driver does,
   * so a slow server is never taken for another database.
   */
  private Connection connectBriefly() throws Exception {
    if (!serverOptional) {
      return connect();
    }
    ProjectDatabaseConfig.Credentials c = requireUrl();
    return RuntimeJdbc.connect(loader(false), c.url(), c.user(), c.password(),
        versionLookupTimeout(c.url()));
  }

  /** The command works without the server: ask it which database it is only briefly. */
  void serverOptional() {
    serverOptional = true;
  }

  private boolean serverOptional;

  /**
   * A 10-second connect timeout instead of the driver's default (21 to 36 s measured on MySQL).
   * Each driver names the setting differently; a timeout the URL sets itself is left alone.
   */
  static Properties versionLookupTimeout(String url) {
    Properties properties = new Properties();
    String lower = url.toLowerCase(Locale.ROOT);
    if (CONNECT_TIMEOUT_KEYS.stream().anyMatch(lower::contains)) {
      return properties;
    }
    if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mariadb:")) {
      properties.setProperty("connectTimeout", "10000");
    } else if (lower.startsWith("jdbc:postgresql:") || lower.startsWith("jdbc:yugabytedb:")) {
      properties.setProperty("connectTimeout", "10");
      properties.setProperty("loginTimeout", "10");
    } else if (lower.startsWith("jdbc:oracle:")) {
      properties.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
    }
    return properties;
  }

  private static final List<String> CONNECT_TIMEOUT_KEYS = List.of(
      "connecttimeout", "logintimeout", "connect_timeout", "oracle.net.connect_timeout");

  private static int[] versionOf(Connection connection) throws java.sql.SQLException {
    java.sql.DatabaseMetaData metadata = connection.getMetaData();
    return new int[] {metadata.getDatabaseMajorVersion(), metadata.getDatabaseMinorVersion()};
  }

  /** A connection to the server failed once in this command: don't wait for it again. */
  private boolean serverUnreachable;

  /** "16.4" as {16, 4}; empty for anything else, also for numbers too big for an int. */
  static int[] parseVersion(String version) {
    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d{1,9})\\.(\\d{1,9})")
        .matcher(version == null ? "" : version);
    return matcher.matches() ? new int[] {Integer.parseInt(matcher.group(1)),
        Integer.parseInt(matcher.group(2))} : new int[0];
  }

  /** The server's major and minor version, asked once per command; empty when unknown. */
  private int[] serverVersion;

  private Dialect chooseDialect(boolean allowDefault, PrintStream out) throws Exception {
    String name = args.option("--dialect");
    if (!blank(name)) {
      return Dialects.byName(name);
    }
    if (hasUrl()) {
      Dialect fromUrl = Dialects.fromJdbcUrl(credentials().url());
      // The PostgreSQL and MySQL drivers also reach CockroachDB, YugabyteDB and TiDB.
      return fromUrl.urlReachesOtherDatabases() ? confirmedByServer(fromUrl) : fromUrl;
    }
    String recorded = SnapshotStore.dialect(snapshot());
    if (recorded != null) {
      return Dialects.byName(recorded);
    }
    if (allowDefault) {
      out.println("No database URL configured: showing PostgreSQL SQL. Use --dialect to change.");
      return Dialects.fallback();
    }
    throw new UsageException("Cannot tell which database to write SQL for.",
        "Configure the database URL, or pass --dialect (" + String.join(", ", Dialects.NAMES) + ").");
  }

  /**
   * The PostgreSQL driver also reaches CockroachDB and YugabyteDB, and the MySQL driver TiDB.
   * The snapshot's recorded dialect tells which, then a CockroachDB Hibernate dialect setting,
   * then the server itself.
   */
  private Dialect confirmedByServer(Dialect fromUrl) throws Exception {
    String recorded = SnapshotStore.dialect(snapshot());
    if (recorded != null) {
      return recordedOrUrl(fromUrl, Dialects.byName(recorded));
    }
    String hibernate = hibernateSettings().get("hibernate.dialect");
    if (hibernate != null) {
      java.util.Optional<Dialect> named = Dialects.NAMES.stream().map(Dialects::byName)
          .filter(dialect -> dialect.acceptsHibernateDialect(hibernate)).findFirst();
      if (named.isPresent()) {
        return named.get();
      }
    }
    if (serverDialect == null) {
      if (serverUnreachable) {
        return fromUrl;
      }
      try (Connection connection = connectBriefly()) {
        serverDialect = Dialects.forConnection(connection).orElse(fromUrl);
        if (serverVersion == null) {
          serverVersion = versionOf(connection);
        }
      } catch (Exception e) {
        Log.debug("Could not ask the database which one it is: {}", e.getMessage());
        serverUnreachable = true;
        return fromUrl;
      }
    }
    return serverDialect;
  }

  /**
   * The dialect the snapshot recorded when it is of the URL's family, either way: a driver
   * also reaches the related databases (hawkBit points one database's driver at its sibling),
   * so the recorded dialect tells which server it is.
   */
  static Dialect recordedOrUrl(Dialect fromUrl, Dialect recorded) {
    return fromUrl.getClass().isInstance(recorded) || recorded.getClass().isInstance(fromUrl)
        ? recorded : fromUrl;
  }

  /** The dialect the server reported, asked once per command. */
  private Dialect serverDialect;

  boolean noBuild() {
    return args.flag("--no-build")
        || "true".equalsIgnoreCase(System.getProperty("migrax.noBuild"))
        || "true".equalsIgnoreCase(System.getenv("MIGRAX_NO_BUILD"));
  }

  /**
   * Class loader with the project's classes and runtime dependencies, running Maven or Gradle
   * when needed. One loader is shared by all steps of a command.
   */
  URLClassLoader loader(boolean compile) throws Exception {
    if (loader != null && (compiled || !compile)) {
      return loader;
    }
    if (loader != null) {
      loader.close();
    }
    String explicit = ProjectContext.explicitClasspath(args.raw);
    List<Path> resolved = List.of();
    ProjectBuild.Result result = null;
    if (explicit == null && !noBuild()) {
      result = new ProjectBuild(root, err)
          .prepare(new ProjectBuild.Request(compile, args.flag("--refresh")));
      result.notes().forEach(Log::debug);
      resolved = result.dependencies();
    } else if (explicit == null) {
      // --no-build: reuse the dependencies resolved by the last build, if there was one.
      resolved = ProjectBuild.cachedClasspath(root);
    }
    boolean quick = result != null && result.classes() != null;
    loader = ProjectContext.runtimeLoader(root, explicit, resolved,
        quick ? result.classes() : null, quick ? result.replaces() : null, extraClasspath());
    compiled = compile;
    return loader;
  }

  /**
   * The jars and folders of {@code migrax.extra-classpath} (path separator or comma between
   * them, relative to the project): what the build leaves out because an application server
   * brings it (SORMAS excludes Hibernate's classmate). One that doesn't exist is named in a
   * warning, as the class loader would leave it out without a word.
   */
  private List<Path> extraClasspath() throws Exception {
    String extra = setting(null, "extra-classpath");
    if (blank(extra)) {
      return List.of();
    }
    List<Path> entries = new ArrayList<>();
    for (String entry : extra.split("[," + Pattern.quote(File.pathSeparator) + "]")) {
      if (!entry.isBlank()) {
        Path path = root.resolve(entry.strip()).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
          Log.warn("migrax.extra-classpath names {}, which doesn't exist: it is left out.",
              Log.terminalText(path.toString()));
        }
        entries.add(path);
      }
    }
    return entries;
  }

  /**
   * Reads the desired schema: the schema file when one is configured ({@link SchemaFile}),
   * otherwise the entities with Hibernate's mapping or annotation scanning.
   */
  ModelExtractor.Result extract(Dialect dialect) throws Exception {
    Path file = schemaFile();
    ModelExtractor.Result result = file != null
        ? SchemaFile.read(this, file, dialect)
        : ModelExtractor.extract(loader(true), entityPackages(), naming(), dialect,
            readerSettings(), extractorMode());
    Names.check(result.model(), file != null ? display(file) : "the entities");
    return result;
  }

  /**
   * The SQL file with the desired schema ({@code --schema-file}, {@code migrax.schema-file}),
   * relative to the project folder; null when the schema comes from entities.
   */
  Path schemaFile() throws Exception {
    String value = setting("--schema-file", "schema-file");
    if (blank(value)) {
      return null;
    }
    Path file = root.resolve(value.trim()).normalize();
    if (args.flag("--migrations-only")) {
      MigrationFiles.requireSchemaFile(this, file);
    }
    return file;
  }

  /** SQL files, repeatable migrations, callbacks and Java migrations. */
  List<Migration> migrationsToRun(boolean withJava) throws Exception {
    migrationFiles();
    return MigrationLoader.load(migrationFolders(), withJava ? loader(false) : null,
        javaPackage());
  }

  Connection connect() throws Exception {
    ProjectDatabaseConfig.Credentials c = requireUrl();
    return RuntimeJdbc.connect(loader(false), c.url(), c.user(), c.password());
  }

  /**
   * Points the connection at a schema; MySQL and MariaDB call schemas databases. SQL Server
   * can't switch, so Migrax names the schema itself ({@link TargetSchema}).
   */
  static void useSchema(Connection connection, String schema) throws Exception {
    String product = connection.getMetaData().getDatabaseProductName();
    if (!Dialects.forProduct(product).map(Dialect::hasSchemas).orElse(true)) {
      throw new UsageException(product + " has no schemas.",
          "Remove --schema/--schemas: the URL already names the database.");
    }
    TargetSchema.use(connection, schema);
  }

  /**
   * Points the connection at the schema a destructive command lists and drops from, and returns
   * its stored name. Listing and dropping must mean the same schema: a database can fold the name
   * when it switches and land in another schema that differs only in case, so that is refused.
   */
  static String useStoredSchema(Connection connection, String schema) throws Exception {
    String stored = DatabaseSchemaReader.storedSchema(connection, schema);
    useSchema(connection, stored);
    Dialect dialect = Dialects.forConnection(connection).orElse(null);
    if (dialect != null && dialect.switchesSchemas() && !dialect.schemasAreDatabases()) {
      // Null: nothing by that name exists, so there is nothing to list or drop.
      String current = connection.getSchema();
      if (current != null && !current.equals(stored)) {
        throw new UsageException("--schema " + schema + " names schema " + stored
            + ", but the connection switched to " + current + ".",
            "Two schemas differ only in case. Connect as the schema's owner, without --schema.");
      }
    }
    return stored;
  }

  /**
   * Makes relative H2 file URLs such as {@code jdbc:h2:file:./data/db} relative to the project
   * root, as the application sees them, instead of the folder Migrax was started from.
   */
  static String resolveRelativeDatabasePath(String url, Path root) {
    if (url == null) {
      return null;
    }
    Matcher matcher = H2_RELATIVE_FILE.matcher(url);
    if (!matcher.matches()) {
      return url;
    }
    String rest = matcher.group(2);
    int options = rest.indexOf(';');
    String path = options < 0 ? rest : rest.substring(0, options);
    String suffix = options < 0 ? "" : rest.substring(options);
    String absolute = root.toAbsolutePath().resolve(path).normalize().toString().replace('\\', '/');
    return matcher.group(1) + absolute + suffix;
  }

  /** Display path relative to the project root. */
  String display(Path path) {
    Path absolute = path.toAbsolutePath().normalize();
    Path base = root.toAbsolutePath().normalize();
    return absolute.startsWith(base) && !absolute.equals(base)
        ? base.relativize(absolute).toString().replace('\\', '/')
        : absolute.toString();
  }

  static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  @Override
  public void close() throws Exception {
    if (loader != null) {
      loader.close();
    }
  }
}
