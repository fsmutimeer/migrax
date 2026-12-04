package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;

/** Joins Vehicle, its nearest entity parent, past the mapped superclass. */
@Entity
public class Car extends Motorized {
  private int seats;
}
