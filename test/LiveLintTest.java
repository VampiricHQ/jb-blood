package blood;

import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.psi.PsiFileFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

final class LiveLintTest {
    static void run(Path sample) throws Exception {
        var command = new ProcessBuilder("blood", "lsp");
        command.environment().put("BLOOD_DB", "workspace-store");
        LintSnapshot.offline(command, sample.getParent().resolve("cache"));
        if (command.environment().containsKey("BLOOD_DB")) throw new AssertionError("Inherited Blood store");
        String source = Files.readString(sample);
        var sampleInput = new BloodWorkspace.Input(sample.getParent(), sample, Map.of(sample, source), () -> false);
        var result = new LiveLint().doAnnotate(sampleInput);
        if (result == null || result.issues().size() != 1) throw new AssertionError("Expected sample lint warning");
        var issue = result.issues().getFirst();
        if (issue.severity() != HighlightSeverity.WARNING || !issue.message().contains("unused_local")
            || !"unused".equals(issue.unused()) || !issue.range().substring(source).equals("unused")) {
            throw new AssertionError(issue);
        }
        testFix(source, issue);
        Path root = Files.createTempDirectory("blood-test-project-");
        try {
            testWorkspace(root);
        } finally {
            NioFiles.deleteRecursively(root);
        }
        System.out.println("PASS live lint, workspace overlays, Unicode, cancellation and quick fix");
    }

    private static void testWorkspace(Path root) throws Exception {
        Files.writeString(root.resolve("workspace.blood"), "Workspace { members: [\"app\", \"library\"] }");
        Path app = Files.createDirectory(root.resolve("app"));
        Path lib = Files.createDirectory(root.resolve("library"));
        Files.writeString(app.resolve("package.blood"), "Package { name: \"app\", deps: [Dep { name: \"library\" }] }");
        Files.writeString(lib.resolve("package.blood"), "Package { name: \"library\" }");
        Path file = Files.writeString(app.resolve("main.blood"), "// saved");
        Path sibling = Files.writeString(lib.resolve("main.blood"), "// saved");
        String text = "namespace app\nfn check() { let _icon = \"🍁\"; let unused = library.ready() }\n";
        String library = "namespace library\npub fn ready() -> bool { true }\n";
        var input = new BloodWorkspace.Input(root, file, Map.of(file, text, sibling, library), () -> false);
        var issues = LintSnapshot.inspect(input);
        if (issues.size() != 1 || issues.getFirst().range().getStartOffset() != text.indexOf("unused")) {
            throw new AssertionError("Workspace or code-point offsets " + issues);
        }
        if (!Files.readString(file).equals("// saved") || !Files.readString(sibling).equals("// saved")) {
            throw new AssertionError("Live lint modified on-disk sources");
        }

        String fixed = text.replace("unused", "_unused");
        var clean = new BloodWorkspace.Input(root, file, Map.of(file, fixed, sibling, library), () -> false);
        if (!LintSnapshot.inspect(clean).isEmpty()) throw new AssertionError("Warning survived fix");

        String reassigned = text.replace("library.ready()", "library.ready(); unused = false");
        var written = new BloodWorkspace.Input(root, file, Map.of(file, reassigned, sibling, library), () -> false);
        if (LintSnapshot.inspect(written).getFirst().unused() != null) {
            throw new AssertionError("Offered a declaration-only edit for a reassigned local");
        }

        String conflict = text.replace("_icon", "_unused");
        var shadowed = new BloodWorkspace.Input(root, file, Map.of(file, conflict, sibling, library), () -> false);
        if (LintSnapshot.inspect(shadowed).getFirst().unused() != null) {
            throw new AssertionError("Offered a conflicting binding name");
        }

        Files.writeString(root.resolve("blood-lint.json"), "{\"allow\":[\"unused_local\"]}");
        if (!LintSnapshot.inspect(input).isEmpty()) throw new AssertionError("Ignored workspace lint configuration");

        String report = """
            {"findings":[{"rule":"unused_local","message":"bad","span":{"file":"library/main.blood","line":1,"col":1}},
                          {"rule":"broken","message":"outside","span":{"file":"app/main.blood","line":120,"col":1}}]}
            """;
        if (!LintReport.parse(report, root.relativize(file), text).isEmpty()) {
            throw new AssertionError("Findings for another file or invalid range");
        }
        try {
            LintSnapshot.inspect(new BloodWorkspace.Input(root, file, input.buffers(), () -> true));
            throw new AssertionError("Stale lint request ran");
        } catch (ProcessCanceledException expected) {
            // An edit invalidated the snapshot.
        }
    }

    private static void testFix(String source, LintReport.Issue issue) {
        var project = ProjectManager.getInstance().getDefaultProject();
        Runnable exercise = () -> WriteCommandAction.runWriteCommandAction(project, () -> {
            var file = PsiFileFactory.getInstance(project).createFileFromText("main.blood", Blood.INSTANCE, source);
            var doc = file.getViewProvider().getDocument();
            int start = issue.range().getStartOffset();
            var stale = new LiveLint.IgnoreUnused("unused", start, doc.getModificationStamp());
            doc.insertString(doc.getTextLength(), "\n");
            stale.invoke(project, null, file);
            if (!doc.getText().equals(source + "\n")) throw new AssertionError("Applied stale quick fix");
            var current = new LiveLint.IgnoreUnused("unused", start, doc.getModificationStamp());
            current.invoke(project, null, file);
            if (!doc.getText().equals(source.replace("let unused", "let _unused") + "\n")) {
                throw new AssertionError("Did not apply quick fix");
            }
        });
        var application = ApplicationManager.getApplication();
        if (application.isDispatchThread()) exercise.run();
        else application.invokeAndWait(exercise);
    }
}
