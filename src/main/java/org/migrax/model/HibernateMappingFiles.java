package org.migrax.model;

import java.io.File;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The mapping an application gives Hibernate outside annotations: the {@code <mapping>} entries
 * and settings of its {@code hibernate.cfg.xml}, and the {@code *.hbm.xml} files under the
 * entity package.
 * Older Hibernate applications (OpenMRS) map most of their entities in hbm.xml files.
 *
 * @param resources hbm.xml class path resources, such as {@code org/shop/Order.hbm.xml}
 * @param classes annotated classes that hibernate.cfg.xml lists by name
 * @param properties the {@code <property>} settings of hibernate.cfg.xml
 * @since 0.20.1
 */
record HibernateMappingFiles(List<String> resources, List<String> classes,
                             Map<String, String> properties) {
  static final String CONFIG = "hibernate.cfg.xml";

  static HibernateMappingFiles none() {
    return new HibernateMappingFiles(List.of(), List.of(), Map.of());
  }

  boolean isEmpty() {
    return resources.isEmpty() && classes.isEmpty();
  }

  /** Reads the project's hibernate.cfg.xml, if any, and the hbm.xml files under the package. */
  static HibernateMappingFiles find(ClassLoader loader, String basePackage) throws Exception {
    TreeSet<String> resources = new TreeSet<>();
    List<String> classes = new ArrayList<>();
    Map<String, String> properties = new LinkedHashMap<>();
    URL config = loader.getResource(CONFIG);
    if (config != null) {
      try (InputStream in = config.openStream()) {
        org.w3c.dom.Document document = parser().parse(in);
        NodeList settings = document.getElementsByTagName("property");
        for (int i = 0; i < settings.getLength(); i++) {
          Element setting = (Element) settings.item(i);
          String name = setting.getAttribute("name").trim();
          // Both spellings: "hibernate.dialect" and the older "dialect"; JPA's own names
          // (javax.persistence.validation.mode) stay as they are.
          String key = name.startsWith("hibernate.") || name.startsWith("javax.")
              || name.startsWith("jakarta.") ? name : "hibernate." + name;
          // As for the application's settings: no connection, schema export or pool.
          if (!name.isEmpty() && !org.migrax.plugin.ProjectDatabaseConfig.notForReading(key)
              && !key.startsWith("hibernate.c3p0")) {
            properties.put(key, setting.getTextContent().trim());
          }
        }
        NodeList mappings = document.getElementsByTagName("mapping");
        for (int i = 0; i < mappings.getLength(); i++) {
          Element mapping = (Element) mappings.item(i);
          String resource = mapping.getAttribute("resource").trim();
          String type = mapping.getAttribute("class").trim();
          if (!resource.isEmpty() && loader.getResource(resource) != null) {
            resources.add(resource);
          } else if (!resource.isEmpty()) {
            org.migrax.util.Log.debug("Left out {}'s mapping {}: it is not on the classpath.",
                CONFIG, resource);
          } else if (!type.isEmpty()) {
            classes.add(type);
          }
        }
      } catch (org.xml.sax.SAXException e) {
        throw new IllegalStateException("Could not read " + config + ": " + e.getMessage(), e);
      }
    }
    List<String> excluded = new ArrayList<>();
    for (String part : basePackage.split(",")) {
      String name = part.trim();
      if (name.startsWith("!")) {
        excluded.add(name.substring(1).trim().replace('.', '/') + "/");
      } else if (!name.isEmpty()) {
        resources.addAll(hbmFiles(loader, name.replace('.', '/')));
      }
    }
    // A further database's package inside this one (com.shop,!com.shop.billing).
    resources.removeIf(resource -> excluded.stream().anyMatch(resource::startsWith));
    return new HibernateMappingFiles(List.copyOf(resources), List.copyOf(classes),
        Map.copyOf(properties));
  }

  /** The *.hbm.xml resources under a package folder, in folders and jars. */
  private static List<String> hbmFiles(ClassLoader loader, String path) throws Exception {
    List<String> found = new ArrayList<>();
    Enumeration<URL> urls = loader.getResources(path);
    while (urls.hasMoreElements()) {
      URL url = urls.nextElement();
      if ("file".equals(url.getProtocol())) {
        Path root = Paths.get(url.toURI());
        if (!Files.isDirectory(root)) {
          continue;
        }
        try (var paths = Files.walk(root)) {
          paths.filter(p -> p.toString().endsWith(".hbm.xml"))
              .forEach(p -> found.add(path + "/"
                  + root.relativize(p).toString().replace(File.separatorChar, '/')));
        }
      } else if (url.openConnection() instanceof JarURLConnection connection) {
        connection.setUseCaches(false);
        try (var jar = connection.getJarFile()) {
          jar.stream().map(java.util.zip.ZipEntry::getName)
              .filter(name -> name.startsWith(path + "/") && name.endsWith(".hbm.xml"))
              .forEach(found::add);
        }
      }
    }
    return found;
  }

  /** An XML parser that never loads a DTD or an external entity. */
  private static javax.xml.parsers.DocumentBuilder parser() throws Exception {
    // The JDK's own parser: the project's (an old Xerces in OpenMRS) may not know the settings.
    DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    javax.xml.parsers.DocumentBuilder builder = factory.newDocumentBuilder();
    // Errors go into the exception, not as "[Fatal Error]" lines on the console.
    builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
      @Override
      public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
        throw e;
      }

      @Override
      public void error(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
        throw e;
      }
    });
    return builder;
  }
}
