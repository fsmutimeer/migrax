package org.migrax.model.interfacefixtures;

import org.migrax.model.fixtures.Entity;
import org.migrax.model.fixtures.Id;
import org.migrax.model.fixtures.Table;

@Entity
@Table(name = "label")
public class TagEntity implements Tag {
  @Id
  private Long id;
}
