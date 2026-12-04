package org.migrax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Jmix application read through EclipseLink. Jmix CRM on SQL Server: FileRef columns came out
 * as varbinary(max) without Jmix's FileRefConverter, and the application failed to insert its
 * demo data; prices came out as decimal(38,0) instead of Jmix Studio's decimal(19,2).
 */
class JmixReaderTest {
  private static final String UNIT = """
      <persistence xmlns="https://jakarta.ee/xml/ns/persistence" version="3.0">
        <persistence-unit name="main">
          <provider>%s</provider>
          <class>com.acme.crm.Item</class>
          <class>%s</class>
          <exclude-unlisted-classes/>
        </persistence-unit>
      </persistence>
      """;

  @TempDir
  Path folder;

  // The converter is outside io.jmix: only the persistence unit Jmix's build writes names it.
  @Test
  void appliesTheConvertersJmixsPersistenceUnitLists() throws Exception {
    compileItem("com.acme.lib", true);
    writeUnit("io.jmix.data.impl.JmixPersistenceProvider", "com.acme.lib.FileRefConverter");
    SchemaModel.Table item = read();
    assertText(item.column("image"));
    assertDecimal(item.column("price"), 19, 2);
    // A precision the entity gives is kept.
    assertDecimal(item.column("rate"), 10, 4);
  }

  // The project not built yet: Jmix's converters are found under io.jmix.
  @Test
  void findsJmixConvertersWithoutAPersistenceUnit() throws Exception {
    compileItem("io.jmix.fake", true);
    assertText(read().column("image"));
  }

  // Another provider's persistence.xml is not Jmix's unit: its classes are not taken.
  @Test
  void ignoresAPersistenceUnitOfAnotherProvider() throws Exception {
    compileItem("com.acme.lib", true);
    writeUnit("org.eclipse.persistence.jpa.PersistenceProvider", "com.acme.lib.FileRefConverter");
    SchemaModel.Column image = read().column("image");
    assertTrue(!image.sqlType().startsWith("varchar"), image.toString());
  }

  // Without Jmix, EclipseLink's own types stay: snapshots of other projects don't change.
  @Test
  void aProjectWithoutJmixKeepsEclipseLinksTypes() throws Exception {
    compileItem("com.acme.lib", false);
    writeUnit("io.jmix.data.impl.JmixPersistenceProvider", "com.acme.lib.FileRefConverter");
    SchemaModel.Column price = read().column("price");
    assertTrue(price.precision() == null || price.precision() != 19 || price.scale() != 2,
        price.toString());
  }

  private void compileItem(String converterPackage, boolean jmix) throws Exception {
    if (jmix) {
      compile("io/jmix/core/annotation/JmixModule.java", "package io.jmix.core.annotation; "
          + "public @interface JmixModule {}");
    }
    String dir = converterPackage.replace('.', '/');
    compile(dir + "/FileRef.java", "package " + converterPackage + "; "
        + "public class FileRef implements java.io.Serializable {}");
    compile(dir + "/FileRefConverter.java", "package " + converterPackage + "; "
        + "@jakarta.persistence.Converter(autoApply = true) public class FileRefConverter "
        + "implements jakarta.persistence.AttributeConverter<FileRef, String> { "
        + "public String convertToDatabaseColumn(FileRef f) { return null; } "
        + "public FileRef convertToEntityAttribute(String s) { return null; } }");
    compile("com/acme/crm/Item.java", "package com.acme.crm; @jakarta.persistence.Entity "
        + "public class Item { @jakarta.persistence.Id Long id; java.math.BigDecimal price; "
        + "@jakarta.persistence.Column(precision = 10, scale = 4) java.math.BigDecimal rate; "
        + "@jakarta.persistence.Column(length = 1024) " + converterPackage + ".FileRef image; }");
  }

  /** What Jmix's build writes for the application. */
  private void writeUnit(String provider, String converter) throws Exception {
    Files.writeString(folder.resolve("classes/com/acme/crm/persistence.xml"),
        UNIT.formatted(provider, converter));
  }

  private SchemaModel.Table read() throws Exception {
    try (URLClassLoader loader = new URLClassLoader(
        new URL[] {folder.resolve("classes").toUri().toURL()}, getClass().getClassLoader())) {
      return ModelExtractor.extract(loader, "com.acme.crm", NamingStrategy.JPA,
          Dialects.byName("sqlserver"), Map.of(), ModelExtractor.Mode.ECLIPSELINK)
          .model().table("item");
    }
  }

  private static void assertText(SchemaModel.Column image) {
    assertTrue(image.sqlType().startsWith("varchar"), image.toString());
    assertEquals(1024, image.length(), image.toString());
  }

  private static void assertDecimal(SchemaModel.Column column, int precision, int scale) {
    assertEquals(List.of(precision, scale), List.of(column.precision(), column.scale()),
        column.toString());
  }

  private void compile(String path, String source) throws Exception {
    Path file = folder.resolve("src").resolve(path);
    Files.createDirectories(file.getParent());
    Files.writeString(file, source);
    Path classes = folder.resolve("classes");
    Files.createDirectories(classes);
    List<String> arguments = new ArrayList<>(List.of("-d", classes.toString(),
        "-cp", classes + File.pathSeparator + System.getProperty("java.class.path"),
        "-sourcepath", folder.resolve("src").toString(), file.toString()));
    assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
        .run(null, null, new ByteArrayOutputStream(), arguments.toArray(String[]::new)), path);
  }
}
