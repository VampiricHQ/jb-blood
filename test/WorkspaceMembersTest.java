package blood;

import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.Set;

final class WorkspaceMembersTest {
    static void run() throws Exception {
        Path root = Files.createTempDirectory("jb-blood-members-");
        try {
            Path app = member(root, "apps/console", "console");
            Path code = member(root, "pkg/model/codec", "codec");
            Path model = member(root, "pkg/model", "model");
            Path support = member(root, "support", "support");
            Path nested = member(root, "apps/console/example", "example");
            member(root, ".blood/pkgs/stale", "stale");
            member(root, "target/generated", "generated");
            member(root, "node_modules/ignored", "ignored");
            member(root, "pkg/.old", "old");
            Files.writeString(support.resolve("check.blood"), "namespace support\npub fn ok() -> bool { true }\n");
            Files.writeString(code.resolve("check.blood"), "namespace codec\npub fn ok() -> bool { true }\n");
            Path source = Files.writeString(Files.createDirectory(model.resolve("src")).resolve("id.blood"),
                "namespace model\npub fn id() -> u64 { 1 }\n");
            Path user = Files.writeString(app.resolve("main.blood"), "namespace console\nfn read() -> u64 { model.id() }\n");
            Files.writeString(app.resolve("package.blood"), "Package { name: \"console\", deps: [Dep { name: \"model\" }] }");
            Files.writeString(nested.resolve("main.blood"), Files.readString(user));
            Path ws = Files.writeString(root.resolve("workspace.blood"), """
                // members: ["wrong"]
                Workspace { members: ["support", "pkg/**", "apps/*",] }
                """);
            var expected = List.of(support, model, code, app);
            if (!WorkspaceMembers.read(root).equals(expected)) throw new AssertionError(WorkspaceMembers.read(root));
            if (ApplicationManager.getApplication() != null) checkVfs(root, Files.readString(ws), expected);
            var files = WorkspaceMembers.files(root);
            if (!files.containsAll(List.of(source, user)) || files.size() != expected.size() + 4)
                throw new AssertionError("Workspace includes unrelated sources " + files);

            var changes = ProjectRename.plan(root, source, Files.readString(source).indexOf("id()"), "key");
            if (!changes.keySet().equals(Set.of(source, user)))
                throw new AssertionError("Cross-package glob rename " + changes);

            Files.writeString(ws, "Workspace { members: [\"./support\", \"**\"] }");
            if (!WorkspaceMembers.read(root).equals(List.of(support, app, nested, model, code)))
                throw new AssertionError("Root glob did not respect package order and exclusions");
            for (String path : List.of("../outside", "/outside", "apps/../support", "C:/outside",
                    "apps\\console", ".blood/pkgs/stale", "pkg/*/codec")) {
                Files.writeString(ws, "Workspace { members: [\"support\", \"" + path + "\"] }");
                reject(root, path);
            }

            Files.writeString(ws, "Workspace { members: [\"pkg/**\"] }");
            Path link = Files.createSymbolicLink(root.resolve("pkg/link"), support);
            reject(root, "recursive link");
            Files.writeString(ws, "Workspace { members: [\"pkg/link\"] }");
            reject(root, "literal link");
            Files.delete(link);
            Files.delete(ws);
            if (!WorkspaceMembers.read(support).equals(List.of(support))) throw new AssertionError("Standalone package");
        } finally {
            NioFiles.deleteRecursively(root);
        }
        System.out.println("PASS workspace glob discovery, scope, symlink safety and cross-package rename");
    }

    private static void checkVfs(Path root, String manifest, List<Path> expected) {
        var fs = LocalFileSystem.getInstance();
        var dir = fs.refreshAndFindFileByNioFile(root);
        if (dir == null) throw new AssertionError("No workspace directory in RubyMine");
        for (Path pkg : expected) fs.refreshAndFindFileByNioFile(pkg.resolve("package.blood"));
        var members = ReadAction.computeBlocking(() ->
            WorkspaceMembers.read(dir, manifest).stream().map(VirtualFile::toNioPath).toList());
        if (!members.equals(expected)) throw new AssertionError("VFS workspace members " + members);
    }

    private static Path member(Path root, String name, String pkg) throws IOException {
        Path dir = Files.createDirectories(root.resolve(name));
        Files.writeString(dir.resolve("package.blood"), "Package { name: \"" + pkg + "\" }");
        return dir;
    }

    private static void reject(Path root, String pattern) throws IOException {
        try {
            WorkspaceMembers.read(root);
            throw new AssertionError("Accepted invalid workspace member " + pattern);
        } catch (IOException expected) {
            // Malformed members must not redirect refactoring outside the workspace.
        }
    }
}
