package fr.xelians.xdh.studio.test;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * The file system of the JVM that runs the tests of a worker: the one of the JDK, with every
 * operation of {@code java.nio.file} shown to the execution that does it ({@link ExecutionAudit}).
 * Opening, creating, deleting, moving, copying a file and listing a directory outside what the
 * execution may touch is refused on the spot, with an {@code AccessDeniedException} whose stack
 * trace says where the worker did it.
 *
 * <p>Installed with the system property the JDK reads at startup, set by
 * datahub-studio-worker-parent on the JVM of the tests:
 * {@code -Djava.nio.file.spi.DefaultFileSystemProvider=fr.xelians.xdh.studio.test.AuditFileSystemProvider}.
 * Outside the execution of a worker it changes nothing.
 */
public final class AuditFileSystemProvider extends FileSystemProvider {

    private final FileSystemProvider delegate;
    private final AuditFileSystem fileSystem;

    /** Called by the JDK with its own provider. */
    public AuditFileSystemProvider(FileSystemProvider delegate) {
        this.delegate = delegate;
        this.fileSystem = new AuditFileSystem(delegate.getFileSystem(URI.create("file:///")));
        // The temporary directory of the JVM is the one of the build: it exists before anything asks for it
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null) {
            new File(tmp).mkdirs();
        }
    }

    /** Whether the file system of this JVM is the audited one. */
    static boolean installed() {
        return java.nio.file.FileSystems.getDefault() instanceof AuditFileSystem;
    }

    /** The path of the JDK behind a path of this file system. */
    static Path unwrap(Path path) {
        return path instanceof AuditPath audited ? audited.delegate : path;
    }

    private Path wrap(Path path) {
        return path == null ? null : new AuditPath(path);
    }

    private static Path read(String operation, Path path) throws IOException {
        Path real = unwrap(path);
        ExecutionAudit.fileOperation(operation, real, false);
        return real;
    }

    private static Path write(String operation, Path path) throws IOException {
        Path real = unwrap(path);
        ExecutionAudit.fileOperation(operation, real, true);
        return real;
    }

    private static Path open(Path path, Set<? extends OpenOption> options) throws IOException {
        boolean writes = false;
        for (OpenOption option : options) {
            if (option != StandardOpenOption.READ && option instanceof StandardOpenOption) {
                writes |= option != StandardOpenOption.SYNC && option != StandardOpenOption.DSYNC && option != StandardOpenOption.SPARSE;
            }
        }
        return writes ? write("write", path) : read("read", path);
    }

    @Override
    public String getScheme() {
        return delegate.getScheme();
    }

    @Override
    public FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
        return delegate.newFileSystem(uri, env);
    }

    @Override
    public FileSystem getFileSystem(URI uri) {
        delegate.getFileSystem(uri);
        return fileSystem;
    }

    @Override
    public Path getPath(URI uri) {
        return wrap(delegate.getPath(uri));
    }

    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        return delegate.newByteChannel(open(path, options), options, attrs);
    }

    @Override
    public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        return delegate.newFileChannel(open(path, options), options, attrs);
    }

    @Override
    public AsynchronousFileChannel newAsynchronousFileChannel(
            Path path, Set<? extends OpenOption> options, ExecutorService executor, FileAttribute<?>... attrs) throws IOException {
        return delegate.newAsynchronousFileChannel(open(path, options), options, executor, attrs);
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        DirectoryStream<Path> stream = delegate.newDirectoryStream(read("list", dir), entry -> filter.accept(wrap(entry)));
        return new DirectoryStream<>() {
            @Override
            public Iterator<Path> iterator() {
                Iterator<Path> entries = stream.iterator();
                return new Iterator<>() {
                    public boolean hasNext() { return entries.hasNext(); }
                    public Path next() { return wrap(entries.next()); }
                };
            }

            @Override
            public void close() throws IOException {
                stream.close();
            }
        };
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        delegate.createDirectory(write("create", dir), attrs);
    }

    @Override
    public void createSymbolicLink(Path link, Path target, FileAttribute<?>... attrs) throws IOException {
        delegate.createSymbolicLink(write("create", link), unwrap(target), attrs);
    }

    @Override
    public void createLink(Path link, Path existing) throws IOException {
        delegate.createLink(write("create", link), read("read", existing));
    }

    @Override
    public void delete(Path path) throws IOException {
        delegate.delete(write("delete", path));
    }

    @Override
    public boolean deleteIfExists(Path path) throws IOException {
        return delegate.deleteIfExists(write("delete", path));
    }

    @Override
    public Path readSymbolicLink(Path link) throws IOException {
        return wrap(delegate.readSymbolicLink(unwrap(link)));
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) throws IOException {
        delegate.copy(read("copy from", source), write("copy to", target), options);
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) throws IOException {
        delegate.move(write("move from", source), write("move to", target), options);
    }

    @Override
    public boolean isSameFile(Path path, Path other) throws IOException {
        return delegate.isSameFile(unwrap(path), unwrap(other));
    }

    @Override
    public boolean isHidden(Path path) throws IOException {
        return delegate.isHidden(unwrap(path));
    }

    @Override
    public FileStore getFileStore(Path path) throws IOException {
        return delegate.getFileStore(unwrap(path));
    }

    // Asking whether a file exists, its size or its date is not policed: every library does it on
    // its way to a file, and creating a directory asks it of each of its parents.
    @Override
    public void checkAccess(Path path, AccessMode... modes) throws IOException {
        delegate.checkAccess(unwrap(path), modes);
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        return delegate.getFileAttributeView(unwrap(path), type, options);
    }

    @Override
    public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
        return delegate.readAttributes(unwrap(path), type, options);
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        return delegate.readAttributes(unwrap(path), attributes, options);
    }

    @Override
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        delegate.setAttribute(write("change", path), attribute, value, options);
    }

    /** The file system of the JDK, whose paths come back to this provider. */
    final class AuditFileSystem extends FileSystem {
        private final FileSystem real;

        AuditFileSystem(FileSystem real) {
            this.real = real;
        }

        @Override public FileSystemProvider provider() { return AuditFileSystemProvider.this; }
        @Override public void close() throws IOException { real.close(); }
        @Override public boolean isOpen() { return real.isOpen(); }
        @Override public boolean isReadOnly() { return real.isReadOnly(); }
        @Override public String getSeparator() { return real.getSeparator(); }
        @Override public Iterable<FileStore> getFileStores() { return real.getFileStores(); }
        @Override public Set<String> supportedFileAttributeViews() { return real.supportedFileAttributeViews(); }
        @Override public UserPrincipalLookupService getUserPrincipalLookupService() { return real.getUserPrincipalLookupService(); }
        @Override public WatchService newWatchService() throws IOException { return real.newWatchService(); }

        @Override
        public Iterable<Path> getRootDirectories() {
            List<Path> roots = new ArrayList<>();
            real.getRootDirectories().forEach(root -> roots.add(wrap(root)));
            return roots;
        }

        @Override
        public Path getPath(String first, String... more) {
            return wrap(real.getPath(first, more));
        }

        @Override
        public PathMatcher getPathMatcher(String syntaxAndPattern) {
            PathMatcher matcher = real.getPathMatcher(syntaxAndPattern);
            return path -> matcher.matches(unwrap(path));
        }
    }

    /** A path of the JDK, of the audited file system: every operation on it goes through the provider above. */
    final class AuditPath implements Path {
        private final Path delegate;

        AuditPath(Path delegate) {
            this.delegate = delegate;
        }

        @Override public FileSystem getFileSystem() { return fileSystem; }
        @Override public boolean isAbsolute() { return delegate.isAbsolute(); }
        @Override public Path getRoot() { return wrap(delegate.getRoot()); }
        @Override public Path getFileName() { return wrap(delegate.getFileName()); }
        @Override public Path getParent() { return wrap(delegate.getParent()); }
        @Override public int getNameCount() { return delegate.getNameCount(); }
        @Override public Path getName(int index) { return wrap(delegate.getName(index)); }
        @Override public Path subpath(int beginIndex, int endIndex) { return wrap(delegate.subpath(beginIndex, endIndex)); }
        @Override public boolean startsWith(Path other) { return delegate.startsWith(unwrap(other)); }
        @Override public boolean endsWith(Path other) { return delegate.endsWith(unwrap(other)); }
        @Override public Path normalize() { return wrap(delegate.normalize()); }
        @Override public Path resolve(Path other) { return wrap(delegate.resolve(unwrap(other))); }
        @Override public Path relativize(Path other) { return wrap(delegate.relativize(unwrap(other))); }
        @Override public URI toUri() { return delegate.toUri(); }
        @Override public Path toAbsolutePath() { return wrap(delegate.toAbsolutePath()); }
        @Override public Path toRealPath(LinkOption... options) throws IOException { return wrap(delegate.toRealPath(options)); }
        @Override public int compareTo(Path other) { return delegate.compareTo(unwrap(other)); }
        @Override public boolean equals(Object other) { return other instanceof AuditPath path && delegate.equals(path.delegate); }
        @Override public int hashCode() { return delegate.hashCode(); }
        @Override public String toString() { return delegate.toString(); }

        @Override
        public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) throws IOException {
            return delegate.register(watcher, events, modifiers);
        }
    }
}
