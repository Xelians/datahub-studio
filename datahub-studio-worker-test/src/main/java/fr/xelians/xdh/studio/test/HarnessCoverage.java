package fr.xelians.xdh.studio.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Sets apart the lines an execution under the harness runs from the ones the other tests run:
 * the audit asks that every line of a worker is run through collect, transform or send, where
 * what it does is watched. The lines are recorded by the agent of JaCoCo, that
 * datahub-studio-worker-parent gives to the tests; without it nothing is recorded, and the audit
 * says so.
 */
final class HarnessCoverage {

    private HarnessCoverage() {}

    /**
     * When a harness is created and after each of its executions: what the tests ran so far goes to
     * the file of JaCoCo, and the count starts again.
     */
    static void begin() {
        Object agent = agent();
        if (agent == null) {
            return;
        }
        try {
            agent.getClass().getMethod("dump", boolean.class).invoke(agent, true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // No file to dump to: start again all the same
            try {
                agent.getClass().getMethod("reset").invoke(agent);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Nothing recorded for this execution
            }
        }
    }

    /**
     * After an execution: what ran since the harness was created or since its last execution (the
     * constructor of the worker, then the call), written next to the reports of the harness.
     */
    static void end() throws IOException {
        Object agent = agent();
        if (agent == null) {
            return;
        }
        try {
            byte[] recorded = (byte[]) agent.getClass().getMethod("getExecutionData", boolean.class).invoke(agent, false);
            Path directory = Files.createDirectories(ExecutionReport.directory());
            Files.write(directory.resolve("lines-" + UUID.randomUUID() + ".exec"), recorded);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Nothing recorded for this execution
        }
    }

    private static Object agent() {
        try {
            return Class.forName("org.jacoco.agent.rt.RT").getMethod("getAgent").invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }
}
