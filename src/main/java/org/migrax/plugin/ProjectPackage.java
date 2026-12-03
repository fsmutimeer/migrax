package org.migrax.plugin;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds a project's entity package.
 *
 * @since 0.10.0
 */
public final class ProjectPackage {
  private ProjectPackage() {}

  /**
   * The package that holds the entities: {@code -Dmigrax.package}, {@code MIGRAX_PACKAGE},
   * {@code migrax.package} in the application config, then the Maven groupId or Gradle group
   * when the {@code @Entity} classes in the sources are in it, otherwise their common package.
   *
   * @param root the project folder (with pom.xml or build.gradle)
   * @return the package, or null when nothing names one
   */
  public static String entityPackage(Path root) throws Exception {
    String configured = firstNonBlank(
        System.getProperty("migrax.package"), System.getenv("MIGRAX_PACKAGE"));
    if (configured != null) {
      return configured;
    }
    try {
      configured = ProjectDatabaseConfig.settings(
          root.resolve("src/main/resources")).get("migrax.package");
    } catch (IOException ignored) {
      configured = null;
    }
    if (configured != null && !configured.isBlank()) {
      return configured.trim();
    }
    String group = buildGroup(root);
    List<String> found = sourceEntityPackages(root);
    if (found.isEmpty() || group != null && found.stream().allMatch(name -> within(name, group))) {
      return group;
    }
    // The group is no package of the entities (Shopizer: com.shopizer, entities in
    // com.salesmanager.core.model; OpenMRS's api module: org.openmrs.api, entities in
    // org.openmrs), or the build has none (Gradle without group): the entities' own package.
    String common = commonPackage(found);
    // At least two parts: "com" alone would read every com.* class of every dependency.
    if (common == null || !common.contains(".")) {
      return group;
    }
    org.migrax.util.Log.infoOnce("entity package " + root, "Entity package: {}, where the "
        + "entities are{}. Set migrax.package to choose another.", common,
        group == null ? "" : " (the build's group is " + group + ")");
    return common;
  }

  /** The Maven groupId or the Gradle group, or null. */
  private static String buildGroup(Path root) throws Exception {
    Path pom = root.resolve("pom.xml");
    if (Files.isRegularFile(pom)) {
      return mavenGroupId(pom);
    }
    for (String file : List.of("build.gradle.kts", "build.gradle")) {
      Path build = root.resolve(file);
      if (Files.isRegularFile(build)) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
            .compile("(?m)^\\s*group\\s*=\\s*[\"']([^\"']+)[\"']")
            .matcher(Files.readString(build));
        if (matcher.find()) {
          return matcher.group(1);
        }
      }
    }
    return null;
  }

  private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)");
  private static final Pattern ENTITY =
      Pattern.compile("@(?:(?:javax|jakarta)\\.persistence\\.)?Entity\\b");
  private static final Pattern PERSISTENCE = Pattern.compile("(?:javax|jakarta)\\.persistence\\.");

  /**
   * The packages of the JPA entities in the project's own sources (src/main/java and
   * src/main/kotlin), sorted. Read from the sources, so it works before the first compile.
   */
  static List<String> sourceEntityPackages(Path root) throws IOException {
    java.util.Set<String> packages = new java.util.TreeSet<>();
    for (String folder : List.of("src/main/java", "src/main/kotlin")) {
      Path sources = root.resolve(folder);
      if (!Files.isDirectory(sources)) {
        continue;
      }
      List<Path> files;
      try (var walk = Files.walk(sources)) {
        files = walk.filter(file -> file.toString().endsWith(".java")
            || file.toString().endsWith(".kt")).toList();
      }
      for (Path file : files) {
        String text;
        try {
          text = Files.readString(file);
        } catch (IOException | java.io.UncheckedIOException e) {
          continue; // Not UTF-8: not worth failing the guess for.
        }
        Matcher name = PACKAGE.matcher(text);
        if (ENTITY.matcher(text).find() && PERSISTENCE.matcher(text).find() && name.find()) {
          packages.add(name.group(1));
        }
      }
    }
    return List.copyOf(packages);
  }

  private static boolean within(String name, String parent) {
    return name.equals(parent) || name.startsWith(parent + ".");
  }

  /** The longest package that holds all of them; null when they share none. */
  static String commonPackage(List<String> packages) {
    String[] common = packages.get(0).split("\\.");
    int length = common.length;
    for (String name : packages) {
      String[] parts = name.split("\\.");
      int same = 0;
      while (same < Math.min(length, parts.length) && parts[same].equals(common[same])) {
        same++;
      }
      length = same;
    }
    return length == 0 ? null : String.join(".", java.util.Arrays.copyOf(common, length));
  }

  private static String mavenGroupId(Path pom) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    Element project = factory.newDocumentBuilder().parse(pom.toFile()).getDocumentElement();
    String groupId = directChildText(project, "groupId");
    if (groupId == null) {
      Element parent = directChild(project, "parent");
      groupId = parent == null ? null : directChildText(parent, "groupId");
    }
    return groupId;
  }

  private static Element directChild(Element parent, String name) {
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      Node child = children.item(i);
      if (child instanceof Element element && name.equals(localName(element))) {
        return element;
      }
    }
    return null;
  }

  private static String directChildText(Element parent, String name) {
    Element child = directChild(parent, name);
    return child == null || child.getTextContent().isBlank() ? null : child.getTextContent().trim();
  }

  private static String localName(Element element) {
    String localName = element.getLocalName();
    if (localName != null) {
      return localName;
    }
    String tagName = element.getTagName();
    int separator = tagName.indexOf(':');
    return separator < 0 ? tagName : tagName.substring(separator + 1);
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return null;
  }
}
