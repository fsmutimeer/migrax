package org.migrax.eclipselinkclash;

import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** The override decides code, not Base's unnamed @Column. */
@Entity
@AttributeOverride(name = "code", column = @Column(name = "code", nullable = false))
public class Coded extends Base {
  @Id
  private Long id;
}
