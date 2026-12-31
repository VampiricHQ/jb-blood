package blood;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.search.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import static blood.Declarations.*;

/** Only read package siblings and direct dependencies. Never spawn a compiler on a completion request. */
@Service(Service.Level.PROJECT)
public final class CompletionIndex {
    private record Entry(long stamp, List<Symbol> declarations) {}
    private final Map<String, Entry> cache = Collections.synchronizedMap(new LinkedHashMap<>(256, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, Entry> entry) { return size() > 512; }
    });

    private static String contents(VirtualFile file) {
        var document = FileDocumentManager.getInstance().getCachedDocument(file);
        if (document != null) return document.getText();
        try {
            return VfsUtilCore.loadText(file);
        } catch (IOException ignored) {
            return "";
        }
    }

    private List<Symbol> declarations(VirtualFile file) {
        var document = FileDocumentManager.getInstance().getCachedDocument(file);
        long stamp = document == null ? file.getModificationStamp() : document.getModificationStamp();
        var saved = cache.get(file.getUrl());
        if (saved != null && saved.stamp() == stamp) return saved.declarations();
        var result = new Declarations(new BloodTokens(contents(file))).read();
        cache.put(file.getUrl(), new Entry(stamp, result));
        return result;
    }

    private static boolean test(String file) {
        return file.endsWith("_tests.blood") || file.endsWith("_spec.blood") || file.equals("tests.blood");
    }

    private static Set<String> dependencies(VirtualFile manifest, boolean includeTests) {
        var names = new HashSet<String>();
        if (manifest == null) return names;
        var tokens = new BloodTokens(contents(manifest));
        for (int i = 0; i < tokens.size(); i++) {
            if (!includeTests && tokens.text(i).equals("test_deps") && tokens.pair(i + 2) > i) {
                i = tokens.pair(i + 2);
            } else if (tokens.text(i).equals("Dep") && tokens.text(i + 1).equals("{")) {
                for (int j = i + 2; j < tokens.pair(i + 1); j++) {
                    if (tokens.pair(j) > j) j = tokens.pair(j);
                    else if (tokens.text(j).equals("name") && tokens.kind(j + 2) == Scan.STRING) {
                        names.add(tokens.text(j + 2).replace("\"", ""));
                        break;
                    }
                }
            }
        }
        return names;
    }

    private static final Pattern PACKAGE_NAME = Pattern.compile("\\bname\\s*:\\s*\"([\\w.-]+)\"");

    // A freshly opened workspace may have no indexed content roots yet.
    private static Collection<VirtualFile> manifests(Project project, VirtualFile folder) {
        var files = new LinkedHashSet<VirtualFile>();
        String root = project.getBasePath();
        for (var dir = folder; dir != null && root != null && VfsUtilCore.isAncestorOrSelf(root, dir); dir = dir.getParent()) {
            var workspace = dir.findChild("workspace.blood");
            if (workspace == null || workspace.getLength() > 256_000) continue;
            for (var member : WorkspaceMembers.read(dir, contents(workspace))) {
                var manifest = member.findChild("package.blood");
                if (manifest != null) files.add(manifest);
            }
            return files;
        }
        if (!project.isDefault() && !DumbService.isDumb(project)) {
            files.addAll(FilenameIndex.getVirtualFilesByName("package.blood", GlobalSearchScope.projectScope(project)));
        }
        return files;
    }

    private static VirtualFile packageRoot(Project project, VirtualFile folder) {
        var root = project.getBasePath();
        for (var dir = folder; dir != null && root != null && VfsUtilCore.isAncestorOrSelf(root, dir); dir = dir.getParent()) {
            if (dir.findChild("package.blood") != null) return dir;
            if (dir.findChild("workspace.blood") != null) break;
        }
        return folder;
    }

    List<Symbol> project(Project project, VirtualFile current, String namespace) {
        var out = new ArrayList<Symbol>();
        if (current == null || current.getParent() == null || !current.isInLocalFileSystem()) return out;
        var folder = packageRoot(project, current.getParent());
        boolean tests = test(current.getName());
        Set<String> deps = dependencies(folder.findChild("package.blood"), tests);
        var dirs = new LinkedHashSet<VirtualFile>();
        dirs.add(folder);
        if (!deps.isEmpty()) {
            for (var file : manifests(project, folder)) {
                ProgressManager.checkCanceled();
                if (file.getLength() > 256_000 || folder.equals(file.getParent())) continue;
                var match = PACKAGE_NAME.matcher(contents(file));
                if (match.find() && deps.remove(match.group(1))) dirs.add(file.getParent());
            }
        }
        for (String dep : deps) out.add(namespace(dep.split("\\.")[0]));
        long remaining = 16_000_000;
        int count = 0, visited = 0;
        for (var dir : dirs) {
            boolean local = dir.equals(folder);
            boolean recurse = dir.findChild("package.blood") != null;
            var pending = new ArrayDeque<VirtualFile>();
            pending.add(dir);
            while (!pending.isEmpty()) {
                for (var file : pending.remove().getChildren()) {
                    ProgressManager.checkCanceled();
                    if (++visited > 24_000) return out;
                    String name = file.getName();
                    if (file.equals(current) || file.is(VFileProperty.SYMLINK) || name.startsWith(".")) continue;
                    if (file.isDirectory()) {
                        // Ordinary subfolders share their parent's Blood package. A nested manifest starts another.
                        if (recurse && !name.equals("node_modules") && file.findChild("package.blood") == null
                                && file.findChild("workspace.blood") == null) pending.add(file);
                        continue;
                    }
                    if (!name.endsWith(".blood") || name.equals("package.blood") || name.equals("workspace.blood")
                        || ((!local || !tests) && test(name)) || file.getLength() > 1_000_000) continue;
                    if (++count > 512 || (remaining -= file.getLength()) < 0) return out;
                    for (var item : declarations(file)) {
                        // Bare private names are package + namespace scoped. Private methods are file-local.
                        if (!item.restricted() || local && (item.owner().equals(namespace) || item.kind().equals("field"))) {
                            out.add(item);
                        }
                    }
                }
            }
        }
        return out;
    }

    static Symbol namespace(String path) {
        return new Symbol(parent(path), simple(path), "namespace", path, "", "", false);
    }

    // The toolchain ships public definitions as one qualified signature per line.
    // Partition once and parse only the owners requested, e.g. std.text or http.Request.
    private static final class Signatures {
        private final Map<String, List<String>> lines = new HashMap<>();
        private final Map<String, List<Symbol>> impls = new HashMap<>();
        private final Map<String, Set<String>> children = new HashMap<>();
        private final Map<String, List<Symbol>> parsed = new ConcurrentHashMap<>();

        Signatures(String filename, String version) {
            Path root = Path.of(System.getProperty("user.home"), ".blood", "default");
            try {
                Path executable = Path.of(Server.executable());
                if (executable.isAbsolute()) root = executable.toRealPath().getParent();
                if (!version.isEmpty()) {
                    var pinned = Path.of(System.getProperty("user.home"), ".blood", "toolchains", "v" + version);
                    if (Files.isDirectory(pinned)) root = pinned;
                    else if (!Files.readString(root.resolve("share/skill/.version")).strip().equals(version)) return;
                }
                var names = Pattern.compile("^\\w+ ([\\w.#]+)");
                for (String line : Files.readAllLines(root.resolve("share/skill/" + filename))) {
                    if (line.startsWith("impl ") || line.startsWith("impl<")) {
                        for (var item : new Declarations(new BloodTokens(line)).read()) {
                            if (item.kind().equals("impl"))
                                impls.computeIfAbsent(implKey(item.receiver()), k -> new ArrayList<>()).add(item);
                        }
                        continue;
                    }
                    var match = names.matcher(line);
                    if (!match.find()) continue;
                    String owner = parent(match.group(1));
                    lines.computeIfAbsent(owner, k -> new ArrayList<>()).add(line);
                    while (!owner.isEmpty()) {
                        if (!children.computeIfAbsent(parent(owner), k -> new LinkedHashSet<>()).add(owner)) break;
                        owner = parent(owner);
                    }
                }
            } catch (IOException ignored) {
                // Project completion works without an installed signature catalog.
            }
        }

        List<Symbol> get(String owner) {
            return parsed.computeIfAbsent(owner, key -> {
                var items = new ArrayList<Symbol>();
                for (String line : lines.getOrDefault(key, List.of())) {
                    for (var item : new Declarations(new BloodTokens(line)).read()) {
                        if (item.owner().equals(key)) items.add(item);
                    }
                }
                for (String line : lines.getOrDefault(parent(key), List.of())) {
                    if (!line.startsWith("type " + key + " ") && !line.startsWith("struct " + key + " ") && !line.startsWith("enum " + key + " ")
                        && !line.startsWith("struct " + key + "<") && !line.startsWith("enum " + key + "<")) continue;
                    for (var item : new Declarations(new BloodTokens(line)).read()) {
                        if (item.owner().equals(key)) items.add(item);
                    }
                }
                for (String child : children.getOrDefault(key, Set.of())) items.add(namespace(child));
                return items;
            });
        }
    }

    private static final Map<String, Signatures> catalogs = new ConcurrentHashMap<>();
    static void invalidateCatalogs() { catalogs.clear(); }
    private static Signatures catalog(String version, boolean standard) {
        String filename = standard ? "std.sig" : "pkg.sig";
        return catalogs.computeIfAbsent(version + "/" + filename, key -> new Signatures(filename, version));
    }

    private static String implKey(String type) {
        if (type.startsWith("[")) return "[]";
        if (type.startsWith("(")) return "()";
        return simple(raw(type));
    }

    static List<Symbol> implementations(String type, String version) {
        String key = implKey(type);
        var data = catalog(version, type.startsWith("std.") || !raw(type).contains("."));
        return data.impls.getOrDefault(key, List.of());
    }

    static List<Symbol> library(String owner, String version) {
        return catalog(version, owner.equals("std") || owner.startsWith("std.")).get(owner);
    }
}
