package blood;

import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.InputValidatorEx;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.refactoring.rename.RenameHandler;
import java.io.IOException;
import java.util.function.Predicate;

/** Standard Refactor → Rename for local bindings and workspace declarations. */
public final class Rename implements RenameHandler {
    private static final String TITLE = "Rename Blood Symbol";
    private record Selection(VirtualFile file, int offset, String name) {}

    private static Selection selection(Project project, Editor editor) {
        if (editor == null || editor.isDisposed() || editor.isViewer() || project == null
                || project.isDisposed() || editor.getProject() != project) return null;
        var doc = editor.getDocument();
        var file = FileDocumentManager.getInstance().getFile(doc);
        if (file == null || !file.isInLocalFileSystem() || file.getFileType() != Blood.INSTANCE
                || !TrustedProjects.isProjectTrusted(project)) return null;
        var text = doc.getImmutableCharSequence();
        int start = editor.getCaretModel().getOffset(), end = start;
        while (start > 0 && word(text.charAt(start - 1))) start--;
        while (end < text.length() && word(text.charAt(end))) end++;
        String name = text.subSequence(start, end).toString();
        return ProjectRename.valid(name) ? new Selection(file, start, name) : null;
    }

    private static boolean word(char c) { return c == '_' || Character.isLetterOrDigit(c); }

    public boolean isAvailableOnDataContext(DataContext context) {
        return selection(CommonDataKeys.PROJECT.getData(context), CommonDataKeys.EDITOR.getData(context)) != null;
    }

    public void invoke(Project project, PsiElement[] elements, DataContext context) {
        rename(project, CommonDataKeys.EDITOR.getData(context));
    }

    public void invoke(Project project, Editor editor, PsiFile file, DataContext context) {
        rename(project, editor);
    }

    private static void rename(Project project, Editor editor) {
        var chosen = selection(project, editor);
        if (chosen == null) return;
        var doc = editor.getDocument();
        long stamp = doc.getModificationStamp();
        InputValidatorEx validator = name -> ProjectRename.valid(name) ? null
            : "Use a Blood identifier, avoiding keywords and built-in types.";
        String name = Messages.showInputDialog(project, "New name for “" + chosen.name() + "”",
            TITLE, null, chosen.name(), validator);
        if (name == null || name.equals(chosen.name()) || editor.isDisposed()) return;

        try {
            if (!chosen.equals(selection(project, editor))) throw new IOException("The selection changed. Please try again.");
            perform(project, editor, stamp, name);
        } catch (IOException e) {
            Messages.showErrorDialog(project, e.getMessage(), TITLE);
        }
    }

    static void perform(Project project, Editor editor, long stamp, String name) throws IOException {
        perform(project, editor, stamp, name, plan -> plan.confirm(project));
    }

    static void perform(Project project, Editor editor, long stamp, String name, Predicate<RenameChange> preview)
            throws IOException {
        var chosen = selection(project, editor);
        var doc = editor.getDocument();
        if (chosen == null || doc.getModificationStamp() != stamp)
            throw new IOException("The file changed. Please try again.");
        var input = BloodWorkspace.capture(project, chosen.file());
        if (input == null) throw new IOException("Open the Blood workspace as a trusted local project.");
        var progress = ProgressManager.getInstance();
        var plan = progress.runProcessWithProgressSynchronously(
            () -> RenameChange.plan(input, chosen.offset(), name), "Checking Blood references", true, project);
        if (editor.isDisposed() || !plan.local() && !preview.test(plan)) return;
        var latest = BloodWorkspace.capture(project, chosen.file());
        if (latest == null || doc.getModificationStamp() != stamp) throw new IOException("Source changed. Retry Rename.");
        var targets = progress.runProcessWithProgressSynchronously(
            () -> plan.prepare(latest), "Verifying Blood sources", true, project);
        if (editor.isDisposed() || latest.stale().getAsBoolean() || !chosen.equals(selection(project, editor)))
            throw new IOException("The file or selection changed. Retry Rename.");
        RenameChange.apply(project, targets, name);
    }
}
