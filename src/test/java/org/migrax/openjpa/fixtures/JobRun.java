package org.migrax.openjpa.fixtures;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;

/** A run of any kind of job. */
@Entity
public class JobRun {
  @Id
  public String id;
  @ManyToOne
  public Job job;
}
