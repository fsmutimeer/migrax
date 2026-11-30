package org.migrax.openjpa.fixtures;

import jakarta.persistence.Entity;

@Entity
public class ExportJob extends Job {
  public String target;
}
