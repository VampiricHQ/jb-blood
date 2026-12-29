package blood;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.command.undo.UndoManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import javax.swing.JDialog;
import javax.swing.Timer;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import com.intellij.psi.PsiDocumentManager;

import java.io.IOException;

final class InsightTest {
    static final String CONDITIONAL = """
        namespace effects
        pub struct Profile { pub name: str, pub nation: str }
        fn render(flag: bool, person: Profile) -> str {
            let chosen = if flag { person } else { person.clone() }
            chosen.name
        }
        """;

    static void run(Project project, Editor editor) {
        var doc = editor.getDocument();
        var helper = editor.getVirtualFile().getParent().findChild("helper.blood");
        var other = FileDocumentManager.getInstance().getDocument(helper);
        String original = doc.getText(), saved = other.getText();
        try {
            if (ActionManager.getInstance().getAction("Blood.ShowType") == null) throw new AssertionError("type action");
            EditorTest.replace(project, editor, CONDITIONAL);
            editor.getCaretModel().moveToOffset(CONDITIONAL.indexOf("chosen") + 2);
            String type = ShowType.resolve(editor);
            if (!"effects.Profile".equals(type)) throw new AssertionError("binding type " + type);
            editor.getSelectionModel().setSelection(CONDITIONAL.indexOf("if flag"), CONDITIONAL.indexOf("\n    chosen.name"));
            type = ShowType.resolve(editor);
            if (!"effects.Profile".equals(type)) throw new AssertionError("selection type " + type);
            editor.getSelectionModel().removeSelection();
            System.out.println("PASS RubyMine inferred types for an unsaved binding and selected expression");

            String caller = "namespace effects\npub fn main() { let _enabled = pending_check(true) } // pending_check\n";
            String pending = saved.replace("should_run", "pending_check");
            WriteCommandAction.runWriteCommandAction(project, () -> other.setText(pending));
            EditorTest.replace(project, editor, caller);
            editor.getCaretModel().moveToOffset(caller.indexOf("pending_check") + 2);
            long stamp = doc.getModificationStamp();
            Rename.perform(project, editor, stamp, "can_run", plan -> {
                String preview = plan.preview();
                if (plan.changes().size() != 2 || !preview.contains("helper.blood") || !preview.contains("main.blood")
                        || !preview.contains("[pending_check → can_run]")) throw new AssertionError(preview);
                if (!GraphicsEnvironment.isHeadless()) cancelPreview(project, plan);
                return false;
            });
            if (!caller.equals(doc.getText()) || !pending.equals(other.getText())) throw new AssertionError("canceled preview");
            try {
                Rename.perform(project, editor, stamp, "can_run", plan -> {
                    WriteCommandAction.runWriteCommandAction(project, () -> other.setText(pending + "// edit\n"));
                    return true;
                });
                throw new AssertionError("stale preview accepted");
            } catch (IOException expected) {
                if (!expected.getMessage().contains("changed") || !caller.equals(doc.getText())
                        || !other.getText().equals(pending + "// edit\n")) throw expected;
            }
            Rename.perform(project, editor, stamp, "can_run", plan -> true);
            if (!doc.getText().equals(caller.replaceFirst("pending_check", "can_run"))
                || !other.getText().equals(pending.replace("pending_check", "can_run") + "// edit\n"))
                throw new AssertionError(doc.getText() + other.getText());
            var active = FileEditorManager.getInstance(project).getSelectedEditor(editor.getVirtualFile());
            UndoManager.getInstance(project).undo(active);
            if (!doc.getText().equals(caller) || !other.getText().equals(pending + "// edit\n"))
                throw new AssertionError("cross-file undo");
            System.out.println("PASS RubyMine cross-file rename, unsaved sources, preview, cancellation, stale edits and one-step undo");
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            editor.getSelectionModel().removeSelection();
            WriteCommandAction.runWriteCommandAction(project, () -> other.setText(saved));
            EditorTest.replace(project, editor, original);
            PsiDocumentManager.getInstance(project).commitDocument(other);
        }
    }

    private static void cancelPreview(Project project, RenameChange plan) {
        var timer = new Timer(100, event -> {
            for (var window : Window.getWindows()) {
                if (window instanceof JDialog dialog && dialog.isShowing()
                        && dialog.getTitle() != null && dialog.getTitle().startsWith("Rename Blood Symbol")) {
                    var wrapper = DialogWrapper.findInstance(dialog.getRootPane());
                    if (wrapper != null) wrapper.doCancelAction();
                }
            }
        });
        timer.start();
        try {
            if (plan.confirm(project)) throw new AssertionError("Canceled preview was accepted");
            System.out.println("PASS graphical editor rename preview dialog and cancel");
        } finally {
            timer.stop();
        }
    }
}
