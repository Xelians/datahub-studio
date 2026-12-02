package fr.xelians.xdh.studio.maven;

import de.thetaphi.forbiddenapis.Checker;
import de.thetaphi.forbiddenapis.ForbiddenApiException;
import de.thetaphi.forbiddenapis.Logger;
import de.thetaphi.forbiddenapis.ParseException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.repository.ProxySelector;
import org.eclipse.aether.repository.RemoteRepository;

/**
 * Second pass of the worker audit: checks the code a worker ships (its {@code compile} and {@code
 * runtime} dependencies) against the rules that protect the platform, {@code
 * fr/xelians/xdh/studio/audit/platform-forbidden-apis.txt} in the SDK jar: no JVM exit, no process, no thread
 * nor pool, no temporary file outside {@code WorkerContext.tempDir()}, no environment variable. The
 * rules on how the worker's own code is written (logging, paths, system properties) are not applied
 * to libraries.
 *
 * <p>A dependency is either trusted, and not checked, or checked. It is trusted when the list of
 * trusted libraries names its {@code groupId:artifactId} (or {@code groupId:*}, every artifact of
 * the group), in any version or with a version range that contains its version. Trust goes by
 * coordinates: the jar is the one Maven resolved for these coordinates. A dependency named in the
 * list but in another version is checked like any other, and the build says in which versions it
 * is trusted.
 *
 * <p>Trusting a library is trusting what it pulls: a dependency that comes to the worker through
 * a trusted library is trusted too, whatever its own coordinates. Maven keeps one path per
 * dependency, the nearest: a library the worker also declares itself comes through the worker,
 * and is checked.
 *
 * <p>The list is read from {@code trustedLibraries}, an http(s) URL (by default the file of the
 * datahub-studio repository, set by datahub-studio-worker-parent) or a local path. A downloaded
 * list is cached in the local Maven repository, one copy per URL. The download goes through the
 * proxy of the Maven settings, without its credentials. When the list cannot be downloaded, or the
 * build is offline, the cached copy is used; without a copy the pass is skipped with a warning.
 */
@Mojo(
    name = "audit-dependencies",
    defaultPhase = LifecyclePhase.PROCESS_CLASSES,
    requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
    threadSafe = true)
public class AuditDependenciesMojo extends AbstractMojo {

  static final String SIGNATURES = "fr/xelians/xdh/studio/audit/platform-forbidden-apis.txt";
  private static final String VERSIONS = "META-INF/versions/";
  private static final int TIMEOUT_MILLIS = 10_000;

  @Parameter(defaultValue = "${project}", readonly = true, required = true)
  private MavenProject project;

  @Parameter(defaultValue = "${session}", readonly = true, required = true)
  private MavenSession session;

  /**
   * Where the list of trusted libraries is read: an http(s) URL, or a local path that replaces the
   * whole list (for a build without access to the URL, never to trust a library: the signing CI
   * reads the list of the datahub-studio repository).
   */
  @Parameter(property = "xdh.audit.trusted-libraries", required = true)
  private String trustedLibraries;

  /**
   * What a dependency that breaks a rule does to the build: {@code warn} (default) lists it and
   * lets the build go on, {@code fail} fails the build, {@code skip} does not check the
   * dependencies. The rules on the code of the worker itself always fail the build. A worker is
   * signed for the platform only when its dependencies pass, whatever this setting.
   */
  @Parameter(property = "xdh.audit.dependencies", defaultValue = "warn")
  private String dependencies;

  /** Skips the pass, like the rest of the audit: for local trials only, never in CI. */
  @Parameter(property = "xdh.audit.skip", defaultValue = "false")
  private boolean skip;

