package blood;

import com.intellij.codeInsight.completion.*;
import com.intellij.ide.impl.OpenProjectTask;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.project.ex.ProjectManagerEx;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

final class EditorTest {
    static void run(Path directory, VirtualFile file) throws Exception {
        var app = ApplicationManager.getApplication();
        var manager = ProjectManagerEx.getInstanceEx();
        com.intellij.ide.trustedProjects.TrustedProjects.setProjectTrusted(directory, true);
        Project project = manager.openProject(directory, OpenProjectTask.build().asNewProject());
        if (project == null) throw new AssertionError("Could not open sample");
        try {
            app.invokeAndWait(() -> com.intellij.openapi.application.WriteAction.run(() -> {
                var modules = com.intellij.openapi.module.ModuleManager.getInstance(project);
                if (modules.getModules().length == 0) {
                    var module = modules.newModule(directory.resolve("sample.iml"), "EMPTY_MODULE");
                    com.intellij.openapi.roots.ModuleRootModificationUtil.addContentRoot(module, file.getParent().getParent());
                }
            }));
            DumbService.getInstance(project).waitForSmartMode();
            BloodRunTest.run(project, file);
            PreviewTest.run(project, file);
            BloodUsagesTest.run(project, file);
            DumbService.getInstance(project).runReadActionInSmartMode(() -> BloodHierarchyTest.run(project));
            com.intellij.openapi.application.ReadAction.run(() -> BloodParameterInfoTest.run(project, file));
            BloodTestsTest.run(project, file);
            DebugBloodTest.run(project, file);
            if (!file.getParent().equals(Server.root(project, file))) throw new AssertionError("Nested Blood package");
            com.intellij.openapi.application.ReadAction.run(() -> CompletionTest.run(project, file));
            CheckedTypesTest.run(project, file);
            CompletionTest.compiler(project, file);
            if (java.nio.file.Files.exists(directory.resolve("framework"))) VampiricTest.run(project, directory.resolve("framework"));
            var handle = new AtomicReference<Editor>();
            app.invokeAndWait(() -> {
                var editor = FileEditorManager.getInstance(project).openTextEditor(
                    new OpenFileDescriptor(project, file), true);
                if (editor == null) throw new AssertionError("editor not open");
                handle.set(editor);
                var psi = PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument());
                if (psi == null || psi.getLanguage() != Blood.LANGUAGE) throw new AssertionError("editor PSI");
                FormatTest.run(project);
                RenameTest.editor(project, editor);
                ExtractTest.run(project, editor);
                InsightTest.run(project, editor);
                completion(project, editor, psi);
                System.out.println("PASS RubyMine editor project " + project.getBasePath());
            });
            if (!app.isHeadlessEnvironment()) InteractiveTest.run(project, handle.get());
        } finally {
            app.invokeAndWait(() -> manager.forceCloseProject(project));
        }
    }

    static void replace(Project project, Editor editor, String source) {
        WriteCommandAction.runWriteCommandAction(project, () -> editor.getDocument().setText(source));
        PsiDocumentManager.getInstance(project).commitDocument(editor.getDocument());
    }

    private static void completion(Project project, Editor editor, PsiFile file) {
        String original = editor.getDocument().getText();
        String code = """
            namespace effects
            struct Profile { pub name: str, pub nation: str }
            fn render(person: Profile) -> str { person.na }
            """;
        try {
            replace(project, editor, code);
            int offset = code.indexOf("person.na") + "person.na".length();
            editor.getCaretModel().moveToOffset(offset);
            var item = file.findElementAt(offset - 1);
            var params = new CompletionParameters(item, file, CompletionType.BASIC, offset, 1, editor, () -> false);
            var contributor = CompletionContributor.forLanguage(Blood.LANGUAGE, editor).stream()
                .filter(SemanticCompletion.class::isInstance).findFirst().orElseThrow();
            var names = new HashSet<String>();
            var results = CompletionService.getCompletionService().createResultSet(params,
                result -> names.add(result.getLookupElement().getLookupString()), contributor, new PlainPrefixMatcher("na"));
            contributor.fillCompletionVariants(params, results);
            if (!names.containsAll(List.of("name", "nation"))) throw new AssertionError("completion " + names);
            System.out.println("PASS registered completion for unsaved person.na " + names);
        } finally {
            replace(project, editor, original);
        }
    }
}
