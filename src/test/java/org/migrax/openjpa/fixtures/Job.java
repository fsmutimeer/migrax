package org.migrax.openjpa.fixtures;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.OneToMany;

import java.util.List;

/**
 * A TABLE_PER_CLASS hierarchy: each kind of job has a table of its own. The runs, inherited by
 * every subclass, give OpenJPA's mapping a foreign key from jobrun to each of those tables.
 */
@Entity
@Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
public class Job {
  @Id
  public String id;
  public String name;
  @OneToMany(mappedBy = "job")
  public List<JobRun> runs;
}
