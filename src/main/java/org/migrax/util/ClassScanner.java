package org.migrax.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Finds classes in a package (including sub-packages) on a class loader, from directories and
 * jars, without initializing them.
 *
 * @since 0.1.0
 */
public final class ClassScanner {
  /**
   * Text in a class file that may make it something {@link #scanMapped} looks for: the
   * annotations its callers' filters accept (JpaExtractor.scanEntities and scanAnnotated,
   * ModelExtractor's Spring Data JDBC aggregates), matched by simple name as those filters do.
   * A new filter needs its marker here, or classes it accepts that fail to load are skipped.
   * The converter marker is the JPA {@code @Converter} only: Jmix's JmixOraclePlatform names
   * EclipseLink's own {@code .../converters/Converter} interface and stopped a scan of io.jmix.
   */
  private static final List<String> MARKERS = List.of("/Entity;", "/Embeddable;",
      "/MappedSuperclass;", "persistence/Converter;", "/MappedEntity;",
      "Lorg/springframework/data/relational/core/mapping/Table;",
      "org/springframework/data/repository/");

  private ClassScanner() {}

  /**
   * Returns the classes under {@code basePackage} that match {@code filter}, sorted by name.
   * {@code basePackage} may list several packages separated by commas; a package after
   * {@code !} is left out with its sub-packages ({@code com.shop,!com.shop.billing}), and a
   * class after {@code !} is left out itself ({@code com.shop,!com.shop.LegacyOrder}).
   *
   * @throws IllegalStateException if a class cannot be loaded, naming the class and its source,
   *     so a missing dependency never silently drops a class
   */
  public static List<Class<?>> scan(ClassLoader loader, String basePackage,
                                    Predicate<Class<?>> filter) throws Exception {
    return scan(loader, basePackage, filter, false);
  }

  /**
   * Like {@link #scan}, for entities and other mapped classes: a class that can't be loaded and
   * whose class file has no mapping annotation (a helper for an optional library that isn't on
   * the classpath) is skipped. One with a mapping annotation still fails the scan.
   *
   * @since 0.20.0
   */
  public static List<Class<?>> scanMapped(ClassLoader loader, String basePackage,
                                          Predicate<Class<?>> filter) throws Exception {
    return scan(loader, basePackage, filter, true);
  }

  private static List<Class<?>> scan(ClassLoader loader, String basePackage,
                                     Predicate<Class<?>> filter, boolean skipUnmapped)
      throws Exception {
    List<String> included = new ArrayList<>();
    List<String> excluded = new ArrayList<>();
    for (String part : basePackage.split(",")) {
      String name = part.trim();
      if (name.startsWith("!")) {
        excluded.add(name.substring(1).trim());
      } else if (!name.isEmpty()) {
        included.add(name);
      }
    }
    // A package with everything in it, or one class.
    Predicate<Class<?>> kept = candidate -> excluded.stream().noneMatch(left ->
        candidate.getName().equals(left) || candidate.getName().startsWith(left + "."))
        && filter.test(candidate);
    Set<Class<?>> found = new LinkedHashSet<>();
    for (String name : included) {
      scan(loader, name, kept, found, skipUnmapped);
    }
    List<Class<?>> sorted = new ArrayList<>(found);
    sorted.sort(Comparator.comparing(Class::getName));
    return sorted;
  }

  private static void scan(ClassLoader loader, String basePackage, Predicate<Class<?>> filter,
                           Set<Class<?>> found, boolean skipUnmapped) throws Exception {
    String path = basePackage.replace('.', '/');
    Enumeration<URL> urls = loader.getResources(path);
    while (urls.hasMoreElements()) {
      URL url = urls.nextElement();
      if ("file".equals(url.getProtocol())) {
        scanDirectory(basePackage, Paths.get(url.toURI()), loader, filter, found,
            skipUnmapped);
      } else if (url.openConnection() instanceof JarURLConnection) {
        // jar: and the jar-like URLs of application servers (Open Liberty's wsjar:).
        scanJar(url, path, loader, filter, found, skipUnmapped);
      } else {
        // An application server's virtual file system (WildFly's vfs:).
        for (VirtualFolder.Entry entry : VirtualFolder.list(url)) {
          if (entry.path().endsWith(".class")) {
            String relative = entry.path().substring(0, entry.path().length() - 6);
            add(basePackage + "." + relative.replace('/', '.'), url + "/" + entry.path(),
                loader, filter, found, skipUnmapped);
          }
        }
      }
    }
  }

