package org.migrax.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * After {@code migrax import}, finds what still ties the project to the old tool: its
 * dependencies and build plugins, and its settings in the application config. A forgotten
 * dependency keeps the old tool migrating at startup next to Migrax.
 *
 * <p>Only names are reported (artifact ids, coordinates, setting keys), never a value, so a
 * password in a build file or the config is not printed.
 */
final class ImportLeftovers {
  /** One line to change: where, what is there, and what to do with it. */
  record Leftover(String file, int line, String what, String action) {
    @Override
    public String toString() {
      return printable(file) + ":" + line + ": " + printable(what) + ": " + action;
    }

    /** Control and format characters from the scanned files would steer the terminal: ?. */
    private static String printable(String text) {
      return UNPRINTABLE.matcher(text).replaceAll("?");
    }
  }

  private enum Kind { POM, GRADLE, TOML, PROPERTIES, YAML }

  private record Found(Path file, Kind kind) {}

  private record Level(int indent, String key) {}

  /** Build output folders; skipped unless they hold a build file of their own (a module). */
  private static final Set<String> OUTPUT_FOLDERS = Set.of("target", "build", "out", "bin",
      "dist", "node_modules");
  private static final List<String> BUILD_FILES = List.of("pom.xml", "build.gradle",
      "build.gradle.kts");
  private static final int MAX_DEPTH = 8;
  private static final Pattern UNPRINTABLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
  private static final Pattern COORDINATE_PART = Pattern.compile("[a-z0-9][a-z0-9_.\\-]*");
  /** The tools' Gradle plugin ids. */
  private static final Set<String> PLUGIN_IDS = Set.of("org.flywaydb.flyway",
      "org.liquibase.gradle");
  /** Longer build script lines are generated, not written by hand: skipped. */
  private static final int MAX_LINE = 10_000;
  /** Larger files are not build files or settings anyone writes by hand: skipped. */
  private static final long MAX_SIZE = 2_000_000;
  private static final Pattern GROUP_ID = Pattern.compile("<groupId>\\s*([^<\\s]+)\\s*</groupId>");
  private static final Pattern ARTIFACT_ID =
      Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");
  private static final Pattern YAML_KEY =
      Pattern.compile("^(\\s*)([A-Za-z0-9_.%\\-\"']+)\\s*:(?:\\s+(.*))?$");
  private static final Pattern NAME_TOKEN = Pattern.compile("[A-Za-z0-9_.:\\-]+");
  private static final Pattern LAST_WORD = Pattern.compile("([A-Za-z][A-Za-z0-9]*)\\z");
  private static final Set<String> DEPENDENCY_WORDS = Set.of("implementation", "api",
      "compileOnly", "runtimeOnly", "compile", "runtime", "classpath", "annotationProcessor",
      "kapt", "developmentOnly", "platform", "enforcedPlatform", "id", "plugin");

  private ImportLeftovers() {}

  /** A Liquibase change that adds rows, in XML: its table. */
  private static final Pattern ROWS_XML = Pattern.compile("<(?:[\\w-]+:)?(?:loadData"
      + "|loadUpdateData|insert)\\b[^<>]*?\\btableName\\s*=\\s*[\"']([\\w$.]{1,128})[\"']");
  /** The same in JSON. */
  private static final Pattern ROWS_JSON = Pattern.compile("\"(?:loadData|loadUpdateData"
      + "|insert)\"\\s*:\\s*\\{[^{}]*?\"tableName\"\\s*:\\s*\"([\\w$.]{1,128})\"");
  /** The same in YAML: the change, then its tableName on a deeper line. */
  private static final Pattern ROWS_YAML = Pattern.compile(
      "^(\\s*)(?:-\\s*)?(?:loadData|loadUpdateData|insert)\\s*:\\s*$");
  private static final Pattern YAML_TABLE = Pattern.compile(
      "^(\\s*)(?:-\\s*)?tableName\\s*:\\s*[\"']?([\\w$.]{1,128})[\"']?\\s*(?:#.*)?$");
  /** Rows a changeset adds in plain SQL. */
  private static final Pattern ROWS_SQL = Pattern.compile(
      "(?i)\\bINSERT\\s+INTO\\s+[\"`]?([\\w$.]{1,128})");

