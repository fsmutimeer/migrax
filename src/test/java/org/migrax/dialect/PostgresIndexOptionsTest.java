package org.migrax.dialect;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The options after an index key, written as PostgreSQL's pg_get_indexdef writes them. */
class PostgresIndexOptionsTest {

  @Test
  void writesOnlyWhatDiffersFromTheDefaults() {
    assertEquals("", PostgresDialect.Catalog.keyOption(null, null, 0));
    // Descending puts nulls first unless told otherwise; ascending puts them last.
    assertEquals("DESC", PostgresDialect.Catalog.keyOption(null, null, 3));
    assertEquals("DESC NULLS LAST", PostgresDialect.Catalog.keyOption(null, null, 1));
    assertEquals("NULLS FIRST", PostgresDialect.Catalog.keyOption(null, null, 2));
    assertEquals("COLLATE \"C\" text_pattern_ops DESC",
        PostgresDialect.Catalog.keyOption("\"C\"", "text_pattern_ops", 3));
  }
}