  @Override
  public void execute() throws MojoExecutionException, MojoFailureException {
    if (skip) {
      getLog().info("Audit of the dependencies skipped (xdh.audit.skip)");
      return;
    }
    if (!List.of("warn", "fail", "skip").contains(dependencies)) {
      throw new MojoExecutionException("xdh.audit.dependencies must be warn, fail or skip, got: " + dependencies);
    }
    if ("skip".equals(dependencies)) {
      getLog().info("Audit of the dependencies skipped (xdh.audit.dependencies=skip)");
      return;
    }
    // A jar, or the classes directory of another module of the same reactor build
    List<Artifact> shipped =
        project.getArtifacts().stream()
            .filter(a -> Artifact.SCOPE_COMPILE.equals(a.getScope()) || Artifact.SCOPE_RUNTIME.equals(a.getScope()))
            .filter(a -> a.getFile() != null && (a.getFile().isDirectory() || a.getFile().getName().endsWith(".jar")))
            .toList();
    if (shipped.isEmpty()) {
      return;
    }

    String list = readTrustedLibraries();
    if (list == null) {
      return;
    }
    Map<String, VersionRange> trusted = parse(list);
    String signatures = readSignatures();

    List<String> refused = new ArrayList<>();
    try (URLClassLoader loader = classLoader()) {
      for (Artifact artifact : shipped) {
        String id = artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getVersion();
        String rule = trustRule(trusted, artifact);
        if (rule != null) {
          getLog().info("Trusted: " + id + " (" + rule + ")");
          continue;
        }
        String through = trustedThrough(trusted, artifact, project.getArtifacts());
        if (through != null) {
          getLog().info("Trusted: " + id + " (through " + through + ")");
          continue;
        }
        String other = otherVersions(trusted, artifact);
        if (other != null) {
          getLog().warn(id + " is trusted in other versions only (" + other + "): its code is checked."
              + " If it fails, align its version in <dependencyManagement>");
        }
        if (!check(loader, signatures, artifact.getFile(), id)) {
          refused.add(id);
        }
      }
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read the dependencies of the worker", e);
    }

    if (!refused.isEmpty()) {
      String message =
          "These dependencies call APIs that harm the platform (see the lines above): "
              + String.join(", ", refused)
              + ". Remove them (an <exclusion> for a transitive one), move to a version trusted in the list,"
              + " or propose them in audit/trusted-libraries.properties of https://github.com/Xelians/datahub-studio"
              + " with the reason of each call. Trusted libraries read from "
              + trustedLibraries;
      if ("fail".equals(dependencies)) {
        throw new MojoFailureException(message);
      }
      getLog().warn(message + ". The build goes on (xdh.audit.dependencies=warn): a worker that ships them is not signed for the platform");
    }
  }

  /**
   * Checks one jar or classes directory; logs each violation with the dependency it comes from.
   * The classes of a multi-release jar ({@code META-INF/versions/N/}) are checked apart from the
   * base ones, which they replace on recent JVMs: the checker indexes classes by name.
   */
  private boolean check(ClassLoader loader, String signatures, File file, String id)
      throws IOException, MojoExecutionException {
    if (file.isDirectory()) {
      Checker checker = checker(loader, signatures, id);
      try (Stream<Path> walk = Files.walk(file.toPath())) {
        checker.addClassesToCheck(walk.filter(f -> isClass(f.toString())).map(Path::toFile).toList());
      }
      return run(checker);
    }
    boolean ok = true;
    try (JarFile jar = new JarFile(file)) {
      // "" for the base classes, META-INF/versions/N/ for each release
      Map<String, List<JarEntry>> releases = new TreeMap<>();
      jar.stream()
          .filter(e -> isClass(e.getName()))
          .filter(e -> !e.getName().startsWith("META-INF/") || e.getName().startsWith(VERSIONS))
          .forEach(e -> releases.computeIfAbsent(release(e.getName()), r -> new ArrayList<>()).add(e));
      for (List<JarEntry> entries : releases.values()) {
        Checker checker = checker(loader, signatures, id);
        for (JarEntry entry : entries) {
          try (InputStream in = jar.getInputStream(entry)) {
            checker.addClassToCheck(in, entry.getName());
          }
        }
        ok &= run(checker);
      }
    }
    return ok;
  }

  private static boolean isClass(String name) {
    return name.endsWith(".class") && !name.endsWith("module-info.class");
  }

  private static String release(String entry) {
    return entry.startsWith(VERSIONS) ? entry.substring(0, entry.indexOf('/', VERSIONS.length()) + 1) : "";
  }

