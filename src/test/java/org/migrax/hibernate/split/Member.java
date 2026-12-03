package org.migrax.hibernate.split;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** OpenMRS's User and LoginCredential: two entities that split one table's columns. */
@Entity
@Table(name = "members")
public class Member {
  @Id
  private Long id;

  private String name;
}
