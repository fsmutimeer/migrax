package org.migrax.mappedfixtures;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.annotations.Subselect;

/** Read from a query, like SORMAS's FirstVaccinationDate: no table. */
@Entity
@Subselect("SELECT MIN(id) AS id FROM visit")
public class FirstVisit {
  @Id
  private Long id;
}
