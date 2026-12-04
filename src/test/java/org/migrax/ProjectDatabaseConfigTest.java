package org.migrax;

import org.migrax.plugin.ProjectDatabaseConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class ProjectDatabaseConfigTest {
  @TempDir
  Path resources;

  @Test
  void readsSpringYamlDatasourceConfiguration() throws Exception {
    Files.writeString(resources.resolve("application.yml"), """
        spring:
          datasource:
            url: jdbc:mysql://localhost:3306/orders
            username: app
            password: secret
        """);

    var credentials = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("jdbc:mysql://localhost:3306/orders", credentials.url());
    assertEquals("app", credentials.user());
    assertEquals("secret", credentials.password());
  }

  // Jmix names its main data store "main" (Jmix CRM).
  @Test
  void readsJmixMainDataStore() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        main.datasource.url=jdbc:hsqldb:file:.jmix/hsqldb/crm
        main.datasource.username=sa
        main.datasource.password=pw
        """);

    var credentials = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("jdbc:hsqldb:file:.jmix/hsqldb/crm", credentials.url());
    assertEquals("sa", credentials.user());
    assertEquals("pw", credentials.password());
  }

  @Test
  void readsQuarkusYamlDatasourceConfiguration() throws Exception {
    Files.writeString(resources.resolve("application.yaml"), """
        quarkus:
          datasource:
            jdbc:
              url: jdbc:mysql://localhost:3306/orders
            username: app
            password: secret
        """);

    var credentials = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("jdbc:mysql://localhost:3306/orders", credentials.url());
    assertEquals("app", credentials.user());
    assertEquals("secret", credentials.password());
  }

  @Test
  void readsQuarkusPropertiesAndResolvesEnvironmentPlaceholders() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        quarkus.datasource.jdbc.url=jdbc:postgresql://localhost:5432/orders
        quarkus.datasource.username=${MIGRAX_TEST_USER:orders}
        quarkus.datasource.password=secret
        """);

    var credentials = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("jdbc:postgresql://localhost:5432/orders", credentials.url());
    assertEquals("orders", credentials.user());
    assertEquals("secret", credentials.password());
  }

  @Test
  void resolvesSystemPropertiesInConfigurationPlaceholders() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        spring.datasource.url=jdbc:mysql://localhost:3306/${migrax.test.database:orders}
        """);
    System.setProperty("migrax.test.database", "test-orders");
    try {
      var credentials = ProjectDatabaseConfig.load(resources, Map.of());
      assertEquals("jdbc:mysql://localhost:3306/test-orders", credentials.url());
    } finally {
      System.clearProperty("migrax.test.database");
    }
  }

  @Test
  void explicitMigraxSettingsOverrideApplicationConfiguration() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        spring.datasource.url=jdbc:mysql://localhost:3306/from-config
        spring.datasource.username=config-user
        """);

    var credentials = ProjectDatabaseConfig.load(resources, Map.of(
        "url", "jdbc:mysql://localhost:3306/override",
        "user", "override-user",
        "password", ""));

    assertEquals("jdbc:mysql://localhost:3306/override", credentials.url());
    assertEquals("override-user", credentials.user());
  }

  @Test
  void defaultsMigrationLocationToClasspathDirectory() throws Exception {
    var settings = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("classpath:db/migration", settings.locations());
    assertEquals(resources.resolve("db/migration"),
        ProjectDatabaseConfig.resolveMigrationDirectory(
            settings.locations(), resources.getParent(), resources));
  }

  @Test
  void springBootDefaultsToClasspathMigrationDirectory() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        spring.datasource.url=jdbc:postgresql://localhost:5432/orders
        spring.datasource.username=app
        """);

    var settings = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("classpath:db/migration", settings.locations());
    assertEquals(resources.resolve("db/migration"),
        ProjectDatabaseConfig.resolveMigrationDirectory(
            settings.locations(), resources.getParent(), resources));
  }

  @Test
  void quarkusDefaultsToClasspathMigrationDirectory() throws Exception {
    Files.writeString(resources.resolve("application.yml"), """
        quarkus:
          datasource:
            jdbc:
              url: jdbc:postgresql://localhost:5432/orders
        """);

    var settings = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("classpath:db/migration", settings.locations());
    assertEquals(resources.resolve("db/migration"),
        ProjectDatabaseConfig.resolveMigrationDirectory(
            settings.locations(), resources.getParent(), resources));
  }

  @Test
  void readsConfiguredMigrationLocationFromApplicationProperties() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        migrax.locations=filesystem:database/sql
        """);

    var settings = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals(resources.getParent().resolve("database/sql"), ProjectDatabaseConfig
        .resolveMigrationDirectory(settings.locations(), resources.getParent(), resources));
  }

  @Test
  void aLocationWithoutPrefixIsAClasspathFolderAsAtStartup() {
    Path project = resources.getParent();
    assertEquals(resources.resolve("db/sql"),
        ProjectDatabaseConfig.resolveMigrationDirectory("db/sql", project, resources));
    assertEquals(project.resolve("db/sql"),
        ProjectDatabaseConfig.resolveMigrationDirectory("filesystem:db/sql", project, resources));
    Path absolute = project.resolve("elsewhere").toAbsolutePath();
    assertEquals(absolute, ProjectDatabaseConfig.resolveMigrationDirectory(
        absolute.toString(), project, resources));
  }

  @Test
  void readsMigraxSettingsFromApplicationProperties() throws Exception {
    Files.writeString(resources.resolve("application.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/current
        migrax.locations=filesystem:current-sql
        """);

    var settings = ProjectDatabaseConfig.load(resources, Map.of());

    assertEquals("jdbc:postgresql://localhost:5432/current", settings.url());
    assertEquals("filesystem:current-sql", settings.locations());
  }

  @Test
  void readsMigraxPropertiesInTheProjectFolderWithoutAnyApplicationConfig(@TempDir Path project)
      throws Exception {
    // A Python, Node.js or Go project: no src/main/resources at all.
    Files.writeString(project.resolve("migrax.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/shop
        migrax.user=shop
        migrax.locations=filesystem:db/migrations
        """);
    Path projectResources = project.resolve("src/main/resources");

    var settings = ProjectDatabaseConfig.load(projectResources, Map.of());

    assertEquals("jdbc:postgresql://localhost:5432/shop", settings.url());
    assertEquals("shop", settings.user());
    assertEquals(project.resolve("db/migrations"), ProjectDatabaseConfig
        .resolveMigrationDirectory(settings.locations(), project, projectResources));
  }

  @Test
  void migraxPropertiesWinsOverApplicationConfigButNotOverOptions(@TempDir Path project)
      throws Exception {
    Path projectResources = Files.createDirectories(project.resolve("src/main/resources"));
    Files.writeString(projectResources.resolve("application.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/from-application
        migrax.locations=filesystem:from-application
        """);
    Files.writeString(project.resolve("migrax.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/from-own-file
        """);

    var settings = ProjectDatabaseConfig.load(projectResources, Map.of());
    assertEquals("jdbc:postgresql://localhost:5432/from-own-file", settings.url());
    // Keys the file leaves out still come from the application config.
    assertEquals("filesystem:from-application", settings.locations());

    var overridden = ProjectDatabaseConfig.load(projectResources,
        Map.of("url", "jdbc:postgresql://localhost:5432/from-option"));
    assertEquals("jdbc:postgresql://localhost:5432/from-option", overridden.url());
  }

  @Test
  void aSystemPropertyWinsOverMigraxProperties(@TempDir Path project) throws Exception {
    Files.writeString(project.resolve("migrax.properties"),
        "migrax.url=jdbc:postgresql://localhost:5432/from-own-file\n");
    System.setProperty("migrax.url", "jdbc:postgresql://localhost:5432/from-property");
    try {
      assertEquals("jdbc:postgresql://localhost:5432/from-property",
          ProjectDatabaseConfig.load(project.resolve("src/main/resources"), Map.of()).url());
    } finally {
      System.clearProperty("migrax.url");
    }
  }

  @Test
  void migraxPropertiesHoldsFurtherDatabasesToo(@TempDir Path project) throws Exception {
    Files.writeString(project.resolve("migrax.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/shop
        migrax.databases.reports.url=jdbc:postgresql://localhost:5432/reports
        """);

    var reports = ProjectDatabaseConfig.loadDatabase(project.resolve("src/main/resources"),
        "reports", Map.of());

    assertEquals("jdbc:postgresql://localhost:5432/reports", reports.url());
  }

  @Test
  void migraxPropertiesCanPickTheProfile(@TempDir Path project) throws Exception {
    Path projectResources = Files.createDirectories(project.resolve("src/main/resources"));
    Files.writeString(projectResources.resolve("application.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/default
        """);
    Files.writeString(projectResources.resolve("application-ci.properties"), """
        migrax.url=jdbc:postgresql://localhost:5432/ci
        """);
    Files.writeString(project.resolve("migrax.properties"), "migrax.profile=ci\n");

    assertEquals("jdbc:postgresql://localhost:5432/ci",
        ProjectDatabaseConfig.load(projectResources, Map.of()).url());
  }

  @Test
  void aResourcesFolderOutsideSrcMainResourcesHasNoOwnFile(@TempDir Path project)
      throws Exception {
    Files.writeString(project.resolve("migrax.properties"),
        "migrax.url=jdbc:postgresql://localhost:5432/elsewhere\n");
    Path config = Files.createDirectories(project.resolve("config"));
    Files.writeString(config.resolve("application.properties"),
        "migrax.url=jdbc:postgresql://localhost:5432/application\n");

    assertEquals("jdbc:postgresql://localhost:5432/application",
        ProjectDatabaseConfig.load(config, Map.of()).url());
  }

  @Test
  void acceptsClasspathLocationsAndRejectsUnsupportedLocationLists() {
    assertEquals(resources.resolve("custom/migrations"), ProjectDatabaseConfig
        .resolveMigrationDirectory(
            "classpath:custom/migrations", resources.getParent(), resources));
    assertThrows(IllegalArgumentException.class, () -> ProjectDatabaseConfig
        .resolveMigrationDirectory(
            "classpath:db/migration,classpath:extra", resources.getParent(), resources));
    assertThrows(IllegalArgumentException.class, () -> ProjectDatabaseConfig
        .resolveMigrationDirectory(
            "classpath:../../outside", resources.getParent(), resources));
  }

  @Test
  void sanitizesCredentialsInJdbcUrls() {
    assertEquals(
        "jdbc:postgresql://user:***@localhost:5432/db",
        org.migrax.plugin.RuntimeJdbc.sanitizeUrl("jdbc:postgresql://user:supersecret@localhost:5432/db"));
    assertEquals(
        "jdbc:mysql://localhost:3306/db?user=root&password=***",
        org.migrax.plugin.RuntimeJdbc.sanitizeUrl("jdbc:mysql://localhost:3306/db?user=root&password=supersecret"));
  }

  @Test
  void sanitizesTheShortAndSpelledOutPasswordNames() {
    java.util.function.UnaryOperator<String> clean = org.migrax.plugin.RuntimeJdbc::sanitizeUrl;
    for (String name : new String[] {
        "passwd", "pass", "pw", "PW", "psw", "pswd", "passphrase", "sslpassphrase", "credential",
        "credentials"}) {
      assertEquals("jdbc:postgresql://db/shop?user=me&" + name + "=***",
          clean.apply("jdbc:postgresql://db/shop?user=me&" + name + "=supersecret"), name);
    }
    assertEquals("jdbc:sqlserver://db;databaseName=shop;pw=***",
        clean.apply("jdbc:sqlserver://db;databaseName=shop;pw=supersecret"));
    // Settings that only look alike stay readable.
    assertEquals("jdbc:postgresql://db/shop?sslmode=require&passwordless=true",
        clean.apply("jdbc:postgresql://db/shop?sslmode=require&passwordless=true"));
    assertEquals("jdbc:postgresql://db/shop?user=me",
        clean.apply("jdbc:postgresql://db/shop?user=me"));
  }

  @Test
  void sanitizesOracleAndSqlServerPasswordForms() {
    java.util.function.UnaryOperator<String> clean = org.migrax.plugin.RuntimeJdbc::sanitizeUrl;
    assertEquals("jdbc:oracle:thin:scott/***@db:1521/FREEPDB1",
        clean.apply("jdbc:oracle:thin:scott/tiger@db:1521/FREEPDB1"));
    assertEquals("jdbc:oracle:thin:scott/***@//db:1521/FREEPDB1",
        clean.apply("jdbc:oracle:thin:scott/tiger@//db:1521/FREEPDB1"));
    assertEquals("jdbc:sqlserver://db;accessToken=***",
        clean.apply("jdbc:sqlserver://db;accessToken=abc"));
    assertEquals("jdbc:mysql://:***@db/shop", clean.apply("jdbc:mysql://:SECRET@db/shop"));
    assertEquals("jdbc:oracle:thin:scott/***@db:1521/FREE",
        clean.apply("jdbc:oracle:thin:scott/SE@CRET@db:1521/FREE"));
    // Without credentials nothing changes.
    assertEquals("jdbc:oracle:thin:@//db:1521/FREEPDB1",
        clean.apply("jdbc:oracle:thin:@//db:1521/FREEPDB1"));
    assertEquals("jdbc:sqlserver://db;user=sa;password=***",
        clean.apply("jdbc:sqlserver://db;user=sa;password={abc;def}};x};encrypt=false"));
    assertEquals("jdbc:sqlserver://db;user=sa;pwd=***",
        clean.apply("jdbc:sqlserver://db;user=sa;pwd=secret"));
    assertEquals("jdbc:mysql://db/shop?user=root&password1=***",
        clean.apply("jdbc:mysql://db/shop?user=root&password1=one&password2=two"));
    // An @ in a password= value may be the end of a user:password@ part: all of it is hidden.
    assertEquals("jdbc:sqlserver://db:***",
        clean.apply("jdbc:sqlserver://db:1433;user=sa;password={a@b;c}"));
    assertEquals("jdbc:postgresql://host:***",
        clean.apply("jdbc:postgresql://host:5432/db?user=a&password=p@q"));
    assertEquals("jdbc:mysql://root:***@db/shop", clean.apply("jdbc:mysql://root:pa;ss@db/shop"));
    // A raw @ in the password: the part after it used to show.
    assertEquals("jdbc:mysql://root:***@db/shop", clean.apply("jdbc:mysql://root:p@ss@db/shop"));
    // A second user:password@ in a multi-host URL used to show.
    assertEquals("jdbc:mysql://u1:***@h2/db", clean.apply("jdbc:mysql://u1:p1@h1,u2:p2@h2/db"));
    // An @ in a later query value hides the host too: more than needed, but no password shows.
    assertEquals("jdbc:mysql://root:***@b", clean.apply("jdbc:mysql://root:pw@host/db?x=a@b"));
    // Many //user: or Oracle parts without an @ used to take seconds (each scanned to the end).
    String users = "jdbc:x:" + "//a:".repeat(40_000);
    assertEquals(users, assertTimeout(Duration.ofSeconds(2), () -> clean.apply(users)));
    String oracle = "jdbc:oracle:a:/".repeat(10_000);
    assertEquals("jdbc:oracle:a:/***",
        assertTimeout(Duration.ofSeconds(2), () -> clean.apply(oracle)));
    // Other secrets in the URL: SQL Server's key store and service principal, SQLCipher's key.
    assertEquals("jdbc:sqlserver://db;keyStoreSecret=***",
        clean.apply("jdbc:sqlserver://db;keyStoreSecret=s1;aadSecurePrincipalSecret=s2"));
    assertEquals("jdbc:sqlite:app.db?cipher=sqlcipher&key=***",
        clean.apply("jdbc:sqlite:app.db?cipher=sqlcipher&key=s3"));
    assertEquals("jdbc:oracle:thin:scott/***@db:1521/svc",
        clean.apply("jdbc:oracle:thin:scott/\"p@ss\"@db:1521/svc"));
    // A malformed braced value is hidden whole, and a very long one doesn't overflow the stack.
    assertEquals("jdbc:sqlserver://db;password=***",
        clean.apply("jdbc:sqlserver://db;password={a}}"));
    assertEquals("jdbc:sqlserver://db;password=***",
        clean.apply("jdbc:sqlserver://db;password={" + "x".repeat(200_000) + "}"));
  }

  @Test
  void findsHibernateSchemaGenerationThatFightsWithMigrations() {
    Map<String, String> config = new java.util.LinkedHashMap<>();
    config.put("quarkus.hibernate-orm.schema-management.strategy", "update");
    config.put("%dev.spring.jpa.hibernate.ddl-auto", "create-drop");
    config.put("%test.quarkus.hibernate-orm.database.generation", "drop-and-create");
    config.put("hibernate.hbm2ddl.auto", "validate");

    assertEquals(java.util.List.of("quarkus.hibernate-orm.schema-management.strategy=update",
            "%dev.spring.jpa.hibernate.ddl-auto=create-drop"),
        ProjectDatabaseConfig.schemaGeneration(config));
  }

  @Test
  void readsThePasswordFromAMountedSecretFile() throws Exception {
    Path secret = Files.writeString(resources.resolve("db-password"), "s3cr3t\n");
    var fromFile = ProjectDatabaseConfig.load(resources, Map.of("password-file", secret.toString()));
    assertEquals("s3cr3t", fromFile.password(), "the trailing line break is not part of it");

    var direct = ProjectDatabaseConfig.load(resources,
        Map.of("password", "given", "password-file", secret.toString()));
    assertEquals("given", direct.password(), "a password given directly wins");

    var missing = assertThrows(IllegalStateException.class, () -> ProjectDatabaseConfig.load(
        resources, Map.of("password-file", resources.resolve("absent").toString())));
    org.junit.jupiter.api.Assertions.assertTrue(
        missing.getMessage().contains("--password-file"), missing.getMessage());
  }
}
