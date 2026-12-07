package fr.xelians.xdh.studio.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.xelians.xdh.studio.StepResult;
import fr.xelians.xdh.studio.WorkerContext;
import fr.xelians.xdh.studio.logging.XDHProcessLogger;
import fr.xelians.xdh.studio.storage.InputBin;
import fr.xelians.xdh.studio.storage.OutputBin;
import fr.xelians.xdh.studio.storage.StoredFile;
import fr.xelians.xdh.studio.transformer.TransformResult;
import fr.xelians.xdh.studio.transformer.Transformer;
import fr.xelians.xdh.studio.transformer.TransformerConfiguration;
import fr.xelians.xdh.studio.form.WorkerForm;
import fr.xelians.xdh.studio.translation.Label;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** What the harness lets a worker do, and what it catches: by what the execution does, whatever the code that does it. */
class WorkerHarnessTest {

    /** A transformer whose bin-based method is the given body. */
    interface Body {
        void run(InputBin in, OutputBin out, WorkerContext context) throws Exception;
    }

    private static Transformer transformer(Body body) {
        return new Transformer() {
            @Override
            public StepResult transform(InputBin collected, OutputBin transformed, WorkerContext context) throws Exception {
                body.run(collected, transformed, context);
                return new StepResult("done");
            }

            @Override
            @SuppressWarnings("removal")
            public TransformResult transform(List<String> names, Path source, Path target, XDHProcessLogger logger) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static AssertionError refused(Body body) {
        return assertThrows(
                AssertionError.class,
                () -> {
                    try (WorkerHarness harness = WorkerHarness.create()) {
                        harness.input("a.txt", "hello");
                        harness.transform(transformer(body));
                    }
                });
    }

    @Test
    void aWorkerReadsItsInputWritesItsOutputAndWorksInItsTemporaryDirectory() throws Exception {
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");
            Path[] temp = new Path[1];

            harness.transform(
                    transformer(
                            (in, out, context) -> {
                                temp[0] = context.tempDir();
                                Path work = Files.createTempFile(context.tempDir(), "work", ".txt");
                                for (StoredFile file : in.files()) {
                                    try (InputStream stream = file.open()) {
                                        Files.writeString(work, new String(stream.readAllBytes(), StandardCharsets.UTF_8).toUpperCase());
                                    }
                                    try (OutputStream stream = out.create(file.name())) {
                                        stream.write(Files.readAllBytes(work));
                                    }
                                }
                                context.store().put("seen", "1");
                            }));

            assertEquals(List.of("a.txt"), harness.published());
            assertEquals("HELLO", harness.outputText("a.txt"));
            assertEquals("1", harness.store().get("seen"));
            assertTrue(harness.lastReport().clean(), harness.lastReport().violations().toString());
            assertTrue(Files.notExists(temp[0]), "the temporary directory is deleted after the call");
        }
    }

    @Test
    void whatAStepPublishedIsTheInputOfTheNext() throws Exception {
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "one");
            harness.transform(transformer((in, out, context) -> out.create("b.txt").close()));
            String[] received = new String[1];

            harness.transform(transformer((in, out, context) -> received[0] = in.single().name()));

            assertEquals("b.txt", received[0]);
        }
    }

    @Test
    void readingAFileOutsideTheBinsIsCaught() throws Exception {
        Path outside = outside();
        Files.writeString(outside, "not for a worker");
        try {
            // No forbidden call here: resolve() of an absolute path, as a worker could write it
            AssertionError error = refused((in, out, context) -> Files.readAllBytes(context.tempDir().resolve(outside.toString())));

            assertTrue(error.getMessage().contains("read outside the bins and the temporary directory: " + outside.toRealPath()), error.getMessage());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void writingAFileOutsideTheOutputBinAndTheTemporaryDirectoryIsCaught() throws Exception {
        Path outside = outside();
        try {
            AssertionError error = refused((in, out, context) -> Files.writeString(context.tempDir().resolve(outside.toString()), "left behind"));

            assertTrue(error.getMessage().contains("write outside the output bin and the temporary directory: "), error.getMessage());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    /** A file of the build that is neither in a bin nor in a temporary directory. */
    private static Path outside() throws Exception {
        return Files.createTempFile(Files.createDirectories(Path.of("target", "outside")), "xdh-outside", ".txt").toAbsolutePath();
    }

    @Test
    void deletingMovingCopyingOrListingOutsideTheBinsIsCaught() throws Exception {
        Path outside = outside();
        try {
            AssertionError deleted = refused((in, out, context) -> Files.delete(outside));
            AssertionError moved = refused((in, out, context) -> Files.move(outside, context.tempDir().resolve("taken.txt")));
            AssertionError copied = refused((in, out, context) -> Files.copy(outside, context.tempDir().resolve("copy.txt")));
            AssertionError listed = refused((in, out, context) -> Files.list(outside.getParent()).close());
            AssertionError exported = refused((in, out, context) -> Files.move(in.single().materialize(), outside.resolveSibling("exported.txt")));

            assertTrue(deleted.getMessage().contains("delete outside the output bin and the temporary directory: " + outside), deleted.getMessage());
            assertTrue(moved.getMessage().contains("move from outside the output bin and the temporary directory: " + outside), moved.getMessage());
            assertTrue(copied.getMessage().contains("copy from outside the bins and the temporary directory: " + outside), copied.getMessage());
            assertTrue(listed.getMessage().contains("list outside the bins and the temporary directory: " + outside.getParent()), listed.getMessage());
            assertTrue(exported.getMessage().contains("outside the output bin and the temporary directory: "), exported.getMessage());
            assertTrue(Files.exists(outside), "the operation is refused, not only reported");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void anInputBinChangedIsCaughtWhateverChangedIt() {
        // java.io.File does not go through the file system of the JVM: the state of the bin tells
        AssertionError moved = refused((in, out, context) -> in.single().materialize().toFile().renameTo(context.tempDir().resolve("moved.txt").toFile()));
        AssertionError removed = refused((in, out, context) -> in.single().materialize().toFile().delete());

        assertTrue(moved.getMessage().contains("the input bin was changed: "), moved.getMessage());
        assertTrue(moved.getMessage().contains("a.txt (removed)"), moved.getMessage());
        assertTrue(removed.getMessage().contains("a.txt (removed)"), removed.getMessage());
    }

    @Test
    void aFileLeftInTheProjectIsCaughtWhateverLeftIt() throws Exception {
        Path left = Path.of("left-by-a-worker.txt").toAbsolutePath();
        try {
            AssertionError error =
                    refused(
                            (in, out, context) -> {
                                Path produced = Files.writeString(context.tempDir().resolve("produced.txt"), "data");
                                produced.toFile().renameTo(left.toFile());
                            });

            assertTrue(error.getMessage().contains("left outside the bins: " + left + " (created)"), error.getMessage());
        } finally {
            Files.deleteIfExists(left);
        }
    }

    @Test
    void aSystemTemporaryDirectoryThatGrowsAtEachExecutionIsCaught() {
        AssertionError error = refused((in, out, context) -> Files.createTempFile("leak", ".tmp"));

        assertTrue(error.getMessage().contains("the temporary directory of the system grows at each execution: "), error.getMessage());
    }

    private static boolean unpacked;

    @Test
    void aLibraryThatUnpacksItselfOnceInTheSystemTemporaryDirectoryIsAllowed() throws Exception {
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");

            harness.transform(
                    transformer(
                            (in, out, context) -> {
                                if (!unpacked) {
                                    unpacked = true;
                                    Files.writeString(Files.createTempFile("native", ".so"), "library");
                                }
                                context.store().put("calls", String.valueOf(context.store().get("calls") == null ? 1 : 2));
                                out.create("b.txt").close();
                            }));

            assertTrue(harness.lastReport().clean(), harness.lastReport().violations().toString());
            // The call was run twice to tell: the test sees one
            assertEquals("1", harness.store().get("calls"));
            assertEquals(List.of("b.txt"), harness.published());
        }
    }

    @Test
    void writingInTheInputBinIsCaught() {
        AssertionError error = refused((in, out, context) -> Files.writeString(in.single().materialize(), "changed"));

        assertTrue(error.getMessage().contains("write outside the output bin and the temporary directory: "), error.getMessage());
    }

    @Test
    void startingAProcessIsCaught() {
        AssertionError error = refused((in, out, context) -> new ProcessBuilder("true").start().waitFor());

        assertTrue(error.getMessage().contains("process started: "), error.getMessage());
    }

    @Test
    void aThreadLeftRunningIsCaught() {
        CountDownLatch release = new CountDownLatch(1);
        try {
            AssertionError error =
                    refused(
                            (in, out, context) -> {
                                Thread thread = new Thread(() -> await(release), "left-running");
                                thread.setDaemon(true);
                                thread.start();
                            });

            assertTrue(error.getMessage().contains("thread still running after the execution: left-running"), error.getMessage());
        } finally {
            release.countDown();
        }
    }

    private static final List<java.io.Closeable> NEVER_CLOSED = new java.util.ArrayList<>();

    @Test
    void aFileLeftOpenIsCaughtWhateverOpenedIt() throws Exception {
        try {
            AssertionError channel = refused((in, out, context) -> NEVER_CLOSED.add(Files.newInputStream(in.single().materialize())));
            AssertionError stream =
                    refused((in, out, context) -> NEVER_CLOSED.add(new java.io.FileOutputStream(context.tempDir().resolve("work.tmp").toFile())));
            AssertionError published = refused((in, out, context) -> NEVER_CLOSED.add(out.create("b.txt")));

            assertTrue(channel.getMessage().contains("file left open after the execution: "), channel.getMessage());
            assertTrue(channel.getMessage().contains("a.txt"), channel.getMessage());
            assertTrue(stream.getMessage().contains("file left open after the execution: "), stream.getMessage());
            assertTrue(stream.getMessage().contains("work.tmp"), stream.getMessage());
            assertTrue(published.getMessage().contains("b.txt"), published.getMessage());
        } finally {
            for (java.io.Closeable open : NEVER_CLOSED) {
                open.close();
            }
            NEVER_CLOSED.clear();
        }
    }

    @Test
    void aConnectionLeftOpenIsCaughtAndAClosedOneIsNot() throws Exception {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress());
                WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");
            int port = server.getLocalPort();

            harness.transform(transformer((in, out, context) -> new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port).close()));
            assertTrue(harness.lastReport().clean(), harness.lastReport().violations().toString());

            AssertionError error =
                    assertThrows(
                            AssertionError.class,
                            () -> harness.transform(transformer((in, out, context) -> NEVER_CLOSED.add(new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port)))));
            assertTrue(error.getMessage().contains("connection left open after the execution: socket:"), error.getMessage());
        } finally {
            for (java.io.Closeable open : NEVER_CLOSED) {
                open.close();
            }
            NEVER_CLOSED.clear();
        }
    }

    @Test
    void whatTheWholeJvmSharesIsNotTheWorkersToChange() {
        java.util.TimeZone zone = java.util.TimeZone.getDefault();
        java.util.Locale locale = java.util.Locale.getDefault();
        javax.net.ssl.HostnameVerifier verifier = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier();
        try {
            AssertionError added = refused((in, out, context) -> System.setProperty("javax.net.ssl.trustStore", "/somewhere"));
            AssertionError changed = refused((in, out, context) -> System.setProperty("file.encoding", "ISO-8859-1"));
            AssertionError time = refused((in, out, context) -> java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Tahiti")));
            AssertionError language = refused((in, out, context) -> java.util.Locale.setDefault(java.util.Locale.JAPAN));
            AssertionError tls = refused((in, out, context) -> javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier((host, session) -> true));

            assertTrue(added.getMessage().contains("changed for the whole JVM: system property javax.net.ssl.trustStore (none -> /somewhere)"), added.getMessage());
            assertTrue(changed.getMessage().contains("changed for the whole JVM: system property file.encoding"), changed.getMessage());
            assertTrue(time.getMessage().contains("changed for the whole JVM: default time zone"), time.getMessage());
            assertTrue(language.getMessage().contains("changed for the whole JVM: default locale"), language.getMessage());
            assertTrue(tls.getMessage().contains("changed for the whole JVM: default TLS host name verifier"), tls.getMessage());
            // The tests that follow get the JVM as it was
            assertEquals(null, System.getProperty("javax.net.ssl.trustStore"));
            assertEquals(zone, java.util.TimeZone.getDefault());
            assertEquals(locale, java.util.Locale.getDefault());
        } finally {
            javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier(verifier);
        }
    }

    @Test
    void aThreadThatEndsWithTheExecutionIsAllowed() throws Exception {
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");

            harness.transform(
                    transformer(
                            (in, out, context) -> {
                                Thread thread = new Thread(() -> { }, "short-lived");
                                thread.start();
                                thread.join();
                            }));

            assertTrue(harness.lastReport().clean(), harness.lastReport().violations().toString());
        }
    }

    @Test
    void whatAThreadOfTheWorkerDoesIsTheWorkers() throws Exception {
        Path outside = outside();
        Files.writeString(outside, "not for a worker");
        try {
            AssertionError error =
                    refused(
                            (in, out, context) -> {
                                Thread thread = new Thread(() -> read(outside), "reader");
                                thread.start();
                                thread.join();
                            });

            assertTrue(error.getMessage().contains("read outside the bins and the temporary directory: "), error.getMessage());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void theFailureOfTheWorkerIsTheOneTheTestSees() {
        try (WorkerHarness harness = WorkerHarness.create()) {
            IllegalStateException failure =
                    assertThrows(IllegalStateException.class, () -> harness.transform(transformer((in, out, context) -> { throw new IllegalStateException("bad file"); })));

            assertEquals("bad file", failure.getMessage());
        }
    }

    /** A transformer the platform builds from its form: a prefix, a count and a header file. */
    public static class Prefixer implements Transformer {
        static Path secret;
        private final String prefix;
        private final int times;
        private final Path header;

        public Prefixer(String prefix, int times, Path header) throws Exception {
            if (secret != null) {
                Files.readAllBytes(secret);
            }
            this.prefix = prefix == null ? "" : prefix.repeat(times);
            this.times = times;
            this.header = header;
        }

        @Override
        public StepResult transform(InputBin collected, OutputBin transformed, WorkerContext context) throws Exception {
            String head = header == null ? "" : Files.readString(header);
            for (StoredFile file : collected.files()) {
                try (InputStream in = file.open(); OutputStream out = transformed.create(file.name())) {
                    out.write((head + prefix + new String(in.readAllBytes(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
                }
            }
            return new StepResult(times + " time(s)");
        }

        @Override
        @SuppressWarnings("removal")
        public TransformResult transform(List<String> names, Path source, Path target, XDHProcessLogger logger) {
            throw new UnsupportedOperationException();
        }
    }

    /** The configuration of {@link Prefixer}. */
    public static class PrefixerConfiguration implements TransformerConfiguration {
        public Label.Translation name() { return Label.of("Prefixer"); }
        public String id() { return "prefixer"; }
        public String version() { return "1.0"; }
        public Class<? extends Transformer> getTransformerClass() { return Prefixer.class; }

        public WorkerForm.Form form() {
            return fields().addInputTextText("prefix", Label.of("Prefix"), false).and().build();
        }

        WorkerForm.Builder fields() {
            return WorkerForm.builder().addInputTextInt("times", Label.of("Times"), true).and().addInputFormFile("header", Label.of("Header"), false).and();
        }
    }

    /** A form that misses a parameter of the constructor. */
    public static class PartialPrefixerConfiguration extends PrefixerConfiguration {
        @Override
        public WorkerForm.Form form() {
            return fields().build();
        }
    }

    @Test
    void aWorkerBuiltFromItsConfigurationGetsTheValuesOfItsFormByName() throws Exception {
        Path header = outside();
        Files.writeString(header, "# ");
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");
            Map<String, Object> values = new HashMap<>();
            values.put("prefix", ">");
            values.put("times", 2);
            // A file of the form: copied next to the bins, where the worker may read it
            values.put("header", header);

            StepResult result = harness.transform(PrefixerConfiguration.class, values);

            assertEquals("# >>hello", harness.outputText("a.txt"));
            assertEquals("2 time(s)", result.getMessage());
            assertTrue(harness.lastReport().clean(), harness.lastReport().violations().toString());
            assertEquals(Prefixer.class.getName(), harness.lastReport().worker());
        } finally {
            Files.deleteIfExists(header);
        }
    }

    @Test
    void theConstructorOfAWorkerBuiltFromItsConfigurationIsWatched() throws Exception {
        Prefixer.secret = outside();
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");

            AssertionError error = assertThrows(AssertionError.class, () -> harness.transform(PrefixerConfiguration.class, Map.of("times", 1)));

            assertTrue(error.getMessage().contains("read outside the bins and the temporary directory: " + Prefixer.secret.toRealPath()), error.getMessage());
        } finally {
            Files.deleteIfExists(Prefixer.secret);
            Prefixer.secret = null;
        }
    }

    @Test
    void aWorkerThePlatformWouldNotLoadOrStartIsRefused() {
        try (WorkerHarness harness = WorkerHarness.create()) {
            harness.input("a.txt", "hello");

            IllegalStateException load = assertThrows(IllegalStateException.class, () -> harness.transform(PartialPrefixerConfiguration.class, Map.of("times", 1)));
            IllegalArgumentException mandatory = assertThrows(IllegalArgumentException.class, () -> harness.transform(PrefixerConfiguration.class, Map.of("prefix", ">")));
            IllegalArgumentException type = assertThrows(IllegalArgumentException.class, () -> harness.transform(PrefixerConfiguration.class, Map.of("times", "2")));
            IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> harness.transform(PrefixerConfiguration.class, Map.of("times", 1, "prefx", ">")));

            assertTrue(load.getMessage().contains("No form input define for parameter : prefix"), load.getMessage());
            assertTrue(mandatory.getMessage().contains("mandatory parameter times not present"), mandatory.getMessage());
            assertTrue(type.getMessage().contains("the value 2 of times is not of type int"), type.getMessage());
            assertTrue(unknown.getMessage().contains("[prefx]"), unknown.getMessage());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void read(Path file) {
        try {
            Files.readAllBytes(file);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
