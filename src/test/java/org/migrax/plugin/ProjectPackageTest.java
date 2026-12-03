package org.migrax.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The entity package guessed from the build and the sources. */
class ProjectPackageTest {

  private static void entity(Path root, String pkg, String name) throws Exception {
    Path file = root.resolve("src/main/java/" + pkg.replace('.', '/') + "/" + name + ".java");
    Files.createDirectories(file.getParent());
    Files.writeString(file, "package " + pkg + ";\n\nimport jakarta.persistence.Entity;\n\n"
        + "@Entity\npublic class " + name + " {}\n");
  }

  private static void pom(Path root, String groupId) throws Exception {
    Files.writeString(root.resolve("pom.xml"), "<project><groupId>" + groupId
        + "</groupId><artifactId>app</artifactId></project>");
  }

  @Test
  void theGroupIdStaysWhenItHoldsTheEntities(@TempDir Path root) throws Exception {
    pom(root, "com.shop");
    entity(root, "com.shop.orders", "Order");
    entity(root, "com.shop.billing", "Invoice");
    assertEquals("com.shop", ProjectPackage.entityPackage(root));
  }

  @Test
  void theEntitiesPackageWinsOverAGroupIdThatHoldsNone(@TempDir Path root) throws Exception {
    // Shopizer: groupId com.shopizer, entities under com.salesmanager.core.model.
    pom(root, "com.shopizer");
    entity(root, "com.salesmanager.core.model.catalog", "Product");
    entity(root, "com.salesmanager.core.model.order", "Order");
    Files.writeString(root.resolve("src/main/java/com/salesmanager/core/model/Helper.java"),
        "package com.salesmanager.core.model;\n\npublic class Helper {}\n");
    assertEquals("com.salesmanager.core.model", ProjectPackage.entityPackage(root));
  }

  @Test
  void aGroupIdBelowTheEntitiesGivesWayToo(@TempDir Path root) throws Exception {
    // OpenMRS's api module: groupId org.openmrs.api, entities in org.openmrs.
    pom(root, "org.openmrs.api");
    entity(root, "org.openmrs", "Location");
    entity(root, "org.openmrs.api.db", "SerializedObject");
    assertEquals("org.openmrs", ProjectPackage.entityPackage(root));
  }

  @Test
  void aGradleBuildWithoutGroupUsesTheEntities(@TempDir Path root) throws Exception {
    Files.writeString(root.resolve("build.gradle"), "plugins { id 'java' }\n");
    entity(root, "org.apereo.cas.services", "JpaRegisteredServiceEntity");
    assertEquals("org.apereo.cas.services", ProjectPackage.entityPackage(root));
  }

  @Test
  void entitiesWithoutACommonPackageKeepTheGroupId(@TempDir Path root) throws Exception {
    pom(root, "com.shop");
    entity(root, "com.shop", "Order");
    entity(root, "org.vendor", "Audit");
    assertEquals("com.shop", ProjectPackage.entityPackage(root));
  }
}
