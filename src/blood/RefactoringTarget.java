package blood;

import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import java.io.IOException;

/** Freeze the initiating editor and selection across dialogs and cancellable background work. */
record RefactoringTarget(Project project, Editor editor, VirtualFile file, long stamp, int caret, int start, int end) {
    static RefactoringTarget capture(Project project, Editor editor) {
        if (project == null || project.isDisposed() || editor == null || editor.isDisposed() || editor.isViewer()
                || editor.getProject() != project || editor.getCaretModel().getCaretCount() != 1) return null;
        var file = editor.getVirtualFile();
        if (file == null || !file.isInLocalFileSystem() || file.getFileType() != Blood.INSTANCE
                || !TrustedProjects.isProjectTrusted(project)) return null;
        var selected = editor.getSelectionModel();
        return new RefactoringTarget(project, editor, file, editor.getDocument().getModificationStamp(),
            editor.getCaretModel().getOffset(), selected.getSelectionStart(), selected.getSelectionEnd());
    }

    BloodWorkspace.Input input() throws IOException {
        if (!equals(capture(project, editor))) throw new IOException("The file or selection changed. Try again.");
        var input = BloodWorkspace.capture(project, file);
        if (input == null) throw new IOException("Open the Blood workspace as a trusted local project.");
        return input;
    }

    void apply(RenameChange change, String title) throws IOException {
        var latest = input();
        var targets = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            () -> change.prepare(latest), "Verifying Blood sources", true, project);
        if (latest.stale().getAsBoolean() || !equals(capture(project, editor)))
            throw new IOException("The file or selection changed. Try again.");
        RenameChange.applyCommand(project, targets, title);
    }
}
