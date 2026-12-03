package org.migrax.plugin;

import java.util.List;

import org.apache.maven.plugins.annotations.Execute;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * {@code mvn migrax:import}: adopts an existing database, managed by Flyway or Liquibase or by no
 * tool ({@code migrax import}).
 */
@Mojo(name = "import", requiresDependencyResolution = ResolutionScope.RUNTIME, threadSafe = true)
@Execute(phase = LifecyclePhase.COMPILE)
public final class ImportMojo extends AbstractMigraxMojo {
  /** flyway, liquibase or database. */
  @Parameter(property = "migrax.from", required = true)
  private String from;

  /** History table: Flyway's, or Liquibase's when it has another name. */
  @Parameter(property = "migrax.table")
  private String table;

  @Override
  protected String command() {
    return "import";
  }

  @Override
  protected void addArguments(List<String> args) {
    args.add(from);
    option(args, "--table", table);
  }
}
