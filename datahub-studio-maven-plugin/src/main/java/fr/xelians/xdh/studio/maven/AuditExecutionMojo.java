package fr.xelians.xdh.studio.maven;

import org.jacoco.core.tools.ExecFileLoader;
import org.jacoco.core.analysis.IMethodCoverage;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.Analyzer;
import java.util.Set;
import java.util.HashSet;
import java.util.HashMap;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

/**
 * Audit of a worker by what it does: its tests ran it under the harness of
 * datahub-studio-worker-test, which watched each execution. The goal reads what the harness
 * reported and the coverage of the tests, and passes the worker when:
 *
 * <ul>
 *   <li>every collector, transformer and sender of the module was executed at least once;
 *   <li>no execution read or wrote outside its bins and its temporary directory, started a
 *       process or left a thread running;
 *   <li>the tests cover every line of the module: what was not run was not watched.
 * </ul>
 *
 * <p>No list of methods nor of libraries: what counts is what happened, whatever the code that
 * did it. With {@code xdh.audit.attestation}, a worker that passes gets an attestation of the jar
 * this build made, for the signing CI to sign and publish next to it.
 */
@Mojo(
    name = "audit-execution",
    defaultPhase = LifecyclePhase.VERIFY,
    requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
    threadSafe = true)
public class AuditExecutionMojo extends AbstractMojo {

  private static final List<String> WORKER_TYPES =
      List.of(
          "fr.xelians.xdh.studio.collector.Collector",
          "fr.xelians.xdh.studio.transformer.Transformer",
          "fr.xelians.xdh.studio.sender.Sender");

  @Parameter(defaultValue = "${project}", readonly = true, required = true)
  private MavenProject project;

  @Parameter(defaultValue = "${plugin}", readonly = true)
  private PluginDescriptor plugin;

  @Parameter(defaultValue = "${session}", readonly = true)
  private MavenSession session;

  /** Where the harness wrote one report per execution. */
  @Parameter(defaultValue = "${project.build.directory}/xdh-execution-audit", required = true)
  private File reports;

  // For each bin-based worker, the directory-based methods of the SDK it must still declare:
  // deprecated, never called by the platform for it, so not asked to be run
  private final Map<String, Set<String>> legacyMethods = new HashMap<>();

  /** Where to write the attestation of a worker that passes; nothing is written otherwise. */
  @Parameter(property = "xdh.audit.attestation")
  private File attestation;

  // The jar to audit when the goal is called alone, after the build (xdh.audit.jar on the command
  // line): the one of the build otherwise
  private File jar;

  /** Skips the audit, like the rest: for local trials only, never in CI. */
  @Parameter(property = "xdh.audit.skip", defaultValue = "false")
  private boolean skip;

  @Override
  public void execute() throws MojoExecutionException, MojoFailureException {
    if (skip) {
      getLog().info("Audit of the executions skipped (xdh.audit.skip)");
      return;
    }
    if ("pom".equals(project.getPackaging())) {
      return;
    }
    commandLine();
    List<String> workers = workers();
    Map<String, Integer> executions = new TreeMap<>();
    workers.forEach(w -> executions.put(w, 0));
    List<String> errors = new ArrayList<>(executionErrors(workers, readReports(), executions));
    Coverage covered = readCoverage();
    errors.addAll(covered.errors());
    errors.addAll(readJar());

    executions.forEach((worker, count) -> getLog().info("Executed " + count + " time(s) under the harness: " + worker));
    if (!errors.isEmpty()) {
      String summary = project.getArtifactId() + " does not pass the audit of its executions: " + errors.size() + " point(s), see the lines above";
      errors.forEach(e -> getLog().error(e));
      throw new MojoFailureException(summary);
    }
    getLog().info(project.getArtifactId() + " passes the audit of its executions: " + workers.size() + " worker(s), " + covered.lines() + " lines covered");
    if (attestation != null) {
      writeAttestation(executions, covered.lines());
    }
  }

  /**
   * What the command line says wins over the POM. The signing CI runs the tests itself, then calls
   * this goal by its coordinates: where the reports are, which jar is audited and where the
   * attestation goes are then its choice, whatever the POM of the worker configures.
   */
  private void commandLine() {
    Properties given = session == null ? new Properties() : session.getUserProperties();
    reports = given.containsKey("xdh.audit.reports") ? new File(given.getProperty("xdh.audit.reports")) : reports;
    jar = given.containsKey("xdh.audit.jar") ? new File(given.getProperty("xdh.audit.jar")) : project.getArtifact().getFile();
    attestation = given.containsKey("xdh.audit.attestation") ? new File(given.getProperty("xdh.audit.attestation")) : attestation;
  }

