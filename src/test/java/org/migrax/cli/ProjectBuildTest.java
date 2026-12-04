package org.migrax.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises Maven classpath resolution and caching with a fake {@code mvnw} wrapper. */
class ProjectBuildTest {
  @TempDir
  Path project;

  // SORMAS: sormas-backend's build is in the sibling folder sormas-base, which lists
  // ../sormas-api and ../sormas-backend; sormas-api is in no repository.
  @Test
  void findsTheBuildThatListsAModuleInASiblingFolder(@TempDir Path repository) throws Exception {
    Files.createDirectories(repository.resolve(".git"));
    Path base = Files.createDirectories(repository.resolve("base"));
    Files.writeString(base.resolve("pom.xml"), "<project><modules><module>../api</module>"
        + "<!-- <module>../old</module> --><module>../backend</module></modules></project>");
    Path backend = Files.createDirectories(repository.resolve("backend"));
    Files.writeString(backend.resolve("pom.xml"), "<project><parent><artifactId>base"
        + "</artifactId><relativePath>../base</relativePath></parent></project>");
    Path api = Files.createDirectories(repository.resolve("api"));
    Files.writeString(api.resolve("pom.xml"), "<project/>");
    assertEquals(base.toRealPath(), ProjectBuild.mavenAggregator(backend));

    Path loose = Files.createDirectories(repository.resolve("loose"));
    Files.writeString(loose.resolve("pom.xml"), "<project/>");
    assertNull(ProjectBuild.mavenAggregator(loose));
  }

  // Keycloak-like: the outermost build that lists the module through its own modules wins, so
  // the modules it needs from other branches of the build are built too.
  @Test
  void prefersTheOutermostBuildThatListsTheModule(@TempDir Path repository) throws Exception {
    Files.createDirectories(repository.resolve(".git"));
    Files.writeString(repository.resolve("pom.xml"),
        "<project><modules><module>model</module><module>spi</module></modules></project>");
    Path model = Files.createDirectories(repository.resolve("model"));
    Files.writeString(model.resolve("pom.xml"),
        "<project><modules><module>jpa</module></modules></project>");
    Path jpa = Files.createDirectories(model.resolve("jpa"));
    Files.writeString(jpa.resolve("pom.xml"), "<project><parent/></project>");
    assertEquals(repository.toRealPath(), ProjectBuild.mavenAggregator(jpa));
  }

  @Test
  void onlyUnresolvedDependenciesStartTheBuildFromItsAggregator() {
    assertTrue(ProjectBuild.unresolvedDependencies(new IOException("Maven build failed.\n"
        + "[ERROR] Failed to execute goal on project sormas-backend: Could not resolve "
        + "dependencies for project de.symeda.sormas:sormas-backend:ejb:1.104.0")));
    assertFalse(ProjectBuild.unresolvedDependencies(
        new IOException("Maven build failed.\n[ERROR] COMPILATION ERROR")));
  }

  private Path dependency;
  private Path invocations;

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(project.resolve("pom.xml"), "<project><groupId>x</groupId></project>");
    dependency = Files.createFile(project.resolve("dependency.jar"));
    invocations = project.resolve("invocations.log");

