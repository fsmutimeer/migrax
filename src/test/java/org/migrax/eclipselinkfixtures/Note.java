package org.migrax.eclipselinkfixtures;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.util.List;
import org.migrax.eclipselinkconverters.TagsConverter;

/** Names a converter in another package: EclipseLink has to be told about it. */
@Entity
public class Note {
  @Id
  private Long id;

  @Convert(converter = TagsConverter.class)
  @Column(length = 500)
  private List<String> tags;
}
