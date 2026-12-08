package fr.xelians.xdh.studio.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static fr.xelians.xdh.studio.audit.Unwatched.Kind.NEVER_CALLED;
import static fr.xelians.xdh.studio.audit.Unwatched.Kind.NOT_REPRODUCIBLE;
import static org.junit.jupiter.api.Assertions.assertThrows;

import fr.xelians.xdh.studio.audit.Unwatched;
import fr.xelians.xdh.studio.maven.AuditExecutionMojo.Coverage;
import fr.xelians.xdh.studio.maven.AuditExecutionMojo.Declared;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.Set;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.X509Certificate;
import org.apache.maven.plugin.MojoExecutionException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The verdict on a worker, from what the harness reported and what the tests covered. */
class AuditExecutionMojoTest {

  private static Properties report(String worker, String kind, String... violations) {
    Properties report = new Properties();
    report.setProperty("worker", worker);
    report.setProperty("kind", kind);
    report.setProperty("complete", "true");
    report.setProperty("violations", Integer.toString(violations.length));
    for (int i = 0; i < violations.length; i++) {
      report.setProperty("violation." + (i + 1), violations[i]);
    }
    return report;
  }

  @Test
  void everyWorkerExecutedAndCleanPasses() {
    Map<String, Integer> executions = new HashMap<>();

    List<String> errors =
        AuditExecutionMojo.executionErrors(
            List.of("a.Collect", "a.Send"),
            List.of(report("a.Collect", "collect"), report("a.Send", "send"), report("a.Send", "send")),
            executions);

    assertEquals(List.of(), errors);
    assertEquals(Map.of("a.Collect", 1, "a.Send", 2), executions);
  }

  @Test
  void aWorkerNeverExecutedIsRefused() {
    List<String> errors =
        AuditExecutionMojo.executionErrors(List.of("a.Collect", "a.Send"), List.of(report("a.Collect", "collect")), new HashMap<>());

    assertEquals(1, errors.size());
    assertTrue(errors.get(0).startsWith("a.Send was never executed under the harness"), errors.get(0));
  }

  @Test
  void oneExecutionThatBreaksARuleIsEnough() {
    List<String> errors =
        AuditExecutionMojo.executionErrors(
            List.of("a.Send"),
            List.of(report("a.Send", "send"), report("a.Send", "send", "process started: /bin/sh"), report("a.Send", "send", "process started: /bin/sh")),
            new HashMap<>());

    assertEquals(List.of("a.Send (send): process started: /bin/sh"), errors);
  }

  @Test
  void anExecutionOfATestDoubleSaysNothingOfTheWorker() {
    List<String> errors =
        AuditExecutionMojo.executionErrors(List.of("a.Send"), List.of(report("a.SendTest$1", "send", "process started: x")), new HashMap<>());

    assertEquals(1, errors.size());
    assertTrue(errors.get(0).startsWith("a.Send was never executed"), errors.get(0));
  }

  @Test
  void aModuleWithoutWorkerIsNotAWorker() {
    assertEquals(
        List.of("No collector, transformer nor sender in this module: not a worker"),
        AuditExecutionMojo.executionErrors(List.of(), List.of(), new HashMap<>()));
  }

  @Test
  void everyLineIsRunUnderTheHarness() {
    Coverage full = AuditExecutionMojo.coverage(Map.of("a.Collect", new long[] {0, 12}, "a.Send", new long[] {0, 4}));
    Coverage partial = AuditExecutionMojo.coverage(Map.of("a.Collect", new long[] {0, 12}, "a.Send", new long[] {3, 1}));

    assertEquals(new Coverage(16, List.of()), full);
    assertEquals(13, partial.lines());
    assertEquals(1, partial.errors().size());
    assertTrue(partial.errors().get(0).startsWith("a.Send: 3 line(s) out of 4 are not run under the harness"), partial.errors().get(0));
  }

  // --- @Unwatched

