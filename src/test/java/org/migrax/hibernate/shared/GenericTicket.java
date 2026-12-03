package org.migrax.hibernate.shared;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Apereo CAS's pattern: one ticket entity per database, all on the same table. */
@Entity(name = "GenericTicket")
@Table(name = "tickets")
public class GenericTicket {
  @Id
  private String id;

  @Column(nullable = false, length = 32000)
  private String body;
}
