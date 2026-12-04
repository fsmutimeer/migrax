package org.migrax.cli;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs the project's own build tool so the CLI works without manual classpath setup.
 *
 * <p>For Maven and Gradle projects it compiles the application when sources changed and
 * resolves the runtime dependency classpath (JPA API, Hibernate, JDBC driver). The resolved
 * classpath is cached in {@code .migrax/classpath.txt} and refreshed only when a build file
 * changes, so repeated commands stay fast.
 */
final class ProjectBuild {
  static final String CLASSPATH_FILE = "classpath.txt";
  static final String CLASSPATH_HASH_FILE = "classpath.hash";
  static final String BUILD_STAMP_FILE = "build.stamp";

  private static final List<String> MAVEN_BUILD_FILES = List.of("pom.xml");
  private static final java.util.regex.Pattern CMD_SPECIAL =
      java.util.regex.Pattern.compile("[&|<>^(),;]");
  /**
   * Properties maven-dependency-plugin's build-classpath reads to leave dependencies out.
   * Cleared as user properties, they also win over a POM property of the same name for every
   * plugin in that run (it compiles too); these names are specific enough. Not classifier: a
   * common name, and only with one does the plugin read type.
   */
  private static final List<String> DEPENDENCY_FILTERS = List.of("excludeScope",
      "includeGroupIds", "excludeGroupIds", "includeArtifactIds", "excludeArtifactIds",
      "includeClassifiers", "excludeClassifiers", "includeTypes", "excludeTypes");
  /**
   * Changes when the Maven command changes what it resolves, so classpaths cached by an older
   * Migrax are resolved again once (2: the filters above are cleared; 3: no test scope).
   */
  private static final String MAVEN_CLASSPATH_VERSION = "maven-classpath-3";
  private static final List<String> GRADLE_BUILD_FILES = List.of(
      "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
      "gradle.properties", "gradle/libs.versions.toml");
  private static final java.util.regex.Pattern MODULE =
      java.util.regex.Pattern.compile("<(module|subproject)>([^<]*)</\\1>");
  private static final List<String> SOURCE_DIRECTORIES = List.of(
      "src/main/java", "src/main/kotlin");
  private static final long TIMEOUT_MINUTES = 15;
  private static final String IGNORE_HEADER =
      "# Machine-local Migrax cache files. Keep snapshot.json under version control.";
  private static final List<String> IGNORED = List.of(
      "classpath.txt", "classpath.txt.new", "classpath.txt.runtime.new", "classpath.hash",
      "build.stamp",
      "migrax-classpath.gradle", QuickCompile.SOURCES_FILE, QuickCompile.STAMP_FILE,
      QuickCompile.CLASSES_DIRECTORY + "/",
      QuickCompile.TEMPORARY_DIRECTORY + "/");

  enum Tool { MAVEN, GRADLE, NONE }

  /** What the caller needs from the build. */
  record Request(boolean compile, boolean refresh) {}

  /**
   * Resolved dependency entries plus a human-readable summary of what happened. When the
   * edited files were compiled without the build tool, {@code classes} holds them and stands
   * in for the build tool's class folder {@code replaces}; both are null otherwise.
   */
  record Result(Tool tool, List<Path> dependencies, List<String> notes, Path classes,
                Path replaces) {
    Result(Tool tool, List<Path> dependencies, List<String> notes) {
      this(tool, dependencies, notes, null, null);
    }
  }

  private final Path root;
  private final PrintStream status;

  ProjectBuild(Path root, PrintStream status) {
    this.root = root;
    this.status = status;
  }

  static Tool detect(Path root) {
    if (Files.isRegularFile(root.resolve("pom.xml"))) {
      return Tool.MAVEN;
    }
    if (Files.isRegularFile(root.resolve("build.gradle"))
        || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
      return Tool.GRADLE;
    }
    return Tool.NONE;
  }

