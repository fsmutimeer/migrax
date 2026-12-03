package org.migrax;

import org.junit.jupiter.api.Test;
import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import org.migrax.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Several unrelated entities on one table (found on Apereo CAS). */
class SharedTableTest {

  private static SchemaModel.Column body(String packages) throws Exception {
    return ModelExtractor.extract(Thread.currentThread().getContextClassLoader(), packages,
        NamingStrategy.SPRING, Dialects.byName("postgresql"), Map.of(),
        ModelExtractor.Mode.HIBERNATE).model().table("tickets").column("body");
  }

  private static List<String> warnings(String packages) throws Exception {
    List<String> warnings = new ArrayList<>();
    Log.Sink previous = Log.setSink(new Log.Sink() {
      @Override
      public void debug(String message) {}

      @Override
      public void info(String message) {}

      @Override
      public void warn(String message) {
        warnings.add(message);
      }

      @Override
      public void error(String message) {}
    });
    try {
      ModelExtractor.extract(Thread.currentThread().getContextClassLoader(), packages,
          NamingStrategy.SPRING, Dialects.byName("postgresql"), Map.of(),
          ModelExtractor.Mode.HIBERNATE);
    } finally {
      Log.setSink(previous);
    }
    return warnings;
  }

  @Test
  void entitiesThatSplitATablesColumnsGiveNoWarning() throws Exception {
    List<String> warnings = warnings("org.migrax.hibernate.split");
    assertTrue(warnings.stream().noneMatch(w -> w.contains("unrelated entities")),
        warnings.toString());
  }

  @Test
  void warnsAndLetsTheProjectChooseTheEntity() throws Exception {
    List<String> warnings = warnings("org.migrax.hibernate.shared");
    assertTrue(warnings.stream().anyMatch(w -> w.contains("Table tickets is mapped by 2 "
        + "unrelated entities") && w.contains("define column body differently")
        && w.contains("migrax.exclude-entities")), warnings.toString());

    SchemaModel.Column chosen = body(ModelExtractor.withoutEntities(
        "org.migrax.hibernate.shared", "org.migrax.hibernate.shared.GenericTicket"));
    assertEquals("text", chosen.sqlType().toLowerCase(Locale.ROOT));
    assertTrue(chosen.nullable());
  }
}
