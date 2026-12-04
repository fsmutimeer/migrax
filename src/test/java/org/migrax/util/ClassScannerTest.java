package org.migrax.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Finding classes in a package, and what happens with a class that can't be loaded. */
class ClassScannerTest {
  @TempDir
  Path folder;

  @Test
  void namesTheJavaFromTheClassFileVersion() {
    assertEquals(" (Java 25)", ClassScanner.newerJava("io/micronaut/X has been compiled by a "
        + "more recent version of the Java Runtime (class file version 69.0), this version of "
        + "the Java Runtime only recognizes class file versions up to 65.0"));
    assertEquals("", ClassScanner.newerJava(null));
    assertEquals("", ClassScanner.newerJava("something else"));
  }

  @Test
  void anUnloadableHelperIsSkippedButAnUnloadableEntityIsNot() throws Exception {
    // Found on Eclipse hawkBit: a helper in the entity package refers to a library that is
    // absent, like Base here, whose class file is deleted after compiling.
    compile("Base", "package demo; public class Base {}");
    compile("Helper", "package demo; public class Helper extends Base {}");
    try (URLClassLoader loader = loader()) {
      List<Class<?>> found = ClassScanner.scanMapped(loader, "demo", c -> true);
      assertEquals(List.of(), found);
      // Strict scans, such as the one for Java migrations, still fail on it.
      IllegalStateException strict = assertThrows(IllegalStateException.class,
          () -> ClassScanner.scan(loader, "demo", c -> true));
      assertTrue(strict.getMessage().contains("demo.Helper"), strict.getMessage());
    }

    compile("Item", "package demo; @jakarta.persistence.Entity public class Item extends Base {}");
    try (URLClassLoader loader = loader()) {
      IllegalStateException error = assertThrows(IllegalStateException.class,
          () -> ClassScanner.scanMapped(loader, "demo", c -> true));
      assertTrue(error.getMessage().contains("demo.Item"), error.getMessage());
    }
  }

  // Jmix: JmixOraclePlatform needs the Oracle driver, and names EclipseLink's own Converter
  // interface, which looked like the JPA @Converter and stopped a scan of io.jmix.
  @Test
  void anUnloadableClassNamingAnotherConverterIsSkipped() throws Exception {
    compile("Base", "package demo; public class Base {}");
    compile("Platform", "package demo; public class Platform extends Base { "
        + "org.eclipse.persistence.mappings.converters.Converter converter; }");
    try (URLClassLoader loader = loader()) {
      assertEquals(List.of(), ClassScanner.scanMapped(loader, "demo", c -> true));
    }
  }

  // The error named the jar entry as jar:file:...app.jar!/demo!/demo/Item.class.
  @Test
  void anUnloadableEntityInAJarIsNamedWithItsJar() throws Exception {
    compile("Base", "package demo; public class Base {}");
    compile("Item", "package demo; @jakarta.persistence.Entity public class Item extends Base {}");
    Path jar = folder.resolve("app.jar");
    try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
      out.putNextEntry(new java.util.jar.JarEntry("demo/"));
      out.closeEntry();
      out.putNextEntry(new java.util.jar.JarEntry("demo/Item.class"));
      out.write(Files.readAllBytes(folder.resolve("classes/demo/Item.class")));
      out.closeEntry();
    }
    try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()},
        getClass().getClassLoader())) {
      IllegalStateException error = assertThrows(IllegalStateException.class,
          () -> ClassScanner.scanMapped(loader, "demo", c -> true));
      assertTrue(error.getMessage().contains("app.jar!/demo/Item.class"), error.getMessage());
      assertFalse(error.getMessage().contains("!/demo!/"), error.getMessage());
    }
  }

  private void compile(String name, String source) throws Exception {
    Path sources = folder.resolve("src");
    Path file = sources.resolve("demo/" + name + ".java");
    Files.createDirectories(file.getParent());
    Files.writeString(file, source);
    Path classes = folder.resolve("classes");
    Files.createDirectories(classes);
    List<String> arguments = new ArrayList<>(List.of("-d", classes.toString(),
        "-cp", classes + java.io.File.pathSeparator + System.getProperty("java.class.path"),
        "-sourcepath", sources.toString(), file.toString()));
    assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler()
        .run(null, null, new ByteArrayOutputStream(), arguments.toArray(String[]::new)));
    Files.deleteIfExists(classes.resolve("demo/Base.class"));
  }

  private URLClassLoader loader() throws Exception {
    return new URLClassLoader(new URL[] {folder.resolve("classes").toUri().toURL()},
        getClass().getClassLoader());
  }
}
