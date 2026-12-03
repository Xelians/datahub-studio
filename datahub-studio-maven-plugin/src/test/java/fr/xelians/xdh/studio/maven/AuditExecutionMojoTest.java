package fr.xelians.xdh.studio.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.xelians.xdh.studio.maven.AuditExecutionMojo.Coverage;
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
}
