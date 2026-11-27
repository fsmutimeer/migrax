package org.migrax.model.interfacefixtures;

import java.util.Set;
import org.migrax.model.fixtures.Entity;
import org.migrax.model.fixtures.Id;
import org.migrax.model.fixtures.JoinColumn;
import org.migrax.model.fixtures.JoinTable;
import org.migrax.model.fixtures.ManyToMany;
import org.migrax.model.fixtures.Table;

/** A collection typed by an interface, with the entity named in targetEntity. */
@Entity
@Table(name = "device")
public class Device {
  @Id
  private Long id;

  @ManyToMany(targetEntity = TagEntity.class)
  @JoinTable(
      name = "device_tag",
      joinColumns = @JoinColumn(name = "device", referencedColumnName = "id"),
      inverseJoinColumns = @JoinColumn(name = "tag", referencedColumnName = "id"))
  private Set<Tag> tags;
}
