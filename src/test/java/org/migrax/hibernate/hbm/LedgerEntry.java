package org.migrax.hibernate.hbm;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/** An annotated entity that refers to an entity mapped in an hbm.xml file. */
@Entity
@Table(name = "ledger_entry")
public class LedgerEntry {
  @Id
  private Long id;

  @ManyToOne
  @JoinColumn(name = "ledger_id")
  private Ledger ledger;
}
