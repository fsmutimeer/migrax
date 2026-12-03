package org.migrax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entities mapped in hbm.xml files, next to annotated ones (found on OpenMRS). */
class HibernateMappingFilesTest {
  // DHIS2 loads its hbm.xml files from the classpath, without hibernate.cfg.xml: verify must
  // not say it found no entities.
  @Test
  void hasHbmMappingsFindsFilesUnderTheEntityPackage() {
    ClassLoader loader = getClass().getClassLoader();
    org.junit.jupiter.api.Assertions.assertTrue(
        ModelExtractor.hasHbmMappings(loader, "org.migrax.hibernate.hbm"));
    org.junit.jupiter.api.Assertions.assertFalse(
        ModelExtractor.hasHbmMappings(loader, "org.migrax.dialectfixtures"));
  }


  private static SchemaModel read(ClassLoader loader) throws Exception {
    return ModelExtractor.extract(loader, "org.migrax.hibernate.hbm", NamingStrategy.JPA,
        Dialects.byName("postgresql"), Map.of(), ModelExtractor.Mode.AUTO).model();
  }

  @Test
  void hbmFilesUnderTheEntityPackageAreRead() throws Exception {
    SchemaModel model = read(Thread.currentThread().getContextClassLoader());
    SchemaModel.Table ledger = model.table("ledger");
    assertNotNull(ledger, "the table mapped only in Ledger.hbm.xml");
    SchemaModel.Column title = ledger.columns().stream()
        .filter(column -> column.name().equals("title")).findFirst().orElseThrow();
    assertEquals(80, title.length());
    assertFalse(title.nullable());
    SchemaModel.Table entry = model.table("ledger_entry");
    assertEquals("ledger", entry.foreignKeys().get(0).referencedTable());
  }

  @Test
  void hibernateCfgXmlListsMappingFilesAndClasses(@TempDir Path dir) throws Exception {
    // The mapping file outside the entity package: only hibernate.cfg.xml names it.
    Path mapping = dir.resolve("mappings/Ledger.hbm.xml");
    Files.createDirectories(mapping.getParent());
    Files.writeString(mapping, Files.readString(Path.of(
        "src/test/resources/org/migrax/hibernate/hbm/Ledger.hbm.xml")));
    Files.writeString(dir.resolve("hibernate.cfg.xml"), """
        <?xml version="1.0"?>
        <!DOCTYPE hibernate-configuration PUBLIC
            "-//Hibernate/Hibernate Configuration DTD 3.0//EN"
            "http://www.hibernate.org/dtd/hibernate-configuration-3.0.dtd">
        <hibernate-configuration>
          <session-factory>
            <mapping resource="mappings/Ledger.hbm.xml"/>
            <mapping resource="mappings/Missing.hbm.xml"/>
            <mapping class="org.migrax.hibernate.hbm.LedgerEntry"/>
          </session-factory>
        </hibernate-configuration>
        """);
    ClassLoader parent = Thread.currentThread().getContextClassLoader();
    // Without the test resources folder, so Ledger.hbm.xml is only found through the file.
    try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()},
        new HidingLoader(parent))) {
      SchemaModel model = ModelExtractor.extract(loader, "org.migrax.nothing.here",
          NamingStrategy.JPA, Dialects.byName("postgresql"), Map.of(),
          ModelExtractor.Mode.HIBERNATE).model();
      assertNotNull(model.table("ledger"));
      assertNotNull(model.table("ledger_entry"), "the class hibernate.cfg.xml lists");
    }
  }

  /** Hides the hbm.xml files of the test resources. */
  private static final class HidingLoader extends ClassLoader {
    HidingLoader(ClassLoader parent) {
      super(parent);
    }

    @Override
    public URL getResource(String name) {
      return name.endsWith(".hbm.xml") ? null : super.getResource(name);
    }

    @Override
    public java.util.Enumeration<URL> getResources(String name) throws java.io.IOException {
      return name.endsWith(".hbm.xml") || name.startsWith("org/migrax/hibernate/hbm")
          ? java.util.Collections.emptyEnumeration() : super.getResources(name);
    }
  }
}