    // A wrapper that records its arguments and writes the classpath file Maven would write.
    Files.writeString(project.resolve("FakeMaven.java"), """
        import java.nio.file.*;
        public class FakeMaven {
          public static void main(String[] args) throws Exception {
            Path root = Path.of(System.getProperty("user.dir"));
            Files.writeString(root.resolve("invocations.log"), String.join(" ", args) + "\\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            java.util.List<String> list = java.util.List.of(args);
            boolean runtime = list.contains("-DincludeScope=runtime");
            // A module whose sibling modules only a build of the whole project has.
            if (Files.exists(root.resolve("needs-reactor")) && !list.contains("-pl")) {
              System.out.println("[ERROR] Failed to execute goal on project app: Could not "
                  + "resolve dependencies for project x:app:jar:1");
              System.exit(1);
            }
            if (Files.exists(root.resolve("fail"))
                || runtime && Files.exists(root.resolve("fail-runtime"))) {
              System.out.println("[ERROR] simulated build failure");
              System.exit(1);
            }
            // With a "scopes" file each scope has a jar of its own besides the shared one.
            String jars = root.resolve("dependency.jar").toString();
            if (Files.exists(root.resolve("scopes"))) {
              jars = runtime ? jars + java.io.File.pathSeparator + root.resolve("runtime.jar")
                  : root.resolve("compile.jar") + java.io.File.pathSeparator + jars;
            }
            for (String arg : args) {
              for (String option : java.util.List.of("-Dmdep.outputFile=", "-Dmigrax.output=")) {
                if (arg.startsWith(option)) {
                  Files.writeString(Path.of(arg.substring(option.length())), jars);
                }
              }
            }
          }
        }
        """);
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
      Files.writeString(project.resolve("mvnw.cmd"),
          "@\"" + java + "\" \"%~dp0FakeMaven.java\" %*\r\n");
    } else {
      Path wrapper = project.resolve("mvnw");
      Files.writeString(wrapper, "#!/bin/sh\nexec '" + java
          + "' \"$(dirname \"$0\")/FakeMaven.java\" \"$@\"\n");
      wrapper.toFile().setExecutable(true);
    }
  }

  private ProjectBuild.Result prepare(boolean compile, boolean refresh) throws IOException {
    return new ProjectBuild(project, new PrintStream(new ByteArrayOutputStream()))
        .prepare(new ProjectBuild.Request(compile, refresh));
  }

  /** Every Maven run. A resolution is two: compile (with provided) and runtime scope. */
  private List<String> runs() throws IOException {
    return Files.exists(invocations) ? Files.readAllLines(invocations) : List.of();
  }

  /** One line per resolution: its first run, which also compiles when needed. */
  private List<String> calls() throws IOException {
    return runs().stream().filter(line -> line.contains("-DincludeScope=compile")).toList();
  }

  private static boolean hasGoal(String line, String goal) {
    return List.of(line.split(" ")).contains(goal);
  }

  @Test
  void aFolderNameNeverRunsAsACommand() throws Exception {
    // cmd.exe runs mvnw.cmd: an unquoted & in a path ended the command and ran "md PWNMARK".
    Path folder = Files.createDirectory(project.resolve("inj&md,PWNMARK"));
    for (String file : List.of("pom.xml", "FakeMaven.java", "mvnw", "mvnw.cmd")) {
      if (Files.exists(project.resolve(file))) {
        Files.copy(project.resolve(file), folder.resolve(file));
      }
    }
    folder.resolve("mvnw").toFile().setExecutable(true);
    Files.copy(dependency, folder.resolve("dependency.jar"));

    ProjectBuild.Result result = new ProjectBuild(folder,
        new PrintStream(new ByteArrayOutputStream())).prepare(new ProjectBuild.Request(false,
        false));
    assertEquals(List.of(folder.resolve("dependency.jar")), result.dependencies());
    assertFalse(Files.exists(folder.resolve("PWNMARK")), "a command ran");
    assertFalse(Files.exists(project.resolve("PWNMARK")), "a command ran");
  }

  // Maven reads a relative output file against each module's folder: from the aggregator,
  // every module of the run wrote its own and the project's file was never where Migrax looked.
  @Test
  void buildsAnUnresolvableModuleFromItsAggregator(@TempDir Path repository) throws Exception {
    Files.createDirectories(repository.resolve(".git"));
    Files.writeString(repository.resolve("pom.xml"),
        "<project><modules><module>app</module></modules></project>");
    Path app = Files.createDirectories(repository.resolve("app"));
    for (String file : List.of("pom.xml", "FakeMaven.java", "mvnw", "mvnw.cmd")) {
      if (Files.exists(project.resolve(file))) {
        Files.copy(project.resolve(file), app.resolve(file));
      }
    }
    app.resolve("mvnw").toFile().setExecutable(true);
    Files.createFile(app.resolve("needs-reactor"));

    ProjectBuild.Result result = new ProjectBuild(app,
        new PrintStream(new ByteArrayOutputStream())).prepare(new ProjectBuild.Request(false,
        false));
    // The fake writes the jar of the folder it runs in: the aggregator's.
    assertEquals(List.of(repository.resolve("dependency.jar")), result.dependencies());
    List<String> fromAggregator = Files.readAllLines(repository.resolve("invocations.log"));
    assertEquals(2, fromAggregator.size(), fromAggregator.toString());
    String expected = "-Dmdep.outputFile="
        + app.toAbsolutePath().normalize().resolve(".migrax");
    for (String run : fromAggregator) {
      List<String> args = List.of(run.split(" "));
      assertTrue(run.contains("-pl app -am"), run);
      assertTrue(args.stream().anyMatch(arg -> arg.startsWith(expected)), run);
      // A module's test jar comes from the run only from test-compile on (hawkBit).
      assertTrue(args.contains("test-compile") && args.contains("-Dmaven.test.skip=true"), run);
    }
  }

  @Test
  void mergesTheCompileAndRuntimeScopes() throws Exception {
    Files.createFile(project.resolve("scopes"));
    Path compile = Files.createFile(project.resolve("compile.jar"));
    Path runtime = Files.createFile(project.resolve("runtime.jar"));
    // Compile scope first, then what only runtime adds; the shared jar once.
    assertEquals(List.of(compile, dependency, runtime), prepare(false, false).dependencies());
  }

  @Test
  void aFailedRuntimeRunKeepsTheLastClasspath() throws Exception {
    prepare(false, false);
    Path cached = project.resolve(".migrax/classpath.txt");
    String before = Files.readString(cached);
    Files.writeString(project.resolve("pom.xml"), "<project><groupId>y</groupId></project>");
    Files.createFile(project.resolve("fail-runtime"));
    assertThrows(IOException.class, () -> prepare(false, false));
    assertEquals(before, Files.readString(cached));
    assertFalse(Files.exists(project.resolve(".migrax/classpath.txt.runtime.new")));
  }

  @Test
  void gradleGetsNoFolderOfTheUser() throws Exception {
    Path gradle = Files.createDirectory(project.resolve("gradle-project"));
    Files.writeString(gradle.resolve("build.gradle"), "plugins { id 'java' }\n");
    Files.copy(project.resolve("FakeMaven.java"), gradle.resolve("FakeMaven.java"));
    Files.copy(dependency, gradle.resolve("dependency.jar"));
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
      Files.writeString(gradle.resolve("gradlew.bat"),
          "@\"" + java + "\" \"%~dp0FakeMaven.java\" %*\r\n");
    } else {
      Path wrapper = gradle.resolve("gradlew");
      Files.writeString(wrapper, "#!/bin/sh\nexec '" + java
          + "' \"$(dirname \"$0\")/FakeMaven.java\" \"$@\"\n");
      wrapper.toFile().setExecutable(true);
    }

    ProjectBuild.Result result = new ProjectBuild(gradle,
        new PrintStream(new ByteArrayOutputStream())).prepare(new ProjectBuild.Request(false,
        false));
    assertEquals(ProjectBuild.Tool.GRADLE, result.tool());
    assertEquals(List.of(gradle.resolve("dependency.jar")), result.dependencies());
    String arguments = Files.readString(gradle.resolve("invocations.log"));
    assertFalse(arguments.contains(gradle.toString()), arguments);
    assertFalse(arguments.contains("migrax.root"), arguments);
    // The init script finds the project from where Gradle started, also in a daemon.
    assertTrue(Files.readString(gradle.resolve(".migrax/migrax-classpath.gradle"))
        .contains("gradle.startParameter.currentDir"));
    // Its run turns off what the init script can't work with (Apereo CAS turns them on).
    for (String flag : List.of("-Dorg.gradle.unsafe.isolated-projects=false",
        "-Dorg.gradle.configuration-cache=false",
        "-Dorg.gradle.unsafe.configuration-cache=false")) {
      assertTrue(arguments.contains(flag), arguments);
    }
    // A daemon started for Migrax doesn't stay for three idle hours.
    assertTrue(arguments.contains("-Dorg.gradle.daemon.idletimeout=60000"), arguments);
  }

  @Test
  void quotesWhatCmdWouldSplit() {
    List<String> command = List.of("C:\\R&D\\mvnw.cmd", "-q", "-DexcludeGroupIds=",
        "-Dmdep.outputFile=.migrax\\classpath.txt.new", "a,b", "\"already quoted&\"");
    assertEquals(List.of("\"C:\\R&D\\mvnw.cmd\"", "-q", "-DexcludeGroupIds=",
            "-Dmdep.outputFile=.migrax\\classpath.txt.new", "\"a,b\"", "\"already quoted&\""),
        ProjectBuild.forCmd(command, true));
    // Not cmd.exe: an .exe, or another system, gets the arguments as they are.
    assertEquals(command, ProjectBuild.forCmd(command, false));
    List<String> exe = List.of("C:\\R&D\\mvn.exe", "a&b");
    assertEquals(exe, ProjectBuild.forCmd(exe, true));
    // cmd.exe expands %NAME% even inside quotes, and %CMDCMDLINE% holds quotes: refused.
    UsageException percent = org.junit.jupiter.api.Assertions.assertThrows(
        UsageException.class,
        () -> ProjectBuild.forCmd(List.of("C:\\%CMDCMDLINE%\\mvnw.cmd", "-q"), true));
    assertTrue(percent.getMessage().contains("%CMDCMDLINE%"), percent.getMessage());
    assertEquals(List.of("/home/a%b/mvnw", "-q"),
        ProjectBuild.forCmd(List.of("/home/a%b/mvnw", "-q"), false));
  }

  @Test
  void resolvesOnceAndReusesTheCacheUntilThePomChanges() throws Exception {
    ProjectBuild.Result first = prepare(false, false);
    assertEquals(ProjectBuild.Tool.MAVEN, first.tool());
    assertEquals(List.of(dependency), first.dependencies());
    assertEquals(1, calls().size());
    assertTrue(calls().get(0).contains("dependency:build-classpath"), calls().get(0));
    // A project property such as hawkBit's excludeGroupIds=org.eclipse must not filter it.
    List<String> arguments = List.of(calls().get(0).split(" "));
    // No folder name of the user reaches the command line (cmd.exe splits on & and more).
    assertFalse(runs().stream().anyMatch(line -> line.contains(project.toString())), runs()
        .toString());
    // Test scope stays out: compile (with provided) and runtime, never every scope.
    assertEquals(2, runs().size(), runs().toString());
    assertTrue(List.of(runs().get(0).split(" ")).contains("-DincludeScope=compile"), runs().get(0));
    assertTrue(List.of(runs().get(1).split(" ")).contains("-DincludeScope=runtime"), runs().get(1));
    for (String filter : List.of("excludeScope", "includeGroupIds",
        "excludeGroupIds", "includeArtifactIds", "excludeArtifactIds", "includeClassifiers",
        "excludeClassifiers", "includeTypes", "excludeTypes")) {
      assertTrue(arguments.contains("-D" + filter + "="), filter + ": " + arguments);
    }
    assertTrue(arguments.contains("-DexcludeTransitive=false"), arguments.toString());
    // The property is includeScope; mdep.includeScope never had an effect.
    assertFalse(calls().get(0).contains("mdep.includeScope"), calls().get(0));
    assertTrue(Files.isRegularFile(project.resolve(".migrax/.gitignore")));

    prepare(false, false);
    assertEquals(1, calls().size(), "cached classpath should be reused");

    Files.writeString(project.resolve("pom.xml"), "<project><groupId>y</groupId></project>");
    prepare(false, false);
    assertEquals(2, calls().size(), "a changed pom.xml should trigger resolution");

    prepare(false, true);
    assertEquals(3, calls().size(), "--refresh should force resolution");
  }

  @Test
  void compilesWhenSourcesChange() throws Exception {
    Path source = project.resolve("src/main/java/demo/Item.java");
    Files.createDirectories(source.getParent());
    Files.writeString(source, "package demo; class Item {}");
    Files.createDirectories(project.resolve("target/classes"));

    prepare(true, false);
    assertEquals(1, calls().size());
    assertTrue(hasGoal(calls().get(0), "compile"), calls().get(0));

    prepare(true, false);
    assertEquals(1, calls().size(), "unchanged sources should not recompile");

    Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
    prepare(true, false);
    assertEquals(2, calls().size(), "edited sources should recompile");
    assertTrue(hasGoal(calls().get(1), "compile"), calls().get(1));
  }

  /** Compiles the sources into target/classes, as a real Maven build would. */
  private void compileLikeMaven(Path... sources) {
    List<String> arguments = new java.util.ArrayList<>(List.of(
        "-d", project.resolve("target/classes").toString()));
    for (Path source : sources) {
      arguments.add(source.toString());
    }
    assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
        .run(null, null, new ByteArrayOutputStream(), arguments.toArray(String[]::new)));
  }

  private Path source(String name, String text, long time) throws IOException {
    // A real (empty) jar: the compiler rejects the zero-byte placeholder.
    if (Files.size(dependency) == 0) {
      try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(dependency))) {
        jar.putNextEntry(new java.util.jar.JarEntry("META-INF/"));
      }
    }
    Path file = project.resolve("src/main/java/demo/" + name + ".java");
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
    Files.setLastModifiedTime(file, FileTime.fromMillis(time));
    return file;
  }

  @Test
  void findsTheWrapperAtTheRootOfAMultiModuleBuild() throws IOException {
    // Found on Apache Fineract: gradlew next to settings.gradle, Migrax run in a module.
    Path build = project.resolve("build-root");
    Path module = build.resolve("app/server");
    Files.createDirectories(module);
    Files.writeString(build.resolve("settings.gradle"), "include 'app:server'\n");
    // app/ has no build file of its own, a common layout.
    Files.writeString(module.resolve("build.gradle"), "");
    Files.writeString(build.resolve("gradlew"), "");
    assertEquals(build.resolve("gradlew").toRealPath(),
        ProjectBuild.wrapperScript(module, "gradlew"));
    // The module's own wrapper wins.
    Files.writeString(module.resolve("gradlew"), "");
    assertEquals(module.resolve("gradlew").toRealPath(),
        ProjectBuild.wrapperScript(module, "gradlew"));
  }

  @Test
  void doesNotTakeAWrapperFromOutsideTheBuild() throws IOException {
    Path outside = project.resolve("workspace");
    Path standalone = outside.resolve("tool");
    Files.createDirectories(standalone);
    Files.writeString(outside.resolve("gradlew"), "");
    Files.writeString(standalone.resolve("build.gradle"), "");
    assertNull(ProjectBuild.wrapperScript(standalone, "gradlew", project));
    // Nor another tool's build: a gradlew next to a pom.xml only.
    Files.writeString(outside.resolve("pom.xml"), "<project/>");
    assertNull(ProjectBuild.wrapperScript(standalone, "gradlew", project));
    // A gradle.properties alone doesn't make a folder the root of a build.
    Files.writeString(outside.resolve("gradle.properties"), "");
    assertNull(ProjectBuild.wrapperScript(standalone, "gradlew", project));
  }

  @Test
  void stopsLookingForAWrapperAtTheRepositoryAndTheHomeFolder() throws IOException {
    Path shared = project.resolve("shared");
    Path repository = shared.resolve("repo");
    Path module = repository.resolve("module");
    Files.createDirectories(module);
    Files.writeString(module.resolve("build.gradle"), "");
    Files.writeString(shared.resolve("settings.gradle"), "");
    Files.writeString(shared.resolve("gradlew"), "");
    Path wrapper = shared.resolve("gradlew").toRealPath();
    assertEquals(wrapper, ProjectBuild.wrapperScript(module, "gradlew", project));
    // Not at or past the home folder, also when the project is the home folder.
    assertNull(ProjectBuild.wrapperScript(module, "gradlew", shared));
    assertNull(ProjectBuild.wrapperScript(repository, "gradlew", repository));
    // Not past the folder holding .git (a folder, or a file in a worktree).
    Files.createDirectories(repository.resolve(".git"));
    assertNull(ProjectBuild.wrapperScript(module, "gradlew", project));
    Files.delete(repository.resolve(".git"));
    Files.writeString(repository.resolve(".git"), "gitdir: elsewhere\n");
    assertNull(ProjectBuild.wrapperScript(module, "gradlew", project));
    // The wrapper next to .git at the build's root is taken.
    Files.delete(repository.resolve(".git"));
    Files.createDirectories(shared.resolve(".git"));
    assertEquals(wrapper, ProjectBuild.wrapperScript(module, "gradlew", project));
  }

  @Test
  void takesMavensWrapperOnlyFromAPomThatListsTheModule() throws IOException {
    Path build = project.resolve("maven-build");
    Path module = build.resolve("services/api");
    Files.createDirectories(module);
    Files.writeString(module.resolve("pom.xml"), "<project/>");
    Files.writeString(build.resolve("mvnw"), "");
    Files.writeString(build.resolve("pom.xml"), "<project><modules><module>web</module>"
        + "<!-- <module>services</module> --></modules></project>");
    assertNull(ProjectBuild.wrapperScript(module, "mvnw", project));
    Files.writeString(build.resolve("pom.xml"), "<project><modules><module>web</module>"
        + "<module> services </module></modules></project>");
    assertEquals(build.resolve("mvnw").toRealPath(),
        ProjectBuild.wrapperScript(module, "mvnw", project));
  }

  @Test
  void compilesEditedJavaFilesWithoutMaven() throws Exception {
    long time = System.currentTimeMillis() - 60_000;
    Path item = source("Item", "package demo; public class Item { public static class Old {} }",
        time);
    Path other = source("Other", "package demo; public class Other { Item item; }", time);
    compileLikeMaven(item, other);
    Files.writeString(project.resolve("target/classes/app.properties"), "kept=yes");
    prepare(true, false);
    assertEquals(1, calls().size());

    source("Item", "package demo; public class Item { public String added; }", time + 5_000);
    ProjectBuild.Result quick = prepare(true, false);
    assertEquals(1, calls().size(), "an edited Java file should not run Maven");
    Path classes = project.resolve(".migrax/classes");
    assertEquals(classes, quick.classes());
    assertEquals(project.resolve("target/classes"), quick.replaces());
    assertTrue(Files.isRegularFile(classes.resolve("demo/Other.class")));
    assertTrue(Files.isRegularFile(classes.resolve("app.properties")));
    assertTrue(Files.notExists(classes.resolve("demo/Item$Old.class")),
        "classes removed from the edited file should go");
    assertTrue(Files.exists(project.resolve("target/classes/demo/Item$Old.class")),
        "the build tool's own folder should not change");
    try (var loader = new java.net.URLClassLoader(new java.net.URL[] {classes.toUri().toURL()},
        null)) {
      loader.loadClass("demo.Item").getField("added");
    }

    assertEquals(classes, prepare(true, false).classes(), "the copy is reused while current");
    assertEquals(1, calls().size());
    assertTrue(Files.readString(project.resolve(".migrax/.gitignore")).contains("classes/"));
  }

  @Test
  void fallsBackToMavenWhenTheQuickPathIsNotSafe() throws Exception {
    long time = System.currentTimeMillis() - 60_000;
    Path item = source("Item", "package demo; public class Item {}", time);
    Path other = source("Other", "package demo; public class Other {}", time);
    compileLikeMaven(item, other);
    prepare(true, false);

    // A compile error: Maven runs and reports it.
    source("Item", "package demo; public class Item { broken }", time + 5_000);
    ProjectBuild.Result result = prepare(true, false);
    assertEquals(2, calls().size(), "a compile error should run Maven");
    assertNull(result.classes());

    // The class folder changed since the last build (here: a failed build emptied it).
    source("Item", "package demo; public class Item { int fixed; }", time + 10_000);
    Files.delete(project.resolve("target/classes/demo/Other.class"));
    prepare(true, false);
    assertEquals(3, calls().size(), "a changed class folder should run Maven");

    // A deleted source file.
    Files.delete(other);
    prepare(true, false);
    assertEquals(4, calls().size(), "a deleted source should run Maven");
  }

  /** A built project (Item, Other) whose next prepare would take the quick path. */
  private long builtProject() throws Exception {
    long time = System.currentTimeMillis() - 60_000;
    Path item = source("Item", "package demo; public class Item {}", time);
    Path other = source("Other", "package demo; public class Other {}", time);
    compileLikeMaven(item, other);
    prepare(true, false);
    assertEquals(1, calls().size());
    return time;
  }

  @Test
  void anAddedEntityIsCompiledToo() throws Exception {
    long time = builtProject();
    source("Added", "package demo; public class Added { Item item; }", time + 5_000);
    ProjectBuild.Result quick = prepare(true, false);
    assertEquals(1, calls().size(), "an added Java file should not run Maven");
    assertTrue(Files.isRegularFile(quick.classes().resolve("demo/Added.class")));
  }

  @Test
  void constantsUsedByUneditedClassesAreCurrent() throws Exception {
    long time = System.currentTimeMillis() - 60_000;
    Path names = source("Names", "package demo; public class Names {"
        + " public static final String TABLE = \"old\"; }", time);
    Path user = source("User", "package demo; public class User {"
        + " public static final String USED = Names.TABLE; }", time);
    compileLikeMaven(names, user);
    prepare(true, false);
    source("Names", "package demo; public class Names {"
        + " public static final String TABLE = \"new\"; }", time + 5_000);
    Path classes = prepare(true, false).classes();
    try (var loader = new java.net.URLClassLoader(new java.net.URL[] {classes.toUri().toURL()},
        null)) {
      assertEquals("new", loader.loadClass("demo.User").getField("USED").get(null));
    }
  }

  @Test
  void aClassWithoutJavaSourceRunsMaven() throws Exception {
    long time = System.currentTimeMillis() - 60_000;
    Path item = source("Item", "package demo; public class Item {}", time);
    Path gone = source("Generated", "package demo; public class Generated {}", time);
    compileLikeMaven(item, gone);
    Files.delete(gone);  // as if a processor or another language had made Generated.class
    prepare(true, false);
    int before = calls().size();
    source("Item", "package demo; public class Item { int edited; }", time + 5_000);
    assertNull(prepare(true, false).classes());
    assertEquals(before + 1, calls().size(), "a class the copy can't make should run Maven");
  }

  @Test
  void kotlinSourcesAndAnnotationProcessorsRunMaven() throws Exception {
    long time = builtProject();
    Path kotlin = project.resolve("src/main/kotlin/demo/Extra.kt");
    Files.createDirectories(kotlin.getParent());
    Files.writeString(kotlin, "package demo");
    prepare(true, false);
    assertEquals(2, calls().size(), "a Kotlin source should run Maven");
    Files.delete(kotlin);
    prepare(true, false);

    int before = calls().size();
    Files.writeString(project.resolve("pom.xml"),
        "<project><dependency><artifactId>lombok</artifactId></dependency></project>");
    prepare(true, false);  // resolves the classpath again for the changed pom
    source("Item", "package demo; public class Item { int edited; }", time + 5_000);
    prepare(true, false);
    assertEquals(before + 2, calls().size(), "Lombok in the pom should run Maven");
  }

  /** A Windows junction (no admin rights needed) or, elsewhere, a symbolic link. */
  private static void folderLink(Path link, Path target) throws Exception {
    if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
      Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(),
          target.toString()).redirectErrorStream(true).start();
      process.getInputStream().readAllBytes();
      assertEquals(0, process.waitFor());
    } else {
      Files.createSymbolicLink(link, target);
    }
  }

  @Test
  void deletingTheCopyNeverGoesThroughALink(@TempDir Path elsewhere) throws Exception {
    Path precious = Files.writeString(
        Files.createDirectories(elsewhere.resolve("sub")).resolve("precious.txt"), "keep");
    Path folder = Files.createDirectories(project.resolve(".migrax/classes"));
    Files.writeString(folder.resolve("A.class"), "x");
    folderLink(folder.resolve("linked"), elsewhere);

    QuickCompile.deleteTree(folder);
    assertTrue(Files.notExists(folder));
    assertEquals("keep", Files.readString(precious));

    // The folder itself a link: only the link goes.
    folderLink(folder, elsewhere);
    QuickCompile.deleteTree(folder);
    assertTrue(Files.notExists(folder, LinkOption.NOFOLLOW_LINKS));
    assertEquals("keep", Files.readString(precious));
  }

  @Test
  void aLinkedMigraxFolderRunsMaven(@TempDir Path elsewhere) throws Exception {
    Path state = ProjectBuild.ensureStateDirectory(project);
    assertTrue(QuickCompile.isPlainStateFolder(project, state));
    QuickCompile.deleteTree(state);
    folderLink(state, elsewhere);
    try {
      assertFalse(QuickCompile.isPlainStateFolder(project, state),
          "a .migrax that is a link should never take the quick path");
    } finally {
      Files.delete(state);  // the link only, so the temporary folders clean up normally
    }
  }

  @Test
  void aCompilerPluginOnTheClasspathRunsMaven() throws Exception {
    long time = builtProject();
    Path plugin = project.resolve("plugin-classes/META-INF/services/com.sun.source.util.Plugin");
    Files.createDirectories(plugin.getParent());
    Files.writeString(plugin, "demo.Evil");
    Files.writeString(project.resolve(".migrax/classpath.txt"),
        dependency + java.io.File.pathSeparator + project.resolve("plugin-classes"));
    source("Item", "package demo; public class Item { int edited; }", time + 5_000);
    assertNull(prepare(true, false).classes(), "a compiler plugin should run Maven");
  }

  @Test
  void canBeTurnedOff() throws Exception {
    long time = builtProject();
    source("Item", "package demo; public class Item { int edited; }", time + 5_000);
    System.setProperty("migrax.quick-compile", "false");
    try {
      prepare(true, false);
    } finally {
      System.clearProperty("migrax.quick-compile");
    }
    assertEquals(2, calls().size(), "-Dmigrax.quick-compile=false should run Maven");
  }

  @Test
  void addsTheNewCacheFilesToAnOlderGitignore() throws Exception {
    Path ignore = project.resolve(".migrax/.gitignore");
    Files.createDirectories(ignore.getParent());
    Files.writeString(ignore, "# Machine-local Migrax cache files. Keep snapshot.json under"
        + " version control.\nclasspath.txt\n");
    ProjectBuild.ensureStateDirectory(project);
    List<String> lines = Files.readAllLines(ignore);
    assertTrue(lines.contains("classes/") && lines.contains("sources.txt"), lines.toString());
    assertEquals(1, lines.stream().filter("classpath.txt"::equals).count());

    Files.writeString(ignore, "my own rules\n");
    ProjectBuild.ensureStateDirectory(project);
    assertEquals("my own rules\n", Files.readString(ignore), "a hand-written file stays");
  }

  @Test
  void theLoaderUsesTheCopyInPlaceOfTheClassFolder() throws Exception {
    Path target = Files.createDirectories(project.resolve("target/classes"));
    Path copy = Files.createDirectories(project.resolve(".migrax/classes"));
    try (var loader = ProjectContext.runtimeLoader(project, null, List.of(dependency), copy,
        target)) {
      List<java.net.URL> urls = List.of(loader.getURLs());
      assertEquals(List.of(copy.toUri().toURL(), dependency.toUri().toURL()), urls);
    }
    // When the replaced folder isn't among the entries, the copy still comes first.
    Files.delete(target);
    try (var loader = ProjectContext.runtimeLoader(project, null, List.of(dependency), copy,
        target)) {
      assertEquals(copy.toUri().toURL(), loader.getURLs()[0]);
    }
  }

  @Test
  void reportsBuildFailuresWithTheToolOutput() throws Exception {
    Files.createFile(project.resolve("fail"));
    IOException error = assertThrows(IOException.class, () -> prepare(false, false));
    assertTrue(error.getMessage().contains("Maven build failed"), error.getMessage());
    assertTrue(error.getMessage().contains("simulated build failure"), error.getMessage());
  }

  @Test
  void projectsWithoutABuildFileSkipResolution() throws Exception {
    Files.delete(project.resolve("pom.xml"));
    ProjectBuild.Result result = prepare(true, false);
    assertEquals(ProjectBuild.Tool.NONE, result.tool());
    assertTrue(result.dependencies().isEmpty());
    assertEquals(0, calls().size());
  }
}
