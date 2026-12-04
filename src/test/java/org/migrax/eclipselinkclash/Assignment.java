package org.migrax.eclipselinkclash;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;

/** A required column with the name of Job's optional one, in another table. */
@Entity
public class Assignment {
  @Id
  private Long id;

  @ManyToOne
  @JoinColumn(name = "device", nullable = false, updatable = false)
  private Device device;
}
