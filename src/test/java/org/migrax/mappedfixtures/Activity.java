package org.migrax.mappedfixtures;

import jakarta.persistence.ManyToOne;
import jakarta.persistence.MappedSuperclass;

/** Like Jmix CRM's UserActivity: a relationship every entity below it has. */
@MappedSuperclass
public abstract class Activity extends BaseObject {
  @ManyToOne
  private Vehicle vehicle;
}
