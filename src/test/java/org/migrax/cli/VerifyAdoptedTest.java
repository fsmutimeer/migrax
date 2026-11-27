package org.migrax.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** verify on a database adopted with import, after Hibernate's validation failed. */
class VerifyAdoptedTest {
  private static final String WRONG_TYPE = "Schema-validation: wrong column type encountered in "
      + "column [decision_strategy] in table [resource_server]";
  private static final List<List<String>> KNOWN =
      List.of(List.of("nullability", "RESOURCE_SERVER.DECISION_STRATEGY", "expected NULL"));

  @Test
  void onlyAWrongColumnTypeOnAnAdoptedDatabaseIsCheckedAgain() {
    assertTrue(VerifyCommand.Adopted.applies(WRONG_TYPE, KNOWN));
    assertTrue(VerifyCommand.Adopted.applies("Wrong column type in SHOP.PUBLIC.TAG for column "
        + "label. Found: integer, expected: varchar(255)", KNOWN), "Hibernate 4");
    assertFalse(VerifyCommand.Adopted.applies(WRONG_TYPE, List.of()), "not adopted");
    assertFalse(VerifyCommand.Adopted.applies(
        "Schema-validation: missing sequence [order_seq]", KNOWN), "not seen structurally");
    assertFalse(VerifyCommand.Adopted.applies(
        "Schema-validation: missing column [points] in table [loyalty_card]", KNOWN));
  }

  @Test
  void nothingElseStructurallyPassesWithAWarning() {
    VerifyCommand.Adopted adopted = VerifyCommand.Adopted.of(WRONG_TYPE, List.of(), 207);
    assertEquals(List.of(), adopted.problems());
    assertTrue(adopted.warning().startsWith(
        "Hibernate's schema validation failed: " + WRONG_TYPE), adopted.warning());
    assertTrue(adopted.warning().contains("207 difference(s) recorded"), adopted.warning());
    assertTrue(adopted.warning().contains("such as sequences, did not run"), adopted.warning());
  }

  @Test
  void aStructuralProblemFailsWithHibernatesMessageToo() {
    String structural = "LOYALTY_CARD.POINTS: column is missing from the database";
    VerifyCommand.Adopted adopted = VerifyCommand.Adopted.of(WRONG_TYPE, List.of(structural), 1);
    assertEquals(List.of(structural, WRONG_TYPE), adopted.problems());
    assertNull(adopted.warning());
  }
}
