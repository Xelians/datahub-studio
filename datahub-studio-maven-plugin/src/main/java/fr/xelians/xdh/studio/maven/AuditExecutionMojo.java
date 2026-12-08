package fr.xelians.xdh.studio.maven;

import fr.xelians.xdh.studio.audit.Unwatched;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumSet;
import java.util.stream.Collectors;
import org.jacoco.core.tools.ExecFileLoader;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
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
 *   <li>the tests cover every line of the module: what was not run was not watched. A method
 *       declared {@link Unwatched} is left out, once its declaration is checked, and named in the
 *       attestation.
 * </ul>
 *
 * <p>No list of methods nor of libraries: what counts is what happened, whatever the code that
 * did it. With {@code xdh.audit.attestation}, a worker that passes gets an attestation of the jar
 * this build made, for the signing CI to sign and publish next to it.
 */
@Mojo(
    name = "audit-execution",
    defaultPhase = LifecyclePhase.VERIFY,
    requiresDependencyResolution = ResolutionScope.COMPILE,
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

  /** Where the harness wrote one report per execution. */
  @Parameter(defaultValue = "${project.build.directory}/xdh-execution-audit", required = true)
  private File reports;

  // For each bin-based worker, the directory-based methods of the SDK it must still declare:
  // deprecated, never called by the platform for it, so not asked to be run
  private final Map<String, Set<String>> legacyMethods = new HashMap<>();

  private static final String UNWATCHED = Type.getDescriptor(Unwatched.class);

  /** The kinds of {@link Unwatched} this build accepts, separated by commas. */
  @Parameter(property = "xdh.audit.unwatched", defaultValue = "NEVER_CALLED")
  private String unwatchedKinds;

  // For each class of the module, its methods declared @Unwatched, by name and descriptor
  private final Map<String, Map<String, Declared>> unwatched = new TreeMap<>();
  private final List<String> declarationErrors = new ArrayList<>();

  /** Where to write the attestation of a worker that passes; nothing is written otherwise. */
  @Parameter(property = "xdh.audit.attestation")
  private File attestation;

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
    Set<Unwatched.Kind> accepted = acceptedKinds(unwatchedKinds);
    List<String> workers = workers(accepted);
    Map<String, Integer> executions = new TreeMap<>();
    workers.forEach(w -> executions.put(w, 0));
    List<String> errors = new ArrayList<>(executionErrors(workers, readReports(), executions));
    errors.addAll(declarationErrors);
    Coverage covered = readCoverage();
    errors.addAll(covered.errors());
    List<Declared> declared = unwatched.values().stream().flatMap(m -> m.values().stream()).toList();
    declared.forEach(d -> getLog().info("Unwatched, " + d.kind() + ": " + d.signature() + " - " + d.reason()));

    executions.forEach((worker, count) -> getLog().info("Executed " + count + " time(s) under the harness: " + worker));
    if (!errors.isEmpty()) {
      String summary = project.getArtifactId() + " does not pass the audit of its executions: " + errors.size() + " point(s), see the lines above";
      errors.forEach(e -> getLog().error(e));
      throw new MojoFailureException(summary);
    }
    getLog().info(project.getArtifactId() + " passes the audit of its executions: " + workers.size() + " worker(s), " + covered.lines() + " lines covered");
    if (attestation != null) {
      writeAttestation(executions, covered.lines(), declared);
    }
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
      List<String> runErrors = new ArrayList<>();
      for (IClassCoverage type : builder.getClasses()) {
        String name = type.getName().replace('/', '.');
        Set<String> skipped = legacyMethods.getOrDefault(name, Set.of());
        Map<String, Declared> declared = unwatched.getOrDefault(name, Map.of());
        long missed = 0;
        long covered = 0;
        for (IMethodCoverage method : type.getMethods()) {
          if (skipped.contains(method.getName() + method.getDesc())) {
            continue;
          }
          Declared d = declared.get(method.getName() + method.getDesc());
          if (d != null) {
            if (method.getLineCounter().getCoveredCount() > 0) {
              runErrors.add(d.signature() + ": declared @Unwatched(" + d.kind() + ") but run under the harness: it is watched, remove @Unwatched");
            }
            continue;
          }
          missed += method.getLineCounter().getMissedCount();
          covered += method.getLineCounter().getCoveredCount();
        }
        if (missed + covered > 0) {
          lines.put(name, new long[] {missed, covered});
        }
      }
      Coverage coverage = coverage(lines);
      runErrors.addAll(coverage.errors());
      return new Coverage(coverage.lines(), runErrors);
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read what the harness recorded in " + reports, e);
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

  /**
   * The concrete collectors, transformers and senders among the classes of the module; reads on
   * the way the methods of every class declared {@link Unwatched}, and checks them.
   */
  private List<String> workers(Set<Unwatched.Kind> accepted) throws MojoExecutionException {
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
            List<Declared> declared = unwatched(Files.readAllBytes(file));
            for (Declared d : declared) {
              unwatched.computeIfAbsent(name, k -> new TreeMap<>()).put(d.method() + d.descriptor(), d);
              declarationErrors.addAll(declarationErrors(candidate, d, accepted));
            }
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

  /** A method declared {@link Unwatched}, as the bytecode gives it. */
  record Declared(String type, String method, String descriptor, String kind, String reason) {
    /** The method as a reader writes it: {@code a.B$1.check(X509Certificate[], String)}. */
    String signature() {
      return type + "." + method + Arrays.stream(Type.getArgumentTypes(descriptor))
          .map(t -> t.getClassName().substring(t.getClassName().lastIndexOf('.') + 1))
          .collect(Collectors.joining(", ", "(", ")"));
    }
  }

  /** The methods of a class declared {@link Unwatched}: retained in the class file only. */
  static List<Declared> unwatched(byte[] classFile) {
    List<Declared> found = new ArrayList<>();
    ClassReader reader = new ClassReader(classFile);
    String type = reader.getClassName().replace('/', '.');
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(int access, String method, String descriptor, String signature, String[] exceptions) {
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                if (!UNWATCHED.equals(annotation)) {
                  return null;
                }
                String[] values = new String[2];
                return new AnnotationVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitEnum(String name, String enumDescriptor, String value) {
                    values[0] = value;
                  }

                  @Override
                  public void visit(String name, Object value) {
                    values[1] = String.valueOf(value);
                  }

                  @Override
                  public void visitEnd() {
                    found.add(new Declared(type, method, descriptor, values[0], values[1]));
                  }
                };
              }
            };
          }
        },
        ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return found;
  }

  /** What is wrong with a declaration, whatever the executions: the run itself is checked with the coverage. */
  static List<String> declarationErrors(Class<?> type, Declared declared, Set<Unwatched.Kind> accepted) {
    List<String> errors = new ArrayList<>();
    String prefix = declared.signature() + ": @Unwatched(" + declared.kind() + ") ";
    if (declared.reason() == null || declared.reason().isBlank()) {
      errors.add(prefix + "without a reason: say why, for the one who signs the attestation");
    }
    Unwatched.Kind kind = Unwatched.Kind.valueOf(declared.kind());
    if (!accepted.contains(kind)) {
      errors.add(prefix + "is not accepted by this build (xdh.audit.unwatched=" + accepted.stream().map(Enum::name).collect(Collectors.joining(",")) + ")");
    }
    if (kind == Unwatched.Kind.NEVER_CALLED && !overrides(type, declared)) {
      errors.add(prefix + "but it overrides no method of a supertype: a method nobody calls is dead code, delete it");
    }
    return errors;
  }

  /** Whether the method overrides or implements a method of a supertype of its class. */
  private static boolean overrides(Class<?> type, Declared declared) {
    Method own = Arrays.stream(type.getDeclaredMethods())
        .filter(m -> m.getName().equals(declared.method()) && Type.getMethodDescriptor(m).equals(declared.descriptor()))
        .findFirst()
        .orElse(null);
    if (own == null || Modifier.isStatic(own.getModifiers()) || Modifier.isPrivate(own.getModifiers())) {
      return false;
    }
    Deque<Class<?>> supertypes = new ArrayDeque<>(Arrays.asList(type.getInterfaces()));
    if (type.getSuperclass() != null) {
      supertypes.add(type.getSuperclass());
    }
    while (!supertypes.isEmpty()) {
      Class<?> supertype = supertypes.pop();
      try {
        Method inherited = supertype.getDeclaredMethod(own.getName(), own.getParameterTypes());
        if (!Modifier.isStatic(inherited.getModifiers()) && !Modifier.isPrivate(inherited.getModifiers())) {
          return true;
        }
      } catch (NoSuchMethodException e) {
        // not declared here: further up
      }
      supertypes.addAll(Arrays.asList(supertype.getInterfaces()));
      if (supertype.getSuperclass() != null) {
        supertypes.add(supertype.getSuperclass());
      }
    }
    return false;
  }

  static Set<Unwatched.Kind> acceptedKinds(String kinds) throws MojoExecutionException {
    Set<Unwatched.Kind> accepted = EnumSet.noneOf(Unwatched.Kind.class);
    for (String kind : kinds == null ? new String[0] : kinds.split(",")) {
      if (kind.isBlank()) {
        continue;
      }
      try {
        accepted.add(Unwatched.Kind.valueOf(kind.trim()));
      } catch (IllegalArgumentException e) {
        throw new MojoExecutionException("xdh.audit.unwatched: unknown kind " + kind.trim() + ", expected among " + Arrays.toString(Unwatched.Kind.values()));
      }
    }
    return accepted;
  }

  private void writeAttestation(Map<String, Integer> executions, long lines, List<Declared> declared) throws MojoExecutionException {
    File jar = project.getArtifact().getFile();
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
            + "  \"coverage\": \"" + (declared.isEmpty() ? "100%" : "100% of the watched lines") + "\",\n"
            + "  \"unwatched\": [" + unwatchedJson(declared) + "],\n"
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

  private static String unwatchedJson(List<Declared> declared) {
    return declared.stream()
        .map(d -> "\n    { \"method\": \"" + json(d.signature()) + "\", \"kind\": \"" + d.kind() + "\", \"reason\": \"" + json(d.reason()) + "\" }")
        .collect(Collectors.joining(",")) + (declared.isEmpty() ? "" : "\n  ");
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
