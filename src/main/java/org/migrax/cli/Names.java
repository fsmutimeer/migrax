package org.migrax.cli;

import org.migrax.model.SchemaModel;
import org.migrax.util.Log;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Names with line breaks or other control characters (MXE118), and the SQL parts of indexes and
 * foreign keys that could end a statement (MXE120). Migrax writes names into SQL comment lines
 * and terminal messages, where a line break would end the comment (the rest of the name would
 * run as SQL) and an escape sequence would control the terminal. Index conditions, key options,
 * methods and key actions go into SQL as they are, so an edited {@code .migrax/snapshot.json}
 * must not add a statement or hide one in a comment. {@link #check} refuses a model with either
 * before anything is written.
 */
final class Names {
  private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
  /** In SQL: control characters other than the line breaks and tabs databases write. */
  private static final Pattern SQL_CONTROL =
      Pattern.compile("[\\p{Cc}\\u2028\\u2029&&[^\\n\\r\\t]]");
  /** {@code $$} or {@code $tag$}: a PostgreSQL dollar quote. */
  private static final Pattern DOLLAR_QUOTE = Pattern.compile("\\$[A-Za-z_0-9]*\\$");
  /** Lines SqlScript reads as a batch separator or a delimiter change, stripped. */
  private static final Pattern SEPARATOR_LINE =
      Pattern.compile("(?i)(?:GO(?:\\s+\\d+)?|/|DELIMITER\\s+\\S+.*)");
  /** The actions SQL allows after ON DELETE and ON UPDATE. */
  private static final List<String> ACTIONS =
      List.of("CASCADE", "SET NULL", "SET DEFAULT", "RESTRICT", "NO ACTION");
  /** An index method: a plain or quoted identifier (btree, gin, "my_method"). */
  private static final Pattern METHOD =
      Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*|\"(?:[^\"\\p{Cc}]|\"\")+\"");

  private Names() {}

  /** Throws MXE118 or MXE120 when a name or SQL part in {@code model} (from {@code source}). */
  static void check(SchemaModel model, String source) {
    for (SchemaModel.Table table : model.tables()) {
      check(table.name(), "A table", source);
      String in = "table " + table.name();
      for (SchemaModel.Column column : table.columns()) {
        check(column.name(), "A column of " + in, source);
        check(column.sequenceName(), "A sequence of " + in, source);
        // Written into migrations as it is, inside parentheses: like an index condition, it
        // must not end the statement (a planted snapshot).
        if (column.generated() != null) {
          checkSql(column.generated().expression(), "Column " + column.name() + " of " + in,
              "generated expression", source);
        }
      }
      if (table.primaryKey() != null) {
        check(table.primaryKey().constraintName(), "The primary key of " + in, source);
        checkAll(table.primaryKey().columns(), "The primary key of " + in, source);
      }
      for (SchemaModel.Index index : table.indexes()) {
        check(index.name(), "An index of " + in, source);
        // Expressions are SQL as the database writes it, like check expressions, not names.
        checkAll(index.columns().stream().filter(c -> !SchemaModel.indexExpression(c)).toList(),
            "An index of " + in, source);
        String what = "Index " + index.name() + " of " + in;
        checkAll(index.details().include(), what, source);
        String method = index.details().method();
        if (method != null && !METHOD.matcher(method).matches()) {
          refuse(what, "method", method, source);
        }
        for (String option : index.details().keyOptions()) {
          checkSql(option, what, "key option", source);
        }
        checkSql(index.where(), what, "condition", source);
      }
      for (SchemaModel.ForeignKey key : table.foreignKeys()) {
        check(key.name(), "A foreign key of " + in, source);
        String what = "Foreign key " + key.name() + " of " + in;
        checkAction(key.onDelete(), what, "ON DELETE", source);
        checkAction(key.onUpdate(), what, "ON UPDATE", source);
        checkAll(key.columns(), "A foreign key of " + in, source);
        check(key.referencedTable(), "A foreign key of " + in, source);
        checkAll(key.referencedColumns(), "A foreign key of " + in, source);
      }
      for (SchemaModel.Check constraint : table.checks()) {
        check(constraint.name(), "A check constraint of " + in, source);
      }
    }
    for (SchemaModel.Sequence sequence : model.sequences()) {
      check(sequence.name(), "A sequence", source);
      String of = "Sequence " + sequence.name();
      check(sequence.table(), of, source);
      check(sequence.nameColumn(), of, source);
      check(sequence.valueColumn(), of, source);
    }
  }

  /**
   * {@code text} on one line: line breaks and tabs shown as {@code \n}, {@code \r},
   * {@code \t}, other control characters as {@link Log#terminalText} shows them.
   */
  static String printable(String text) {
    if (text == null || !CONTROL.matcher(text).find()) {
      return text;
    }
    return Log.terminalText(
        text.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t"));
  }

  private static void checkAction(String action, String what, String clause, String source) {
    if (action != null && !ACTIONS.contains(action.toUpperCase(Locale.ROOT))) {
      refuse(what, clause + " action", action, source);
    }
  }

  private static void checkSql(String sql, String what, String part, String source) {
    if (sql != null && unsafe(sql)) {
      refuse(what, part, sql, source);
    }
  }

  /**
   * Whether SQL holds a control character (line breaks and tabs aside: PostgreSQL writes a
   * CASE over several lines), a dollar quote, a line Migrax's script splitter reads as a batch
   * separator ({@code GO}, {@code /}, {@code DELIMITER}), or a {@code ;}, {@code --} or
   * {@code /*} outside quotes, or ends inside quotes: it could end the statement or hide the
   * rest. Quotes are read the ways the script splitter and the drivers read them (with or
   * without backticks, brackets and backslash escapes); SQL that is unsafe in one of them is.
   */
  static boolean unsafe(String sql) {
    if (SQL_CONTROL.matcher(sql).find() || DOLLAR_QUOTE.matcher(sql).find()) {
      return true;
    }
    for (String line : sql.split("\\R", -1)) {
      // SqlScript strips every kind of white space, Unicode spaces too.
      if (SEPARATOR_LINE.matcher(line.strip()).matches()) {
        return true;
      }
    }
    return endsOrHides(sql, false, false, false) || endsOrHides(sql, true, false, false)
        || endsOrHides(sql, true, true, false) || endsOrHides(sql, true, true, true);
  }

  /**
   * One reading of {@code sql}: {@code ;}, {@code --} or {@code /*} outside quotes, or an
   * unclosed quote. {@code allQuotes} also reads backticks and {@code [...]} as quotes, as the
   * script splitter does; {@code backslash} lets a backslash escape the next character in a
   * string, as MySQL (in '...' and "...") and PostgreSQL's E'...' strings do; {@code hash}
   * reads {@code #} as MySQL's comment to the end of the line.
   */
  private static boolean endsOrHides(String sql, boolean allQuotes, boolean backslash,
                                     boolean hash) {
    char close = 0;
    for (int i = 0; i < sql.length(); i++) {
      char c = sql.charAt(i);
      if (close != 0) {
        if (backslash && c == '\\' && (close == '\'' || close == '"')) {
          i++;
        } else if (c == close) {
          // A doubled quote closes and opens again, which keeps it inside.
          close = 0;
        }
        continue;
      }
      char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
      if (c == '\'' || c == '"' || allQuotes && c == '`') {
        close = c;
      } else if (allQuotes && c == '[') {
        close = ']';
      } else if (c == ';' || c == '-' && next == '-' || c == '/' && next == '*') {
        return true;
      } else if (hash && c == '#') {
        int end = sql.indexOf('\n', i);
        i = end < 0 ? sql.length() : end;
      }
    }
    return close != 0;
  }

  private static void refuse(String what, String part, String value, String source) {
    throw new UsageException(ErrorCode.UNSAFE_SQL_PART,
        what + " in " + source + " can't go into SQL safely: its " + part + " is "
            + printable(value) + ".",
        "Correct it in " + source + ". For .migrax/snapshot.json, restore it from version "
            + "control or from the newest file in .migrax/history.");
  }

  private static void checkAll(List<String> names, String what, String source) {
    for (String name : names) {
      check(name, what, source);
    }
  }

  private static void check(String name, String what, String source) {
    if (name != null && CONTROL.matcher(name).find()) {
      String shown = printable(name);
      throw new UsageException(ErrorCode.CONTROL_CHARACTER_IN_NAME,
          what + " in " + source + " has a name with a line break or control character: "
              + shown + ".",
          "Rename it in " + source + ": SQL comments and messages can't show it safely.");
    }
  }
}
