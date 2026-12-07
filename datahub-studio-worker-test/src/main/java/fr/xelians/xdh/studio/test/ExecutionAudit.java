package fr.xelians.xdh.studio.test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * Watches one execution of a worker, and says what it did that a worker must not do:
 *
 * <ul>
 *   <li>read, list or copy a file outside its input bin, its output bin and its temporary
 *       directory;
 *   <li>write, create, delete or move a file outside its output bin and its temporary directory;
 *   <li>change its input bin: what was collected is still there, as it was, after the call;
 *   <li>leave a file behind in the directory of the project;
 *   <li>fill the temporary directory of the JVM a little more at each call;
 *   <li>leave a file of its bins or of a temporary directory open: a stream never closed, that
 *       keeps the space of the file after the purge deleted it;
 *   <li>leave a thread running or a connection open after it returned: nothing outlives an
 *       execution;
 *   <li>change what the whole JVM shares, and so every channel of the platform: a system
 *       property, the default time zone or locale, the default authenticator, proxy, TLS
 *       settings, standard streams;
 *   <li>start a process.
 * </ul>
 *
 * <p>What counts is what happened, whatever the code that did it: the worker, a library it calls
 * or a thread either started. Three sources, none of them a list of methods:
 *
 * <ul>
 *   <li>the file system of the JVM ({@link AuditFileSystemProvider}), for every operation of
 *       {@code java.nio.file}, refused on the spot;
 *   <li>the flight recorder of the JVM, for the reads and writes of {@code java.io} streams, the
 *       processes and the threads;
 *   <li>the state of the disk before and after the call, whatever wrote it.
 * </ul>
 *
 * <p>Reading the JDK, the classpath and a few files of the system (name resolution, time zones,
 * certificates, fonts, random numbers) is always allowed. The temporary directory of the JVM
 * ({@code java.io.tmpdir}), which libraries use on their own, may be written during the call. What
 * is still there afterwards is given to the harness, which runs the call again: a library that
 * unpacks itself once leaves nothing the second time, a leak does.
 */
final class ExecutionAudit {

    private static final Duration THREADS_GRACE = Duration.ofSeconds(2);
    private static final int SNAPSHOT_LIMIT = 50_000;

    /** Files of the system any Java code reads without asking: never the data of someone else. */
    private static final List<String> SYSTEM_READS =
            List.of(
                    "/dev/random", "/dev/urandom", "/dev/null",
                    "/etc/hosts", "/etc/resolv.conf", "/etc/nsswitch.conf", "/etc/host.conf", "/etc/gai.conf",
                    "/etc/localtime", "/etc/timezone", "/usr/share/zoneinfo",
                    "/etc/ssl", "/etc/pki", "/usr/share/ca-certificates",
                    "/etc/fonts", "/usr/share/fonts", "/usr/local/share/fonts",
                    "/proc/self", "/proc/meminfo", "/proc/cpuinfo", "/sys/fs/cgroup");

    /** The execution a thread works for: the thread of the call, and the threads started from it. */
    private static final InheritableThreadLocal<ExecutionAudit> CURRENT = new InheritableThreadLocal<>();

    /** The files the JVM holds open, as the system tells them (Linux). */
    private static final Path OPEN_FILES = AuditFileSystemProvider.unwrap(Path.of("/proc/self/fd"));

    private static final String SOCKET = "socket:";

    private final List<Path> inputs = new ArrayList<>();
    private final List<Path> readable = new ArrayList<>();
    private final List<Path> writable = new ArrayList<>();
    private final Path work;
    private final Path systemTemp;
    private final Path project;
    private final Set<String> violations = Collections.synchronizedSet(new LinkedHashSet<>());
    // The threads that ran before the execution started
    private final Set<Long> before = new HashSet<>();