  private Checker checker(ClassLoader loader, String signatures, String id) throws IOException, MojoExecutionException {
    Logger logger =
        new Logger() {
          public void error(String msg) {
            if ("fail".equals(dependencies)) {
              getLog().error("[" + id + "] " + msg);
            } else {
              getLog().warn("[" + id + "] " + msg);
            }
          }
          public void warn(String msg) { getLog().debug("[" + id + "] " + msg); }
          public void info(String msg) { getLog().debug("[" + id + "] " + msg); }
          public void debug(String msg) { getLog().debug("[" + id + "] " + msg); }
        };
    // Classes a library refers to but does not ship (optional dependencies) are not a violation
    Checker checker =
        new Checker(logger, loader, Checker.Option.FAIL_ON_VIOLATION, Checker.Option.IGNORE_SIGNATURES_OF_MISSING_CLASSES);
    try {
      checker.parseSignaturesString(signatures);
    } catch (ParseException e) {
      throw new MojoExecutionException("Invalid signatures " + SIGNATURES, e);
    }
    return checker;
  }

  private static boolean run(Checker checker) {
    try {
      checker.run();
      return true;
    } catch (ForbiddenApiException e) {
      return false;
    }
  }

  private String readSignatures() throws MojoExecutionException {
    try (InputStream in = getClass().getClassLoader().getResourceAsStream(SIGNATURES)) {
      if (in == null) {
        throw new MojoExecutionException("Signatures not found in the SDK: " + SIGNATURES);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new MojoExecutionException("Cannot read the signatures " + SIGNATURES, e);
    }
  }

  /** All the dependencies, provided ones included: the checker resolves the supertypes through them. */
  private URLClassLoader classLoader() throws IOException {
    List<URL> urls = new ArrayList<>();
    for (Artifact a : project.getArtifacts()) {
      if (a.getFile() != null) {
        urls.add(a.getFile().toURI().toURL());
      }
    }
    return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
  }

  /** The list, or null when it cannot be read. */
  private String readTrustedLibraries() throws MojoExecutionException {
    if (!trustedLibraries.startsWith("http://") && !trustedLibraries.startsWith("https://")) {
      try {
        return Files.readString(Path.of(trustedLibraries));
      } catch (IOException e) {
        return unavailable("Cannot read " + trustedLibraries, e);
      }
    }
    Path cache = cacheFile();
    try {
      if (session.isOffline()) {
        throw new IOException("offline build");
      }
      String list = download();
      parse(list); // never cache an invalid list
      Files.createDirectories(cache.getParent());
      // Atomic, for builds running in parallel
      Path tmp = Files.createTempFile(cache.getParent(), "trusted-libraries", ".tmp");
      Files.writeString(tmp, list);
      Files.move(tmp, cache, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      getLog().info("Trusted libraries read from " + trustedLibraries);
      return list;
    } catch (IOException e) {
      if (Files.isRegularFile(cache)) {
        getLog().warn("Cannot download " + trustedLibraries + " (" + e.getMessage() + "): using the copy cached in " + cache);
        try {
          return Files.readString(cache);
        } catch (IOException ex) {
          return unavailable("Cannot read " + cache, ex);
        }
      }
      return unavailable("Cannot download " + trustedLibraries, e);
    }
  }

  private String download() throws IOException {
    URL url = new URL(trustedLibraries);
    HttpURLConnection connection = (HttpURLConnection) url.openConnection(proxy());
    connection.setConnectTimeout(TIMEOUT_MILLIS);
    connection.setReadTimeout(TIMEOUT_MILLIS);
    if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
      throw new IOException("HTTP " + connection.getResponseCode());
    }
    try (InputStream in = connection.getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The proxy Maven would use for this URL (settings.xml, nonProxyHosts included). */
  private Proxy proxy() {
    ProxySelector selector = session.getRepositorySession().getProxySelector();
    org.eclipse.aether.repository.Proxy proxy =
        selector == null ? null : selector.getProxy(new RemoteRepository.Builder("xdh-audit", "default", trustedLibraries).build());
    if (proxy == null) {
      return Proxy.NO_PROXY;
    }
    if (proxy.getAuthentication() != null) {
      getLog().warn("The credentials of the proxy " + proxy.getHost() + " are not sent: if the download fails,"
          + " set xdh.audit.trusted-libraries to a local copy of the list");
    }
    return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxy.getHost(), proxy.getPort()));
  }

  private String unavailable(String message, Exception cause) {
    getLog().warn(message + " (" + cause.getMessage() + "): dependencies not audited, the signing CI will audit them");
    return null;
  }

  /** One cached copy per URL, so that a branch or a commit never reads the list of another. */
  private Path cacheFile() throws MojoExecutionException {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(trustedLibraries.getBytes(StandardCharsets.UTF_8));
      return Path.of(session.getLocalRepository().getBasedir(), ".cache", "datahub-studio", HexFormat.of().formatHex(hash) + ".properties");
    } catch (NoSuchAlgorithmException e) {
      throw new MojoExecutionException("SHA-256 unavailable", e);
    }
  }

