package org.migrax.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MojoClasspathTest {

  @Test
  void leavesOutEntriesThatDoNotExistYet(@TempDir Path folder) throws Exception {
    Path jar = Files.createFile(folder.resolve("driver.jar"));
    Path classes = folder.resolve("target/classes");
    assertEquals(List.of(jar.toString()),
        AbstractMigraxMojo.existing(List.of(classes.toString(), jar.toString())));
  }
}
