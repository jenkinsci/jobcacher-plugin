package jenkins.plugins.jobcacher.arbitrary;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.FilePath;
import hudson.Functions;
import hudson.model.TaskListener;
import hudson.util.FileVisitor;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jenkins.plugins.itemstorage.local.LocalObjectPath;
import jenkins.plugins.jobcacher.ArbitraryFileCache.CompressionMethod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SymlinkSafeDirScannerTest {

    @TempDir
    private Path tempDir;

    @ParameterizedTest
    @EnumSource(
            value = CompressionMethod.class,
            names = {"ZIP", "TARGZ", "TAR_ZSTD"})
    void symlinkedCacheRootIsCachedLikeTheDirectoryItPointsTo(CompressionMethod compressionMethod) throws Exception {
        Path target = Files.createDirectories(tempDir.resolve("target"));
        Files.writeString(target.resolve("a.txt"), "a");
        Files.createDirectories(target.resolve("sub"));
        Files.writeString(target.resolve("sub/b.txt"), "b");
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "secret");
        assumeTrue(canCreateSymbolicLink(target.resolve("inner-link"), outside), "symbolic links are not supported");
        Path rootLink = tempDir.resolve("root-link");
        Files.createSymbolicLink(rootLink, target);

        Path restored = tempDir.resolve("restored");
        cacheAndRestore(compressionMethod, rootLink, restored);

        assertThat(Files.readString(restored.resolve("a.txt")), is("a"));
        assertThat(Files.readString(restored.resolve("sub/b.txt")), is("b"));
        // The symlink inside the target directory is still not followed: it is either dropped (ZIP) or restored
        // as a symlink (TAR), but never replaced by a copy of the directory it points to.
        Path innerLink = restored.resolve("inner-link");
        assertThat(!Files.exists(innerLink, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(innerLink), is(true));
    }

    @Test
    void symlinkedScanRootIsWalkedButSymlinksBelowItAreNotFollowed() throws Exception {
        Path target = Files.createDirectories(tempDir.resolve("target"));
        Files.writeString(target.resolve("a.txt"), "a");
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "secret");
        assumeTrue(canCreateSymbolicLink(target.resolve("inner-link"), outside), "symbolic links are not supported");
        Path rootLink = tempDir.resolve("root-link");
        Files.createSymbolicLink(rootLink, target);

        RecordingVisitor visitor = new RecordingVisitor();
        new SymlinkSafeDirScanner("**/*", null, false, TaskListener.NULL).scan(rootLink.toFile(), visitor);

        assertThat(visitor.files, contains("a.txt"));
        assertThat(visitor.symlinks, contains("inner-link"));
    }

    @Test
    void unreadableExcludedDirectoryIsSkipped() throws Exception {
        Path root = createRootWithUnreadableDirectory("private");
        Path unreadable = root.resolve("private");
        Set<PosixFilePermission> original = posixPermissionsOrSkip(unreadable);
        try {
            makeUnreadable(unreadable);
            RecordingVisitor visitor = new RecordingVisitor();
            new SymlinkSafeDirScanner("**/*", "private/**", false, TaskListener.NULL).scan(root.toFile(), visitor);

            assertThat(visitor.files, contains("keep.txt"));
        } finally {
            Files.setPosixFilePermissions(unreadable, original);
        }
    }

    @Test
    void unreadableDirectoryThatCannotHoldIncludedFilesIsSkipped() throws Exception {
        Path root = createRootWithUnreadableDirectory("other");
        Path unreadable = root.resolve("other");
        Set<PosixFilePermission> original = posixPermissionsOrSkip(unreadable);
        try {
            makeUnreadable(unreadable);
            RecordingVisitor visitor = new RecordingVisitor();
            new SymlinkSafeDirScanner("keep.txt", null, false, TaskListener.NULL).scan(root.toFile(), visitor);

            assertThat(visitor.files, contains("keep.txt"));
        } finally {
            Files.setPosixFilePermissions(unreadable, original);
        }
    }

    @Test
    void unreadableIncludedDirectoryStillFails() throws Exception {
        Path root = createRootWithUnreadableDirectory("private");
        Path unreadable = root.resolve("private");
        Set<PosixFilePermission> original = posixPermissionsOrSkip(unreadable);
        try {
            makeUnreadable(unreadable);
            RecordingVisitor visitor = new RecordingVisitor();
            assertThrows(
                    IOException.class,
                    () -> new SymlinkSafeDirScanner("**/*", null, false, TaskListener.NULL)
                            .scan(root.toFile(), visitor));
        } finally {
            Files.setPosixFilePermissions(unreadable, original);
        }
    }

    @Test
    void unreadableScanRootStillFails() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("root"));
        Files.writeString(root.resolve("keep.txt"), "keep");
        Set<PosixFilePermission> original = posixPermissionsOrSkip(root);
        try {
            makeUnreadable(root);
            RecordingVisitor visitor = new RecordingVisitor();
            assertThrows(
                    IOException.class,
                    () -> new SymlinkSafeDirScanner("**/*", null, false, TaskListener.NULL)
                            .scan(root.toFile(), visitor));
        } finally {
            Files.setPosixFilePermissions(root, original);
        }
    }

    @Test
    void readableDirectoriesAreStillFilteredByIncludesAndExcludes() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("root"));
        Files.writeString(root.resolve("keep.txt"), "keep");
        Files.writeString(Files.createDirectories(root.resolve("private")).resolve("secret.txt"), "secret");
        Files.writeString(Files.createDirectories(root.resolve("other")).resolve("x.txt"), "x");

        RecordingVisitor visitor = new RecordingVisitor();
        new SymlinkSafeDirScanner("**/*", "private/**", false, TaskListener.NULL).scan(root.toFile(), visitor);

        assertThat(visitor.files, containsInAnyOrder("keep.txt", "other/x.txt"));
    }

    private Path createRootWithUnreadableDirectory(String name) throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("root"));
        Files.writeString(root.resolve("keep.txt"), "keep");
        Files.writeString(Files.createDirectories(root.resolve(name)).resolve("secret.txt"), "secret");
        return root;
    }

    private static Set<PosixFilePermission> posixPermissionsOrSkip(Path directory) throws IOException {
        assumeFalse(Functions.isWindows(), "POSIX permissions are not supported on Windows");
        assumeTrue(
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "POSIX permissions are not supported");
        return Files.getPosixFilePermissions(directory);
    }

    /** Removes all permissions from the directory, unless the test still can read it (e.g. running as root). */
    private static void makeUnreadable(Path directory) throws IOException {
        Files.setPosixFilePermissions(directory, Set.of());
        assumeFalse(Files.isReadable(directory) && Files.isExecutable(directory), "directory is still readable");
    }

    private static boolean canCreateSymbolicLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private void cacheAndRestore(CompressionMethod compressionMethod, Path source, Path restored)
            throws IOException, InterruptedException {
        ArbitraryFileCacheStrategy strategy = compressionMethod.getCacheStrategy();
        LocalObjectPath cache = new LocalObjectPath(new FilePath(tempDir.resolve("storage")
                .resolve(strategy.createCacheName("cache"))
                .toFile()));
        FilePath workspacePath = new FilePath(
                Files.createDirectories(tempDir.resolve("workspace")).toFile());

        strategy.cache(new FilePath(source.toFile()), "**/*", null, true, cache, workspacePath, TaskListener.NULL);
        strategy.restore(cache, new FilePath(restored.toFile()), workspacePath);
    }

    private static final class RecordingVisitor extends FileVisitor {

        private final List<String> files = new ArrayList<>();
        private final List<String> symlinks = new ArrayList<>();

        @Override
        public void visit(File file, String relativePath) {
            files.add(relativePath);
        }

        @Override
        public void visitSymlink(File link, String target, String relativePath) {
            symlinks.add(relativePath);
        }

        @Override
        public boolean understandsSymlink() {
            return true;
        }
    }
}
