package fr.xelians.xdh.studio.test;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * What one execution of a worker did that a worker must not do. Written to the reports directory
 * ({@code target/xdh-execution-audit}), one file per execution, for the audit of the worker
 * (goal {@code datahub-studio:audit-execution}), which checks that every worker of the jar was
 * executed and that no execution broke a rule.
 *
 * @param worker the class of the worker
 * @param kind {@code collect}, {@code transform} or {@code send}
 * @param complete whether everything was watched: the file system of the JVM was the audited one
 *     and its temporary directory the one of the build (the settings datahub-studio-worker-parent
 *     gives to the tests). An execution watched in part does not count for the audit
 * @param violations one line per rule broken, empty when the execution is clean
 */
public record ExecutionReport(String worker, String kind, boolean complete, List<String> violations) {

    /** System property that moves the reports directory. */
    public static final String DIRECTORY_PROPERTY = "xdh.audit.reports";

    public static final String DEFAULT_DIRECTORY = "target/xdh-execution-audit";

    public boolean clean() {
        return violations.isEmpty();
    }

    static Path directory() {
        return Path.of(System.getProperty(DIRECTORY_PROPERTY, DEFAULT_DIRECTORY));
    }

    void write() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("worker", worker);
        properties.setProperty("kind", kind);
        properties.setProperty("complete", Boolean.toString(complete));
        properties.setProperty("violations", Integer.toString(violations.size()));
        for (int i = 0; i < violations.size(); i++) {
            properties.setProperty("violation." + (i + 1), violations.get(i));
        }
        Path directory = Files.createDirectories(directory());
        try (Writer out = Files.newBufferedWriter(directory.resolve(worker + "-" + UUID.randomUUID() + ".properties"), StandardCharsets.UTF_8)) {
            properties.store(out, "Execution of a worker under datahub-studio-worker-test");
        }
    }
}
