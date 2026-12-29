package blood;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.vfs.VFileProperty;
import com.intellij.openapi.vfs.VirtualFile;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Blood's workspace members, expanded identically for rename mirrors and the IDE's VFS. */
abstract class WorkspaceMembers<T> {
    private static final String PACKAGE = "package.blood", WORKSPACE = "workspace.blood";
    private static final int LIMIT = 65_536;

    private static final WorkspaceMembers<Path> DISK = new WorkspaceMembers<>() {
        String name(Path file) { return file.getFileName().toString(); }
        boolean link(Path file) { return Files.isSymbolicLink(file); }
        boolean directory(Path file) { return Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS); }
        boolean manifest(Path file) { return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS); }
        Path child(Path dir, String name) { return dir.resolve(name); }
        Iterable<Path> children(Path dir) throws IOException {
            try (var files = Files.list(dir)) { return files.toList(); }
        }
    };

    private static final WorkspaceMembers<VirtualFile> VFS = new WorkspaceMembers<>() {
        String name(VirtualFile file) { return file.getName(); }
        boolean link(VirtualFile file) { return file.is(VFileProperty.SYMLINK); }
        boolean directory(VirtualFile file) { return file.isDirectory(); }
        boolean manifest(VirtualFile file) { return !file.isDirectory(); }
        VirtualFile child(VirtualFile dir, String name) { return dir.findChild(name); }
        Iterable<VirtualFile> children(VirtualFile dir) {
            // Never refresh the project tree while computing completion under read access.
            return Arrays.asList(dir.getChildren());
        }
    };

    abstract String name(T file);
    abstract boolean link(T file);
    abstract boolean directory(T file);
    abstract boolean manifest(T file);
    abstract T child(T dir, String name);
    abstract Iterable<T> children(T dir) throws IOException;

    static List<Path> read(Path root) throws IOException {
        DISK.checkLink(root);
        Path ws = root.resolve(WORKSPACE);
        DISK.checkLink(ws);
        if (!DISK.manifest(ws)) return List.of(root);
        List<Path> members = DISK.expand(root, Files.readString(ws));
        if (members.isEmpty()) throw new IOException("Cannot determine the Blood workspace members.");
        return members;
    }

    static List<VirtualFile> read(VirtualFile root, String text) {
        try {
            VFS.checkLink(root);
            return VFS.expand(root, text);
        } catch (IOException e) {
            return List.of(); // An incomplete manifest cannot safely confer package visibility.
        }
    }

    private static List<String> patterns(String text) throws IOException {
        var tokens = new BloodTokens(text);
        for (int i = 0; i < tokens.size(); i++) {
            if (!tokens.text(i).equals("members") || !tokens.text(i + 1).equals(":")
                || !tokens.text(i + 2).equals("[")) continue;
            var result = new ArrayList<String>();
            for (int j = i + 3; j < tokens.pair(i + 2); j++) {
                if (tokens.text(j).equals(",")) continue;
                String value = tokens.text(j);
                if (tokens.kind(j) != Scan.STRING || value.length() < 3
                        || !value.startsWith("\"") || !value.endsWith("\""))
                    throw new IOException("Invalid Blood workspace member.");
                result.add(value.substring(1, value.length() - 1));
            }
            return result;
        }
        return List.of();
    }

    private void checkLink(T entry) throws IOException {
        if (entry != null && link(entry))
            throw new IOException("Blood workspace member traverses a symbolic link at " + entry);
    }

    private boolean hasPackage(T dir) throws IOException {
        T pkg = child(dir, PACKAGE);
        checkLink(pkg);
        return pkg != null && manifest(pkg);
    }

    private static boolean skipped(String name) {
        return name.startsWith(".") || name.equals("target") || name.equals("node_modules");
    }

    private record Folder<T>(T dir, String relative) {}

    private List<T> expand(T root, String text) throws IOException {
        var members = new LinkedHashSet<T>();
        int visited = 0;
        for (String pattern : patterns(text)) {
            ProgressManager.checkCanceled();
            boolean deep = pattern.equals("**") || pattern.endsWith("/**");
            boolean shallow = pattern.endsWith("/*");
            if (pattern.startsWith("/") || pattern.contains("//") || pattern.contains("\\"))
                throw new IOException("Workspace member outside the project.");
            String prefix = pattern.equals("**") ? "." : deep || shallow
                ? pattern.substring(0, pattern.lastIndexOf('/')) : pattern;
            T base = root;
            for (String part : prefix.split("/")) {
                if (part.isEmpty() || part.equals(".")) continue;
                if (skipped(part) || part.contains(":") || part.contains("*") || part.indexOf(0) >= 0)
                    throw new IOException("Invalid workspace member " + pattern);
                if (base == null) continue; // Validate remaining components even for missing glob parents.
                base = child(base, part);
                checkLink(base);
                if (base != null && !directory(base)) base = null;
            }
            if (base == null) {
                if (deep || shallow) continue;
                throw new IOException("Missing Blood workspace member " + pattern);
            }
            if (!deep && !shallow) {
                if (!hasPackage(base)) throw new IOException("Missing package.blood in " + pattern);
                members.add(base);
                continue;
            }

            // A glob does not include its base. Recursive globs continue through package
            // boundaries. Each expansion sorts independently, preserving manifest order.
            var queue = new ArrayDeque<Folder<T>>();
            queue.add(new Folder<>(base, ""));
            var found = new TreeMap<String, T>();
            while (!queue.isEmpty()) {
                Folder<T> parent = queue.remove();
                for (T entry : children(parent.dir())) {
                    ProgressManager.checkCanceled();
                    String name = name(entry);
                    if (skipped(name)) continue;
                    checkLink(entry);
                    if (!directory(entry)) continue;
                    if (++visited > LIMIT) throw new IOException("Too many workspace directories.");
                    String relative = parent.relative() + name;
                    if (hasPackage(entry)) found.put(relative, entry);
                    if (deep) queue.add(new Folder<>(entry, relative + "/"));
                }
            }
            members.addAll(found.values());
        }
        return List.copyOf(members);
    }

    /** Visit each declared package exactly once. A nested manifest starts a separate package. */
    static List<Path> files(Path root) throws IOException {
        var sources = new ArrayList<Path>();
        List<Path> members = read(root);
        // The workspace's own entry point may live in a root manifest outside members.
        if (!members.contains(root) && DISK.hasPackage(root)) sources.add(root.resolve(PACKAGE));
        for (Path member : members) {
            Files.walkFileTree(member, new SimpleFileVisitor<>() {
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    ProgressManager.checkCanceled();
                    if (!dir.equals(member) && (skipped(dir.getFileName().toString())
                            || Files.exists(dir.resolve(PACKAGE), LinkOption.NOFOLLOW_LINKS)
                            || Files.exists(dir.resolve(WORKSPACE), LinkOption.NOFOLLOW_LINKS)
                            || Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)))
                        return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String name = file.getFileName().toString();
                    if (!skipped(name) && name.endsWith(".blood") && !name.equals(WORKSPACE)) {
                        DISK.checkLink(file);
                        if (attrs.isRegularFile()) sources.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return sources;
    }
}
