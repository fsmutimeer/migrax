package org.migrax.openjpa.fixtures;

import jakarta.persistence.Entity;

@Entity
public class ImportJob extends Job {
  public String source;
}
