package blood;

import com.intellij.execution.configurations.ConfigurationTypeUtil;
import com.intellij.execution.executors.DefaultDebugExecutor;
import com.intellij.execution.runners.ProgramRunner;
import com.intellij.openapi.application.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.platform.dap.*;
import com.intellij.xdebugger.*;
import com.intellij.xdebugger.breakpoints.*;
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator;
import com.intellij.xdebugger.frame.XValue;
import java.util.concurrent.CompletableFuture;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

final class DebugBloodTest {
    static void run(Project project, VirtualFile file) throws Exception {
        var root = ReadAction.computeBlocking(() -> DebugBlood.packageRoot(project, file));
        if (root == null || !root.equals(file.getParent())) throw new AssertionError("Blood debug package");
        var profile = new DebugBlood.Profile(root.toNioPath());
        var type = XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(DebugBlood.Breakpoint.class);
        var provider = DapLaunchArgumentsProvider.getEP_NAME().findExtensionOrFail(DebugBlood.Arguments.class);
        var launch = provider.getLaunchArguments(project, profile);
        var adapter = DebugAdapterSupportProvider.getEP_NAME().findExtensionOrFail(DebugBlood.Adapter.class);
        if (!type.canPutAt(file, 19, project) || type.canPutAt(root.findChild("package.blood"), 0, project)
                || ProgramRunner.getRunner(DefaultDebugExecutor.EXECUTOR_ID, profile) == null
                || !launch.getArguments().get("program").equals(profile.binary().toString())
                || !launch.getArguments().get("cwd").equals(root.getPath())
                || launch.getAdapterId() != adapter.getAdapterId()
                || adapter.createDebugAdapterDescriptor(project).getBreakpointsDescription()
                    .getSourceBreakpointType() != type.getClass())
            throw new AssertionError("Blood LLDB registration");
        var factory = ConfigurationTypeUtil.findConfigurationType(BloodRun.class).getConfigurationFactories()[0];
        var config = (BloodRun.Config)factory.createTemplateConfiguration(project);
        config.target = new BloodRun.Target("sample", "effects.main");
        config.arguments = "--option \"two words\"";
        if (!provider.isApplicable(DefaultDebugExecutor.EXECUTOR_ID, config)
                || !provider.getLaunchArguments(project, config).getArguments().get("args")
                    .equals(java.util.List.of("--option", "two words")))
            throw new AssertionError("Blood debug configuration arguments");
        if (System.getenv("BLOOD_LLDB_DAP") != null) debug(project, file, config, type);
        System.out.println("PASS Blood debug registration");
    }

    private static void debug(Project project, VirtualFile file, DebugBlood.Target profile,
                              DebugBlood.Breakpoint type) throws Exception {
        var app = ApplicationManager.getApplication();
        var debugger = XDebuggerManager.getInstance(project);
        var manager = debugger.getBreakpointManager();
        var breakpoint = new AtomicReference<XBreakpoint<?>>();
        int line = 19; // let result = ... (zero-based)
        app.invokeAndWait(() -> WriteAction.run(() -> breakpoint.set(manager.addLineBreakpoint(
            type, file.getUrl(), line, type.createBreakpointProperties(file, line)))));
        var session = new AtomicReference<XDebugSession>();
        try {
            app.invokeAndWait(() -> {
                try { DebugBlood.launch(project, profile); }
                catch (Exception e) { throw new AssertionError(e); }
            });
            await("LLDB breakpoint", () -> {
                for (var current : debugger.getDebugSessions()) {
                    if (current.getRunProfile() != profile) continue;
                    session.set(current);
                    if (current.isStopped()) throw new AssertionError("Stopped before reaching breakpoint");
                    var position = current.getCurrentPosition();
                    if (current.isSuspended() && position != null && file.equals(position.getFile())
                            && position.getLine() == line) return true;
                }
                return false;
            });
            var value = new CompletableFuture<XValue>();
            var stopped = session.get();
            stopped.getCurrentStackFrame().getEvaluator().evaluate("unused", new XDebuggerEvaluator.XEvaluationCallback() {
                public void evaluated(XValue variable) { value.complete(variable); }
                public void errorOccurred(String error) { value.completeExceptionally(new AssertionError(error)); }
            }, stopped.getCurrentPosition());
            if (value.get(10, TimeUnit.SECONDS) == null) throw new AssertionError("LLDB local variable");
            app.invokeAndWait(() -> stopped.stepOver(false));
            await("LLDB step", () -> stopped.isSuspended() && stopped.getCurrentPosition() != null
                && stopped.getCurrentPosition().getLine() == line + 1);
            app.invokeAndWait(stopped::resume);
            await("LLDB exit", () -> session.get().isStopped() && !Files.exists(profile.temp()));
            System.out.println("PASS LLDB breakpoint, Blood source mapping, local variable, step, resume and cleanup");
        } finally {
            app.invokeAndWait(() -> {
                if (session.get() != null && !session.get().isStopped()) session.get().stop();
                WriteAction.run(() -> manager.removeBreakpoint(breakpoint.get()));
            });
        }
    }

    private static void await(String name, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out: " + name);
            Thread.sleep(50);
        }
    }
}
