package org.migrax.eclipselinkconverters;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.util.List;

/** A converter outside the entity package, like Jmix's for dynamic attributes. */
@Converter
public class TagsConverter implements AttributeConverter<List<String>, String> {
  @Override
  public String convertToDatabaseColumn(List<String> tags) {
    return tags == null ? null : String.join(",", tags);
  }

  @Override
  public List<String> convertToEntityAttribute(String text) {
    return text == null ? null : List.of(text.split(","));
  }
}
