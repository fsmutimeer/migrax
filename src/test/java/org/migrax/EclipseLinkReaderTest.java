package org.migrax;

import org.migrax.dialect.Dialects;
import org.migrax.model.ModelExtractor;
import org.migrax.model.NamingStrategy;
import org.migrax.model.SchemaModel;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** EclipseLink's own mapping of the test entities, read without a database. */
class EclipseLinkReaderTest {
  private static ModelExtractor.Result read(String dialect) throws Exception {
    return read("org.migrax.hibernate.fixtures", dialect);
  }

  private static ModelExtractor.Result read(String basePackage, String dialect)
      throws Exception {
    return ModelExtractor.extract(Thread.currentThread().getContextClassLoader(), basePackage,
        NamingStrategy.JPA, Dialects.byName(dialect), Map.of(), ModelExtractor.Mode.ECLIPSELINK);
  }

  @Test
  void readsEclipseLinksNamesAndIdStrategies() throws Exception {
    ModelExtractor.Result result = read("postgresql");
    assertTrue(result.source().startsWith("EclipseLink 4."), result.source());
    SchemaModel model = result.model();

    // EclipseLink's own default names, in lower case: TAG, ID.
    SchemaModel.Table tag = model.table("tag");
    assertNotNull(tag, model.tables().toString());
    assertTrue(tag.column("id").identity(), "GenerationType.IDENTITY");

    // GenerationType.SEQUENCE: a database sequence that starts one block in.
    SchemaModel.Sequence orders = model.sequence("purchaseorderseq");
    assertEquals(20L, orders.allocationSize());
    assertEquals(20L, orders.initialValue());

    // A plain @GeneratedValue: a row in EclipseLink's SEQUENCE table.
    SchemaModel.Sequence defaults = model.sequence("SEQ_GEN");
    assertTrue(defaults.inTable());
    assertEquals("sequence", defaults.table());
    assertNotNull(model.table("sequence").column("seq_count"));
  }

  @Test
  void followsTheDatabase() throws Exception {
    // MySQL has no sequences: EclipseLink uses an identity column instead, and its table
    // names are case-sensitive, so they keep EclipseLink's spelling.
    SchemaModel model = read("mysql").model();
    assertEquals(null, model.sequence("purchaseorderseq"));
    assertTrue(model.tables().stream().anyMatch(t -> t.name().equals("TAG")),
        model.tables().toString());
  }

  // Jmix CRM: CategoryAttribute converts with a class outside the scanned packages, which
  // EclipseLink reported as "not found" and the annotation scan took over.
  @Test
  void findsAConverterOutsideTheEntityPackage() throws Exception {
    ModelExtractor.Result result = read("org.migrax.eclipselinkfixtures", "postgresql");
    SchemaModel.Column tags = result.model().table("note").column("tags");
    assertNotNull(tags, result.model().tables().toString());
    assertTrue(tags.sqlType().toLowerCase(java.util.Locale.ROOT).startsWith("varchar"),
        tags.sqlType());
  }

  // hawkBit: sp_action.rollout_group is JpaAction's optional reference and the read-only join
  // column of RolloutTargetGroup's one-to-many, declared not null; a required column of the same
  // name in another table had the same effect. EclipseLink shares one field per name, so the
  // column took the flags of whichever mapping came first, which changed from run to run.
  @Test
  void aColumnTakesItsNullabilityFromTheMappingThatWritesIt() throws Exception {
    for (int run = 0; run < 5; run++) {
      SchemaModel model = read("org.migrax.eclipselinkclash", "postgresql").model();
      assertTrue(model.table("job").column("device").nullable(), model.table("job").toString());
      assertFalse(model.table("assignment").column("device").nullable(),
          model.table("assignment").toString());
    }
  }

  // An @AttributeOverride decides over the inherited @Column; an unnamed @Column applies.
  @Test
  void anOverrideDecidesOverTheInheritedColumn() throws Exception {
    SchemaModel.Table coded = read("org.migrax.eclipselinkclash", "postgresql").model()
        .table("coded");
    assertFalse(coded.column("code").nullable(), coded.toString());
    assertFalse(coded.column("label").nullable(), coded.toString());
  }

  // Fineract: a columnDefinition (longtext, json) came out as varchar(255), and nullable although
  // the entity says nullable = false.
  @Test
  void keepsAColumnDefinitionAndItsNullability() throws Exception {
    SchemaModel.Table job = read("org.migrax.eclipselinkclash", "postgresql").model()
        .table("job");
    SchemaModel.Column body = job.column("body");
    assertEquals("text", body.sqlType(), body.toString());
    assertFalse(body.nullable(), body.toString());
    // columnDefinition = "0" is no type: the Integer's.
    assertEquals("integer", job.column("status").sqlType(), job.column("status").toString());
  }
}
