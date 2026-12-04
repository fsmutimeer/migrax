package org.migrax.eclipselinkclash;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;

/** Columns an entity inherits, one of them overridden there. */
@MappedSuperclass
public abstract class Base {
  @Column(length = 20)
  private String code;

  @Column(nullable = false)
  private String label;
}
