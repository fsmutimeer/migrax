package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;
import jakarta.persistence.ManyToOne;

/** An entity whose parent is a mapped superclass: it owns its table. */
@Entity
public class Visit extends BaseObject {
  private String place;
  @ManyToOne
  private FirstVisit first;
}