  /**
   * The tables Liquibase changelogs in the project add rows to ({@code loadData},
   * {@code loadUpdateData}, {@code insert}, or {@code INSERT INTO} in SQL), as written there.
   * Whether those changesets ran here (contexts, labels) is not known from the files.
   */
  static Set<String> liquibaseRows(Path root) throws IOException {
    Set<String> tables = new java.util.TreeSet<>();
    for (Path file : projectFiles(root, name -> name.endsWith(".xml") || name.endsWith(".yaml")
        || name.endsWith(".yml") || name.endsWith(".json") || name.endsWith(".sql"))) {
      String text;
      try {
        text = Files.readString(file, StandardCharsets.UTF_8);
      } catch (IOException e) {
        continue;
      }
      String name = name(file);
      boolean sql = name.endsWith(".sql");
      String header = "--liquibase formatted sql";
      int start = 0;
      while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
        start++;
      }
      if (sql ? !text.regionMatches(true, start, header, 0, header.length())
          : !text.contains("databaseChangeLog")) {
        continue;
      }
      List<Pattern> patterns = name.endsWith(".xml") ? List.of(ROWS_XML, ROWS_SQL)
          : name.endsWith(".json") ? List.of(ROWS_JSON, ROWS_SQL) : List.of(ROWS_SQL);
      for (Pattern pattern : patterns) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
          tables.add(matcher.group(1));
        }
      }
      if (name.endsWith(".yaml") || name.endsWith(".yml")) {
        yamlRows(text.lines().toList(), tables);
      }
    }
    return tables;
  }

  private static void yamlRows(List<String> lines, Set<String> tables) {
    for (int i = 0; i < lines.size(); i++) {
      Matcher change = ROWS_YAML.matcher(lines.get(i));
      if (!change.matches()) {
        continue;
      }
      int indent = change.group(1).length();
      for (int j = i + 1; j < lines.size(); j++) {
        String line = lines.get(j);
        if (line.isBlank()) {
          continue;
        }
        if (line.length() - line.stripLeading().length() <= indent) {
          break;
        }
        Matcher table = YAML_TABLE.matcher(line);
        if (table.matches()) {
          tables.add(table.group(2));
          break;
        }
      }
    }
  }

  /**
   * The project's files whose names {@code wanted} accepts, up to {@link #MAX_SIZE}: hidden
   * folders, build output and links out of the project are skipped.
   */
  private static List<Path> projectFiles(Path root, java.util.function.Predicate<String> wanted)
      throws IOException {
    List<Path> files = new ArrayList<>();
    Path realRoot = root.toRealPath();
    Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
            String name = name(dir);
            boolean skip = !dir.equals(root) && (name.startsWith(".")
                || OUTPUT_FOLDERS.contains(name)
                && BUILD_FILES.stream().noneMatch(file -> Files.isRegularFile(dir.resolve(file)))
                || !insideProject(dir));
            return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
          }

          /** False for a Windows junction (not a symbolic link to Java) that leads elsewhere. */
          private boolean insideProject(Path dir) {
            try {
              Path real = dir.toRealPath();
              return real.startsWith(realRoot) && !real.equals(realRoot);
            } catch (IOException e) {
              return false;
            }
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (attributes.isRegularFile() && wanted.test(name(file))
                && attributes.size() <= MAX_SIZE) {
              files.add(file);
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException e) {
            return FileVisitResult.CONTINUE;
          }
        });
    return files;
  }

  /**
   * Scans the build files ({@code pom.xml}, {@code build.gradle[.kts]}, {@code
   * *.versions.toml}) and application settings ({@code application*.properties}, {@code .yml},
   * {@code .yaml}) under {@code root} for {@code tool} ("flyway" or "liquibase").
   */
  static List<Leftover> find(Path root, String tool) throws IOException {
    return find(root, root, tool);
  }

  /**
   * Like {@link #find(Path, String)} over the whole build {@code module} belongs to (the parent
   * folders whose Maven or Gradle build lists it as a module), with paths shown relative to
   * {@code module}: a sibling module that still has the old tool is found too.
   */
  static List<Leftover> findInBuild(Path module, String tool) throws IOException {
    return find(buildRoot(module), module, tool);
  }

  /** The top of the multi-module build that lists {@code module}, or {@code module} itself. */
  static Path buildRoot(Path module) {
    Path root = module.toAbsolutePath().normalize();
    for (int depth = 0; depth < MAX_DEPTH && root.getParent() != null; depth++) {
      Path parent = root.getParent();
      Path name = root.getFileName();
      if (name == null || !listsModule(parent, name.toString())) {
        break;
      }
      root = parent;
    }
    return root;
  }

  private static boolean listsModule(Path folder, String name) {
    for (String build : List.of("pom.xml", "settings.gradle", "settings.gradle.kts")) {
      Path file = folder.resolve(build);
      try {
        if (Files.isRegularFile(file) && Files.size(file) <= MAX_SIZE) {
          String text = Files.readString(file, StandardCharsets.UTF_8);
          if (build.equals("pom.xml") ? text.contains("<module>" + name + "</module>")
              : text.contains("\"" + name + "\"") || text.contains("'" + name + "'")
                  || text.contains(":" + name + "\"") || text.contains(":" + name + "'")) {
            return true;
          }
        }
      } catch (IOException e) {
        // Unreadable: not a build that lists the module.
      }
    }
    return false;
  }

  private static List<Leftover> find(Path root, Path shownFrom, String tool) throws IOException {
    List<Found> files = new ArrayList<>();
    for (Path file : projectFiles(root, name -> kind(name) != null)) {
      files.add(new Found(file, kind(name(file))));
    }
    files.sort(Comparator.comparing(Found::file));
    List<Leftover> found = new ArrayList<>();
    Path from = shownFrom.toAbsolutePath().normalize();
    for (Found each : files) {
      String shown = from.relativize(each.file().toAbsolutePath().normalize()).toString()
          .replace('\\', '/');
      String text;
      try {
        text = Files.readString(each.file(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        continue; // Not UTF-8 or unreadable: nothing we can point to.
      }
      switch (each.kind()) {
        case POM -> scanPom(shown, text, tool, found);
        case GRADLE -> scanBuildScript(shown, text.lines().toList(), tool, "//", found);
        case TOML -> scanBuildScript(shown, text.lines().toList(), tool, "#", found);
        case PROPERTIES -> scanProperties(shown, text.lines().toList(), tool, found);
        case YAML -> scanYaml(shown, text.lines().toList(), tool, found);
      }
    }
    return found;
  }

  private static String name(Path path) {
    Path name = path.getFileName();
    return name == null ? "" : name.toString();
  }

  private static Kind kind(String name) {
    if (name.equals("pom.xml")) {
      return Kind.POM;
    }
    if (name.equals("build.gradle") || name.equals("build.gradle.kts")) {
      return Kind.GRADLE;
    }
    if (name.endsWith(".versions.toml")) {
      return Kind.TOML;
    }
    if (name.startsWith("application")) {
      if (name.endsWith(".properties")) {
        return Kind.PROPERTIES;
      }
      if (name.endsWith(".yml") || name.endsWith(".yaml")) {
        return Kind.YAML;
      }
    }
    return null;
  }

  /**
   * Dependencies and plugins whose artifact id names the tool. Exclusions are not reported, and
   * neither are the project's own artifacts (same group id as the project or its parent), so a
   * module called {@code flyway-demo-api} is left alone. Tags are found with indexOf, never with
   * a pattern that searches to the end again for each opening tag, so a broken POM stays fast.
   */
  private static void scanPom(String file, String text, String tool, List<Leftover> found) {
    // Comments become spaces, so offsets still give the right line numbers.
    String pom = blank(text, "<!--", "-->", true);
    int[] lineStarts = lineStarts(pom);
    Set<String> ownGroups = new HashSet<>(Set.of("${project.groupId}", "${groupId}"));
    String outside = pom;
    int parentStart = pom.indexOf("<parent>");
    int parentEnd = parentStart < 0 ? -1 : pom.indexOf("</parent>", parentStart);
    if (parentEnd >= 0) {
      Matcher group = GROUP_ID.matcher(pom.substring(parentStart, parentEnd));
      if (group.find()) {
        ownGroups.add(group.group(1));
      }
      outside = blank(pom, "<parent>", "</parent>", false);
    }
    int firstBlock = firstIndex(outside, "<dependencies>", "<dependencyManagement>", "<build>",
        "<profiles>");
    Matcher projectGroup = GROUP_ID.matcher(outside);
    if (projectGroup.find() && projectGroup.start() < firstBlock) {
      ownGroups.add(projectGroup.group(1));
    }
    List<Leftover> inPom = new ArrayList<>();
    scanBlocks(file, pom, lineStarts, "dependency", List.of("exclusions"), tool, ownGroups,
        inPom);
    scanBlocks(file, pom, lineStarts, "plugin",
        List.of("dependencies", "configuration", "executions"), tool, ownGroups, inPom);
    inPom.sort(Comparator.comparingInt(Leftover::line));
    found.addAll(inPom);
  }

  private static void scanBlocks(String file, String pom, int[] lineStarts, String element,
                                 List<String> inner, String tool, Set<String> ownGroups,
                                 List<Leftover> found) {
    String open = "<" + element + ">";
    String close = "</" + element + ">";
    int from = 0;
    while (true) {
      int start = pom.indexOf(open, from);
      int end = start < 0 ? -1 : pom.indexOf(close, start + open.length());
      if (end < 0) {
        return;
      }
      from = end + close.length();
      String body = pom.substring(start + open.length(), end);
      for (String name : inner) {
        body = blank(body, "<" + name + ">", "</" + name + ">", false);
      }
      Matcher artifact = ARTIFACT_ID.matcher(body);
      if (!artifact.find() || !lower(artifact.group(1)).contains(tool)) {
        continue;
      }
      Matcher group = GROUP_ID.matcher(body);
      if (group.find() && ownGroups.contains(group.group(1))) {
        continue;
      }
      int line = lineOf(lineStarts, start + open.length() + artifact.start());
      found.add(new Leftover(file, line, element + " " + artifact.group(1), "remove it"));
    }
  }

  /**
   * {@code text} with each part from {@code open} to {@code close} turned into spaces (line
   * breaks kept). An {@code open} without its {@code close} blanks the rest when {@code toEnd}
   * (an unclosed comment), else ends the search.
   */
  private static String blank(String text, String open, String close, boolean toEnd) {
    StringBuilder result = null;
    int from = 0;
    while (true) {
      int start = text.indexOf(open, from);
      if (start < 0) {
        break;
      }
      int end = text.indexOf(close, start + open.length());
      if (end < 0 && !toEnd) {
        break;
      }
      int stop = end < 0 ? text.length() : end + close.length();
      if (result == null) {
        result = new StringBuilder(text);
      }
      for (int i = start; i < stop; i++) {
        if (text.charAt(i) != '\n') {
          result.setCharAt(i, ' ');
        }
      }
      if (end < 0) {
        break;
      }
      from = stop;
    }
    return result == null ? text : result.toString();
  }

  private static int firstIndex(String text, String... needles) {
    int first = text.length();
    for (String needle : needles) {
      int at = text.indexOf(needle);
      if (at >= 0 && at < first) {
        first = at;
      }
    }
    return first;
  }

  private static int[] lineStarts(String text) {
    List<Integer> starts = new ArrayList<>(List.of(0));
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '\n') {
        starts.add(i + 1);
      }
    }
    return starts.stream().mapToInt(Integer::intValue).toArray();
  }

  /** The 1-based line of an offset, from {@link #lineStarts}. */
  private static int lineOf(int[] lineStarts, int offset) {
    int index = Arrays.binarySearch(lineStarts, offset);
    return index >= 0 ? index + 1 : -index - 1;
  }

  /**
   * Gradle scripts and version catalogs: a coordinate or plugin id of the tool in quotes
   * ({@code "org.flywaydb:flyway-core"}, {@code 'io.quarkus:quarkus-flyway'}), or outside quotes
   * one of its configurations ({@code liquibaseRuntime}), its settings block ({@code flyway {}),
   * a catalog entry ({@code flyway-core = ...}) or accessor ({@code libs.flyway.core}). Other
   * quoted text is a value and is not shown, even when the tool's name is in it; of a
   * coordinate only the group and artifact are shown, never the version.
   */
  private static void scanBuildScript(String file, List<String> lines, String tool,
                                      String comment, List<Leftover> found) {
    boolean inBlockComment = false;
    boolean groovy = file.endsWith(".gradle");
    StringBuilder openString = new StringBuilder();
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      if (inBlockComment) {
        int end = line.indexOf("*/");
        if (end < 0) {
          continue;
        }
        line = line.substring(end + 2);
        inBlockComment = false;
      }
      if (!comment.equals("#")) {
        int start = line.indexOf("/*");
        if (start >= 0) {
          int end = line.indexOf("*/", start + 2);
          inBlockComment = end < 0;
          line = line.substring(0, start) + (end < 0 ? "" : line.substring(end + 2));
        }
      }
      if (line.length() > MAX_LINE) {
        continue;
      }
      line = blankLongStrings(line, groovy, comment, openString);
      if (line.contains("project(")) {
        continue; // A module of this build, even when its name has the tool in it.
      }
      String name = toolName(line, comment, tool);
      if (name != null) {
        found.add(new Leftover(file, i + 1, name, "remove it"));
      }
    }
  }

  /**
   * {@code line} with the text of triple-quoted strings ({@code """..."""}, {@code '''...'''})
   * and, in Groovy, slashy strings ({@code /.../}, {@code $/.../$}) replaced by spaces: their
   * text is a value, possibly over several lines. {@code open} holds the closing delimiter of
   * a string still open at the end of the line, empty when none is.
   */
  private static String blankLongStrings(String line, boolean groovy, String comment,
                                         StringBuilder open) {
    StringBuilder result = new StringBuilder(line.length());
    int i = 0;
    while (i < line.length()) {
      if (open.length() > 0) {
        int end = closing(line, i, open.toString());
        int stop = end < 0 ? line.length() : end + open.length();
        result.append(" ".repeat(stop - i));
        if (end >= 0) {
          open.setLength(0);
        }
        i = stop;
        continue;
      }
      if (line.startsWith(comment, i)) {
        result.append(line, i, line.length());
        break;
      }
      char ch = line.charAt(i);
      if (line.startsWith("\"\"\"", i) || line.startsWith("'''", i)) {
        open.append(line, i, i + 3);
        result.append("   ");
        i += 3;
      } else if (ch == '"' || ch == '\'') {
        int end = line.indexOf(ch, i + 1);
        int stop = end < 0 ? line.length() : end + 1;
        result.append(line, i, stop);
        i = stop;
      } else if (groovy && line.startsWith("$/", i)) {
        open.append("/$");
        result.append("  ");
        i += 2;
      } else if (groovy && ch == '/' && !line.startsWith("/*", i)
          && startsValue(result.toString())) {
        open.append('/');
        result.append(' ');
        i++;
      } else {
        result.append(ch);
        i++;
      }
    }
    return result.toString();
  }

  /** Where {@code delimiter} closes a string in {@code line} from {@code from}, or -1. */
  private static int closing(String line, int from, String delimiter) {
    int end = line.indexOf(delimiter, from);
    // A slashy string's / can be escaped as \/.
    while (end > 0 && delimiter.equals("/") && line.charAt(end - 1) == '\\') {
      end = line.indexOf(delimiter, end + 1);
    }
    return end;
  }

  /** Whether a / after {@code before} starts a Groovy slashy string rather than dividing. */
  private static boolean startsValue(String before) {
    String text = before.stripTrailing();
    return text.isEmpty() || "=(,:[?!{~".indexOf(text.charAt(text.length() - 1)) >= 0
        || endsWithWord(text, "return");
  }

  private static boolean endsWithWord(String text, String word) {
    return text.endsWith(word) && (text.length() == word.length()
        || !Character.isLetterOrDigit(text.charAt(text.length() - word.length() - 1)));
  }

  /** The first name of the tool on a build script line, reading quoted text as described. */
  private static String toolName(String line, String comment, String tool) {
    StringBuilder unquoted = new StringBuilder();
    int i = 0;
    while (i < line.length()) {
      char ch = line.charAt(i);
      if (line.startsWith(comment, i)) {
        break;
      }
      if (ch == '"' || ch == '\'') {
        int end = line.indexOf(ch, i + 1);
        String quoted = end < 0 ? line.substring(i + 1) : line.substring(i + 1, end);
        String flushed = unquotedName(unquoted.toString(), tool, line.substring(i));
        if (flushed != null) {
          return flushed;
        }
        String before = unquoted.toString();
        unquoted.setLength(0);
        String coordinate = coordinate(quoted, tool, before);
        if (coordinate != null) {
          return coordinate;
        }
        if (end < 0) {
          return null;
        }
        i = end + 1;
        continue;
      }
      unquoted.append(ch);
      i++;
    }
    return unquotedName(unquoted.toString(), tool, "");
  }

  private static String unquotedName(String text, String tool, String rest) {
    Matcher token = NAME_TOKEN.matcher(text);
    while (token.find()) {
      String name = token.group();
      String after = text.substring(token.end()) + rest;
      String low = lower(name);
      boolean block = low.equals(tool) && after.stripLeading().startsWith("{");
      boolean configuration = low.startsWith(tool) && name.length() > tool.length()
          && Character.isUpperCase(name.charAt(tool.length()));
      boolean catalogEntry = low.startsWith(tool + "-") && after.stripLeading().startsWith("=");
      boolean accessor = low.startsWith("libs.")
          && List.of(low.split("\\.")).contains(tool);
      if (block || configuration || catalogEntry || accessor) {
        return name;
      }
    }
    return null;
  }

  /**
   * The tool's plugin id ({@code org.flywaydb.flyway}), or the group and artifact when quoted
   * text is {@code group:artifact[:version]} with a dotted group and an artifact named after the
   * tool, both in lower case as published. The version may be anything
   * ({@code $flywayVersion}, {@code 10.+}) and is left out. Null for anything else, such as a
   * URL, text with spaces or capitals. The text is shown only after a Gradle configuration or
   * plugin word ({@link #isConfiguration}) or a catalog's {@code module =}; anywhere else
   * ({@code x = '...'}, {@code "key" to "..."}) it may be any value, so just the tool is named
   * ({@code flyway coordinate}).
   */
  private static String coordinate(String quoted, String tool, String before) {
    String[] parts = quoted.split(":", 3);
    if (parts.length == 1) {
      return PLUGIN_IDS.contains(quoted) && quoted.contains(tool) ? quoted : null;
    }
    String group = parts[0];
    String artifact = parts[1];
    if (!group.contains(".") || !COORDINATE_PART.matcher(group).matches()
        || !COORDINATE_PART.matcher(artifact).matches()) {
      return null;
    }
    boolean named = artifact.startsWith(tool + "-") || artifact.endsWith("-" + tool)
        || artifact.contains("-" + tool + "-") || artifact.equals(tool);
    if (!named) {
      return null;
    }
    return isDependency(before) ? group + ":" + artifact : tool + " coordinate";
  }

  /**
   * Whether quoted text after {@code before} is a dependency or plugin
   * ({@code implementation '...'}, {@code classpath("...")}, a catalog's {@code module = "..."})
   * rather than a value, which may be anything.
   */
  private static boolean isDependency(String before) {
    String text = before.stripTrailing();
    if (text.endsWith("=")) {
      return endsWithWord(text.substring(0, text.length() - 1).stripTrailing(), "module");
    }
    if (text.endsWith("(")) {
      text = text.substring(0, text.length() - 1).stripTrailing();
    }
    Matcher word = LAST_WORD.matcher(text);
    return word.find() && isConfiguration(word.group(1));
  }

  /**
   * A Gradle configuration or plugin call: {@code implementation}, {@code classpath},
   * {@code testRuntimeOnly}, {@code liquibaseRuntime}, {@code platform}, {@code id}...
   */
  private static boolean isConfiguration(String word) {
    return DEPENDENCY_WORDS.contains(word) || word.endsWith("Implementation")
        || word.endsWith("Api") || word.endsWith("CompileOnly") || word.endsWith("RuntimeOnly")
        || word.endsWith("Runtime") || word.endsWith("AnnotationProcessor");
  }

  private static void scanProperties(String file, List<String> lines, String tool,
                                     List<Leftover> found) {
    boolean continued = false;
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i).strip();
      boolean continuation = continued;
      // A line ending in an odd number of backslashes goes on in the next one: part of a value.
      int backslashes = 0;
      while (backslashes < line.length()
          && line.charAt(line.length() - 1 - backslashes) == '\\') {
        backslashes++;
      }
      boolean comment = line.startsWith("#") || line.startsWith("!");
      continued = backslashes % 2 != 0 && (continuation || !comment);
      if (continuation || line.isEmpty() || comment) {
        continue;
      }
      int end = 0;
      while (end < line.length() && line.charAt(end) != '=' && line.charAt(end) != ':'
          && !Character.isWhitespace(line.charAt(end))) {
        end++;
      }
      String value = line.substring(end).replaceFirst("^\\s*[=:]?\\s*", "");
      addSetting(file, i + 1, line.substring(0, end), value, tool, found);
    }
  }

  private static void scanYaml(String file, List<String> lines, String tool,
                               List<Leftover> found) {
    Deque<Level> levels = new ArrayDeque<>();
    int blockIndent = -1;
    String pendingKey = null;
    int pendingLine = 0;
    // A list value: its key, line and items, reported once its last item is read.
    String listKey = null;
    int listLine = 0;
    List<String> listItems = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      String trimmed = line.strip();
      boolean item = trimmed.startsWith("-") && !line.startsWith("---");
      if (listKey != null && !item && !trimmed.isEmpty() && !trimmed.startsWith("#")) {
        addSetting(file, listLine, listKey, String.join(", ", listItems), tool, found);
        listKey = null;
      }
      if (line.startsWith("---")) {
        levels.clear();
        blockIndent = -1;
        pendingKey = null;
        continue;
      }
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      int indent = line.length() - line.stripLeading().length();
      if (blockIndent >= 0 && indent > blockIndent) {
        continue; // Inside a multi-line value (| or >).
      }
      blockIndent = -1;
      if (pendingKey != null && item) {
        listKey = pendingKey;
        listLine = pendingLine;
        listItems.clear();
      }
      if (listKey != null && item) {
        listItems.add(trimmed.substring(1).strip());
      }
      pendingKey = null;
      Matcher matcher = YAML_KEY.matcher(line);
      if (trimmed.startsWith("-") || !matcher.matches()) {
        continue;
      }
      while (!levels.isEmpty() && levels.peekLast().indent() >= indent) {
        levels.removeLast();
      }
      String key = matcher.group(2).replace("\"", "").replace("'", "");
      List<String> path = new ArrayList<>(levels.stream().map(Level::key).toList());
      path.add(key);
      String full = String.join(".", path);
      String value = matcher.group(3) == null ? "" : matcher.group(3).strip();
      if (value.isEmpty() || value.startsWith("#")) {
        levels.addLast(new Level(indent, key));
        pendingKey = full;
        pendingLine = i + 1;
      } else {
        if (value.startsWith("|") || value.startsWith(">")) {
          blockIndent = indent;
        }
        addSetting(file, i + 1, full, value, tool, found);
      }
    }
    if (listKey != null) {
      addSetting(file, listLine, listKey, String.join(", ", listItems), tool, found);
    }
  }

  private static void addSetting(String file, int line, String key, String value, String tool,
                                 List<Leftover> found) {
    String name = key.startsWith("%") && key.indexOf('.') > 0
        ? key.substring(key.indexOf('.') + 1) : key; // Quarkus profile: %prod.quarkus...
    // Jmix: main.liquibase.* for its main data store.
    for (String prefix : List.of("spring." + tool, "quarkus." + tool, "main." + tool, tool)) {
      boolean matches = name.regionMatches(true, 0, prefix, 0, prefix.length())
          && (name.length() == prefix.length() || name.charAt(prefix.length()) == '.');
      if (matches) {
        String rest = name.length() == prefix.length() ? ""
            : name.substring(prefix.length() + 1).replace("\"", "");
        found.add(new Leftover(file, line, key, action(prefix, rest, value, tool)));
        return;
      }
    }
  }

  /**
   * What replaces a setting of the old tool. Url, user, password, locations, schemas and
   * placeholders have a Migrax key; for a further datasource (Quarkus {@code
   * quarkus.flyway.<name>.*}, Micronaut {@code flyway.datasources.<name>.*}) it is the key of
   * {@code migrax.databases.<name>}. Where the old tool is turned off ({@code enabled: false},
   * Quarkus {@code migrate-at-start=false}), Migrax has to be turned off too, or it migrates
   * where the old tool didn't.
   */
  private static String action(String prefix, String rest, String value, String tool) {
    List<String> parts = new ArrayList<>(List.of(rest.split("\\.", -1)));
    String database = null;
    if (prefix.equals(tool) && parts.size() > 2 && lower(parts.get(0)).equals("datasources")) {
      database = parts.get(1);
      parts = parts.subList(2, parts.size());
    } else if (prefix.startsWith("quarkus.") && parts.size() > 1
        && !lower(parts.get(0)).equals("placeholders")) {
      database = parts.get(0);
      parts = parts.subList(1, parts.size());
    }
    if (database != null && lower(database).equals("default")) {
      database = null;
    }
    String base = database == null ? "migrax." : "migrax.databases." + database + ".";
    if (parts.size() == 2 && lower(parts.get(0)).equals("placeholders")) {
      return "use " + base + "placeholders." + parts.get(1) + " instead";
    }
    if (parts.size() != 1) {
      return "remove it";
    }
    String setting = lower(parts.get(0));
    boolean off = setting.isEmpty() // A flow value: spring.liquibase: {enabled: false}
        ? value.replace(" ", "").toLowerCase(Locale.ROOT).matches(".*[{,]enabled:false[,}].*")
        : (setting.equals("enabled") || setting.equals("migrate-at-start")) && isFalse(value);
    if (database == null && off) {
      return "set migrax.enabled to false instead";
    }
    String replacement = switch (lower(parts.get(0))) {
      case "url", "jdbc-url" -> "url";
      case "user", "username" -> "user";
      case "password" -> "password";
      case "locations" -> "locations";
      case "schemas", "default-schema", "default-schema-name" -> "schemas";
      default -> null;
    };
    if ("locations".equals(replacement) && value.contains("{vendor}")) {
      return "use " + base + "locations instead, one folder per database: Migrax doesn't "
          + "expand {vendor}";
    }
    return replacement == null ? "remove it" : "use " + base + replacement + " instead";
  }

  /** A setting's value is false, quoted or not, before any comment. */
  private static boolean isFalse(String value) {
    String bare = value.replaceFirst("\\s+#.*$", "").strip().replace("\"", "")
        .replace("'", "");
    return bare.equalsIgnoreCase("false");
  }

  private static String lower(String text) {
    return text.toLowerCase(Locale.ROOT);
  }
}
