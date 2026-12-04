package org.migrax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectContextTest {
  @TempDir
  Path directory;

  // SORMAS excludes Hibernate's classmate, which its application server brings:
  // migrax.extra-classpath adds the jar to what the build resolves.
  @Test
  void extraClasspathEntriesAreAddedToTheProjectClasspath() throws Exception {
    Path app = Files.createDirectories(directory.resolve("app"));
    Path classes = Files.createDirectories(directory.resolve("classes"));
    Path extra = Files.createDirectories(app.resolve("lib/extra"));
    Files.writeString(extra.resolve("extra-marker.txt"), "present");
    Files.writeString(app.resolve("migrax.properties"),
        "migrax.package=org.example\nmigrax.extra-classpath=lib/extra\n");
    Project project = new Project(Args.parse(new String[] {"plan", "--dir", app.toString(),
        "--classpath", classes.toString()}),
        new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
    assertNotNull(project.loader(false).getResource("extra-marker.txt"));
  }

  // An extra entry is not a resolved dependency: without a build, lib/*.jar is still read.
  @Test
  void extraClasspathKeepsTheDependencyFolders() throws Exception {
    Path lib = Files.createDirectories(directory.resolve("lib"));
    Path jar = Files.createFile(lib.resolve("driver.jar"));
    Path extra = Files.createDirectories(directory.resolve("extra"));
    try (var loader = ProjectContext.runtimeLoader(directory, null, java.util.List.of(), null,
        null, java.util.List.of(extra))) {
      var urls = java.util.List.of(loader.getURLs());
      assertTrue(urls.contains(jar.toUri().toURL()), urls.toString());
      assertTrue(urls.contains(extra.toUri().toURL()), urls.toString());
    }
  }

  // DHIS2 read through --classpath: plain Spring, no Spring Boot, so Hibernate's own names.
  @Test
  void guessesHibernatesNamingWithoutSpringBootOnAnExplicitClasspath() throws Exception {
    Path app = Files.createDirectories(directory.resolve("app"));
    Files.writeString(app.resolve("migrax.properties"), "migrax.package=org.example\n");
    Path classes = Files.createDirectories(directory.resolve("classes"));
    java.io.PrintStream err = new java.io.PrintStream(new java.io.ByteArrayOutputStream());

    Project explicit = new Project(Args.parse(new String[] {"plan", "--dir", app.toString(),
        "--classpath", classes.toString()}), err);
    assertEquals(org.migrax.model.NamingStrategy.JPA, explicit.naming());
    // doctor compares the two: they must agree, or it would advise switching to spring.
    assertEquals(org.migrax.model.NamingStrategy.JPA, explicit.frameworkNaming());

    Project guessed = new Project(Args.parse(new String[] {"plan", "--dir", app.toString()}),
        err);
    assertEquals(org.migrax.model.NamingStrategy.SPRING, guessed.naming());

    Files.writeString(app.resolve("migrax.properties"),
        "migrax.package=org.example\nmigrax.naming=spring\n");
    Project configured = new Project(Args.parse(new String[] {"plan", "--dir", app.toString(),
        "--classpath", classes.toString()}), err);
    assertEquals(org.migrax.model.NamingStrategy.SPRING, configured.naming());
  }

  @Test
  void aClasspathFileMayListOnePathPerLine() throws Exception {
    String separator = java.io.File.pathSeparator;
    Path lines = directory.resolve("cp.txt");
    Files.writeString(lines, "lib/a.jar\r\nlib/b.jar\n\n  lib/c.jar  \n");
    assertEquals("lib/a.jar" + separator + "lib/b.jar" + separator + "lib/c.jar",
        ProjectContext.explicitClasspath(new String[] {"plan", "--classpath", "@" + lines}));
    Path joined = directory.resolve("cp1.txt");
    Files.writeString(joined, "lib/a.jar" + separator + "lib/b.jar\n");
    assertEquals("lib/a.jar" + separator + "lib/b.jar",
        ProjectContext.explicitClasspath(new String[] {"plan", "--classpath", "@" + joined}));
  }

  @Test
  void findsProjectRootFromNestedWorkingDirectory() throws Exception {
    Path root = directory.resolve("project");
    Path nested = root.resolve("src/main/java");
    Files.createDirectories(nested);
    Files.writeString(root.resolve("pom.xml"), "<project/>");

    assertEquals(root, ProjectContext.findRoot(nested));
  }

  @Test
  void migraxPropertiesMarksAProjectWithoutABuildFile() throws Exception {
    // A Python service inside a repository whose root has a pom.xml.
    Files.writeString(directory.resolve("pom.xml"), "<project/>");
    Path service = directory.resolve("services/shop");
    Path nested = service.resolve("db/migrations");
    Files.createDirectories(nested);
    Files.writeString(service.resolve("migrax.properties"), "migrax.url=jdbc:sqlite:shop.db\n");

    assertEquals(service, ProjectContext.findRoot(nested));
  }

  @Test
  void theJakartaFileInResourcesDoesNotStopTheSearch() throws Exception {
    Path root = directory.resolve("app");
    Path migrations = root.resolve("src/main/resources/db/migration");
    Files.createDirectories(migrations);
    Files.writeString(root.resolve("pom.xml"), "<project/>");
    Files.writeString(root.resolve("src/main/resources/migrax.properties"),
        "migrax.locations=db/migration\n");
    Files.createDirectories(root.resolve("target/classes"));
    Files.writeString(root.resolve("target/classes/migrax.properties"),
        "migrax.locations=db/migration\n");

    assertEquals(root, ProjectContext.findRoot(migrations));
    assertEquals(root, ProjectContext.findRoot(root.resolve("target/classes")));
  }

  @Test
  void usesMavenGroupIdWhenEntityPackageIsNotSpecified() throws Exception {
    Path root = directory.resolve("project");
    Files.createDirectories(root);
    Files.writeString(root.resolve("pom.xml"), """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <parent><groupId>io.example</groupId></parent>
          <artifactId>orders</artifactId>
        </project>
        """);

    assertEquals("io.example", ProjectContext.packageName(root, null));
    assertEquals("io.custom", ProjectContext.packageName(root, "io.custom"));
  }

  @Test
  void addsExplicitRuntimeClasspathEntries() throws Exception {
    Path applicationClasses = directory.resolve("application-classes");
    Files.createDirectories(applicationClasses.resolve("sample"));
    Files.writeString(applicationClasses.resolve("sample/runtime-marker.txt"), "present");

    try (var loader = ProjectContext.runtimeLoader(
        directory, new String[]{"migrate", "--classpath", applicationClasses.toString()})) {
      assertTrue(loader.getResource("sample/runtime-marker.txt") != null);
    }
  }

  @Test
  void usesGradleGroupOrConfiguredPackage() throws Exception {
    Path gradle = Files.createDirectories(directory.resolve("gradle-project"));
    Files.writeString(gradle.resolve("build.gradle.kts"),
        "plugins { java }\n\ngroup = \"com.example.shop\"\nversion = \"1.0\"\n");
    org.junit.jupiter.api.Assertions.assertEquals("com.example.shop",
        ProjectContext.packageName(gradle, null));

    Files.createDirectories(gradle.resolve("src/main/resources"));
    Files.writeString(gradle.resolve("src/main/resources/application.properties"),
        "migrax.package=com.example.domain\n");
    org.junit.jupiter.api.Assertions.assertEquals("com.example.domain",
        ProjectContext.packageName(gradle, null));
  }

  @Test
  void addsTheJarsOfTheDriversFolderAfterTheProjectsOwn(@TempDir Path drivers) throws Exception {
    Files.writeString(drivers.resolve("postgresql.jar"), "");
    Files.writeString(drivers.resolve("readme.txt"), "");
    System.setProperty("migrax.drivers", drivers.toString());
    try {
      assertEquals(java.util.List.of(drivers.resolve("postgresql.jar").toAbsolutePath()),
          ProjectContext.driverJars());
      Path own = Files.createFile(drivers.resolve("own-driver.jar.copy"));
      try (var loader = ProjectContext.runtimeLoader(drivers, own.toString(), java.util.List.of())) {
        var urls = java.util.Arrays.asList(loader.getURLs());
        assertEquals(own.toUri().toURL(), urls.get(0), "the project's classpath comes first");
        assertEquals(drivers.resolve("postgresql.jar").toUri().toURL(), urls.get(urls.size() - 1));
      }
    } finally {
      System.clearProperty("migrax.drivers");
    }
  }

  @Test
  void readsTheClasspathFromAFile(@TempDir Path dir) throws Exception {
    // The Gradle plugin passes it so: a large project's classpath is too long for Windows.
    Path file = dir.resolve("classpath.txt");
    Files.writeString(file, "a.jar" + java.io.File.pathSeparator + "b.jar\n");
    assertEquals("a.jar" + java.io.File.pathSeparator + "b.jar",
        ProjectContext.explicitClasspath(new String[] {"--classpath", "@" + file}));
    assertEquals("plain.jar",
        ProjectContext.explicitClasspath(new String[] {"--classpath", "plain.jar"}));

    Files.writeString(file, "  \n");
    UsageException empty = org.junit.jupiter.api.Assertions.assertThrows(UsageException.class,
        () -> ProjectContext.explicitClasspath(new String[] {"--classpath", "@" + file}));
    assertTrue(empty.getMessage().contains("is empty"), empty.getMessage());
    org.junit.jupiter.api.Assertions.assertThrows(UsageException.class,
        () -> ProjectContext.explicitClasspath(new String[] {"--classpath",
            "@" + dir.resolve("missing.txt")}));
  }
}