  /**
   * Lines {@code groupId:artifactId}, {@code *} allowed as artifactId (the whole group); {@code #}
   * starts a comment. A key alone trusts every version; {@code key = versionRange} trusts the
   * versions of a Maven range, with or without an upper bound ({@code [2.15,)} is 2.15 and later).
   * A key appears once. The map holds {@code null} for a key trusted in every version. Not
   * java.util.Properties: it would split the key on the colon.
   */
  static Map<String, VersionRange> parse(String list) throws MojoExecutionException {
    Map<String, VersionRange> trusted = new LinkedHashMap<>();
    int n = 0;
    for (String line : list.split("\\R")) {
      n++;
      line = line.strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      int eq = line.indexOf('=');
      String key = eq < 0 ? line : line.substring(0, eq).strip();
      String spec = eq < 0 ? "" : line.substring(eq + 1).strip();
      if (!key.matches("[^:*\\s]+:([^:*\\s]+|\\*)")) {
        throw new MojoExecutionException("Trusted libraries, line " + n + ": expected groupId:artifactId, or groupId:artifactId = versionRange, got: " + line);
      }
      if (trusted.containsKey(key)) {
        throw new MojoExecutionException("Trusted libraries, line " + n + ": " + key + " is already listed, merge the two ranges: " + line);
      }
      if (spec.isEmpty()) {
        trusted.put(key, null); // every version
        continue;
      }
      try {
        VersionRange range = VersionRange.createFromVersionSpec(spec);
        // A bare version is a recommendation that matches everything in Maven: say what is meant
        if (!range.hasRestrictions()) {
          throw new InvalidVersionSpecificationException(
              "write a range, such as [2.15,) for 2.15 and later or [2.15,3), or no version at all to trust every version");
        }
        trusted.put(key, range);
      } catch (InvalidVersionSpecificationException e) {
        throw new MojoExecutionException("Trusted libraries, line " + n + ": " + e.getMessage() + ": " + line);
      }
    }
    return trusted;
  }

  /** The rule that trusts the artifact, or null. */
  static String trustRule(Map<String, VersionRange> trusted, Artifact artifact) {
    var version = new DefaultArtifactVersion(artifact.getVersion());
    for (String key : keys(artifact)) {
      if (!trusted.containsKey(key)) {
        continue;
      }
      VersionRange range = trusted.get(key);
      if (range == null || range.containsVersion(version)) {
        return rule(key, range);
      }
    }
    return null;
  }

  /**
   * The trusted library through which the artifact comes to the worker, with the rule that trusts
   * it, or null. Read on the dependency trail of the artifact: the project, then each dependency
   * down to the artifact itself.
   */
  static String trustedThrough(Map<String, VersionRange> trusted, Artifact artifact, Collection<Artifact> all) {
    List<String> trail = artifact.getDependencyTrail();
    if (trail == null || trail.size() < 3) {
      return null; // a direct dependency of the worker
    }
    for (String ancestor : trail.subList(1, trail.size() - 1)) {
      for (Artifact candidate : all) {
        if (ancestor.equals(candidate.getId())) {
          String rule = trustRule(trusted, candidate);
          if (rule != null) {
            return candidate.getGroupId() + ":" + candidate.getArtifactId() + ":" + candidate.getVersion() + ", " + rule;
          }
        }
      }
    }
    return null;
  }

  /** The rules that name the artifact, whatever its version, or null. */
  static String otherVersions(Map<String, VersionRange> trusted, Artifact artifact) {
    List<String> rules = new ArrayList<>();
    for (String key : keys(artifact)) {
      if (trusted.containsKey(key)) {
        rules.add(rule(key, trusted.get(key)));
      }
    }
    return rules.isEmpty() ? null : String.join(", ", rules);
  }

  private static String rule(String key, VersionRange range) {
    return range == null ? key : key + " = " + range;
  }

  private static List<String> keys(Artifact artifact) {
    return List.of(artifact.getGroupId() + ":" + artifact.getArtifactId(), artifact.getGroupId() + ":*");
  }
}
