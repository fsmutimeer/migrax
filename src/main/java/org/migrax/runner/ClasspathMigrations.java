package org.migrax.runner;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Loads migrations packaged with an application ({@code classpath:db/migration}), from
 * directories and jars, for running migrations at application startup.
 *
 * @since 0.1.0
 */
public final class ClasspathMigrations {
  private ClasspathMigrations() {}

  /**
   * SQL migrations of several classpath folders. A file name found in two of them is an error,
   * because both would be recorded under that name.
   *
   * @since 0.5.0
   */
  public static List<Migration> load(ClassLoader loader, List<String> locations)
      throws IOException {
    Map<String, String> folderOf = new LinkedHashMap<>();
    List<Migration> migrations = new ArrayList<>();
    for (String location : new java.util.LinkedHashSet<>(locations.stream()
        .map(String::trim).filter(location -> !location.isEmpty()).toList())) {
      for (Migration migration : load(loader, location)) {
        String other = folderOf.putIfAbsent(migration.version(), location);
        if (other != null) {
          throw new IllegalStateException("Two migration locations contain "
              + migration.version() + ": " + other + " and " + location
              + ". Migration file names must be unique across all locations.");
        }
        migrations.add(migration);
      }
    }
    return migrations;
  }

  /**
   * SQL migrations of the locations as the application names them: classpath folders
   * ({@code db/migration}, {@code classpath:db/migration}) and folders on disk
   * ({@code filesystem:<path>}). The Java API and the drift check at startup read them so.
   *
   * @since 0.20.1
   */
  public static List<Migration> loadLocations(ClassLoader loader, List<String> locations)
      throws Exception {
    List<String> classpath = new ArrayList<>();
    List<java.nio.file.Path> folders = new ArrayList<>();
    for (String location : locations) {
      if (location.startsWith("filesystem:")) {
        folders.add(java.nio.file.Path.of(location.substring("filesystem:".length())));
      } else {
        classpath.add(location);
      }
    }
    List<Migration> found = new ArrayList<>(load(loader, classpath));
    found.addAll(Migration.load(MigrationLoader.sqlFiles(folders)));
    return found;
  }

  /** SQL migrations in a classpath folder such as {@code db/migration}; sub-folders skipped. */
  public static List<Migration> load(ClassLoader loader, String location) throws IOException {
    String folder = location.replace("classpath:", "").replaceAll("^/+", "")
        .replaceAll("/+$", "");
    Map<String, Migration> migrations = new LinkedHashMap<>();
    MigrationIndex index = MigrationIndex.read(loader);
    if (index != null && index.covers(folder)) {
      // Written at build time, for classpaths that can't be listed (native executables).
      for (String path : index.sqlIn(folder)) {
        try (InputStream in = loader.getResourceAsStream(path)) {
          if (in == null) {
            throw new IOException("Migration " + path + " is in " + MigrationIndex.RESOURCE
                + " but not on the classpath.");
          }
          String name = path.substring(path.lastIndexOf('/') + 1);
          migrations.putIfAbsent(name, Migration.ofSql(name,
              new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
      }
      return new ArrayList<>(migrations.values());
    }
    if (index != null && !loader.getResources(folder).hasMoreElements()) {
      org.migrax.util.Log.warn("Migration folder " + folder + " was not listed when the "
          + "application was built (" + MigrationIndex.RESOURCE + " lists " + index.folders()
          + "), and it can't be read now. Set migrax.locations before the build.");
    }
    Enumeration<URL> urls = loader.getResources(folder);
    while (urls.hasMoreElements()) {
      URL url = urls.nextElement();
      if ("file".equals(url.getProtocol())) {
        try {
          Path directory = Paths.get(url.toURI());
          try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(Files::isRegularFile)
                .filter(f -> f.getFileName().toString().endsWith(".sql")).toList()) {
              String name = file.getFileName().toString();
              migrations.putIfAbsent(name, Migration.ofSql(name,
                  Files.readString(file, StandardCharsets.UTF_8)));
            }
          }
        } catch (URISyntaxException e) {
          throw new IOException("Invalid migration folder URL " + url, e);
        }
      } else if (!(url.openConnection() instanceof JarURLConnection)) {
        // An application server's virtual file system (WildFly's vfs:).
        for (org.migrax.util.VirtualFolder.Entry entry : org.migrax.util.VirtualFolder.list(url)) {
          String name = entry.path();
          if (name.endsWith(".sql") && name.indexOf('/') < 0) {
            try (InputStream in = entry.opener().open()) {
              migrations.putIfAbsent(name, Migration.ofSql(name,
                  new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            }
          }
        }
      } else if (url.openConnection() instanceof JarURLConnection connection) {
        connection.setUseCaches(false);
        try (JarFile jar = connection.getJarFile()) {
          String prefix = connection.getEntryName() == null ? folder + "/"
              : connection.getEntryName().replaceAll("/?$", "/");
          Enumeration<JarEntry> entries = jar.entries();
          while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String path = entry.getName();
            if (!entry.isDirectory() && path.startsWith(prefix) && path.endsWith(".sql")
                && path.indexOf('/', prefix.length()) < 0) {
              String name = path.substring(prefix.length());
              try (InputStream in = jar.getInputStream(entry)) {
                migrations.putIfAbsent(name, Migration.ofSql(name,
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)));
              }
            }
          }
        }
      }
    }
    return new ArrayList<>(migrations.values());
  }
}
