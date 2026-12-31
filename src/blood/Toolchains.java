package blood;

import com.intellij.execution.ExecutionException;
import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.options.*;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.*;
import com.intellij.openapi.ui.*;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.vfs.*;
import com.intellij.platform.lsp.api.LspClientManager;
import com.intellij.ui.components.*;
import com.intellij.util.ui.FormBuilder;
import javax.swing.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

public final class Toolchains extends AnAction implements DumbAware {
    private static final String EXECUTABLE = "blood.compiler.path";
    private static final String EXECUTION = "blood.mcp.execute";
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+");

    static String compiler() {
        return ApplicationManager.getApplication() == null ? "" : PropertiesComponent.getInstance().getValue(EXECUTABLE, "");
    }
    static boolean executionEnabled() {
        return "1".equals(System.getenv("JB_BLOOD_MCP_EXECUTION")) || PropertiesComponent.getInstance().getBoolean(EXECUTION);
    }

    public static final class Settings implements Configurable {
        private final JBTextField path = new JBTextField(44);
        private final JBCheckBox execute = new JBCheckBox("Allow MCP clients to build, test and run code in trusted Blood projects");
        public String getDisplayName() { return "Blood"; }
        public JComponent createComponent() {
            path.getEmptyText().setText("Auto-detect (" + Server.detect() + ")");
            return FormBuilder.createFormBuilder().addLabeledComponent("Blood executable", path)
                .addComponent(new JBLabel("Use an absolute path or leave blank for automatic detection."))
                .addVerticalGap(10).addComponent(execute)
                .addComponent(new JBLabel("Programs run with your account’s permissions. Only enable this for trusted clients."))
                .addComponentFillVertically(new JPanel(), 0).getPanel();
        }
        public void reset() {
            path.setText(compiler());
            execute.setSelected(PropertiesComponent.getInstance().getBoolean(EXECUTION));
        }
        public boolean isModified() {
            return !path.getText().strip().equals(compiler())
                || execute.isSelected() != PropertiesComponent.getInstance().getBoolean(EXECUTION);
        }
        public void apply() throws ConfigurationException {
            String exe = path.getText().strip();
            if (!exe.isEmpty()) {
                try {
                    Path file = Path.of(exe);
                    if (!file.isAbsolute() || !Files.isRegularFile(file) || !Files.isExecutable(file))
                        throw new ConfigurationException("Choose the absolute path of an executable file.");
                } catch (InvalidPathException e) { throw new ConfigurationException("Invalid Blood executable path."); }
            }
            boolean changed = !exe.equals(compiler());
            PropertiesComponent.getInstance().setValue(EXECUTABLE, exe, "");
            PropertiesComponent.getInstance().setValue(EXECUTION, execute.isSelected());
            if (changed) restart();
        }
    }