  /** What the reports of the harness say against the worker; counts the executions of each worker. */
  static List<String> executionErrors(List<String> workers, List<Properties> reports, Map<String, Integer> executions) {
    List<String> errors = new ArrayList<>();
    if (workers.isEmpty()) {
      errors.add("No collector, transformer nor sender in this module: not a worker");
    }
    for (Properties report : reports) {
      String worker = report.getProperty("worker", "");
      // An execution of something else than a worker of this module (a test double) says nothing of it
      if (!workers.contains(worker)) {
        continue;
      }
      // Run without the settings datahub-studio-worker-parent gives to the tests: watched in part only
      if (!Boolean.parseBoolean(report.getProperty("complete"))) {
        String error = worker + " (" + report.getProperty("kind") + "): executed without the audited file system or with another java.io.tmpdir"
            + " (the argLine of Surefire and Failsafe must keep the one of datahub-studio-worker-parent): the execution does not count";
        if (!errors.contains(error)) {
          errors.add(error);
        }
        continue;
      }
      executions.merge(worker, 1, Integer::sum);
      int violations = Integer.parseInt(report.getProperty("violations", "0"));
      for (int i = 1; i <= violations; i++) {
        String error = worker + " (" + report.getProperty("kind") + "): " + report.getProperty("violation." + i);
        if (!errors.contains(error)) {
          errors.add(error);
        }
      }
    }
    for (String worker : workers) {
      if (executions.getOrDefault(worker, 0) == 0) {
        errors.add(worker + " was never executed under the harness (WorkerHarness of datahub-studio-worker-test): nothing says what it does");
      }
    }
    return errors;
  }

  /** The lines covered, and one error per class that has lines no execution under the harness ran. */
  record Coverage(long lines, List<String> errors) {}

  /**
   * @param classes for each class of the module, the lines no execution ran and the lines one ran
   */
  static Coverage coverage(Map<String, long[]> classes) {
    List<String> errors = new ArrayList<>();
    long lines = 0;
    for (Map.Entry<String, long[]> type : new TreeMap<>(classes).entrySet()) {
      long missed = type.getValue()[0];
      long covered = type.getValue()[1];
      lines += covered;
      if (missed > 0) {
        errors.add(type.getKey() + ": " + missed + " line(s) out of " + (missed + covered)
            + " are not run under the harness. Every line is run through collect, transform or send: what is not run there is not watched");
      }
    }
    return new Coverage(lines, errors);
  }

  /**
   * The lines of the module the executions under the harness ran: the harness records what each
   * of them runs (JaCoCo), apart from what the other tests run.
   */
  private Coverage readCoverage() throws MojoExecutionException {
    File classes = new File(project.getBuild().getOutputDirectory());
    ExecFileLoader recorded = new ExecFileLoader();
    int files = 0;
    try {
      if (reports.isDirectory()) {
        try (Stream<Path> found = Files.list(reports.toPath())) {
          for (Path file : found.filter(f -> f.toString().endsWith(".exec")).sorted().toList()) {
            recorded.load(file.toFile());
            files++;
          }
        }
      }
      if (files == 0) {
        return new Coverage(0, List.of("No line recorded under the harness: the tests did not run under JaCoCo (the argLine of datahub-studio-worker-parent), or there is no test"));
      }
      CoverageBuilder builder = new CoverageBuilder();
      new Analyzer(recorded.getExecutionDataStore(), builder).analyzeAll(classes);
      Map<String, long[]> lines = new TreeMap<>();
      for (IClassCoverage type : builder.getClasses()) {
        String name = type.getName().replace('/', '.');
        Set<String> skipped = legacyMethods.getOrDefault(name, Set.of());
        long missed = 0;
        long covered = 0;
        for (IMethodCoverage method : type.getMethods()) {
          if (skipped.contains(method.getName() + method.getDesc())) {
            continue;
          }
          missed += method.getLineCounter().getMissedCount();
          covered += method.getLineCounter().getCoveredCount();
        }
        if (missed + covered > 0) {
          lines.put(name, new long[] {missed, covered});
        }
      }
      return coverage(lines);
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read what the harness recorded in " + reports, e);
    }
  }

