package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;

/** Shape's table-per-class child: its own table, its own key name. */
@Entity
public class Circle extends Shape {
  private int radius;
}
