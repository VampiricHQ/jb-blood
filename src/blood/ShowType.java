package blood;

import com.intellij.codeInsight.hint.HintManager;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.util.text.StringUtil;
import java.io.IOException;

public final class ShowType extends AnAction implements DumbAware {
    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    public void update(AnActionEvent event) {
        var editor = event.getData(CommonDataKeys.EDITOR);
        var project = event.getProject();
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        event.getPresentation().setEnabledAndVisible(project != null && editor != null && file != null
            && file.isInLocalFileSystem() && file.getFileType() == Blood.INSTANCE && TrustedProjects.isProjectTrusted(project));
    }

    public void actionPerformed(AnActionEvent event) {
        var editor = event.getData(CommonDataKeys.EDITOR);
        if (editor == null || editor.isDisposed()) return;
        try {
            String type = resolve(editor);
            if (editor.isDisposed()) return;
            if (type == null || type.isBlank()) {
                HintManager.getInstance().showErrorHint(editor, "Blood could not infer a type here. Select an expression or check for errors.");
            } else {
                HintManager.getInstance().showInformationHint(editor, StringUtil.escapeXmlEntities(type));
            }
        } catch (IOException e) {
            if (!editor.isDisposed()) HintManager.getInstance().showErrorHint(editor, StringUtil.escapeXmlEntities(e.getMessage()));
        }
    }

    static String resolve(Editor editor) throws IOException {
        var project = editor.getProject();
        if (project == null) return null;
        var input = BloodWorkspace.capture(project, editor.getVirtualFile());
        if (input == null) return null;
        int caret = editor.getCaretModel().getOffset();
        var selection = editor.getSelectionModel();
        int start = selection.getSelectionStart(), end = selection.getSelectionEnd();
        String inferred = ProgressManager.getInstance().runProcessWithProgressSynchronously(() -> {
            var sources = BloodWorkspace.read(input, false);
            try (var copy = BloodWorkspace.mirror(input, sources)) {
                return start < end ? CompilerTypes.expression(copy.file(), start, end)
                    : CompilerTypes.at(copy.file(), caret);
            }
        }, "Asking Blood for the inferred type", true, project);
        if (editor.isDisposed() || input.stale().getAsBoolean() || editor.getCaretModel().getOffset() != caret
                || selection.getSelectionStart() != start || selection.getSelectionEnd() != end) return null;
        return inferred;
    }
}