    private static void restart() {
        CheckedTypes.invalidate();
        CompletionIndex.invalidateCatalogs();
        for (var project : ProjectManager.getInstance().getOpenProjects()) {
            if (!project.isDisposed() && TrustedProjects.isProjectTrusted(project)) {
                var service = project.getServiceIfCreated(CompilerInsight.class);
                if (service != null) service.cancel();
                LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(Server.class);
            }
        }
    }

    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }
    private static VirtualFile folder(AnActionEvent e) {
        Project project = e.getProject();
        var file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (project == null || project.getBasePath() == null || !TrustedProjects.isProjectTrusted(project)
                || file == null || !file.isInLocalFileSystem() || file.getFileType() != Blood.INSTANCE
                || !VfsUtilCore.isAncestorOrSelf(project.getBasePath(), file)) return null;
        return Server.root(project, file);
    }
    public void update(AnActionEvent e) { e.getPresentation().setEnabledAndVisible(folder(e) != null); }

    static VirtualFile manifest(VirtualFile root) {
        var workspace = root.findChild("workspace.blood");
        return workspace == null ? root.findChild("package.blood") : workspace;
    }

    static String selected(Project project, VirtualFile file) {
        if (file == null || !file.isInLocalFileSystem() || file.getParent() == null) return "";
        var manifest = manifest(Server.root(project, file));
        if (manifest == null || manifest.getLength() > 256_000) return effective("");
        var doc = FileDocumentManager.getInstance().getDocument(manifest);
        return effective(doc == null ? "" : pin(doc.getImmutableCharSequence()));
    }

    static String effective(String pin) {
        String override = System.getenv("BLOOD_TOOLCHAIN");
        if ("local".equals(override)) return "";
        return override != null && VERSION.matcher(override).matches() ? override : pin;
    }

    static String pin(CharSequence text) {
        var t = new BloodTokens(text);
        for (int i = 2; i < t.size(); i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            if (t.text(i).equals("toolchain") && t.text(i + 1).equals(":") && t.kind(i + 2) == Scan.STRING) {
                String v = t.text(i + 2).replace("\"", "");
                if (VERSION.matcher(v).matches()) return v;
            }
        }
        return "";
    }

    static String version(Path folder) throws IOException {
        var match = VERSION.matcher(run(folder, "-V"));
        if (!match.find()) throw new IOException("Cannot detect the Blood version. Check the configured executable.");
        return match.group();
    }

    static String run(Path folder, String... args) throws IOException {
        try {
            var command = new GeneralCommandLine(Server.executable()).withParameters(args)
                .withWorkDirectory(folder.toFile()).withEnvironment("BLOOD_TOOLCHAIN_AUTO", "0");
            var handler = new CapturingProcessHandler(command);
            var progress = ProgressManager.getInstance().getProgressIndicator();
            var result = progress == null ? handler.runProcess(180000)
                : handler.runProcessWithProgressIndicator(progress, 180000, true);
            ProgressManager.checkCanceled();
            String text = (result.getStdout() + result.getStderr()).strip();
            if (result.isTimeout()) throw new IOException("Blood timed out.");
            if (result.getExitCode() != 0) throw new IOException(text.isEmpty() ? "Blood command failed." : text);
            return text;
        } catch (ExecutionException e) { throw new IOException(e.getMessage(), e); }
    }

    // Let the installed compiler edit a private copy. Apply its changes through the IDE for undo.
    static String pinned(String name, String source, String version) throws IOException {
        if (!VERSION.matcher(version).matches() || !Set.of("workspace.blood", "package.blood").contains(name))
            throw new IOException("Expected a Blood manifest and version X.Y.Z.");
        var temp = Files.createTempDirectory("jb-blood-pin-");
        try {
            Path file = Files.writeString(temp.resolve(name), source);
            run(temp, "toolchain", "use", version);
            String changed = Files.readString(file);
            if (!pin(changed).equals(version)) throw new IOException("Blood did not apply the requested version.");
            return changed;
        } finally { NioFiles.deleteRecursively(temp); }
    }

    public void actionPerformed(AnActionEvent event) {
        var root = folder(event);
        if (root == null) return;
        var project = event.getProject();
        var manifest = manifest(root);
        var manager = FileDocumentManager.getInstance();
        var document = manifest == null ? null : manager.getDocument(manifest);
        String name = manifest == null ? "" : manifest.getName();
        String source = document == null ? "" : document.getText();
        try {
            var progress = ProgressManager.getInstance();
            String info = progress.runProcessWithProgressSynchronously(() ->
                run(root.toNioPath(), "-V") + "\n" + run(root.toNioPath(), "toolchain", "list", "--no-color"),
                "Detecting Blood Toolchains", true, project);
            String pin = pin(source);
            var version = new JComboBox<String>();
            version.setEditable(true);
            VERSION.matcher(info).results().map(match -> match.group()).distinct().forEach(version::addItem);
            if (!pin.isEmpty()) version.setSelectedItem(pin);
            var action = new JComboBox<String>();
            if (document != null) action.addItem("Pin in " + name);
            action.addItem("Install version");
            action.addItem("Set user default");
            var dialog = new DialogWrapper(project) {
                { setTitle("Manage Blood Toolchains"); setOKButtonText("Apply"); init(); }
                protected JComponent createCenterPanel() {
                    var installed = new JBTextArea(info, 5, 50);
                    installed.setEditable(false);
                    return FormBuilder.createFormBuilder().addComponent(new JBLabel(Server.executable()))
                        .addComponent(new JBScrollPane(installed))
                        .addComponent(new JBLabel(root.getPath() + "   ·   " + (pin.isEmpty() ? "No pin" : "Pinned to " + pin)))
                        .addLabeledComponent("Action", action).addLabeledComponent("Version", version).getPanel();
                }
            };
            if (!dialog.showAndGet() || project.isDisposed() || !TrustedProjects.isProjectTrusted(project)) return;
            String value = Objects.toString(version.getEditor().getItem(), "").strip();
            if (!VERSION.matcher(value).matches()) throw new IOException("Enter a version like 0.0.28.");
            if (action.getSelectedItem().toString().startsWith("Pin")) {
                String updated = progress.runProcessWithProgressSynchronously(() -> pinned(name, source, value),
                    "Pinning Blood " + value, true, project);
                if (!manifest.isValid() || !manifest.isWritable() || !document.isWritable() || manifest.is(VFileProperty.SYMLINK)
                        || !source.equals(document.getText())) throw new IOException("Manifest changed or is read-only.");
                WriteCommandAction.runWriteCommandAction(project, "Pin Blood " + value, null, () -> document.setText(updated));
                manager.saveDocument(document);
                if (manager.isDocumentUnsaved(document)) throw new IOException("Save the manifest to activate the pin.");
            } else {
                String verb = action.getSelectedItem().equals("Install version") ? "install" : "default";
                String output = progress.runProcessWithProgressSynchronously(() -> run(root.toNioPath(), "toolchain", verb, value),
                    "Blood Toolchain " + verb, true, project);
                Messages.showInfoMessage(project, output.isEmpty() ? "Blood " + value : output, "Blood Toolchains");
            }
            restart();
        } catch (IOException e) { Messages.showErrorDialog(project, e.getMessage(), "Blood Toolchains"); }
    }
}
