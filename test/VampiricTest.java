package blood;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import java.nio.file.*;
import java.util.Map;

/** Optional, against an isolated source-only copy of vampiric-web/framework. */
final class VampiricTest {
    static void run(Project project, Path framework) throws Exception {
        Path api = framework.resolve("server/api.blood");
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(api);
        if (file == null) throw new AssertionError(api);
        if (!Server.root(project, file).toNioPath().equals(framework)) throw new AssertionError("Blood workspace root");
        ReadAction.run(() -> {
            member(project, file, "vamp_web.Req", "RequestStatus");
            member(project, file, "vamp_web.request_status().me", "message");
            member(project, file, "req.hea", "header");
            member(project, file, "std.sys.Fs.re", "read_text");
        });

        String source = Files.readString(api);
        String edited = source.replace("let body = req.body_bytes()", "let check_diagnostic = true\n    let body = req.body_bytes()");
        int offset = edited.indexOf("check_diagnostic");
        var input = new BloodWorkspace.Input(framework, api, Map.of(api, edited), () -> false);
        if (offset < 0 || LintSnapshot.inspect(input).stream().noneMatch(issue ->
            issue.range().getStartOffset() == offset && issue.message().contains("unused_local"))) {
            throw new AssertionError("Expected a lint warning for check_diagnostic");
        }
        if (!Files.readString(api).equals(source)) throw new AssertionError("Saved editor text");
        try (var mirror = BloodWorkspace.mirror(input, BloodWorkspace.read(input, false))) {
            int start = edited.indexOf("result.endpoints");
            int dot = start + "result".length();
            var checked = CheckedTypes.read(mirror.file(), edited);
            if (CheckedTypes.available()) {
                String endpoints = checked.expression(start, start + "result.endpoints".length());
                if (!"vamp_web.ApiSchema".equals(checked.receiver(edited, dot))
                        || !"std.Vec<vamp_web.ApiEndpoint>".equals(endpoints))
                    throw new AssertionError("Missing Vampiric compiler types in the editor snapshot");
                System.out.println("PASS Vampiric native compiler type of result.endpoints " + endpoints);
            }
            var type = CompilerTypes.receiver(mirror.file(), checked, dot);
            if (!"vamp_web.ApiSchema".equals(type)) throw new AssertionError("Vampiric receiver " + type);
            System.out.println("PASS Vampiric cross-package compiler inference " + type);
        }
        Path assets = framework.resolve("web/assets.blood");
        String code = Files.readString(assets);
        int name = code.indexOf("asset_type(name:") + "asset_type(".length();
        var edits = RenameSession.plan(assets, code, name, "filename");
        if (edits.size() < 2 || edits.stream().anyMatch(e -> !code.substring(e.start(), e.end()).equals("name")))
            throw new AssertionError("Unexpected asset_type edits " + edits);
        System.out.println("PASS Vampiric workspace completion, live lint and " + edits.size() + " asset_type rename edits");

        var snapshot = new BloodWorkspace.Input(framework, assets, Map.of(assets, code), () -> false);
        var rename = RenameChange.plan(snapshot, code.indexOf("fn asset_type") + 3, "asset_media_type");
        if (!rename.changes().containsKey(Path.of("server/assets.blood"))
            || !rename.changes().containsKey(Path.of("web/assets.blood"))
            || !rename.changes().containsKey(Path.of("web/assets_tests.blood"))
            || !Files.readString(assets).equals(code))
            throw new AssertionError(rename.preview());
        int count = rename.changes().values().stream().mapToInt(java.util.List::size).sum();
        System.out.println("PASS Vampiric asset_type rename " + count + " edits in " + rename.changes().keySet());
    }

    private static void member(Project project, VirtualFile file, String expression, String expected) {
        String code = "namespace vamp_server\nfn test_request(req: http.Request) { " + expression;
        var result = SemanticCompletion.complete(project, file, code, code.length());
        if (result.stream().noneMatch(item -> item.name().equals(expected))) throw new AssertionError(expression);
    }
}
