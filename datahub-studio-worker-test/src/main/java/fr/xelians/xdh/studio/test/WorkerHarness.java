package fr.xelians.xdh.studio.test;

import fr.xelians.xdh.studio.ChannelMetricsRepository;
import fr.xelians.xdh.studio.ChannelStore;
import fr.xelians.xdh.studio.StepResult;
import fr.xelians.xdh.studio.WorkerContext;
import fr.xelians.xdh.studio.collector.Collector;
import fr.xelians.xdh.studio.logging.Step;
import fr.xelians.xdh.studio.logging.XDHProcessLogger;
import fr.xelians.xdh.studio.sender.Sender;
import fr.xelians.xdh.studio.sender.SenderResult;
import fr.xelians.xdh.studio.storage.InputBin;
import fr.xelians.xdh.studio.storage.LegacyBridge;
import fr.xelians.xdh.studio.storage.OutputBin;
import fr.xelians.xdh.studio.storage.StoredFile;
import fr.xelians.xdh.studio.tools.TempWorkDir;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.slf4j.LoggerFactory;

/**
 * Runs a worker as the platform does, in a test: an input bin, an output bin, a temporary
 * directory created before the call and deleted after it, a context. Each execution is watched
 * (see {@link ExecutionAudit}): one that reads or writes outside its bins and its temporary
 * directory, starts a process or leaves a thread running fails with an {@link AssertionError}
 * that says what it did, and is reported to the audit of the worker.
 *
 * <pre>{@code
 * try (WorkerHarness harness = WorkerHarness.create()) {
 *     harness.input("invoice.xml", "<invoice/>");
 *     harness.transform(new MyTransformer());
 *     assertEquals(List.of("invoice.pdf"), harness.published());
 * }
 * }</pre>
 *
 * <p>The files the worker published become the input of the next call: a collect followed by a
 * transform and a send runs the three steps of a channel. External systems (an HTTP server, an
 * SFTP server) are the business of the test: a worker calls out freely.
 */
public final class WorkerHarness implements AutoCloseable {

    private final Path root;
    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final Map<String, Long> metrics = new ConcurrentHashMap<>();
    private Path input;
    private Path output;
    private String webhook;
    private int executions;
    private ExecutionReport lastReport;

    private WorkerHarness(Path root) throws IOException {
        this.root = root;
        this.input = Files.createDirectory(root.resolve("input"));
    }

