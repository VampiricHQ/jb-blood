package blood;

import com.intellij.execution.*;
import com.intellij.execution.filters.Filter;
import com.intellij.execution.filters.OpenFileHyperlinkInfo;
import com.intellij.openapi.project.Project;
import java.util.regex.Pattern;
import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.OSProcessHandler;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;

public final class Lint extends AnAction {
    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    private boolean available(AnActionEvent event) {
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        var project = event.getProject();
        return project != null && file != null && file.isInLocalFileSystem()
            && file.getFileType() == Blood.INSTANCE && TrustedProjects.isProjectTrusted(project);
    }

    public void update(AnActionEvent event) {
        event.getPresentation().setEnabledAndVisible(available(event));
    }

    static GeneralCommandLine command(VirtualFile file) {
        return new GeneralCommandLine(Server.executable(), "lint", "--no-color", file.getPath())
            .withWorkDirectory(file.getParent().getPath());
    }

    static Filter locations(Project project, VirtualFile file) {
        Pattern location = Pattern.compile("^(?:" + Pattern.quote(file.getPath()) + "|"
            + Pattern.quote(file.getName()) + "):([1-9][0-9]{0,8}):([1-9][0-9]{0,8}):");
        return (line, length) -> {
            var match = location.matcher(line);
            if (!match.find()) return null;
            int start = length - line.length();
            var link = new OpenFileHyperlinkInfo(project, file, Integer.parseInt(match.group(1)) - 1,
                Integer.parseInt(match.group(2)) - 1);
            return new Filter.Result(start, start + match.end() - 1, link);
        };
    }

    public void actionPerformed(AnActionEvent event) {
        if (!available(event)) return;
        var project = event.getProject();
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        var manager = FileDocumentManager.getInstance();
        var document = manager.getCachedDocument(file);
        if (document != null) {
            manager.saveDocument(document);
            if (manager.isDocumentUnsaved(document)) {
                Messages.showErrorDialog(project, "Save the file before linting.", "Blood");
                return;
            }
        }
        try {
            new RunContentExecutor(project, new OSProcessHandler(command(file)))
                .withFilter(locations(project, file))
                .withTitle("Blood lint · " + file.getName()).run();
        } catch (ExecutionException e) {
            Messages.showErrorDialog(project, e.getMessage(), "Cannot Start Blood");
        }
    }
}
