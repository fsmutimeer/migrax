package org.migrax.hibernate.shared;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** The PostgreSQL variant of the ticket table. */
@Entity(name = "PostgresTicket")
@Table(name = "tickets")
public class PostgresTicket {
  @Id
  private String id;

  @Column(columnDefinition = "text")
  private String body;
}
