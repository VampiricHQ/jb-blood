package blood;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.platform.lsp.api.*;
import java.nio.file.*;

public final class Server implements LspIntegrationProvider {
    static String executable() {
        String configured = Toolchains.compiler();
        return configured.isEmpty() ? detect() : configured;
    }

    static String detect() {
        String override = System.getenv("BLOOD_EXECUTABLE");
        if (override != null && Path.of(override).isAbsolute()) return override;
        Path local = Path.of(System.getProperty("user.home"), ".local", "bin", "blood");
        if (Files.isExecutable(local)) return local.toString();
        var installed = Path.of(System.getProperty("user.home"), ".blood", "bin", "blood");
        return Files.isExecutable(installed) ? installed.toString() : "blood";
    }

    // A repository can contain multiple independent Blood workspaces. The language
    // server discovers its manifest from the working directory at startup.
    static VirtualFile root(Project project, VirtualFile file) {
        String base = project.getBasePath();
        VirtualFile nearest = null;
        for (var dir = file.getParent(); dir != null && base != null && VfsUtilCore.isAncestorOrSelf(base, dir);
                dir = dir.getParent()) {
            if (dir.findChild("workspace.blood") != null) return dir;
            if (nearest == null && dir.findChild("package.blood") != null) nearest = dir;
        }
        return nearest == null ? file.getParent() : nearest;
    }

    public void fileOpened(Project project, VirtualFile file, LspClientStarter starter) {
        if (file.getFileType() != Blood.INSTANCE || !file.isInLocalFileSystem()
                || project.getBasePath() == null || !TrustedProjects.isProjectTrusted(project)) return;
        var folder = root(project, file);
        if (folder == null || !VfsUtilCore.isAncestorOrSelf(project.getBasePath(), folder)) return;
        starter.ensureClientStarted(new LspClientDescriptor(project, "Blood", new VirtualFile[] { folder }) {
            public boolean isSupportedFile(VirtualFile f) {
                return f.isInLocalFileSystem() && f.getFileType() == Blood.INSTANCE && folder.equals(root(project, f));
            }
            public String getLanguageId(VirtualFile f) { return "blood"; }
            public GeneralCommandLine createCommandLine() {
                return new GeneralCommandLine(executable(), "lsp").withWorkDirectory(folder.getPath());
            }
        });
    }
}
