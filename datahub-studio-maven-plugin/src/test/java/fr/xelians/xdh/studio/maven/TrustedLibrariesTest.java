package fr.xelians.xdh.studio.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.artifact.versioning.VersionRange;
import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.Test;

/** The list of trusted libraries: its format, and how an artifact matches it. */
class TrustedLibrariesTest {

  private static DefaultArtifact artifact(String g, String a, String v) {
    return new DefaultArtifact(g, a, v, "compile", "jar", null, new DefaultArtifactHandler("jar"));
  }

  @Test
  void theListOfTheRepositoryIsValid() throws Exception {
    assertTrue(AuditDependenciesMojo.parse(Files.readString(Path.of("../audit/trusted-libraries.properties"))).size() > 0);
  }

  @Test
  void matchesByCoordinatesAndRange() throws Exception {
    Map<String, VersionRange> trusted =
        AuditDependenciesMojo.parse("# comment\n\ncommons-io:commons-io = [2.15,3)\norg.apache.poi:* = [5.4.1,6)\n");
    assertEquals("commons-io:commons-io = [2.15,3)", AuditDependenciesMojo.trustRule(trusted, artifact("commons-io", "commons-io", "2.20.0")));
    assertEquals("org.apache.poi:* = [5.4.1,6)", AuditDependenciesMojo.trustRule(trusted, artifact("org.apache.poi", "poi-ooxml", "5.4.1")));
    assertNull(AuditDependenciesMojo.trustRule(trusted, artifact("commons-io", "commons-io", "2.11.0")));
    assertNull(AuditDependenciesMojo.trustRule(trusted, artifact("commons-io", "commons-io", "3.0")));
    assertEquals("commons-io:commons-io = [2.15,3)", AuditDependenciesMojo.otherVersions(trusted, artifact("commons-io", "commons-io", "2.11.0")));
    assertNull(AuditDependenciesMojo.otherVersions(trusted, artifact("org.other", "lib", "1.0")));
  }

  @Test
  void trustsAGroupOrALibraryInEveryVersionOrFromAVersion() throws Exception {
    Map<String, VersionRange> trusted =
        AuditDependenciesMojo.parse("org.apache.commons:*\ncom.google.guava:guava =\ncommons-io:commons-io = [2.15,)\n");
    assertEquals("org.apache.commons:*", AuditDependenciesMojo.trustRule(trusted, artifact("org.apache.commons", "commons-lang3", "3.0")));
    assertEquals("org.apache.commons:*", AuditDependenciesMojo.trustRule(trusted, artifact("org.apache.commons", "commons-text", "9.9")));
    assertEquals("com.google.guava:guava", AuditDependenciesMojo.trustRule(trusted, artifact("com.google.guava", "guava", "33.3.1-jre")));
    assertEquals("commons-io:commons-io = [2.15,)", AuditDependenciesMojo.trustRule(trusted, artifact("commons-io", "commons-io", "3.0")));
    assertNull(AuditDependenciesMojo.trustRule(trusted, artifact("commons-io", "commons-io", "2.11.0")));
    // the group is trusted, not the groups that start like it
    assertNull(AuditDependenciesMojo.trustRule(trusted, artifact("org.apache.commons.other", "lib", "1.0")));
    assertNull(AuditDependenciesMojo.trustRule(trusted, artifact("com.google.guava", "failureaccess", "1.0")));
    // an artifact in a trusted version is not reported as trusted in other versions only
    assertEquals("commons-io:commons-io = [2.15,)", AuditDependenciesMojo.otherVersions(trusted, artifact("commons-io", "commons-io", "2.11.0")));
  }

  @Test
  void trustsWhatATrustedLibraryPulls() throws Exception {
    Map<String, VersionRange> trusted = AuditDependenciesMojo.parse("org.apache.tika:*\n");
    DefaultArtifact worker = artifact("fr.example", "worker-lib", "1.0");
    DefaultArtifact tika = artifact("org.apache.tika", "tika-parsers", "2.6.0");
    DefaultArtifact pulledByTika = artifact("com.github.junrar", "junrar", "7.5.2");
    DefaultArtifact pulledDeeper = artifact("net.byteseek", "byteseek", "2.0.3");
    DefaultArtifact pulledByWorker = artifact("org.example", "other", "1.0");
    String project = "fr.example:worker:jar:1.0";
    tika.setDependencyTrail(List.of(project, tika.getId()));
    worker.setDependencyTrail(List.of(project, worker.getId()));
    pulledByTika.setDependencyTrail(List.of(project, tika.getId(), pulledByTika.getId()));
    pulledDeeper.setDependencyTrail(List.of(project, worker.getId(), tika.getId(), pulledByTika.getId(), pulledDeeper.getId()));
    pulledByWorker.setDependencyTrail(List.of(project, worker.getId(), pulledByWorker.getId()));
    List<org.apache.maven.artifact.Artifact> all = List.of(worker, tika, pulledByTika, pulledDeeper, pulledByWorker);

    assertEquals("org.apache.tika:tika-parsers:2.6.0, org.apache.tika:*", AuditDependenciesMojo.trustedThrough(trusted, pulledByTika, all));
    assertEquals("org.apache.tika:tika-parsers:2.6.0, org.apache.tika:*", AuditDependenciesMojo.trustedThrough(trusted, pulledDeeper, all));
    // not through a trusted library: a direct dependency, and what an untrusted library pulls
    assertNull(AuditDependenciesMojo.trustedThrough(trusted, worker, all));
    assertNull(AuditDependenciesMojo.trustedThrough(trusted, pulledByWorker, all));
    // the trusted library itself is trusted by its own rule, not through another
    assertNull(AuditDependenciesMojo.trustedThrough(trusted, tika, all));
  }

  @Test
  void refusesAnEntryThatDoesNotSayWhatItTrusts() {
    for (String line : new String[] {
        "commons-io:commons-io = 2.20.0", // a bare version matches every version in Maven
        "commons-io:commons-io = [2.15,3)\ncommons-io:commons-io = [1,2)", // listed twice
        "commons-io = [2.15,3)",
        "*:* = [1,2)",
        ":commons-io = [1,2)",
        "commons-io:commons-io:2.20.0 = [1,2)",
        "commons-io:commons-io [2.15,3)",
    }) {
      assertThrows(MojoExecutionException.class, () -> AuditDependenciesMojo.parse(line), line);
    }
  }
}
