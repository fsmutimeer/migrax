package org.migrax.ops;

/**
 * Drops an index.
 *
 * @param constraint whether the index belongs to a unique constraint, which is dropped instead
 *     (since 0.20.0)
 */
public record DropIndex(String table, String name, boolean constraint) implements Operation {
  public DropIndex(String table, String name) {
    this(table, name, false);
  }

  public String kind() {
    return "drop_index";
  }
}
