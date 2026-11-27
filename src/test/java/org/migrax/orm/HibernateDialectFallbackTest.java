package org.migrax.orm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialect;
import org.migrax.dialect.Dialects;

/**
 * Every Hibernate 5 release must get the newest dialect class it has. The sets list, per
 * release, the dialect classes Migrax names that are inside that release's hibernate-core jar.
 */
class HibernateDialectFallbackTest {

  private static final Set<String> HIBERNATE_50 = Set.of("DerbyTenSeven", "H2", "HSQL",
      "MySQL57InnoDB", "Oracle12c", "PostgreSQL94", "SQLServer2012");
  private static final Set<String> HIBERNATE_52 = union(HIBERNATE_50,
      Set.of("MariaDB103", "MySQL57", "PostgreSQL95"));
  private static final Set<String> HIBERNATE_53 = union(HIBERNATE_52, Set.of("MySQL8"));
  private static final Set<String> HIBERNATE_54 = union(HIBERNATE_53,
      Set.of("CockroachDB192", "CockroachDB201", "PostgreSQL10"));

  @Test
  void everyHibernate5ReleaseGetsADialectItHas() {
    Map<String, Set<String>> releases = Map.of("5.0.12", HIBERNATE_50, "5.1.17", HIBERNATE_50,
        "5.2.18", HIBERNATE_52, "5.3.24", HIBERNATE_53, "5.4.33", HIBERNATE_54);
    for (String name : Dialects.NAMES) {
      if (Dialects.byName(name).hibernateDialects(5).isEmpty()) {
        continue;
      }
      for (Map.Entry<String, Set<String>> release : releases.entrySet()) {
        String chosen = pick(name, release.getValue());
        assertTrue(release.getValue().contains(chosen),
            name + " on Hibernate " + release.getKey() + " gets " + chosen);
      }
    }
  }

  @Test
  void newestDialectOfEachReleaseIsChosen() {
    assertEquals("PostgreSQL94", pick("postgresql", HIBERNATE_50));
    assertEquals("PostgreSQL95", pick("postgresql", HIBERNATE_53));
    assertEquals("PostgreSQL10", pick("postgresql", HIBERNATE_54));
    assertEquals("MySQL57InnoDB", pick("mysql", HIBERNATE_50));
    assertEquals("MySQL57", pick("mysql", HIBERNATE_52));
    assertEquals("MySQL8", pick("mysql", HIBERNATE_53));
    assertEquals("MySQL57InnoDB", pick("mariadb", HIBERNATE_50));
    assertEquals("MariaDB103", pick("mariadb", HIBERNATE_52));
    assertEquals("PostgreSQL94", pick("cockroachdb", HIBERNATE_50));
    assertEquals("PostgreSQL95", pick("cockroachdb", HIBERNATE_53));
    assertEquals("CockroachDB201", pick("cockroachdb", HIBERNATE_54));
  }

  /** The dialect, without package and "Dialect", that Migrax picks on a release. */
  private static String pick(String database, Set<String> release) {
    Dialect dialect = Dialects.byName(database);
    return shortName(HibernateSchemaReader.firstLoadable(loaderOf(release),
        dialect.hibernateDialects(5)));
  }

  /** A class loader that has only the given org.hibernate.dialect classes, as empty classes. */
  private static ClassLoader loaderOf(Set<String> dialects) {
    return new ClassLoader(null) {
      @Override
      protected Class<?> findClass(String className) throws ClassNotFoundException {
        if (!className.startsWith("org.hibernate.dialect.")
            || !dialects.contains(shortName(className))) {
          throw new ClassNotFoundException(className);
        }
        byte[] bytes = emptyClass(className.replace('.', '/'));
        return defineClass(className, bytes, 0, bytes.length);
      }
    };
  }

  /** The class file of an empty public class that extends Object. */
  private static byte[] emptyClass(String internalName) {
    try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
         DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeInt(0xCAFEBABE);
      out.writeShort(0);
      out.writeShort(52);
      out.writeShort(5);
      out.writeByte(7);
      out.writeShort(2);
      out.writeByte(1);
      out.writeUTF(internalName);
      out.writeByte(7);
      out.writeShort(4);
      out.writeByte(1);
      out.writeUTF("java/lang/Object");
      out.writeShort(0x0021);
      out.writeShort(1);
      out.writeShort(3);
      out.writeShort(0);
      out.writeShort(0);
      out.writeShort(0);
      out.writeShort(0);
      out.flush();
      return bytes.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String shortName(String className) {
    return className.replace("org.hibernate.dialect.", "").replaceAll("Dialect$", "");
  }

  private static Set<String> union(Set<String> a, Set<String> b) {
    Set<String> all = new HashSet<>(a);
    all.addAll(b);
    return Set.copyOf(all);
  }
}
