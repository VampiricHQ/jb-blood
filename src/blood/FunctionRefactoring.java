package blood;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.ui.Messages;
import java.io.IOException;

/** Change Signature and Safe Delete on the declared name of a top-level function. */
public abstract class FunctionRefactoring extends AnAction {
    public static final class ChangeSignature extends FunctionRefactoring {
        public ChangeSignature() { super(false); }
    }
    public static final class SafeDelete extends FunctionRefactoring {
        public SafeDelete() { super(true); }
    }

    private final boolean delete;
    private final String title;

    private FunctionRefactoring(boolean delete) {
        this.delete = delete;
        title = delete ? "Safe Delete Blood Function" : "Change Blood Signature";
    }

    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    public void update(AnActionEvent event) {
        var target = RefactoringTarget.capture(event.getProject(), event.getData(CommonDataKeys.EDITOR));
        event.getPresentation().setEnabledAndVisible(target != null && target.start() == target.end());
    }

    public void actionPerformed(AnActionEvent event) {
        var project = event.getProject();
        var target = RefactoringTarget.capture(project, event.getData(CommonDataKeys.EDITOR));
        if (target == null) return;
        try {
            var function = FunctionChange.at(target.editor().getDocument().getText(), target.caret());
            String newParameters = delete ? null : Messages.showInputDialog(project,
                "Edit the parameter list for " + function.name() + ". Keep existing names to reorder them.\n"
                + "For each added parameter, supply a literal for callers, e.g. limit: u64 = 10.",
                title, null, function.parameters().replaceAll("\\s+", " "), null);
            if (!delete && (newParameters == null || newParameters.equals(function.parameters()))) return;
            var input = target.input();
            var change = ProgressManager.getInstance().runProcessWithProgressSynchronously(
                () -> function.plan(input, newParameters), "Checking Blood references", true, project);
            if (!target.editor().isDisposed() && change.confirm(project,
                    title + " — " + function.name() + " (workspace only)", delete ? "Delete" : "Apply"))
                target.apply(change, title + " " + function.name());
        } catch (IOException e) {
            Messages.showErrorDialog(project, e.getMessage(), title);
        }
    }
}
