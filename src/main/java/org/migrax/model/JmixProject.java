package org.migrax.model;

import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.migrax.util.Log;
import org.w3c.dom.NodeList;

/**
 * A Jmix application: Jmix's own converters, such as io.jmix.core.entity.FileRefConverter (a
 * FileRef stored as text), live in Jmix's jars, outside the application's package. Jmix's build
 * lists them in the persistence unit it writes to {@code <application package>/persistence.xml}.
 * Jmix's add-on tables are left to Jmix, which creates them with its own changelogs.
 */
final class JmixProject {
  /** A class every Jmix application has. */
  private static final String MARKER = "io.jmix.core.annotation.JmixModule";

  private JmixProject() {}

  static boolean present(ClassLoader loader) {
    try {
      Class.forName(MARKER, false, loader);
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /**
   * Jmix's converters: those the persistence unit lists, or without one (the project not built
   * yet) those under io.jmix.
   */
  static List<Class<?>> converters(ClassLoader loader, String basePackage) throws Exception {
    URL unit = unit(loader, basePackage);
    if (unit == null) {
      Log.debug("No Jmix persistence unit found under {}: scanning io.jmix", basePackage);
      return JpaExtractor.scanAnnotated(loader, "io.jmix", "Converter");
    }
    Log.debug("Jmix persistence unit: {}", unit);
    List<Class<?>> found = new ArrayList<>();
    try (InputStream in = unit.openStream()) {
      for (String name : classNames(in)) {
        try {
          Class<?> type = Class.forName(name, false, loader);
          if (Arrays.stream(type.getAnnotations())
              .anyMatch(a -> a.annotationType().getSimpleName().equals("Converter"))) {
            found.add(type);
          }
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
          Log.warn("Jmix lists {} in {}, but it can't be loaded: {}", name, unit, e.toString());
        }
      }
    }
    return found;
  }

  /**
   * The persistence unit Jmix's build wrote for the application: persistence.xml in the base
   * package or the nearest package above it, with Jmix's provider.
   */
  private static URL unit(ClassLoader loader, String basePackage) throws Exception {
    if (basePackage == null) {
      return null;
    }
    for (String pkg : basePackage.split(",")) {
      String path = pkg.trim().replace('.', '/');
      while (!path.isEmpty()) {
        URL url = loader.getResource(path + "/persistence.xml");
        if (url != null) {
          try (InputStream in = url.openStream()) {
            if (jmixUnit(in)) {
              return url;
            }
          } catch (Exception e) {
            // Another application's persistence.xml, or one that doesn't parse: not Jmix's.
            Log.debug("Skipping {}: {}", url, e.toString());
          }
        }
        int dot = path.lastIndexOf('/');
        path = dot < 0 ? "" : path.substring(0, dot);
      }
    }
    return null;
  }

  private static boolean jmixUnit(InputStream in) throws Exception {
    NodeList providers = HibernateMappingFiles.parser().parse(in)
        .getElementsByTagName("provider");
    for (int i = 0; i < providers.getLength(); i++) {
      if (providers.item(i).getTextContent().trim().startsWith("io.jmix.")) {
        return true;
      }
    }
    return false;
  }

  /** The class names a persistence.xml lists, in order. */
  private static Set<String> classNames(InputStream in) throws Exception {
    NodeList classes = HibernateMappingFiles.parser().parse(in)
        .getElementsByTagName("class");
    Set<String> names = new LinkedHashSet<>();
    for (int i = 0; i < classes.getLength(); i++) {
      String name = classes.item(i).getTextContent().trim();
      if (!name.isEmpty()) {
        names.add(name);
      }
    }
    return names;
  }
}