  /**
   * What the jar holds that was not audited. Each class of the jar is, byte for byte, either a
   * class of the module (the ones the executions ran) or a class of a dependency the worker
   * declares: nothing is added to the jar after the tests, and no class is replaced.
   *
   * @param jar the jar the build made
   * @param classes the directory of the compiled classes of the module
   * @param dependencies the jars of the dependencies the worker ships or is given
   */
  static List<String> jarErrors(File jar, Path classes, List<File> dependencies) throws IOException {
    Map<String, Set<String>> known = new HashMap<>();
    for (File dependency : dependencies) {
      if (!dependency.isFile()) {
        continue;
      }
      try (ZipFile zip = new ZipFile(dependency)) {
        for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
          if (entry.getName().endsWith(".class")) {
            try (InputStream in = zip.getInputStream(entry)) {
              known.computeIfAbsent(entry.getName(), n -> new HashSet<>()).add(sha256(in));
            }
          }
        }
      }
    }
    List<String> errors = new ArrayList<>();
    try (ZipFile zip = new ZipFile(jar)) {
      for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
        String name = entry.getName();
        if (!name.endsWith(".class")) {
          continue;
        }
        String content;
        try (InputStream in = zip.getInputStream(entry)) {
          content = sha256(in);
        }
        Path own = classes.resolve(name).normalize();
        boolean audited = own.startsWith(classes) && Files.isRegularFile(own);
        if (audited) {
          try (InputStream in = Files.newInputStream(own)) {
            audited = content.equals(sha256(in));
          }
        }
        if (!audited && !known.getOrDefault(name, Set.of()).contains(content)) {
          errors.add(jar.getName() + " holds " + name + ", which is neither a class of the module as it was audited nor a class of a declared dependency:"
              + " nothing is added to the jar after the tests, and a library is shipped as it is (not relocated, not rewritten)");
        }
      }
    }
    return errors;
  }

  private List<String> readJar() throws MojoExecutionException {
    if (jar == null || !jar.isFile()) {
      return List.of("No jar to audit: the goal runs after the package phase (mvn verify), or with xdh.audit.jar");
    }
    List<File> dependencies = new ArrayList<>();
    for (org.apache.maven.artifact.Artifact artifact : project.getArtifacts()) {
      if (artifact.getFile() != null) {
        dependencies.add(artifact.getFile());
      }
    }
    try {
      return jarErrors(jar, Path.of(project.getBuild().getOutputDirectory()), dependencies);
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read " + jar, e);
    }
  }

  private static String sha256(InputStream in) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[1 << 16];
      for (int n; (n = in.read(buffer)) > 0; ) {
        digest.update(buffer, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private List<Properties> readReports() throws MojoExecutionException {
    List<Properties> read = new ArrayList<>();
    if (!reports.isDirectory()) {
      return read;
    }
    try (Stream<Path> files = Files.list(reports.toPath())) {
      for (Path file : files.filter(f -> f.toString().endsWith(".properties")).sorted().toList()) {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
          properties.load(in);
        }
        read.add(properties);
      }
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read the reports of the harness in " + reports, e);
    }
    return read;
  }

  /** The concrete collectors, transformers and senders among the classes of the module. */
  private List<String> workers() throws MojoExecutionException {
    Path classes = Path.of(project.getBuild().getOutputDirectory());
    if (!Files.isDirectory(classes)) {
      return List.of();
    }
    List<String> workers = new ArrayList<>();
    try {
      List<URL> urls = new ArrayList<>();
      for (String element : project.getCompileClasspathElements()) {
        urls.add(new File(element).toURI().toURL());
      }
      try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
          Stream<Path> files = Files.walk(classes)) {
        List<Class<?>> types = new ArrayList<>();
        for (String type : WORKER_TYPES) {
          try {
            types.add(Class.forName(type, false, loader));
          } catch (ClassNotFoundException e) {
            // an SDK without this kind of worker
          }
        }
        for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
          String name = classes.relativize(file).toString().replace(File.separatorChar, '.').replaceAll("\\.class$", "");
          if (name.equals("module-info") || name.endsWith("package-info")) {
            continue;
          }
          try {
            Class<?> candidate = Class.forName(name, false, loader);
            boolean concrete = !candidate.isInterface() && !java.lang.reflect.Modifier.isAbstract(candidate.getModifiers());
            if (concrete && types.stream().anyMatch(t -> t.isAssignableFrom(candidate))) {
              workers.add(name);
              legacyMethods.put(name, legacyMethods(candidate, types));
            }
          } catch (ClassNotFoundException | LinkageError e) {
            getLog().debug("Not loaded, not a worker: " + name + " (" + e + ")");
          }
        }
      }
    } catch (Exception e) {
      throw new MojoExecutionException("Cannot read the classes of the worker in " + classes, e);
    }
    return workers;
  }

  /**
   * The deprecated methods of the SDK a worker declares besides the bin-based one of the same
   * name: empty for a directory-based worker, whose deprecated method is the one that runs.
   */
  private static Set<String> legacyMethods(Class<?> worker, List<Class<?>> types) {
    Set<String> deprecated = new HashSet<>();
    Set<String> names = new HashSet<>();
    for (Class<?> type : types) {
      if (!type.isAssignableFrom(worker)) {
        continue;
      }
      for (java.lang.reflect.Method method : type.getMethods()) {
        if (method.isAnnotationPresent(Deprecated.class)) {
          deprecated.add(method.getName() + java.lang.invoke.MethodType.methodType(method.getReturnType(), method.getParameterTypes()).toMethodDescriptorString());
          names.add(method.getName());
        }
      }
    }
    boolean binBased = false;
    Set<String> declared = new HashSet<>();
    for (java.lang.reflect.Method method : worker.getDeclaredMethods()) {
      if (method.isSynthetic() || method.isBridge()) {
        continue;
      }
      String signature = method.getName() + java.lang.invoke.MethodType.methodType(method.getReturnType(), method.getParameterTypes()).toMethodDescriptorString();
      if (deprecated.contains(signature)) {
        declared.add(signature);
      } else if (names.contains(method.getName())) {
        binBased = true;
      }
    }
    return binBased ? declared : Set.of();
  }

  private void writeAttestation(Map<String, Integer> executions, long lines) throws MojoExecutionException {
    if (jar == null || !jar.isFile()) {
      throw new MojoExecutionException("No jar to attest: run the goal after the package phase (mvn verify)");
    }
    String auditor = plugin == null ? "unknown" : plugin.getGroupId() + ":" + plugin.getArtifactId() + ":" + plugin.getVersion();
    StringBuilder workers = new StringBuilder();
    executions.forEach(
        (worker, count) ->
            workers.append(workers.length() == 0 ? "" : ",").append("\n    { \"class\": \"").append(json(worker)).append("\", \"executions\": ").append(count).append(" }"));
    String json =
        "{\n"
            + "  \"artifact\": \"" + json(project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion()) + "\",\n"
            + "  \"file\": \"" + json(jar.getName()) + "\",\n"
            + "  \"sha256\": \"" + sha256(jar) + "\",\n"
            + "  \"auditor\": \"" + json(auditor) + "\",\n"
            + "  \"workers\": [" + workers + "\n  ],\n"
            + "  \"linesCovered\": " + lines + ",\n"
            + "  \"coverage\": \"100%\",\n"
            + "  \"auditedAt\": \"" + Instant.now().truncatedTo(ChronoUnit.SECONDS) + "\"\n"
            + "}\n";
    try {
      if (attestation.getAbsoluteFile().getParentFile() != null) {
        Files.createDirectories(attestation.getAbsoluteFile().getParentFile().toPath());
      }
      Files.writeString(attestation.toPath(), json);
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot write the attestation to " + attestation, e);
    }
    getLog().info("Attestation of " + jar.getName() + " written to " + attestation);
  }

  static String json(String value) {
    StringBuilder escaped = new StringBuilder();
    for (char c : value.toCharArray()) {
      if (c == '"' || c == '\\') {
        escaped.append('\\').append(c);
      } else if (c < 0x20) {
        escaped.append(String.format("\\u%04x", (int) c));
      } else {
        escaped.append(c);
      }
    }
    return escaped.toString();
  }

  private static String sha256(File file) throws MojoExecutionException {
    try (InputStream in = Files.newInputStream(file.toPath())) {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[1 << 16];
      for (int n; (n = in.read(buffer)) > 0; ) {
        digest.update(buffer, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (IOException | NoSuchAlgorithmException e) {
      throw new MojoExecutionException("Cannot hash " + file, e);
    }
  }
}
