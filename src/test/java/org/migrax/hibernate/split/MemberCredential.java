package org.migrax.hibernate.split;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** The password columns of the members table. */
@Entity
@Table(name = "members")
public class MemberCredential {
  @Id
  private Long id;

  private String password;
}