    /** A harness of its own directory, under {@code target/} when the test runs in a Maven module. */
    public static WorkerHarness create() {
        try {
            Path target = Path.of("target");
            Path parent = Files.isDirectory(target) ? Files.createDirectories(target.resolve("xdh-worker-harness")) : null;
            Path root = parent == null ? Files.createTempDirectory("xdh-worker-harness") : Files.createTempDirectory(parent, "run");
            // The lines run from here to the end of each call are the ones of the harness: the
            // worker is created after the harness, so that its constructor counts
            HarnessCoverage.begin();
            return new WorkerHarness(root.toAbsolutePath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Puts a file in the input bin of the next call. */
    public WorkerHarness input(String name, byte[] content) {
        try {
            Files.write(input.resolve(checked(name)), content);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public WorkerHarness input(String name, String content) {
        return input(name, content.getBytes(StandardCharsets.UTF_8));
    }

    /** The body of the webhook that triggers the next collect. */
    public WorkerHarness webhook(String body) {
        this.webhook = body;
        return this;
    }

    /** The key-value store of the channel, kept from one call to the next. */
    public Map<String, String> store() {
        return store;
    }

    /** The metrics the workers incremented. */
    public Map<String, Long> metrics() {
        return metrics;
    }

    public StepResult collect(Collector collector) throws Exception {
        return run(collector, "collect", Step.COLLECT, (in, out, context) -> collector.collect(out, context));
    }

    public StepResult transform(fr.xelians.xdh.studio.transformer.Transformer transformer) throws Exception {
        return run(transformer, "transform", Step.TRANSFORMATION, transformer::transform);
    }

    public SenderResult send(Sender sender) throws Exception {
        return run(sender, "send", Step.TRANSFER, sender::send);
    }

    /** The names of the files the last call published. */
    public List<String> published() {
        return output == null ? List.of() : names(output);
    }

    /** The content of a file the last call published. */
    public byte[] output(String name) {
        try {
            return Files.readAllBytes(output.resolve(checked(name)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String outputText(String name) {
        return new String(output(name), StandardCharsets.UTF_8);
    }

    /** What the last execution did that a worker must not do; clean when it did nothing of the kind. */
    public ExecutionReport lastReport() {
        return lastReport;
    }

    @Override
    public void close() {
        delete(root);
    }

    @FunctionalInterface
    private interface Call<R> {
        R call(InputBin input, OutputBin output, WorkerContext context) throws Exception;
    }

    private <R> R run(Object worker, String kind, Step step, Call<R> call) throws Exception {
        executions++;
        Map<String, String> storeBefore = new HashMap<>(store);
        Map<String, Long> metricsBefore = new HashMap<>(metrics);
        Path out = root.resolve("execution-" + executions).resolve("output");
        ExecutionAudit.Outcome<R> outcome = attempt(worker, kind, step, call, out.getParent(), input);
        List<String> violations = new ArrayList<>(outcome.violations());

        // Files are left in the temporary directory of the JVM. A library that unpacks itself there
        // does it once: the same call, run again, must leave nothing more. Otherwise the directory
        // grows at each execution, until the disk of the platform is full.
        if (violations.isEmpty() && outcome.failure() == null && !outcome.left().isEmpty()) {
            Map<String, String> storeAfter = new HashMap<>(store);
            Map<String, Long> metricsAfter = new HashMap<>(metrics);
            restore(store, storeBefore);
            restore(metrics, metricsBefore);
            ExecutionAudit.Outcome<R> again = attempt(worker, kind, step, call, root.resolve("execution-" + executions + "-again"), input);
            restore(store, storeAfter);
            restore(metrics, metricsAfter);
            violations.addAll(again.violations());
            again.left().forEach(file -> violations.add("the temporary directory of the system grows at each execution: " + file));
        }
        lastReport = new ExecutionReport(worker.getClass().getName(), kind, ExecutionAudit.complete(), violations);
        lastReport.write();

        // A rule broken comes first: the failure of the worker is often its consequence
        if (!lastReport.clean()) {
            throw new AssertionError(message(lastReport), outcome.failure());
        }
        if (outcome.failure() != null) {
            if (outcome.failure() instanceof Exception e) {
                throw e;
            }
            throw (Error) outcome.failure();
        }
        // What was published is what the next step receives
        output = out;
        input = out;
        return outcome.result();
    }

    private <R> ExecutionAudit.Outcome<R> attempt(Object worker, String kind, Step step, Call<R> call, Path execution, Path input) throws IOException {
        Files.createDirectory(execution);
        Path out = Files.createDirectory(execution.resolve("output"));
        Path temp = Files.createDirectory(execution.resolve("temp"));
        DirectoryBins bins = new DirectoryBins(input, out, temp);
        WorkerContext context = context(step, temp, bins);

        Callable<R> body =
                () -> {
                    ClassLoader previous = Thread.currentThread().getContextClassLoader();
                    Thread.currentThread().setContextClassLoader(worker.getClass().getClassLoader());
                    bind(temp);
                    try {
                        return call.call(bins.input(), bins.output(), context);
                    } finally {
                        unbind();
                        Thread.currentThread().setContextClassLoader(previous);
                    }
                };
        // A worker that stops the JVM (System.exit) stops the platform: the build fails, and says why
        Thread exit =
                new Thread(
                        () -> {
                            ExecutionReport report =
                                    new ExecutionReport(worker.getClass().getName(), kind, ExecutionAudit.complete(), List.of("the JVM was stopped during the execution (System.exit)"));
                            System.err.println(message(report));
                            try {
                                report.write();
                            } catch (IOException | RuntimeException e) {
                                // The build fails all the same: the JVM of the tests is gone
                            }
                        });
        Runtime.getRuntime().addShutdownHook(exit);
        ExecutionAudit.Outcome<R> outcome;
        try {
            outcome = new ExecutionAudit(List.of(input), List.of(out, temp), execution).run(body);
        } finally {
            HarnessCoverage.end();
            HarnessCoverage.begin();
            Runtime.getRuntime().removeShutdownHook(exit);
        }
        // As the platform does: the temporary directory does not outlive the call
        delete(temp);
        return outcome;
    }

    private static <K, V> void restore(Map<K, V> map, Map<K, V> state) {
        map.clear();
        map.putAll(state);
    }

    private static String message(ExecutionReport report) {
        return "The " + report.kind() + " of " + report.worker() + " broke the rules of a worker:\n  - "
                + String.join("\n  - ", report.violations());
    }

    private WorkerContext context(Step step, Path temp, DirectoryBins bins) {
        XDHProcessLogger logger = new XDHProcessLogger("test", step, LoggerFactory.getLogger("xdh.worker"));
        ChannelStore channelStore =
                new ChannelStore() {
                    public void put(String key, String value) { store.put(key, value); }
                    public String get(String key) { return store.get(key); }
                    public String remove(String key) { return store.remove(key); }
                    public void clear() { store.clear(); }
                };
        ChannelMetricsRepository channelMetrics = (key, delta) -> metrics.merge(key, delta, Long::sum);
        String body = webhook;
        return new WorkerContext() {
            public XDHProcessLogger logger() { return logger; }
            public ChannelStore store() { return channelStore; }
            public ChannelMetricsRepository metrics() { return channelMetrics; }
            public Path tempDir() { return temp; }
            public String channelId() { return "test-channel"; }
            public String collectId() { return step == Step.COLLECT ? null : "test-collect"; }
            public String webhook() { return body; }
            public LegacyBridge legacyBridge() { return bins; }
        };
    }

    @SuppressWarnings("removal")
    private static void bind(Path temp) {
        TempWorkDir.bind(temp);
    }

    @SuppressWarnings("removal")
    private static void unbind() {
        TempWorkDir.unbind();
    }

    /** The bins of one execution, over directories, and the bridge to the directory-based methods of SDK 4.2. */
    private static final class DirectoryBins implements LegacyBridge {
        private final Path in;
        private final Path out;
        private final Path temp;

        DirectoryBins(Path in, Path out, Path temp) {
            this.in = in;
            this.out = out;
            this.temp = temp;
        }

        InputBin input() {
            return () -> {
                List<StoredFile> files = new ArrayList<>();
                for (String name : names(in)) {
                    files.add(stored(in.resolve(name)));
                }
                return files;
            };
        }

        OutputBin output() {
            return new OutputBin() {
                public OutputStream create(String name) throws IOException {
                    return Files.newOutputStream(out.resolve(checked(name)));
                }

                public void put(String name, Path localFile) throws IOException {
                    Files.copy(localFile, out.resolve(checked(name)), StandardCopyOption.REPLACE_EXISTING);
                }

                public String uniqueName(String desired) {
                    String name = checked(desired);
                    int dot = name.lastIndexOf('.');
                    String base = dot <= 0 ? name : name.substring(0, dot);
                    String extension = dot <= 0 ? "" : name.substring(dot);
                    for (int n = 1; Files.exists(out.resolve(name)); n++) {
                        name = base + "-" + n + extension;
                    }
                    return name;
                }

                public List<String> published() {
                    return names(out);
                }
            };
        }

        public Path expose(InputBin bin) {
            return in;
        }

        public Path stage(OutputBin bin) throws IOException {
            return Files.createDirectories(temp.resolve("staged"));
        }

        public void publish(OutputBin bin, Path staged, List<String> fileNames) throws IOException {
            for (String name : fileNames) {
                bin.put(name, staged.resolve(name));
            }
        }

        public void publishAll(OutputBin bin, Path staged) throws IOException {
            publish(bin, staged, names(staged));
        }

        private static StoredFile stored(Path file) {
            return new StoredFile() {
                public String name() { return file.getFileName().toString(); }

                public long size() {
                    try {
                        return Files.size(file);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }

                public Instant lastModified() {
                    try {
                        return Files.getLastModifiedTime(file).toInstant();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }

                public InputStream open() throws IOException { return Files.newInputStream(file); }

                public Path materialize() { return file; }
            };
        }
    }

    private static List<String> names(Path directory) {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A bin holds files, not paths: a name that leaves the bin is refused. */
    private static String checked(String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.equals("..") || name.equals(".")) {
            throw new IllegalArgumentException("Not a file name of a bin: " + name);
        }
        return name;
    }

    private static void delete(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (IOException e) {
            // left in target/, removed by mvn clean
        }
    }
}
