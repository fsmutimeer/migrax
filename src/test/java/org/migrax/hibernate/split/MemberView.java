package org.migrax.hibernate.split;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.annotations.Subselect;

/** A read-only view entity: it has no table, so it never counts as sharing one. */
@Entity
@Subselect("select id, name from members")
public class MemberView {
  @Id
  private Long id;

  @Column(length = 10)
  private String name;
}
