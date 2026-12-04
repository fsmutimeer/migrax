package org.migrax.cli;

import org.junit.jupiter.api.Test;
import org.migrax.model.ModelExtractor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What doctor says reads the entities when Hibernate is absent (Jmix: EclipseLink), or when
 * migrax.extractor names the provider (Fineract).
 */
class DoctorReaderLineTest {
  @Test
  void namesTheProviderThatReadsTheEntities() {
    assertEquals("EclipseLink 5.0.2: entities are read from EclipseLink's own mapping, with its "
        + "names (migrax.naming doesn't apply)",
        DoctorCommand.readerLine(ModelExtractor.Mode.ECLIPSELINK, "5.0.2"));
    assertEquals("OpenJPA 4.1.1: entities are read from OpenJPA's own mapping, with its names "
        + "(migrax.naming doesn't apply)",
        DoctorCommand.readerLine(ModelExtractor.Mode.OPENJPA, "4.1.1"));
    assertEquals("Hibernate not found: entities are read by scanning JPA annotations",
        DoctorCommand.readerLine(null, null));
  }

  // --extractor annotations scans even with EclipseLink there; Hibernate on this classpath is
  // read in AUTO, so no provider is chosen then either.
  @Test
  void theProviderFollowsTheExtractorSetting() {
    ClassLoader loader = getClass().getClassLoader();
    assertEquals(ModelExtractor.Mode.ECLIPSELINK,
        ModelExtractor.jpaProvider(loader, ModelExtractor.Mode.ECLIPSELINK));
    assertEquals(ModelExtractor.Mode.OPENJPA,
        ModelExtractor.jpaProvider(loader, ModelExtractor.Mode.OPENJPA));
    assertNull(ModelExtractor.jpaProvider(loader, ModelExtractor.Mode.ANNOTATIONS));
    assertNull(ModelExtractor.jpaProvider(loader, ModelExtractor.Mode.AUTO));
  }
}