  /** The case that asked for it: the methods of a trust manager HttpClient never calls. */
  static final X509ExtendedTrustManager TRUST_ALL = new X509ExtendedTrustManager() {
    @Unwatched(kind = NEVER_CALLED, reason = "HttpClient checks the server through SSLEngine only")
    public void checkServerTrusted(X509Certificate[] chain, String authType) { }
    @Unwatched(kind = NEVER_CALLED, reason = "HttpClient checks the server through SSLEngine only")
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) { }
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
    public void checkClientTrusted(X509Certificate[] chain, String authType) { }
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) { }
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
  };

  static class Declarations implements Runnable {
    @Unwatched(kind = NEVER_CALLED, reason = "required by Runnable")
    public void run() { }

    @Unwatched(kind = NEVER_CALLED, reason = "nobody")
    void nobodyCallsIt() { }

    @Unwatched(kind = NOT_REPRODUCIBLE, reason = " ")
    void atTheStopOfThePlatform() { }

    @Override
    public String toString() {
      return "not declared";
    }
  }

  static class Inheriting extends Declarations {
    @Override
    @Unwatched(kind = NEVER_CALLED, reason = "required by Runnable, two levels up")
    public void run() { }
  }

  private static List<Declared> declared(Class<?> type) throws Exception {
    // relative to the package: Outer$Nested.class, Outer$1.class
    try (InputStream in = type.getResourceAsStream(type.getName().substring(type.getName().lastIndexOf('.') + 1) + ".class")) {
      return AuditExecutionMojo.unwatched(in.readAllBytes());
    }
  }

  private static Declared declared(Class<?> type, String method) throws Exception {
    return declared(type).stream().filter(d -> d.method().equals(method)).findFirst().orElseThrow();
  }

  @Test
  void unwatchedReadFromTheClassFile() throws Exception {
    List<Declared> found = declared(TRUST_ALL.getClass());

    assertEquals(2, found.size());
    Declared first = found.get(0);
    assertEquals(TRUST_ALL.getClass().getName(), first.type());
    assertEquals("NEVER_CALLED", first.kind());
    assertEquals("HttpClient checks the server through SSLEngine only", first.reason());
    assertEquals(TRUST_ALL.getClass().getName() + ".checkServerTrusted(X509Certificate[], String)", first.signature());
  }

  @Test
  void neverCalledThatOverridesIsAccepted() throws Exception {
    Set<Unwatched.Kind> byDefault = EnumSet.of(NEVER_CALLED);
    for (Declared d : declared(TRUST_ALL.getClass())) {
      assertEquals(List.of(), AuditExecutionMojo.declarationErrors(TRUST_ALL.getClass(), d, byDefault));
    }
    assertEquals(List.of(), AuditExecutionMojo.declarationErrors(Declarations.class, declared(Declarations.class, "run"), byDefault));
    assertEquals(List.of(), AuditExecutionMojo.declarationErrors(Inheriting.class, declared(Inheriting.class, "run"), byDefault));
  }

  @Test
  void neverCalledThatOverridesNothingIsDeadCode() throws Exception {
    List<String> errors = AuditExecutionMojo.declarationErrors(Declarations.class, declared(Declarations.class, "nobodyCallsIt"), EnumSet.of(NEVER_CALLED));

    assertEquals(List.of(Declarations.class.getName() + ".nobodyCallsIt(): @Unwatched(NEVER_CALLED) but it overrides no method of a supertype:"
        + " a method nobody calls is dead code, delete it"), errors);
  }

  @Test
  void aKindTheBuildDoesNotAcceptAndABlankReasonAreRefused() throws Exception {
    Declared stop = declared(Declarations.class, "atTheStopOfThePlatform");

    List<String> errors = AuditExecutionMojo.declarationErrors(Declarations.class, stop, EnumSet.of(NEVER_CALLED));

    String prefix = Declarations.class.getName() + ".atTheStopOfThePlatform(): @Unwatched(NOT_REPRODUCIBLE) ";
    assertEquals(List.of(prefix + "without a reason: say why, for the one who signs the attestation",
        prefix + "is not accepted by this build (xdh.audit.unwatched=NEVER_CALLED)"), errors);
    assertEquals(1, AuditExecutionMojo.declarationErrors(Declarations.class, stop, EnumSet.allOf(Unwatched.Kind.class)).size());
  }

  @Test
  void acceptedKindsFromTheProperty() throws Exception {
    assertEquals(EnumSet.of(NEVER_CALLED), AuditExecutionMojo.acceptedKinds("NEVER_CALLED"));
    assertEquals(EnumSet.allOf(Unwatched.Kind.class), AuditExecutionMojo.acceptedKinds(" NEVER_CALLED , NOT_REPRODUCIBLE "));
    assertEquals(EnumSet.noneOf(Unwatched.Kind.class), AuditExecutionMojo.acceptedKinds(""));
    assertThrows(MojoExecutionException.class, () -> AuditExecutionMojo.acceptedKinds("WHATEVER"));
  }
}
