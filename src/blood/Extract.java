package blood;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.InputValidatorEx;
import com.intellij.openapi.ui.Messages;
import com.intellij.util.ui.JBUI;
import javax.swing.JComponent;
import java.io.IOException;
import java.util.function.Predicate;

/** Extract a selected expression in the current editor as one undoable refactoring. */
public abstract class Extract extends AnAction {
    public static final class Variable extends Extract {
        public Variable() { super(false); }
    }
    public static final class Function extends Extract {
        public Function() { super(true); }
    }

    private final boolean function;
    private final String title;

    private Extract(boolean function) {
        this.function = function;
        title = function ? "Extract Blood Function" : "Extract Blood Variable";
    }

    private static RefactoringTarget selection(Project project, Editor editor) {
        var target = RefactoringTarget.capture(project, editor);
        return target != null && target.start() != target.end() ? target : null;
    }

    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    public void update(AnActionEvent event) {
        event.getPresentation().setEnabledAndVisible(selection(event.getProject(), event.getData(CommonDataKeys.EDITOR)) != null);
    }

    public void actionPerformed(AnActionEvent event) {
        var project = event.getProject();
        var editor = event.getData(CommonDataKeys.EDITOR);
        var chosen = selection(project, editor);
        if (chosen == null) return;
        InputValidatorEx validator = name -> RenamePlan.valid(name) ? null
            : "Start with a lowercase letter or underscore. Avoid keywords and built-in types.";
        String name = Messages.showInputDialog(project, function ? "Function name" : "Variable name",
            title, null, "", validator);
        if (name == null) return;
        try {
            if (!chosen.equals(selection(project, editor))) throw new IOException("The selection changed. Try again.");
            perform(project, editor, name, plan -> confirm(project, plan));
        } catch (IOException e) {
            Messages.showErrorDialog(project, e.getMessage(), title);
        }
    }

    void perform(Project project, Editor editor, String name, Predicate<ExtractPlan> preview) throws IOException {
        var chosen = selection(project, editor);
        if (chosen == null) throw new IOException("Select an expression in a trusted local Blood project.");
        var input = chosen.input();
        var progress = ProgressManager.getInstance();
        var plan = progress.runProcessWithProgressSynchronously(
            () -> ExtractPlan.create(input, chosen.start(), chosen.end(), name, function),
            "Checking the Blood extraction", true, project);
        if (editor.isDisposed() || !preview.test(plan)) return;
        chosen.apply(plan.change(), title + " " + name);
    }

    boolean confirm(Project project, ExtractPlan plan) {
        var dialog = new DialogWrapper(project) {
            {
                setTitle(title);
                setOKButtonText("Extract");
                init();
            }
            protected JComponent createCenterPanel() {
                var panel = DiffManager.getInstance().createRequestPanel(project, getDisposable(), getWindow());
                var factory = DiffContentFactory.getInstance();
                panel.setRequest(new SimpleDiffRequest(title, factory.create(project, plan.original(), Blood.INSTANCE),
                    factory.create(project, plan.revised(), Blood.INSTANCE), "Current file", "After extraction"));
                panel.getComponent().setPreferredSize(JBUI.size(900, 500));
                return panel.getComponent();
            }
        };
        return dialog.showAndGet();
    }
}
