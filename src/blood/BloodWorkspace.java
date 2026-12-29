package blood;

import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.vfs.VirtualFile;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;

/** The editor captures immutable buffers under read access. Only workers touch the filesystem. */
final class BloodWorkspace {
    private static final Set<String> SKIP = Set.of(".git", ".idea", ".blood", "node_modules");
    private static final long MAX_BYTES = 32L * 1024 * 1024;

    record Input(Path base, Path file, Map<Path, CharSequence> buffers, BooleanSupplier stale) {
        void checkCurrent() {
            ProgressManager.checkCanceled();
            if (stale.getAsBoolean()) throw new ProcessCanceledException();
        }
    }

    static Input capture(Project project, VirtualFile file) {
        if (file == null || !file.isInLocalFileSystem() || file.getFileType() != Blood.INSTANCE
            || project.getBasePath() == null || !TrustedProjects.isProjectTrusted(project)) return null;
        var base = Path.of(project.getBasePath());
        var path = file.toNioPath();
        var manager = FileDocumentManager.getInstance();
        var document = manager.getCachedDocument(file);
        if (!path.startsWith(base) || document == null) return null;
        var buffers = new HashMap<Path, CharSequence>();
        var stamps = new HashMap<Document, Long>();
        for (var other : manager.getUnsavedDocuments()) {
            var sibling = manager.getFile(other);
            if (sibling == null || !sibling.isInLocalFileSystem() || !includes(sibling.getName())) continue;
            var otherPath = sibling.toNioPath();
            if (!otherPath.startsWith(base)) continue;
            buffers.put(otherPath, other.getImmutableCharSequence());
            stamps.put(other, other.getModificationStamp());
        }
        buffers.put(path, document.getImmutableCharSequence());
        stamps.put(document, document.getModificationStamp());
        return new Input(base, path, buffers, () -> project.isDisposed() || !file.isValid()
            || stamps.entrySet().stream().anyMatch(e -> e.getKey().getModificationStamp() != e.getValue()));
    }

    static boolean includes(String name) {
        return name.endsWith(".blood") || name.equals("package.lock") || name.equals("blood-lint.json");
    }

    private static Path manifestRoot(Input input) {
        Path nearest = null;
        for (Path dir = input.file().getParent(); dir != null && dir.startsWith(input.base()); dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("workspace.blood"), LinkOption.NOFOLLOW_LINKS)) return dir;
            if (nearest == null && Files.isRegularFile(dir.resolve("package.blood"), LinkOption.NOFOLLOW_LINKS)) {
                nearest = dir;
            }
        }
        return nearest;
    }

    /** Project edits retain the exact sources used by the compiler for validation before writing. */
    record Sources(Path root, Map<Path, String> files, boolean loose) {
        Path relative(Path file) { return root.relativize(file); }
    }

    static Sources read(Input input, boolean refactoring) throws IOException {
        input.checkCurrent();
        var root = manifestRoot(input);
        if (root == null) {
            if (3L * input.buffers().get(input.file()).length() > MAX_BYTES) throw new IOException("File is too large");
            return new Sources(input.file().getParent(),
                Map.of(input.file().getFileName(), input.buffers().get(input.file()).toString()), true);
        }
        var sources = new TreeMap<Path, String>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            private long bytes;
            private int entries;

            private void visit() throws IOException {
                if (++entries > 50_000) throw new IOException("Blood workspace exceeds the 50,000 entry limit.");
                if (entries % 64 == 0) input.checkCurrent();
            }

            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                visit();
                return SKIP.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                visit();
                if (!includes(file.getFileName().toString())) return FileVisitResult.CONTINUE;
                if (refactoring && !attributes.isRegularFile())
                    throw new IOException("Cannot safely rename through linked source " + file);
                if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
                var buffer = input.buffers().get(file);
                bytes += buffer == null ? attributes.size() : 3L * buffer.length();
                if (bytes > MAX_BYTES) throw new IOException("Blood workspace exceeds the 32 MiB source limit.");
                String text = buffer == null ? Files.readString(file) : buffer.toString();
                if (text.startsWith("\uFEFF")) text = text.substring(1);
                // A Document uses LF even when the backing file is saved with CRLF.
                if (text.indexOf('\r') >= 0) text = text.replace("\r\n", "\n").replace('\r', '\n');
                sources.put(root.relativize(file), text);
                return FileVisitResult.CONTINUE;
            }
        });
        input.checkCurrent();
        if (!sources.containsKey(root.relativize(input.file()))) throw new IOException("Source is not in the Blood workspace.");
        return new Sources(root, Collections.unmodifiableMap(sources), false);
    }

    /** A compiler may modify its private mirror. No staged paths are shared with the checkout. */
    record Mirror(Path temp, Path root, Path file) implements AutoCloseable {
        @Override public void close() throws IOException { NioFiles.deleteRecursively(temp); }
    }

    static Mirror mirror(Input input, Sources sources) throws IOException {
        input.checkCurrent();
        var temp = Files.createTempDirectory("jb-blood-");
        try {
            var root = Files.createDirectory(temp.resolve("src"));
            if (sources.loose()) Files.writeString(root.resolve("package.blood"), "Package { name: \"scratch\" }\n");
            for (var entry : sources.files().entrySet()) {
                input.checkCurrent();
                Path target = root.resolve(entry.getKey());
                Files.createDirectories(target.getParent());
                Files.writeString(target, entry.getValue());
            }
            return new Mirror(temp, root, root.resolve(sources.relative(input.file())));
        } catch (IOException | RuntimeException e) {
            NioFiles.deleteRecursively(temp);
            throw e;
        }
    }
}