    /**
     * @param inputs what the execution may read only: its input bin
     * @param outputs what the execution may read and write: its output bin and temporary directory
     * @param work a directory of the harness, for the recording
     */
    ExecutionAudit(List<Path> inputs, List<Path> outputs, Path work) {
        this.work = real(work);
        this.systemTemp = real(Path.of(System.getProperty("java.io.tmpdir")));
        this.project = real(Path.of(""));
        inputs.forEach(p -> this.inputs.add(real(p)));
        outputs.forEach(p -> writable.add(real(p)));
        writable.add(systemTemp);
        readable.addAll(writable);
        readable.addAll(this.inputs);
        Path jdk = real(Path.of(System.getProperty("java.home")));
        readable.add(jdk);
        // The configuration of the JDK: on some systems, links to files kept elsewhere (/etc)
        try (var files = Files.walk(jdk.resolve("conf"), 4)) {
            files.forEach(file -> readable.add(real(file)));
        } catch (IOException | RuntimeException e) {
            // A JDK without configuration directory
        }
        for (String property : List.of("java.class.path", "jdk.module.path")) {
            String value = System.getProperty(property);
            if (value != null && !value.isBlank()) {
                for (String entry : value.split(File.pathSeparator)) {
                    if (!entry.isBlank()) {
                        readable.add(real(Path.of(entry)));
                    }
                }
            }
        }
        // The agents of the JVM (JaCoCo) load their classes when a class is first loaded: a worker
        // the harness builds is loaded under watch
        for (String argument : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-javaagent:")) {
                String jar = argument.substring("-javaagent:".length()).split("=", 2)[0];
                readable.add(real(Path.of(jar)));
            }
        }
        SYSTEM_READS.forEach(p -> readable.add(real(Path.of(p))));
    }

    /**
     * Whether everything is watched: the file system of the JVM is the audited one, and its
     * temporary directory is the one of the build, that nothing else writes to. Otherwise (a test
     * run without the settings of datahub-studio-worker-parent) only the flight recorder watches.
     */
    static boolean complete() {
        Path temp = real(Path.of(System.getProperty("java.io.tmpdir")));
        return AuditFileSystemProvider.installed() && temp.startsWith(real(Path.of("target")));
    }

    /** Called by the file system for each operation: refused when the execution may not do it. */
    static void fileOperation(String operation, Path path, boolean write) throws AccessDeniedException {
        ExecutionAudit audit = CURRENT.get();
        if (audit == null) {
            return;
        }
        Path file = real(path);
        if (!under(file, write ? audit.writable : audit.readable)) {
            audit.violations.add(operation + " outside " + (write ? "the output bin and the temporary directory: " : "the bins and the temporary directory: ") + file);
            throw new AccessDeniedException(file.toString(), null, "a worker does not " + operation + " outside its bins and its temporary directory");
        }
    }

    /**
     * The result of the execution, or the exception it threw, what it did that it must not, and
     * the files it left in the temporary directory of the JVM.
     */
    record Outcome<R>(R result, Throwable failure, List<String> violations, List<String> left) {}

    <R> Outcome<R> run(Callable<R> execution) throws IOException {
        // A path of the file system of the JVM, as the flight recorder expects
        Path dump = Path.of(work.resolve("execution.jfr").toString());
        Map<String, String> inputBefore = new TreeMap<>();
        for (Path input : inputs) {
            inputBefore.putAll(snapshot(input, true));
        }
        long self = Thread.currentThread().getId();
        R result = null;
        Throwable failure = null;
        try (Recording recording = new Recording()) {
            for (String event : List.of("jdk.FileRead", "jdk.FileWrite", "jdk.ProcessStart", "jdk.ThreadStart", "jdk.VirtualThreadStart")) {
                recording.enable(event).withThreshold(Duration.ZERO).withoutStackTrace();
            }
            Thread.getAllStackTraces().keySet().forEach(t -> before.add(t.getId()));
            recording.start();
            Map<String, Object> jvmBefore = jvm();
            Properties propertiesBefore = (Properties) System.getProperties().clone();
            Map<String, String> openBefore = openFiles();
            Map<String, String> projectBefore = snapshot(project, false);
            Map<String, String> tempBefore = systemTemp();
            CURRENT.set(this);
            try {
                result = execution.call();
            } catch (Throwable t) {
                failure = t;
            } finally {
                CURRENT.remove();
            }
            waitForThreads();
            leftOpen(openBefore)
                    .values()
                    .forEach(file -> violations.add((file.startsWith(SOCKET) ? "connection" : "file") + " left open after the execution: " + file));
            Map<String, String> projectAfter = snapshot(project, false);
            Map<String, String> tempAfter = systemTemp();
            recording.stop();
            recording.dump(dump);
            recorded(dump, self);
            jvmChanges(jvmBefore, jvm());
            // The tests that follow get the JVM as it was
            System.setProperties(propertiesBefore);
            TimeZone.setDefault((TimeZone) jvmBefore.get(TIME_ZONE));
            Locale.setDefault((Locale) jvmBefore.get(LOCALE));
            compare("the input bin was changed", inputBefore, inputAfter());
            compare("left outside the bins", projectBefore, projectAfter);
            List<String> left = new ArrayList<>();
            tempAfter.forEach(
                    (file, state) -> {
                        if (!state.equals(tempBefore.get(file))) {
                            left.add(file);
                        }
                    });
            return new Outcome<>(result, failure, List.copyOf(violations), left);
        } finally {
            Files.deleteIfExists(dump);
        }
    }

    private static final String PROPERTY = "system property ";
    private static final String TIME_ZONE = "default time zone";
    private static final String LOCALE = "default locale";

    /** Properties the JDK sets by itself the first time it needs them (fonts, images, time). */
    private static final List<String> LAZY_PROPERTIES = List.of("user.timezone", "java.awt.", "awt.", "sun.", "java2d.", "jdk.");

    /** What the whole JVM shares, and that a worker has no business changing. */
    private static Map<String, Object> jvm() {
        Map<String, Object> state = new TreeMap<>();
        System.getProperties().forEach((key, value) -> state.put(PROPERTY + key, String.valueOf(value)));
        state.put(TIME_ZONE, TimeZone.getDefault());
        state.put(LOCALE, Locale.getDefault());
        state.put("default authenticator", Authenticator.getDefault());
        state.put("default proxy selector", ProxySelector.getDefault());
        state.put("default cookie handler", CookieHandler.getDefault());
        state.put("default TLS socket factory", HttpsURLConnection.getDefaultSSLSocketFactory());
        state.put("default TLS host name verifier", HttpsURLConnection.getDefaultHostnameVerifier());
        try {
            state.put("default TLS context", SSLContext.getDefault());
        } catch (NoSuchAlgorithmException | RuntimeException e) {
            // No default context on this JVM
        }
        state.put("default handler of uncaught exceptions", Thread.getDefaultUncaughtExceptionHandler());
        state.put("standard output", System.out);
        state.put("standard error", System.err);
        state.put("standard input", System.in);
        state.values().removeIf(java.util.Objects::isNull);
        return state;
    }

    private void jvmChanges(Map<String, Object> was, Map<String, Object> is) {
        Set<String> all = new java.util.TreeSet<>(was.keySet());
        all.addAll(is.keySet());
        for (String what : all) {
            Object old = was.get(what);
            Object now = is.get(what);
            boolean property = what.startsWith(PROPERTY);
            // A value for the properties and the settings that have one, the object itself for the others
            boolean same = property || old instanceof TimeZone || old instanceof Locale ? java.util.Objects.equals(old, now) : old == now;
            if (same || property && old == null && LAZY_PROPERTIES.stream().anyMatch(what.substring(PROPERTY.length())::startsWith)) {
                continue;
            }
            violations.add("changed for the whole JVM: " + what + (property || old instanceof TimeZone || old instanceof Locale ? " (" + describe(old) + " -> " + describe(now) + ")" : ""));
        }
    }

    private static String describe(Object value) {
        return value == null ? "none" : value instanceof TimeZone zone ? zone.getID() : value.toString();
    }

    private Map<String, String> inputAfter() throws IOException {
        Map<String, String> after = new TreeMap<>();
        for (Path input : inputs) {
            after.putAll(snapshot(input, true));
        }
        return after;
    }

    /**
     * What is open now and was not before the execution. The other end of a connection the
     * execution closed (a server the test runs in this JVM) is left the time to close as well.
     */
    private Map<String, String> leftOpen(Map<String, String> openBefore) {
        long deadline = System.nanoTime() + THREADS_GRACE.toNanos();
        while (true) {
            Map<String, String> left = new TreeMap<>();
            openFiles().forEach(
                    (descriptor, file) -> {
                        if (!file.equals(openBefore.get(descriptor))) {
                            left.put(descriptor, file);
                        }
                    });
            if (left.values().stream().noneMatch(file -> file.startsWith(SOCKET)) || System.nanoTime() > deadline) {
                return left;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return left;
            }
        }
    }

    /**
     * The sockets, and the files of the bins and of the temporary directories, the JVM holds open,
     * by descriptor: whatever opened them, a stream of java.io as well as a channel or a library.
     */
    private Map<String, String> openFiles() {
        Map<String, String> open = new TreeMap<>();
        if (!Files.isDirectory(OPEN_FILES)) {
            return open;
        }
        try (var descriptors = Files.newDirectoryStream(OPEN_FILES)) {
            for (Path descriptor : descriptors) {
                try {
                    Path file = Files.readSymbolicLink(descriptor);
                    if (file.toString().startsWith(SOCKET) || file.isAbsolute() && (under(file, inputs) || under(file, writable))) {
                        open.put(descriptor.getFileName().toString(), file.toString());
                    }
                } catch (IOException | RuntimeException e) {
                    // Closed meanwhile
                }
            }
        } catch (IOException e) {
            // Nothing to tell
        }
        return open;
    }

    /** The temporary directory of the JVM, when it is the one of the build: nothing else writes to it. */
    private Map<String, String> systemTemp() throws IOException {
        return complete() ? new TreeMap<>(snapshot(systemTemp, false)) : Map.of();
    }

    private void compare(String what, Map<String, String> beforeCall, Map<String, String> afterCall) {
        Set<String> all = new java.util.TreeSet<>(beforeCall.keySet());
        all.addAll(afterCall.keySet());
        for (String file : all) {
            String was = beforeCall.get(file);
            String is = afterCall.get(file);
            if (was == null) {
                violations.add(what + ": " + file + " (created)");
            } else if (is == null) {
                violations.add(what + ": " + file + " (removed)");
            } else if (!was.equals(is)) {
                violations.add(what + ": " + file + " (modified)");
            }
        }
    }

    /** The regular files under a directory, each with its size and date, or its content when {@code hashed}. */
    private Map<String, String> snapshot(Path directory, boolean hashed) throws IOException {
        Map<String, String> files = new HashMap<>();
        if (!Files.isDirectory(directory)) {
            return files;
        }
        String repository = System.getProperty("jdk.jfr.repository");
        Path recordings = repository == null ? null : real(Path.of(repository));
        Files.walkFileTree(
                directory,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        boolean skipped =
                                // What the build and the JVM write on their own
                                (dir.getParent() != null && dir.getParent().equals(project) && (name.equals("target") || name.equals(".git")))
                                        || name.startsWith("hsperfdata_")
                                        || dir.equals(recordings);
                        return skipped || files.size() > SNAPSHOT_LIMIT ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (attrs.isRegularFile()) {
                            files.put(file.toString(), hashed ? sha256(file) : attrs.size() + "@" + attrs.lastModifiedTime().toMillis());
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
        return files;
    }

    /** Leaves a thread started during the execution the time to end, before it counts as left running. */
    private void waitForThreads() {
        long deadline = System.nanoTime() + THREADS_GRACE.toNanos();
        while (System.nanoTime() < deadline
                && Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.isAlive() && !before.contains(t.getId()))) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** What the flight recorder saw of the thread of the execution and of the threads started from it. */
    private void recorded(Path dump, long self) throws IOException {
        List<RecordedEvent> events = new ArrayList<>(RecordingFile.readAllEvents(dump));
        events.sort(Comparator.comparing(RecordedEvent::getStartTime));

        Set<Long> lineage = new HashSet<>(Set.of(self));
        Map<Long, String> startedNames = new HashMap<>();
        boolean grown = true;
        while (grown) {
            grown = false;
            for (RecordedEvent event : events) {
                String type = event.getEventType().getName();
                if (!type.equals("jdk.ThreadStart") && !type.equals("jdk.VirtualThreadStart")) {
                    continue;
                }
                RecordedThread child = type.equals("jdk.ThreadStart") && event.hasField("thread") ? event.getThread("thread") : event.getThread();
                RecordedThread parent = event.hasField("parentThread") ? event.getThread("parentThread") : null;
                if (child == null || parent == null) {
                    continue;
                }
                if (lineage.contains(parent.getJavaThreadId()) && lineage.add(child.getJavaThreadId())) {
                    startedNames.put(child.getJavaThreadId(), child.getJavaName());
                    grown = true;
                }
            }
        }

        for (RecordedEvent event : events) {
            RecordedThread thread = event.getThread();
            if (thread == null || !lineage.contains(thread.getJavaThreadId())) {
                continue;
            }
            switch (event.getEventType().getName()) {
                case "jdk.FileRead" -> {
                    String path = event.getString("path");
                    if (path != null && !under(real(Path.of(path)), readable)) {
                        violations.add("read outside the bins and the temporary directory: " + real(Path.of(path)));
                    }
                }
                case "jdk.FileWrite" -> {
                    String path = event.getString("path");
                    if (path != null && !under(real(Path.of(path)), writable)) {
                        violations.add("write outside the output bin and the temporary directory: " + real(Path.of(path)));
                    }
                }
                case "jdk.ProcessStart" -> violations.add("process started: " + event.getString("command"));
                default -> { }
            }
        }
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && startedNames.containsKey(thread.getId())) {
                violations.add("thread still running after the execution: " + thread.getName());
            }
        }
    }

    private static boolean under(Path file, List<Path> roots) {
        return roots.stream().anyMatch(file::startsWith);
    }

    /**
     * The path of the JDK, absolute, symbolic links resolved when the file exists (a temporary
     * directory is often behind one). Never a path of the audited file system: the audit does not
     * watch itself.
     */
    private static Path real(Path path) {
        Path absolute = AuditFileSystemProvider.unwrap(path).toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            Path parent = absolute.getParent();
            if (parent == null || absolute.getFileName() == null) {
                return absolute;
            }
            return real(parent).resolve(absolute.getFileName());
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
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
}
