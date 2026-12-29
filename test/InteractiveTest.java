package blood;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.platform.lsp.api.LspClientManager;
import com.intellij.platform.lsp.api.LspServerState;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Optional full desktop run; this project is a disposable copy of test/sample. */
final class InteractiveTest {
    static void run(Project project, Editor editor) throws Exception {
        var app = ApplicationManager.getApplication();
        String original = editor.getDocument().getText();
        try {
            await("Blood language server", () -> LspClientManager.getInstance(project)
                .getClients(Server.class).stream().anyMatch(c -> c.getState() == LspServerState.Running));
            app.invokeAndWait(() -> {
                var tabs = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                for (var other : tabs.getOpenFiles()) if (!other.equals(editor.getVirtualFile())) tabs.closeFile(other);
                tabs.openFile(editor.getVirtualFile(), true);
                editor.getContentComponent().requestFocusInWindow();
                com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project).restart();
            });
            await("unused_local inline warning", () -> warning(project, editor, "unused"));
            app.invokeAndWait(() -> EditorTest.replace(project, editor, original.replace("let unused", "let second")));
            await("moved warning after edit", () -> warning(project, editor, "second"));
            app.invokeAndWait(() -> EditorTest.replace(project, editor, original.replace("let unused", "let _unused")));
            await("clean buffer after fix", () -> !warning(project, editor, ""));
            String code = """
                namespace effects

                pub struct Profile {
                    pub name: str
                    pub nation: str
                }

                fn render(person: Profile) -> str {
                    person.na
                }
                """;
            app.invokeAndWait(() -> {
                EditorTest.replace(project, editor, code);
                editor.getCaretModel().moveToOffset(code.indexOf("person.na") + "person.na".length());
                com.intellij.openapi.wm.IdeFocusManager.getInstance(project)
                    .requestFocus(editor.getContentComponent(), true);
            });
            await("keyboard focus", editor.getContentComponent()::isFocusOwner);
            app.invokeAndWait(() -> new CodeCompletionHandlerBase(CompletionType.BASIC).invokeCompletion(project, editor));
            await("completion popup", () -> {
                var lookup = LookupManager.getActiveLookup(editor);
                if (lookup == null) return false;
                var names = lookup.getItems().stream().map(item -> item.getLookupString()).toList();
                return names.containsAll(List.of("name", "nation"));
            });
            app.invokeAndWait(() -> {
                var lookup = (com.intellij.codeInsight.lookup.impl.LookupImpl)LookupManager.getActiveLookup(editor);
                var selected = lookup.getItems().stream().filter(item -> item.getLookupString().equals("name")).findFirst().orElseThrow();
                lookup.finishLookup('\n', selected);
                if (!editor.getDocument().getText().contains("person.name")) throw new AssertionError("completion insertion");
                EditorTest.replace(project, editor, code.replace("person.na", "person"));
                editor.getCaretModel().moveToOffset(code.indexOf("person.na") + "person".length());
            });
            app.invokeAndWait(() -> {
                var data = com.intellij.ide.DataManager.getInstance().getDataContext(editor.getContentComponent());
                com.intellij.openapi.editor.actionSystem.TypedAction.getInstance().actionPerformed(editor, '.', data);
            });
            await("typed dot and completion insertion", () -> {
                var look = LookupManager.getActiveLookup(editor);
                return look != null && look.getItems().stream().anyMatch(item -> item.getLookupString().equals("nation"));
            });
            if (CheckedTypes.available()) {
                app.invokeAndWait(() -> {
                    LookupManager.hideActiveLookup(project);
                    EditorTest.replace(project, editor, InsightTest.CONDITIONAL);
                    editor.getCaretModel().moveToOffset(InsightTest.CONDITIONAL.indexOf("chosen.name"));
                    new CodeCompletionHandlerBase(CompletionType.BASIC).invokeCompletion(project, editor);
                });
                await("native local type in Ctrl+Space lookup", () -> {
                    var lookup = LookupManager.getActiveLookup(editor);
                    if (lookup == null) return false;
                    for (var item : lookup.getItems()) {
                        if (!item.getLookupString().equals("chosen")) continue;
                        var presentation = new com.intellij.codeInsight.lookup.LookupElementPresentation();
                        item.renderElement(presentation);
                        if ("effects.Profile".equals(presentation.getTypeText())) return true;
                    }
                    return false;
                });
            }
            String conditional = InsightTest.CONDITIONAL.replace("chosen.name", "chosen.na");
            int caret = conditional.indexOf("chosen.na") + "chosen.na".length();
            app.invokeAndWait(() -> {
                LookupManager.hideActiveLookup(project);
                EditorTest.replace(project, editor, conditional);
                editor.getCaretModel().moveToOffset(caret);
                var fast = SemanticCompletion.complete(project, editor.getVirtualFile(), conditional, caret);
                if (fast.stream().anyMatch(item -> item.name().equals("nation")))
                    throw new AssertionError("The compiler test can be answered by the declaration index alone");
                new CodeCompletionHandlerBase(CompletionType.BASIC).invokeCompletion(project, editor);
            });
            await("compiler completion after conditional inference", () -> {
                var lookup = LookupManager.getActiveLookup(editor);
                return lookup != null && lookup.getItems().stream().map(item -> item.getLookupString())
                    .toList().containsAll(List.of("name", "nation"));
            });
            app.invokeAndWait(() -> {
                LookupManager.hideActiveLookup(project);
                // The same receiver offset now has a different type, with different members.
                String updated = conditional.replace("Profile", "Account").replace("nation", "street").replace("chosen.na", "chosen");
                EditorTest.replace(project, editor, updated);
                editor.getCaretModel().moveToOffset(updated.lastIndexOf("chosen") + "chosen".length());
                var data = com.intellij.ide.DataManager.getInstance().getDataContext(editor.getContentComponent());
                com.intellij.openapi.editor.actionSystem.TypedAction.getInstance().actionPerformed(editor, '.', data);
            });
            await("typed dot after editing a compiler-inferred value", () -> {
                var lookup = LookupManager.getActiveLookup(editor);
                if (lookup == null) return false;
                var items = lookup.getItems().stream().map(item -> item.getLookupString()).toList();
                return items.contains("street") && !items.contains("nation");
            });
        } finally {
            app.invokeAndWait(() -> {
                LookupManager.hideActiveLookup(project);
                EditorTest.replace(project, editor, original);
            });
        }
    }

    private static boolean warning(Project project, Editor editor, String name) {
        var doc = editor.getDocument();
        return DaemonCodeAnalyzerImpl.getHighlights(doc, HighlightSeverity.WARNING, project).stream()
            .anyMatch(info -> info.getDescription() != null && info.getDescription().contains("unused_local")
                && (name.isEmpty() || info.getDescription().contains("`" + name + "`")));
    }

    private static void await(String what, BooleanSupplier check) throws InterruptedException {
        var app = ApplicationManager.getApplication();
        boolean[] done = { false };
        for (int attempt = 0; attempt < 160; attempt++) {
            app.invokeAndWait(() -> done[0] = check.getAsBoolean());
            if (done[0]) {
                System.out.println("PASS graphical editor " + what);
                return;
            }
            Thread.sleep(150);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }
}
