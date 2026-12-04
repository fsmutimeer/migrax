package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;

/** Shape's other table-per-class child. */
@Entity
public class Square extends Shape {
  private int side;
}
