package org.migrax.mappedfixtures;

import jakarta.persistence.MappedSuperclass;

/** A mapped superclass between two entities of a JOINED hierarchy. */
@MappedSuperclass
public abstract class Motorized extends Vehicle {
  private int power;
}
