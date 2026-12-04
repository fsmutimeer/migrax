package org.migrax.eclipselinkclash;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import java.util.List;

/**
 * hawkBit's RolloutTargetGroup: a read-only one-to-many whose join column, declared not null,
 * lies in the job table, where Job's own reference maps it as optional.
 */
@Entity
public class Device {
  @Id
  private Long id;

  @OneToMany
  @JoinColumn(name = "device", nullable = false, insertable = false, updatable = false)
  private List<Job> jobs;
}
