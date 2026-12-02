package org.migrax.hibernate.validated;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

/** Bean Validation constraints that Hibernate turns into NOT NULL columns. */
@Entity
@Table(name = "account")
public class Account {
  @Id
  private Long id;

  @NotBlank
  private String name;

  @NotNull
  private String owner;

  @NotEmpty
  private String tags;

  private String note;

  /** tinyint in H2's dialect, smallint in PostgreSQL's. */
  private Byte level;
}
