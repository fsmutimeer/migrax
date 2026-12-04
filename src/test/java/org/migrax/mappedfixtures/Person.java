package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;

/** In Party's table: no second key for Activity's relationship. */
@Entity
public class Person extends Party {
  private String name;
}
