package org.migrax.diff;

import org.migrax.model.SchemaModel;
import org.migrax.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The entity-model snapshot in {@code .migrax/snapshot.json}, plus the model after each
 * generated migration in {@code .migrax/history/<migration>.json}.
 *
 * @since 0.1.0
 */
public final class SnapshotStore {
  private SnapshotStore() {}

  public static Path projectSnapshot(Path root) {
    return root.resolve(".migrax/snapshot.json");
  }

  /** Model recorded after a generated migration, e.g. for squashing. */
  public static Path historySnapshot(Path root, String migrationName) {
    return historySnapshotIn(root.resolve(".migrax"), migrationName);
  }

  /**
   * Model recorded after a generated migration, in a state folder: {@code .migrax}, or
   * {@code .migrax/<name>} for a further database.
   *
   * @since 0.15.0
   */
  public static Path historySnapshotIn(Path state, String migrationName) {
    String name = migrationName.endsWith(".sql")
        ? migrationName.substring(0, migrationName.length() - 4) : migrationName;
    return state.resolve("history").resolve(name + ".json");
  }

  public static void save(Path path, SchemaModel model) throws Exception {
    save(path, model, null, null, null);
  }

  public static void save(Path path, SchemaModel model, String dialect) throws Exception {
    save(path, model, dialect, null, null);
  }

  /** Saves the snapshot with the dialect and naming strategy it was generated with. */
  public static void save(Path path, SchemaModel model, String dialect, String naming)
      throws Exception {
    save(path, model, dialect, naming, null);
  }

  /**
   * Saves the snapshot with the dialect, naming strategy and database server version it was
   * generated with.
   *
   * @since 0.9.0
   */
  public static void save(Path path, SchemaModel model, String dialect, String naming,
                          String server) throws Exception {
    // The differences recorded when Migrax adopted the database stay known.
    Json.write(path, model, dialect, naming, server, knownDifferences(path));
  }

  /**
   * Saves the snapshot of a database Migrax adopts, with the differences between it and the
   * entities that the database already had, so drift checks don't report them.
   *
   * @param known each difference as its kind, object and detail
   * @since 0.20.0
   */
  public static void save(Path path, SchemaModel model, String dialect, String naming,
                          String server, List<List<String>> known) throws Exception {
    Json.write(path, model, dialect, naming, server, known);
  }

  /**
   * The differences recorded in a snapshot file when its database was adopted; empty when the
   * file is missing, has none or can't be read.
   *
   * @since 0.20.0
   */
  public static List<List<String>> knownDifferences(Path path) {
    try {
      return Files.isRegularFile(path) ? Json.knownDifferences(Files.readString(path)) : List.of();
    } catch (Exception e) {
      return List.of(); // merge conflicts or a broken file: reported where it is loaded
    }
  }

  /**
   * The snapshots a build packages into the application, so it can check for drift when it
   * starts: {@code .migrax/snapshot.json} as {@code META-INF/migrax/snapshot.json}, and each
   * further database's {@code .migrax/<name>/snapshot.json} as
   * {@code META-INF/migrax/<name>/snapshot.json}. Empty when the project has none.
   *
   * @return the files by their path inside the application
   * @since 0.16.0
   */
  public static java.util.Map<String, Path> packaged(Path root) throws java.io.IOException {
    java.util.Map<String, Path> files = new java.util.TreeMap<>();
    Path state = root.resolve(".migrax");
    if (Files.isRegularFile(state.resolve("snapshot.json"))) {
      files.put("META-INF/migrax/snapshot.json", state.resolve("snapshot.json"));
    }
    if (Files.isDirectory(state)) {
      try (var children = Files.list(state)) {
        for (Path child : children.filter(Files::isDirectory).toList()) {
          String name = String.valueOf(child.getFileName());
          Path snapshot = child.resolve("snapshot.json");
          if (Files.isRegularFile(snapshot) && isDatabaseName(name)) {
            files.put("META-INF/migrax/" + name + "/snapshot.json", snapshot);
          }
        }
      }
    }
    return files;
  }

  private static boolean isDatabaseName(String name) {
    try {
      org.migrax.runner.Databases.checkName(name);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  public static SchemaModel load(Path path) throws Exception {
    String content = Files.readString(path);
    if (content.contains("<<<<<<<") || content.contains(">>>>>>>")) {
      throw new IllegalStateException("Snapshot file '" + path + "' has git merge conflicts. "
          + "Run 'migrax merge' to rebuild it.");
    }
    try {
      return Json.parse(content);
    } catch (Exception e) {
      throw new IllegalStateException(
          "Corrupt snapshot file '" + path + "': " + e.getMessage()
              + ". Restore the file from version control or re-generate.", e);
    }
  }

  /**
   * Naming strategy id recorded in the snapshot, or null. Keeps names stable when detection
   * would change, e.g. after the database URL moves from application config to env vars.
   */
  public static String naming(Path path) {
    try {
      return Files.exists(path) ? Json.rootString(Files.readString(path), "naming") : null;
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * Database server version recorded in the snapshot ({@code major.minor}), or null.
   *
   * @since 0.9.0
   */
  public static String server(Path path) {
    try {
      return Files.exists(path) ? Json.rootString(Files.readString(path), "server") : null;
    } catch (Exception e) {
      return null;
    }
  }

  /** Dialect recorded in the snapshot, or null. */
  public static String dialect(Path path) {
    try {
      return Files.exists(path) ? Json.dialect(Files.readString(path)) : null;
    } catch (Exception e) {
      return null;
    }
  }
}
