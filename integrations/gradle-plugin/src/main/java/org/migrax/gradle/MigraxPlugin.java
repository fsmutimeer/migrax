package org.migrax.gradle;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.language.jvm.tasks.ProcessResources;
import org.gradle.process.CommandLineArgumentProvider;

/**
 * Applies with {@code plugins { id("org.migrax") version "0.1.0" }} and adds one task per
 * Migrax command: migraxGenerate, migraxMigrate, migraxStatus, migraxPlan, migraxCheck,
 * migraxRollback, migraxLint, migraxVerify, migraxDrift, migraxSquash, migraxMerge,
 * migraxImport, migraxNew and migraxRepair.
 *
 * <p>Command options can be passed with {@code -Pmigrax.args="--allow-destructive"}.
 *
 * <p>It also packages {@code .migrax/snapshot.json} as {@code META-INF/migrax/snapshot.json},
 * for {@code migrax.drift.check} at startup.
 */
public class MigraxPlugin implements Plugin<Project> {
  /** Commands that read the entities and therefore need compiled classes. */
  private static final List<String> NEEDS_CLASSES = List.of(
      "generate", "plan", "check", "verify", "drift", "merge", "inspect");
  private static final List<String> COMMANDS = List.of(
      "generate", "migrate", "status", "plan", "check", "rollback", "lint", "verify", "drift",
      "squash", "merge", "import", "new", "repair", "inspect", "doctor");

  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("java");
    MigraxExtension extension = project.getExtensions().create("migrax", MigraxExtension.class);
    extension.getVersion().convention(pluginVersion());

    Configuration cli = project.getConfigurations().create("migrax", configuration -> {
      configuration.setVisible(false);
      configuration.setCanBeConsumed(false);
      configuration.setDescription("The Migrax command line tool.");
      configuration.defaultDependencies(dependencies -> dependencies.add(
          project.getDependencies().create("org.migrax:migrax:" + extension.getVersion().get())));
    });

    // The snapshot goes into the application, so it can check for drift when it starts
    // (migrax.drift.check): .migrax/snapshot.json as META-INF/migrax/snapshot.json, and each
    // further database's .migrax/<name>/snapshot.json next to it.
    project.getTasks().named("processResources", ProcessResources.class, task ->
        task.from(project.file(".migrax"), spec -> {
          spec.include("snapshot.json", "*/snapshot.json");
          spec.exclude("history/**", "pending/**");
          spec.into("META-INF/migrax");
        }));

    for (String command : COMMANDS) {
      String name = "migrax" + Character.toUpperCase(command.charAt(0)) + command.substring(1);
      project.getTasks().register(name, JavaExec.class, task -> {
        task.setGroup("migrax");
        task.setDescription("Runs 'migrax " + command + "'.");
        task.getMainClass().set("org.migrax.cli.Main");
        task.setClasspath(cli);
        task.setStandardInput(System.in);
        if (NEEDS_CLASSES.contains(command)) {
          task.dependsOn("classes");
        }
        task.getArgumentProviders().add(new Arguments(project, extension, command));
      });
    }
  }

  /**
   * The command line of one task. It keeps only what Gradle's configuration cache can store
   * (strings, providers, the runtime classpath as a lazy file collection), never the Project,
   * and passes the classpath in a file: a large project's classpath is longer than a Windows
   * command line may be (Apereo CAS).
   */
  static final class Arguments implements CommandLineArgumentProvider {
    private final String command;
    private final Provider<String> extra;
    private final ListProperty<String> args;
    private final String projectDir;
    private final FileCollection classpath;
    private final Provider<RegularFile> classpathFile;
    private final Property<String> packageName;
    private final Property<String> url;
    private final Property<String> user;
    private final Property<String> password;
    private final Property<String> locations;
    private final Property<String> naming;
    private final Property<String> dialect;

    Arguments(Project project, MigraxExtension extension, String command) {
      this.command = command;
      this.extra = project.getProviders().gradleProperty("migrax.args");
      this.args = extension.getArgs();
      this.projectDir = project.getProjectDir().getAbsolutePath();
      this.classpath = project.getExtensions().getByType(SourceSetContainer.class)
          .getByName(SourceSet.MAIN_SOURCE_SET_NAME).getRuntimeClasspath();
      this.classpathFile = project.getLayout().getBuildDirectory()
          .file("migrax/" + command + "-classpath.txt");
      this.packageName = extension.getPackageName();
      this.url = extension.getUrl();
      this.user = extension.getUser();
      this.password = extension.getPassword();
      this.locations = extension.getLocations();
      this.naming = extension.getNaming();
      this.dialect = extension.getDialect();
    }

    @Override
    public Iterable<String> asArguments() {
      List<String> result = new ArrayList<>();
      result.add(command);
      String more = extra.getOrNull();
      if (more != null && !more.isBlank()) {
        result.addAll(Arrays.asList(more.trim().split("\\s+")));
      }
      result.addAll(args.getOrElse(List.of()));
      result.add("--dir");
      result.add(projectDir);
      result.add("--classpath");
      result.add("@" + writeClasspath());
      option(result, "--package", packageName);
      option(result, "--url", url);
      option(result, "--user", user);
      option(result, "--password", password);
      option(result, "--locations", locations);
      option(result, "--naming", naming);
      if (!command.equals("migrate") && !command.equals("status")) {
        option(result, "--dialect", dialect);
      }
      if (System.console() == null && !result.contains("--no-input")
          && command.toLowerCase(Locale.ROOT).equals("generate")) {
        result.add("--no-input");
      }
      return result;
    }

    private String writeClasspath() {
      File file = classpathFile.get().getAsFile();
      try {
        Files.createDirectories(file.toPath().getParent());
        // Gradle lists output folders that don't exist yet (a module without sources).
        Files.writeString(file.toPath(), String.join(File.pathSeparator, classpath.getFiles()
            .stream().filter(File::exists).map(File::getAbsolutePath).toList()));
      } catch (IOException e) {
        throw new UncheckedIOException("Could not write " + file, e);
      }
      return file.getAbsolutePath();
    }
  }

  private static void option(List<String> args, String name, Property<String> value) {
    if (value.isPresent() && !value.get().isBlank()) {
      args.add(name);
      args.add(value.get());
    }
  }

  private static String pluginVersion() {
    Properties properties = new Properties();
    try (InputStream in = MigraxPlugin.class.getResourceAsStream("/migrax-gradle.properties")) {
      if (in != null) {
        properties.load(in);
      }
    } catch (IOException ignored) {
      // Fall back below.
    }
    return properties.getProperty("version", "0.20.1-SNAPSHOT");
  }
}
