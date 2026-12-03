package org.migrax.hibernate.hbm;

/** Mapped in Ledger.hbm.xml only, as most OpenMRS entities are. */
public class Ledger {
  private Long id;
  private String title;

  public Long getId() {
    return id;
  }

  public void setId(Long id) {
    this.id = id;
  }

  public String getTitle() {
    return title;
  }

  public void setTitle(String title) {
    this.title = title;
  }
}
