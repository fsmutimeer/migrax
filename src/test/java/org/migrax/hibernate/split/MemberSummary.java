package org.migrax.hibernate.split;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.annotations.Subselect;

/** A second view entity with the same column defined differently. */
@Entity
@Subselect("select id, name from members")
public class MemberSummary {
  @Id
  private Long id;

  @Column(length = 40, nullable = false)
  private String name;
}