  private static void scanDirectory(String pkg, Path root, ClassLoader loader,
                                    Predicate<Class<?>> filter, Set<Class<?>> found,
                                    boolean skipUnmapped) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      for (Path classFile : paths.filter(p -> p.toString().endsWith(".class")).toList()) {
        String relative = root.relativize(classFile).toString().replace(File.separatorChar, '.');
        String className = pkg + "." + relative.substring(0, relative.length() - 6);
        add(className, classFile.toString(), loader, filter, found, skipUnmapped);
      }
    }
  }

  private static void scanJar(URL url, String path, ClassLoader loader,
                              Predicate<Class<?>> filter, Set<Class<?>> found,
                              boolean skipUnmapped) throws Exception {
    JarURLConnection connection = (JarURLConnection) url.openConnection();
    connection.setUseCaches(false);
    // The folder inside the jar: the package path, or deeper for a jar nested in a deployment.
    String prefix = connection.getEntryName() == null ? path + "/"
        : connection.getEntryName().replaceAll("/?$", "/");
    String root = prefix.substring(0, prefix.length() - path.length() - 1);
    String jarUrl = url.toString();
    jarUrl = jarUrl.contains("!/") ? jarUrl.substring(0, jarUrl.lastIndexOf("!/")) : jarUrl;
    try (var jar = connection.getJarFile()) {
      var entries = jar.entries();
      while (entries.hasMoreElements()) {
        var entry = entries.nextElement();
        if (!entry.isDirectory() && entry.getName().startsWith(prefix)
            && entry.getName().endsWith(".class")) {
          String className = entry.getName().substring(root.length()).replace('/', '.');
          className = className.substring(0, className.length() - 6);
          add(className, jarUrl + "!/" + entry.getName(), loader, filter, found,
              skipUnmapped);
        }
      }
    }
  }

  private static void add(String className, String source, ClassLoader loader,
                          Predicate<Class<?>> filter, Set<Class<?>> found,
                          boolean skipUnmapped) {
    if (className.endsWith("package-info") || className.endsWith("module-info")) {
      return;
    }
    try {
      Class<?> candidate = Class.forName(className, false, loader);
      if (filter.test(candidate)) {
        found.add(candidate);
      }
    } catch (UnsupportedClassVersionError failure) {
      throw new IllegalStateException("Could not load class '" + className + "' while scanning "
          + source + ": the project needs a newer Java" + newerJava(failure.getMessage())
          + " than the one running Migrax (Java " + Runtime.version().feature()
          + "). Run Migrax with that Java, for example by pointing JAVA_HOME at it.", failure);
    } catch (ClassNotFoundException | LinkageError failure) {
      if (skipUnmapped && !mayBeMapped(loader, className)) {
        Log.debug("Skipped class '{}' while scanning {}: it can't be loaded ({}) and has no "
            + "mapping annotation.", className, source, failure.toString());
        return;
      }
      throw new IllegalStateException(
          "Could not load class '" + className + "' while scanning " + source + ".", failure);
    }
  }

  /**
   * Whether a class that can't be loaded may be an entity or another mapped class: its class
   * file names a mapping annotation, or can't be read.
   */
  static boolean mayBeMapped(ClassLoader loader, String className) {
    try (InputStream in = loader.getResourceAsStream(className.replace('.', '/') + ".class")) {
      if (in == null) {
        return true;
      }
      String text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
      return MARKERS.stream().anyMatch(text::contains);
    } catch (IOException e) {
      return true;
    }
  }

  /** " (Java 25)" from the JVM's "class file version 69.0" message, else "". */
  static String newerJava(String message) {
    java.util.regex.Matcher version = java.util.regex.Pattern
        .compile("class file version (\\d+)").matcher(String.valueOf(message));
    return version.find() ? " (Java " + (Integer.parseInt(version.group(1)) - 44) + ")" : "";
  }
}
