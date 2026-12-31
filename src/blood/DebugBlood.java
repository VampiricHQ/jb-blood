package blood;

import com.intellij.execution.*;
import com.intellij.execution.configurations.*;
import com.intellij.execution.executors.DefaultDebugExecutor;
import com.intellij.execution.runners.*;
import com.intellij.icons.AllIcons;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.*;
import com.intellij.platform.dap.*;
import com.intellij.platform.dap.connection.*;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlinx.coroutines.JobKt;

import javax.swing.Icon;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** The IDE owns the Debug tool window, breakpoints and DAP protocol. LLDB launches the binary. */
public final class DebugBlood extends AnAction {
    private static final DebugAdapterId ID = new DebugAdapterId("blood-lldb", "Blood LLDB") {};

    public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    static VirtualFile packageRoot(Project project, VirtualFile file) {
        if (project == null || project.getBasePath() == null || !TrustedProjects.isProjectTrusted(project)
                || file == null || !file.isInLocalFileSystem() || file.getFileType() != Blood.INSTANCE) return null;
        for (var dir = file.getParent(); dir != null && VfsUtilCore.isAncestorOrSelf(project.getBasePath(), dir);
                dir = dir.getParent()) {
            var manifest = dir.findChild("package.blood");
            if (manifest != null && !manifest.isDirectory()) return dir;
        }
        return null;
    }

    public void update(AnActionEvent event) {
        event.getPresentation().setEnabledAndVisible(
            packageRoot(event.getProject(), event.getData(CommonDataKeys.VIRTUAL_FILE)) != null);
    }

    public void actionPerformed(AnActionEvent event) {
        var project = event.getProject();
        var root = packageRoot(project, event.getData(CommonDataKeys.VIRTUAL_FILE));
        if (root == null) return;
        FileDocumentManager.getInstance().saveAllDocuments();
        try {
            launch(project, new Profile(root.toNioPath()));
        } catch (ExecutionException e) {
            Messages.showErrorDialog(project, e.getMessage(), "Cannot Start Blood Debugger");
        }
    }

    static void launch(Project project, Target profile) throws ExecutionException {
        ExecutionEnvironmentBuilder.create(project, DefaultDebugExecutor.getDebugExecutorInstance(), profile)
            .buildAndExecute();
    }

    interface Target extends RunProfile {
        Path debugPackage();
        default List<String> debugArgs() { return List.of(); }
        default String debugEntry() { return ""; }

        // The platform requests launch arguments and the adapter separately for the same run profile.
        default Path temp() {
            return PathManager.getTempDir().resolve("blood-debug-" + SESSION + "-" + System.identityHashCode(this));
        }
        default Path binary() { return temp().resolve("program"); }
    }

    private static final UUID SESSION = UUID.randomUUID();

    record Profile(Path debugPackage) implements Target {
        public String getName() { return "Blood · " + debugPackage.getFileName(); }
        public Icon getIcon() { return AllIcons.Actions.StartDebugger; }
        public RunProfileState getState(Executor executor, ExecutionEnvironment env) throws ExecutionException {
            return state(env, this);
        }
    }

    static RunProfileState state(ExecutionEnvironment env, Target target) throws ExecutionException {
        if (target.debugPackage() == null || !TrustedProjects.isProjectTrusted(env.getProject()))
            throw new ExecutionException("Debugging requires a trusted local Blood package.");
        // LLDB itself starts the debuggee. A null result selects the DAP process console.
        return (unused, runner) -> null;
    }

    public static final class Arguments implements DapLaunchArgumentsProvider {
        public boolean isApplicable(String executorId, RunProfile profile) {
            return profile instanceof Target target && DefaultDebugExecutor.EXECUTOR_ID.equals(executorId)
                && target.debugPackage() != null;
        }

        public LaunchRequestArguments getLaunchArguments(Project project, RunProfile runProfile) {
            var profile = (Target) runProfile;
            return new LaunchRequestArguments(ID, DapStartRequest.Launch, Map.of(
                "program", profile.binary().toString(), "cwd", profile.debugPackage().toString(),
                "args", profile.debugArgs(), "disableASLR", false));
        }
    }

    public static final class Breakpoint extends com.intellij.platform.dap.xdebugger.DapLineBreakpointTypeBase {
        public Breakpoint() { super("blood-line", "Blood Line Breakpoints", null); }

