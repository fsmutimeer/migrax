package org.migrax.mappedfixtures;

import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;

/** Like SORMAS's AbstractDomainObject: every entity extends it. */
@MappedSuperclass
public abstract class BaseObject {
  @Id
  private Long id;
  private String uuid;
}
