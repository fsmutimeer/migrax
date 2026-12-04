package org.migrax.eclipselinkclash;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;

/** hawkBit's sp_action.rollout_group: an optional reference the application writes. */
@Entity
public class Job {
  @Id
  private Long id;

  @ManyToOne
  @JoinColumn(name = "device", updatable = false)
  private Device device;

  // Fineract's m_template.text: EclipseLink keeps the definition apart from the type name.
  @Column(name = "body", columnDefinition = "text", nullable = false)
  private String body;

  // Fineract's PostDatedChecks.status: a default written where the type goes.
  @Column(name = "status", columnDefinition = "0")
  private Integer status;
}