        public boolean canPutAt(VirtualFile file, int line, Project project) {
            return file.isInLocalFileSystem() && file.getFileType() == Blood.INSTANCE
                && !file.getName().equals("package.blood") && !file.getName().equals("workspace.blood");
        }
    }

    public static final class Adapter implements DebugAdapterSupportProvider<DebugAdapterId> {
        public DebugAdapterId getAdapterId() { return ID; }

        public DebugAdapterDescriptor<DebugAdapterId> createDebugAdapterDescriptor(Project project) {
            return new DebugAdapterDescriptor<>() {
                public DebugAdapterId getId() { return ID; }
                public DapBreakpointsDescription getBreakpointsDescription() {
                    // DAP requires a non-null exception type. A line type has no default exception breakpoint.
                    return new DapBreakpointsDescription(Breakpoint.class, Breakpoint.class, null);
                }

                public Object launchDebugAdapter(ExecutionEnvironment env, ExecutionResult result, String sessionId,
                        Continuation<? super DebugAdapterHandle> continuation) throws ExecutionException {
                    var profile = (Target) env.getRunProfile();
                    try {
                        return start(project, profile, () -> JobKt.ensureActive(continuation.getContext()));
                    } catch (IOException e) {
                        throw new ExecutionException("Cannot debug Blood package: " + e.getMessage(), e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ExecutionException("Blood build interrupted", e);
                    }
                }
            };
        }
    }

    private static DebugAdapterHandle start(Project project, Target profile, Runnable check)
            throws IOException, InterruptedException, ExecutionException {
        var base = project.getBasePath();
        var root = profile.debugPackage();
        if (base == null || root == null || !TrustedProjects.isProjectTrusted(project)
                || !root.toRealPath().startsWith(Path.of(base).toRealPath())
                || !(Files.isRegularFile(root.resolve("package.blood"), LinkOption.NOFOLLOW_LINKS)
                    || Files.isRegularFile(root.resolve("workspace.blood"), LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("Choose a package in a trusted local Blood project.");
        String custom = System.getenv("BLOOD_LLDB_DAP");
        Path adapter = custom == null || custom.isBlank()
            ? PathEnvironmentVariableUtil.findFirst("lldb-dap") : Path.of(custom);
        if (adapter == null || !adapter.isAbsolute() || !Files.isRegularFile(adapter) || !Files.isExecutable(adapter))
            throw new IOException("Install lldb-dap on PATH or set BLOOD_LLDB_DAP to its absolute executable path.");

        Files.createDirectories(profile.temp().getParent());
        Files.createDirectory(profile.temp());
        Session session = null;
        try {
            build(profile, root, check);
            check.run();
            var command = new GeneralCommandLine(adapter.toString(), "--no-lldbinit").withWorkDirectory(root.toFile());
            session = new Session(new CommandLineDebugAdapterHandle(command), profile.temp());
            return session;
        } finally {
            if (session == null) FileUtil.delete(profile.temp().toFile());
        }
    }

    // The adapter launch runs off the EDT. Rebuild on every restart and honour Stop during compilation.
    private static void build(Target profile, Path root, Runnable check) throws IOException, InterruptedException {
        var log = profile.temp().resolve("build.log");
        var command = new ArrayList<>(List.of(Server.executable(), "build", "--dev", "--symbols", "--no-color",
            "-o", profile.binary().toString()));
        String entry = profile.debugEntry();
        if (!entry.isBlank()) {
            if (!BloodRun.validEntry(entry)) throw new IOException("Invalid Blood entry point.");
            command.add(entry);
        }
        var process = new ProcessBuilder(command).directory(root.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                check.run();
                if (System.nanoTime() > deadline) throw new IOException("Blood debug build timed out.");
            }
            if (process.exitValue() != 0 || !Files.isExecutable(profile.binary())) {
                try (var output = Files.newInputStream(log)) {
                    throw new IOException("Blood debug build failed. " +
                        new String(output.readNBytes(8192), StandardCharsets.UTF_8).strip());
                }
            }
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
            }
        }
    }

    private record Session(DebugAdapterHandle adapter, Path temp) implements DebugAdapterHandle {
        public InputStream getInput() { return adapter.getInput(); }
        public OutputStream getOutput() { return adapter.getOutput(); }
        public Object disconnect(Continuation<? super Unit> continuation) throws ExecutionException {
            try { return adapter.disconnect(continuation); }
            finally { FileUtil.delete(temp.toFile()); }
        }
    }
}