  Result prepare(Request request) throws IOException {
    Tool tool = detect(root);
    List<String> notes = new ArrayList<>();
    if (tool == Tool.NONE) {
      notes.add("No pom.xml or build.gradle found; using compiled classes and jars found in "
          + "standard folders. Set MIGRAX_CLASSPATH if dependencies are missing.");
      return new Result(tool, List.of(), notes);
    }

    Path state = ensureStateDirectory(root);
    Path classpathFile = state.resolve(CLASSPATH_FILE);
    Path hashFile = state.resolve(CLASSPATH_HASH_FILE);
    Path stampFile = state.resolve(BUILD_STAMP_FILE);

    String buildHash = buildFilesHash(tool);
    boolean classpathCurrent = !request.refresh()
        && Files.isRegularFile(classpathFile)
        && Files.isRegularFile(hashFile)
        && Files.readString(hashFile).trim().equals(buildHash)
        && readClasspath(classpathFile).stream().allMatch(Files::exists);

    Map<String, Long> sources = request.compile() ? sourceFiles() : null;
    String sourceStamp = sources == null ? null : stamp(sources);
    boolean classesCurrent = !request.compile()
        || (sourceStamp != null
            && Files.isRegularFile(stampFile)
            && Files.readString(stampFile).trim().equals(sourceStamp)
            && hasCompiledClasses());

    if (classpathCurrent && classesCurrent) {
      return new Result(tool, readClasspath(classpathFile), notes);
    }
    // Only in a .migrax that is a plain folder of this project: the quick path deletes folders
    // in it, and a link (or a Windows junction) would point those deletes somewhere else.
    if (classpathCurrent && !quickCompileDisabled()
        && QuickCompile.isPlainStateFolder(root, state)) {
      // Only sources changed: compile them directly, without the build tool.
      QuickCompile quick = new QuickCompile(root, state);
      List<Path> dependencies = readClasspath(classpathFile);
      Path classes = quick.classes(tool, sources, sourceStamp, dependencies);
      if (classes != null) {
        notes.add("Compiled the Java sources into " + classes + " without "
            + (tool == Tool.MAVEN ? "Maven" : "Gradle") + ".");
        return new Result(tool, dependencies, notes, classes,
            root.resolve(QuickCompile.outputDirectory(tool)));
      }
    }

    List<String> work = new ArrayList<>();
    if (!classesCurrent) {
      work.add("compiling");
    }
    if (!classpathCurrent) {
      work.add("resolving dependencies");
    }
    String toolName = tool == Tool.MAVEN ? "Maven" : "Gradle";
    status.println("migrax: " + String.join(" and ", work) + " with " + toolName
        + (classpathCurrent ? "..." : " (the first run can take a minute)..."));

    // Write to a temporary file so a failed build keeps the last good cached classpath.
    Path freshClasspath = state.resolve(CLASSPATH_FILE + ".new");
    Files.deleteIfExists(freshClasspath);
    if (tool == Tool.MAVEN) {
      // Two scopes, as the plugin can't leave out only test: compile (with provided, the API
      // jars entities need, such as jakarta.persistence in Jakarta EE apps) and runtime (the
      // JDBC driver). Test dependencies stay out of the process that migrates.
      Path runtimeClasspath = state.resolve(CLASSPATH_FILE + ".runtime.new");
      Files.deleteIfExists(runtimeClasspath);
      try {
        try {
          run(mavenCommand(!classesCurrent, "compile", freshClasspath, null), toolName, root);
          run(mavenCommand(false, "runtime", runtimeClasspath, null), toolName, root);
        } catch (IOException e) {
          // A module whose sibling modules are not in the local repository (SORMAS's backend
          // needs sormas-api): Maven finds them only when it builds them in the same run, from
          // the build that lists the module.
          Path aggregator = unresolvedDependencies(e) ? mavenAggregator(root) : null;
          if (aggregator == null) {
            throw e;
          }
          String module = realPath(aggregator).relativize(realPath(root)).toString()
              .replace('\\', '/');
          status.println("migrax: building " + module + " with the modules it needs, from "
              + aggregator.getFileName() + "...");
          run(mavenCommand(true, "compile", freshClasspath, module), toolName, aggregator);
          run(mavenCommand(true, "runtime", runtimeClasspath, module), toolName, aggregator);
        }
        // Compile scope first, then what only runtime adds; the check below reports a run
        // that wrote nothing.
        if (Files.isRegularFile(freshClasspath)) {
          Set<Path> merged = new LinkedHashSet<>(readClasspath(freshClasspath));
          if (Files.isRegularFile(runtimeClasspath)) {
            merged.addAll(readClasspath(runtimeClasspath));
          }
          Files.writeString(freshClasspath, String.join(File.pathSeparator,
              merged.stream().map(Path::toString).toList()), StandardCharsets.UTF_8);
        }
      } finally {
        Files.deleteIfExists(runtimeClasspath);
      }
    } else {
      run(gradleCommand(!classesCurrent, freshClasspath, state), toolName, root);
    }

    if (!Files.isRegularFile(freshClasspath)) {
      throw new IOException(toolName + " finished but did not write the dependency classpath to "
          + freshClasspath + ". Set MIGRAX_CLASSPATH manually, or pass --classpath.");
    }
    Files.move(freshClasspath, classpathFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    Files.writeString(hashFile, buildHash);
    if (request.compile()) {
      Map<String, Long> built = sourceFiles();
      Files.writeString(stampFile, stamp(built));
      new QuickCompile(root, state).recordBuild(tool, built);
    }
    return new Result(tool, readClasspath(classpathFile), notes);
  }

  /** MIGRAX_QUICK_COMPILE=false (or -Dmigrax.quick-compile=false) always runs the build tool. */
  private static boolean quickCompileDisabled() {
    String value = System.getProperty("migrax.quick-compile",
        System.getenv("MIGRAX_QUICK_COMPILE"));
    return "false".equalsIgnoreCase(value == null ? null : value.trim());
  }

  /** Creates {@code .migrax/} with a .gitignore that keeps machine-local files out of git. */
  static Path ensureStateDirectory(Path root) throws IOException {
    Path state = root.resolve(".migrax");
    Files.createDirectories(state);
    Path ignore = state.resolve(".gitignore");
    if (!Files.exists(ignore)) {
      Files.writeString(ignore, IGNORE_HEADER + "\n" + String.join("\n", IGNORED) + "\n");
    } else {
      // Folders set up by an older version: add the cache files it didn't know yet.
      String text = Files.readString(ignore, StandardCharsets.UTF_8);
      if (text.startsWith(IGNORE_HEADER)) {
        List<String> lines = text.lines().map(String::trim).toList();
        List<String> missing = IGNORED.stream().filter(line -> !lines.contains(line)).toList();
        if (!missing.isEmpty()) {
          Files.writeString(ignore, (text.endsWith("\n") ? text : text + "\n")
              + String.join("\n", missing) + "\n", StandardCharsets.UTF_8);
        }
      }
    }
    return state;
  }


  /**
   * The dependency classpath saved by an earlier build, for --no-build. Entries that no longer
   * exist are skipped; empty when nothing was cached.
   */
  static List<Path> cachedClasspath(Path root) throws IOException {
    Path file = root.resolve(".migrax").resolve(CLASSPATH_FILE);
    if (!Files.isRegularFile(file)) {
      return List.of();
    }
    return readClasspath(file).stream().filter(Files::exists).toList();
  }

  static List<Path> readClasspath(Path file) throws IOException {
    String content = Files.readString(file, StandardCharsets.UTF_8).trim();
    List<Path> entries = new ArrayList<>();
    if (content.isEmpty()) {
      return entries;
    }
    for (String item : content.split("[" + java.util.regex.Pattern.quote(File.pathSeparator)
        + "\\r\\n]+")) {
      if (!item.isBlank()) {
        entries.add(Path.of(item.trim()));
      }
    }
    return entries;
  }

  /**
   * @param module the project's folder relative to the Maven build that lists it, which builds
   *     it with the modules it needs ({@code -pl module -am}), or null to build the project alone
   */
  private List<String> mavenCommand(boolean compile, String scope, Path classpathFile,
                                    String module) throws IOException {
    List<String> command = new ArrayList<>();
    command.add(executable("mvnw", "mvn"));
    command.add("-q");
    command.add("-B");
    if (module != null) {
      // Each module of the run writes the file; the project comes last, after those it needs.
      command.add("-pl");
      command.add(module);
      command.add("-am");
    }
    if (module != null) {
      // A module can depend on another one's test jar (hawkBit's REST modules on
      // hawkbit-rest-core:tests), and the build offers it only from the test-compile phase on.
      // maven.test.skip keeps the tests from being compiled.
      command.add("test-compile");
      command.add("-Dmaven.test.skip=true");
    } else if (compile) {
      command.add("compile");
    }
    command.add("dependency:build-classpath");
    // Maven reads a relative file against each module's own folder: with -pl -am every module
    // of the run, the parent POM included, wrote its own file and the project's was elsewhere.
    // An absolute one is written by each module in turn, the project last.
    command.add("-Dmdep.outputFile=" + (module == null ? fromRoot(classpathFile)
        : classpathFile.toAbsolutePath().normalize().toString()));
    command.add("-DincludeScope=" + scope);
    // The filters read plain property names, and a project may define one for another tool
    // (hawkBit's excludeGroupIds=org.eclipse for its license check dropped its own modules and
    // EclipseLink), so each is cleared.
    for (String filter : DEPENDENCY_FILTERS) {
      command.add("-D" + filter + "=");
    }
    // A project property excludeTransitive=true would keep only direct dependencies.
    command.add("-DexcludeTransitive=false");
    return command;
  }


  private List<String> gradleCommand(boolean compile, Path classpathFile, Path state)
      throws IOException {
    Path initScript = state.resolve("migrax-classpath.gradle");
    Files.writeString(initScript, """
        // Written by Migrax: writes the main runtime classpath of the project in the folder
        // Gradle was started in to -Dmigrax.output (relative to that folder).
        allprojects { p ->
          def start = gradle.startParameter.currentDir.canonicalFile
          if (p.projectDir.canonicalFile == start) {
            p.tasks.register('migraxClasspath') {
              doLast {
                def files = p.sourceSets.main.runtimeClasspath.files.collect { it.absolutePath }
                def output = new File(System.getProperty('migrax.output'))
                if (!output.absolute) {
                  output = new File(start, output.path)
                }
                output.text = files.join(File.pathSeparator)
              }
            }
          }
        }
        """);
    List<String> command = new ArrayList<>();
    command.add(executable("gradlew", "gradle"));
    command.add("-q");
    command.add("--console=plain");
    // A daemon Gradle starts for Migrax stops after one idle minute instead of three hours, so
    // it doesn't hold the build's memory (up to Fineract's 4 GB) long after Migrax ends. It is
    // still reused by the next run within that minute (Lombok or Kotlin projects run Gradle
    // after every entity edit: 4 s instead of 15 s on Jmix), and a daemon the user already runs
    // is reused and keeps its own timeout. A timeout in gradle.properties applies to the user's
    // own daemons, not to the ones Migrax starts.
    command.add("-Dorg.gradle.daemon.idletimeout=60000");
    command.add("-I");
    command.add(fromRoot(initScript));
    // The init script reaches into projects in ways the configuration cache and Isolated
    // Projects refuse; builds that turn them on in gradle.properties (Apereo CAS) failed.
    // For this run only; older Gradle versions ignore the properties they don't know.
    command.add("-Dorg.gradle.unsafe.isolated-projects=false");
    command.add("-Dorg.gradle.isolated-projects=false");
    command.add("-Dorg.gradle.unsafe.configuration-cache=false");
    command.add("-Dorg.gradle.configuration-cache=false");
    command.add("-Dmigrax.output=" + fromRoot(classpathFile));
    if (compile) {
      command.add("classes");
    }
    command.add("migraxClasspath");
    return command;
  }

  /**
   * A file of Migrax's own, relative to the project folder the build runs in: no folder name
   * of the user reaches the build's command line (cmd.exe runs on {@code R&D} as two commands).
   */
  private String fromRoot(Path file) {
    Path base = root.toAbsolutePath().normalize();
    Path target = file.toAbsolutePath().normalize();
    return target.startsWith(base) ? base.relativize(target).toString() : target.toString();
  }

  /** Prefers the project's wrapper script, then the tool on PATH. */
  private String executable(String wrapper, String tool) throws IOException {
    boolean windows = isWindows();
    Path wrapperScript = wrapperScript(root,
        windows ? wrapper + (wrapper.equals("mvnw") ? ".cmd" : ".bat") : wrapper);
    if (wrapperScript != null) {
      return wrapperScript.toString();
    }
    List<String> names = windows ? List.of(tool + ".cmd", tool + ".bat", tool + ".exe")
        : List.of(tool);
    String path = System.getenv("PATH");
    if (path != null) {
      for (String directory : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
        for (String name : names) {
          if (directory.isBlank()) {
            continue;
          }
          Path candidate = Path.of(directory.trim()).resolve(name);
          if (Files.isRegularFile(candidate)) {
            return candidate.toString();
          }
        }
      }
    }
    String home = System.getenv(tool.equals("mvn") ? "MAVEN_HOME" : "GRADLE_HOME");
    if (home != null && !home.isBlank()) {
      for (String name : names) {
        Path candidate = Path.of(home, "bin", name);
        if (Files.isRegularFile(candidate)) {
          return candidate.toString();
        }
      }
    }
    throw new IOException("Could not find " + tool + " or a ./" + wrapper + " wrapper. Install "
        + tool + ", add it to PATH, or pass --no-build with --classpath / MIGRAX_CLASSPATH.");
  }

  /**
   * The wrapper script in the project folder, or in the nearest folder above it that is the
   * root of the same build: a module's build runs with the wrapper at the build's root
   * ({@code gradlew} next to {@code settings.gradle}, {@code mvnw} next to a {@code pom.xml}
   * that lists the module). The search ends at the folder holding {@code .git} and never goes
   * past the user's home folder, so a script someone left in a shared parent folder never runs.
   */
  static Path wrapperScript(Path project, String name) {
    String home = System.getProperty("user.home");
    return wrapperScript(project, name, home == null || home.isBlank() ? null : Path.of(home));
  }

  /**
   * The wrapper script for the project, searching no further up than the home folder.
   *
   * @param home the last folder searched (a wrapper there counts only for a project in it),
   *     or null to search up to the folder holding {@code .git} or the root
   */
  static Path wrapperScript(Path project, String name, Path home) {
    boolean maven = name.startsWith("mvnw");
    Path start = realPath(project);
    Path stop = home == null ? null : realPath(home);
    for (Path folder = start; folder != null; folder = folder.getParent()) {
      if (!folder.equals(start) && folder.equals(stop)) {
        return null;
      }
      Path script = folder.resolve(name);
      if (Files.isRegularFile(script) && (folder.equals(start)
          || (maven ? listsModule(folder, start) : settingsFile(folder)))) {
        return script;
      }
      if (folder.equals(stop) || Files.exists(folder.resolve(".git"))) {
        return null;
      }
    }
    return null;
  }

  /** The folder with links and short names resolved, so it compares with the home folder. */
  private static Path realPath(Path folder) {
    Path absolute = folder.toAbsolutePath().normalize();
    try {
      return absolute.toRealPath();
    } catch (IOException e) {
      return absolute;
    }
  }

  /** Whether the folder holds Gradle's settings file, which makes it the root of a build. */
  private static boolean settingsFile(Path folder) {
    return Files.isRegularFile(folder.resolve("settings.gradle"))
        || Files.isRegularFile(folder.resolve("settings.gradle.kts"));
  }

  /** Whether the folder's pom.xml lists a module that is the project or a folder above it. */
  private static boolean listsModule(Path folder, Path project) {
    return listedModules(folder).stream().anyMatch(project::startsWith);
  }

  /**
   * The module folders folder/pom.xml lists, outside comments; entries that are no folder name
   * are left out. Empty when there is no readable pom.xml.
   */
  private static List<Path> listedModules(Path folder) {
    String text;
    try {
      text = withoutXmlComments(Files.readString(folder.resolve("pom.xml")));
    } catch (IOException e) {
      return List.of();
    }
    List<Path> listed = new ArrayList<>();
    java.util.regex.Matcher module = MODULE.matcher(text);
    while (module.find()) {
      try {
        listed.add(folder.resolve(module.group(2).trim()).normalize());
      } catch (java.nio.file.InvalidPathException e) {
        // Not a folder name; the other modules may still match.
      }
    }
    return listed;
  }

  /** Whether Maven failed because a dependency is not in any repository it reads. */
  static boolean unresolvedDependencies(IOException failure) {
    String message = String.valueOf(failure.getMessage());
    return message.contains("Could not resolve dependencies");
  }

  /**
   * The folder of the Maven build that lists the project as a module (directly or through its
   * modules' own lists), so it can build the project with the sibling modules it needs: the
   * folders above it, up to the one holding {@code .git} and never past the home folder, and
   * the parent POM's {@code relativePath} (SORMAS keeps its build in a sibling folder,
   * {@code ../sormas-base}). The outermost one wins; null when none lists the project.
   */
  static Path mavenAggregator(Path project) {
    String home = System.getProperty("user.home");
    Path stop = home == null || home.isBlank() ? null : realPath(Path.of(home));
    Path start = realPath(project);
    List<Path> candidates = new ArrayList<>();
    for (Path folder = start.getParent(); folder != null; folder = folder.getParent()) {
      if (folder.equals(stop)) {
        break;
      }
      candidates.add(folder);
      if (Files.exists(folder.resolve(".git"))) {
        break;
      }
    }
    // The parent POM's folder only inside the same repository (or home folder) as the others.
    Path parent = parentPomFolder(start);
    Path top = candidates.isEmpty() ? null : candidates.get(candidates.size() - 1);
    if (parent != null && top != null && parent.startsWith(top) && !candidates.contains(parent)
        && !parent.equals(start)) {
      candidates.add(parent);
    }
    Path found = null;
    for (Path candidate : candidates) {
      if (Files.isRegularFile(candidate.resolve("pom.xml"))
          && modules(candidate, new java.util.HashSet<>(), 0).contains(start)
          && (found == null || found.startsWith(candidate))) {
        found = candidate;
      }
    }
    return found;
  }

  /** The folder of the parent POM ({@code <relativePath>}, by default the folder above). */
  private static Path parentPomFolder(Path project) {
    try {
      String pom = withoutXmlComments(Files.readString(project.resolve("pom.xml")));
      int open = pom.indexOf("<parent>");
      int close = pom.indexOf("</parent>", Math.max(open, 0));
      if (open < 0 || close < 0) {
        return null;
      }
      java.util.regex.Matcher relative = java.util.regex.Pattern
          .compile("<relativePath>([^<]*)</relativePath>").matcher(pom.substring(open, close));
      String path = relative.find() ? relative.group(1).trim() : "..";
      if (path.isEmpty()) {
        return null;
      }
      Path target = project.resolve(path).normalize();
      Path folder = path.endsWith(".xml") ? target.getParent() : target;
      return folder == null ? null : realPath(folder);
    } catch (IOException | java.nio.file.InvalidPathException e) {
      return null;
    }
  }

  /** The module folders a pom.xml lists, and theirs in turn. */
  private static Set<Path> modules(Path folder, Set<Path> seen, int depth) {
    Set<Path> all = new LinkedHashSet<>();
    if (depth > 8 || !seen.add(folder)) {
      return all;
    }
    for (Path module : listedModules(folder)) {
      Path listed = realPath(module);
      all.add(listed);
      all.addAll(modules(listed, seen, depth + 1));
    }
    return all;
  }

  /** The XML text without its comments, so a commented-out module doesn't count. */
  private static String withoutXmlComments(String xml) {
    StringBuilder result = new StringBuilder(xml.length());
    int from = 0;
    for (int start = xml.indexOf("<!--"); start >= 0; start = xml.indexOf("<!--", from)) {
      result.append(xml, from, start);
      int end = xml.indexOf("-->", start + 4);
      if (end < 0) {
        return result.toString();
      }
      from = end + 3;
    }
    return result.append(xml, from, xml.length()).toString();
  }

  /** Runs the build tool in {@code folder}: the project, or the Maven build that lists it. */
  private void run(List<String> command, String toolName, Path folder) throws IOException {
    ProcessBuilder builder = new ProcessBuilder(forCmd(command, isWindows()))
        .directory(folder.toFile())
        .redirectErrorStream(true);
    Process process;
    try {
      process = builder.start();
    } catch (IOException e) {
      throw new IOException("Could not start " + toolName + " (" + command.get(0) + "): "
          + e.getMessage(), e);
    }
    process.getOutputStream().close();
    byte[] output;
    try (InputStream stream = process.getInputStream()) {
      output = stream.readAllBytes();
    }
    try {
      if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
        process.destroyForcibly();
        throw new IOException(toolName + " did not finish within " + TIMEOUT_MINUTES + " minutes.");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
      throw new IOException("Interrupted while waiting for " + toolName + ".", e);
    }
    if (process.exitValue() != 0) {
      String log = new String(output, StandardCharsets.UTF_8).strip();
      throw new IOException(toolName + " build failed (exit code " + process.exitValue()
          + "). Fix the build, or pass --no-build to skip it.\n" + tail(log, 40));
    }
  }

  private static String tail(String text, int lines) {
    List<String> all = text.lines().toList();
    return String.join(System.lineSeparator(),
        all.subList(Math.max(0, all.size() - lines), all.size()));
  }

  private String buildFilesHash(Tool tool) throws IOException {
    List<String> files = tool == Tool.MAVEN ? MAVEN_BUILD_FILES : GRADLE_BUILD_FILES;
    MessageDigest digest = sha256();
    if (tool == Tool.MAVEN) {
      digest.update(MAVEN_CLASSPATH_VERSION.getBytes(StandardCharsets.UTF_8));
    }
    for (String file : files) {
      Path path = root.resolve(file);
      digest.update(file.getBytes(StandardCharsets.UTF_8));
      if (Files.isRegularFile(path)) {
        digest.update(Files.readAllBytes(path));
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  /** Source files (relative path with forward slashes) and their modification times. */
  private Map<String, Long> sourceFiles() throws IOException {
    Map<String, Long> sources = new LinkedHashMap<>();
    for (String directory : SOURCE_DIRECTORIES) {
      Path folder = root.resolve(directory);
      if (!Files.isDirectory(folder)) {
        continue;
      }
      List<Path> files;
      try (Stream<Path> walk = Files.walk(folder)) {
        files = walk.filter(Files::isRegularFile).sorted().toList();
      }
      for (Path file : files) {
        sources.put(root.relativize(file).toString().replace(File.separatorChar, '/'),
            Files.getLastModifiedTime(file).toMillis());
      }
    }
    return sources;
  }

  /** Fingerprint of source files: names and modification times, so edits and deletes count. */
  private static String stamp(Map<String, Long> sources) {
    MessageDigest digest = sha256();
    sources.forEach((file, time) -> {
      // The platform separator, as earlier versions wrote it, so existing stamps stay valid.
      digest.update(file.replace('/', File.separatorChar).getBytes(StandardCharsets.UTF_8));
      digest.update(Long.toString(time).getBytes(StandardCharsets.UTF_8));
    });
    return HexFormat.of().formatHex(digest.digest());
  }

  private boolean hasCompiledClasses() {
    return ProjectContext.CLASS_DIRECTORIES.stream()
        .map(root::resolve)
        .anyMatch(Files::isDirectory);
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable.", e);
    }
  }

  /**
   * On Windows a .cmd or .bat file runs through cmd.exe, which reads its whole command line:
   * outside quotes, {@code & | < > ^ ( )} and the separators {@code , ;} split it, so a wrapper
   * in a folder such as {@code R&D} ran the rest as a command. Such parts are quoted; Java
   * passes a quoted part as it is. cmd.exe still expands {@code %NAME%} inside quotes, and a
   * variable's value can hold quotes ({@code %CMDCMDLINE%} does), so a part with {@code %} is
   * refused: no quoting keeps cmd.exe from expanding it.
   */
  static List<String> forCmd(List<String> command, boolean windows) {
    String program = command.get(0).toLowerCase(Locale.ROOT);
    if (!windows || !(program.endsWith(".cmd") || program.endsWith(".bat"))) {
      return command;
    }
    for (String part : command) {
      if (part.indexOf('%') >= 0) {
        throw new UsageException("The build's command line would hold a %, which cmd.exe "
            + "expands even inside quotes: " + Names.printable(part),
            "Move the project to a folder without % in its path, or pass --classpath (or "
                + "--no-build after a build) so that Migrax doesn't run the build.");
      }
    }
    List<String> quoted = new ArrayList<>();
    for (String part : command) {
      quoted.add(part.indexOf('"') < 0 && CMD_SPECIAL.matcher(part).find()
          ? '"' + part + '"' : part);
    }
    return quoted;
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }
}
