package blood;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.command.undo.UndoManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.psi.PsiDocumentManager;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.io.IOException;
import javax.swing.JDialog;
import javax.swing.Timer;

final class ExtractTest {
    private static final String SOURCE = """
        namespace effects
        pub fn main() { let _v = combine(4, 2); let _flag = false && should_run(true) }
        fn combine(a: i32, b: i32) -> i32 {
            let offset = a + 2
            offset * b + offset
        } // keep this comment
        /// Unreferenced.
        priv fn spare() -> bool { true }
        """;

    static void run(Project project, Editor editor) {
        var actions = ActionManager.getInstance();
        if (!(actions.getAction("Blood.ExtractFunction") instanceof Extract.Function function)
                || !(actions.getAction("Blood.ExtractVariable") instanceof Extract.Variable variable)
                || !(actions.getAction("Blood.ChangeSignature") instanceof FunctionRefactoring.ChangeSignature)
                || !(actions.getAction("Blood.SafeDelete") instanceof FunctionRefactoring.SafeDelete))
            throw new AssertionError("Missing Blood refactoring action");
        var doc = editor.getDocument();
        var other = FileDocumentManager.getInstance().getDocument(editor.getVirtualFile().getParent().findChild("helper.blood"));
        String original = doc.getText(), saved = other.getText();
        var active = FileEditorManager.getInstance(project).getSelectedEditor(editor.getVirtualFile());
        try {
            EditorTest.replace(project, editor, SOURCE);
            String expression = "offset * b + offset";
            select(editor, expression);
            function.perform(project, editor, "scale", plan -> {
                if (!plan.revised().contains("scale(offset, b)\n} // keep this comment\n\n"
                        + "priv fn scale(offset: i32, b: i32) -> i32 {\n    " + expression))
                    throw new AssertionError(plan.revised());
                return true;
            });
            if (!doc.getText().contains("priv fn scale")) throw new AssertionError("Function not extracted");
            UndoManager.getInstance(project).undo(active);
            if (!doc.getText().equals(SOURCE)) throw new AssertionError("Function undo");
            select(editor, "a + 2");
            variable.perform(project, editor, "initial", plan -> {
                if (!plan.revised().contains("let initial: i32 = a + 2\n    let offset = initial"))
                    throw new AssertionError(plan.revised());
                if (GraphicsEnvironment.isHeadless()) return false;
                var cancel = new Timer(100, event -> {
                    for (var window : Window.getWindows()) {
                        if (window instanceof JDialog dialog && dialog.isShowing()
                                && "Extract Blood Variable".equals(dialog.getTitle())) {
                            var wrapper = DialogWrapper.findInstance(dialog.getRootPane());
                            if (wrapper != null) wrapper.doCancelAction();
                        }
                    }
                });
                cancel.start();
                try { return variable.confirm(project, plan); }
                finally { cancel.stop(); }
            });
            if (!doc.getText().equals(SOURCE)) throw new AssertionError("Canceled extraction");
            reject(() -> variable.perform(project, editor, "offset", plan -> true), "already used");
            select(editor, "b + offset");
            reject(() -> function.perform(project, editor, "wrong", plan -> true), "complete value");
            if (!doc.getText().equals(SOURCE)) throw new AssertionError("Invalid extraction modified source");
            select(editor, "should_run(true)");
            variable.perform(project, editor, "allowed", plan -> true);
            if (!doc.getText().contains("false && ({ let allowed: bool = should_run(true); allowed })"))
                throw new AssertionError("Moved a short-circuit operand: " + doc.getText());
            UndoManager.getInstance(project).undo(active);
            if (!doc.getText().equals(SOURCE)) throw new AssertionError("Variable undo");

            String helper = saved + "\npub fn report() -> str { \"🥰 ${combine(7, 8)}\" }\n";
            WriteCommandAction.runWriteCommandAction(project, () -> other.setText(helper));
            editor.getSelectionModel().removeSelection();
            editor.getCaretModel().moveToOffset(SOURCE.indexOf("fn combine") + 4);
            var selected = RefactoringTarget.capture(project, editor);
            reject(() -> plan(selected, null), "is referenced");
            var signature = plan(selected, "b: i32, a: i32, enabled: bool = true");
            if (signature.changes().size() != 2) throw new AssertionError(signature.preview());
            selected.apply(signature, "Change Blood Signature");
            if (!doc.getText().contains("combine(2, 4, true)") || !doc.getText().contains("b: i32, a: i32, enabled: bool")
                    || !other.getText().equals(helper.replace("7, 8", "8, 7, true"))) throw new AssertionError(signature.preview());
            UndoManager.getInstance(project).undo(active);
            if (!doc.getText().equals(SOURCE) || !other.getText().equals(helper)) throw new AssertionError("Signature undo");

            editor.getCaretModel().moveToOffset(SOURCE.indexOf("spare"));
            var spare = RefactoringTarget.capture(project, editor);
            var deletion = plan(spare, null);
            spare.apply(deletion, "Safe Delete Blood Function");
            if (!doc.getText().equals(SOURCE.substring(0, SOURCE.indexOf("///")))) throw new AssertionError(doc.getText());
            UndoManager.getInstance(project).undo(active);
            if (!doc.getText().equals(SOURCE)) throw new AssertionError("Safe Delete undo");

            var reorder = new ParameterChange("a: i32, b: i32", "b: i32, a: i32");
            var removal = new ParameterChange("a: i32, b: i32", "b: i32");
            reject(() -> removal.checkBody(" { a + b }"), "mentions");
            if (!"2".equals(removal.call("combine(1, 2)", new BloodTokens("combine(1, 2)"),
                    new RenamePlan.Edit(0, 7, "combine")).text())) throw new AssertionError("Argument removal");
            String effects = "combine(read(), 2)";
            reject(() -> reorder.call(effects, new BloodTokens(effects), new RenamePlan.Edit(0, 7, "combine")), "complex");
            System.out.println("PASS Blood extraction, call-site signature changes, Safe Delete, preview cancellation and undo");
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            editor.getSelectionModel().removeSelection();
            WriteCommandAction.runWriteCommandAction(project, () -> other.setText(saved));
            EditorTest.replace(project, editor, original);
            PsiDocumentManager.getInstance(project).commitDocument(other);
        }
    }

    private static void select(Editor editor, String expression) {
        int start = SOURCE.indexOf(expression);
        editor.getCaretModel().moveToOffset(start);
        editor.getSelectionModel().setSelection(start, start + expression.length());
    }

    private static RenameChange plan(RefactoringTarget target, String parameters) throws IOException {
        var input = target.input();
        var function = FunctionChange.at(target.editor().getDocument().getText(), target.caret());
        return ProgressManager.getInstance().runProcessWithProgressSynchronously(
            () -> function.plan(input, parameters), "Checking Blood references", true, target.project());
    }

    @FunctionalInterface private interface Attempt { void run() throws IOException; }

    private static void reject(Attempt action, String reason) throws IOException {
        try {
            action.run();
            throw new AssertionError("Expected rejection: " + reason);
        } catch (IOException e) {
            if (e.getMessage() == null || !e.getMessage().contains(reason)) throw e;
        }
    }
}
