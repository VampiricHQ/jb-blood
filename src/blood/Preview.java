package blood;

import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.*;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.*;
import com.intellij.ui.jcef.*;

import java.awt.Dimension;
import java.io.IOException;
import java.util.Map;
import javax.swing.*;

public final class Preview extends AnAction {
    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }
    private static boolean allowed(Project project, VirtualFile file) {
        return project != null && !project.isDisposed() && project.getBasePath() != null && file != null
            && file.isValid() && file.getFileType() == Blood.INSTANCE && file.isInLocalFileSystem()
            && VfsUtilCore.isAncestorOrSelf(project.getBasePath(), file) && TrustedProjects.isProjectTrusted(project);
    }
    public void update(AnActionEvent event) {
        event.getPresentation().setEnabledAndVisible(allowed(event.getProject(), event.getData(CommonDataKeys.VIRTUAL_FILE)));
    }
    public void actionPerformed(AnActionEvent event) {
        var project = event.getProject();
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        if (!allowed(project, file)) return;
        if (!JBCefApp.isSupported()) {
            Messages.showErrorDialog(project, "Enable the JetBrains Web Browser (JCEF) plugin.", "Blood UI Preview");
            return;
        }
        var window = new Window(project, file);
        window.show();
        window.rebuild();
    }

    static final class Window extends DialogWrapper {
        final JBCefBrowser browser = new JBCefBrowser();
        private final Project project;
        private final VirtualFile file;
        private PreviewHost host;

        Window(Project project, VirtualFile file) {
            super(project, false);
            this.project = project;
            this.file = file;
            setTitle("Blood UI Preview · " + file.getName());
            setModal(false);
            setResizable(true);
            setCancelButtonText("Close");
            Disposer.register(getDisposable(), browser);
            Disposer.register(getDisposable(), () -> { if (host != null) host.dispose(); });
            init();
        }

        protected JComponent createCenterPanel() {
            var view = browser.getComponent();
            view.setPreferredSize(new Dimension(480, 480));
            return view;
        }
        protected Action[] createActions() {
            return new Action[]{new AbstractAction("Rebuild") {
                public void actionPerformed(java.awt.event.ActionEvent e) { rebuild(); }
            }, new AbstractAction("Reset") {
                public void actionPerformed(java.awt.event.ActionEvent e) { if (host != null) browser.loadURL(host.url); }
            }, getCancelAction()};
        }

        void rebuild() {
            if (!allowed(project, file)) { doCancelAction(); return; }
            var manager = FileDocumentManager.getInstance();
            var doc = manager.getDocument(file);
            if (doc == null) return;
            String pin = Toolchains.selected(project, file);
            String source = doc.getText();
            try {
                Map<String, byte[]> assets;
                try {
                    assets = build(source, pin, false);
                } catch (PreviewBuild.MissingPackages missing) {
                    if (Messages.showYesNoDialog(project, missing.getMessage(), "Blood UI Preview",
                            Messages.getQuestionIcon()) != Messages.YES) return;
                    assets = build(source, pin, true);
                }
                if (!isDisposed() && allowed(project, file)) load(assets);
            } catch (IOException e) {
                Messages.showErrorDialog(project, e.getMessage(), "Cannot Preview Blood UI");
            }
        }

        private Map<String, byte[]> build(String source, String pin, boolean fetch) throws IOException {
            return ProgressManager.getInstance().runProcessWithProgressSynchronously(
                () -> PreviewBuild.compile(source, pin, fetch), "Compiling Blood UI Preview", true, project);
        }

        void load(Map<String, byte[]> assets) throws IOException {
            var next = new PreviewHost(assets);
            browser.loadURL(next.url);
            if (host != null) host.dispose();
            host = next;
        }
    }
}
