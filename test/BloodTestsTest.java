package blood;

import com.intellij.execution.DefaultExecutionResult;
import com.intellij.execution.actions.ConfigurationContext;
import com.intellij.execution.actions.RunConfigurationProducer;
import com.intellij.execution.configurations.RunConfiguration;
import com.intellij.execution.configurations.RuntimeConfigurationError;
import com.intellij.execution.executors.DefaultRunExecutor;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.execution.runners.ExecutionEnvironmentBuilder;
import com.intellij.execution.testframework.actions.AbstractRerunFailedTestsAction;
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.*;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class BloodTestsTest {
    static void run(Project project, VirtualFile sample) throws Exception {
        var dir = Files.createTempDirectory(sample.getParent().getParent().toNioPath(), "test runner ");
        Files.writeString(dir.resolve("package.blood"), "Package { name: \"runner\", version: \"0.0.1\" }\n");
        var source = """
            namespace runner
            test "passes" { assert true }
            test "property fails" (seed: u64) { assert seed < 3 }
            @skip("not available")
            test "skip" { assert false }
            """;
        var path = Files.writeString(dir.resolve("cases_tests.blood"), source);
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        var config = ReadAction.computeBlocking(() -> {
            var psi = PsiManager.getInstance(project).findFile(file);
            var marker = new BloodTests.Marker();
            var test = psi.findElementAt(source.indexOf("test \"property"));
            if (marker.getInfo(test) == null || marker.getInfo(test.getNextSibling()) != null)
                throw new AssertionError("test gutter");
            var producer = RunConfigurationProducer.getInstance(BloodTests.Producer.class);
            var seed = psi.findElementAt(source.indexOf("seed <"));
            var single = (BloodTests.Config) producer.createLightConfiguration(new ConfigurationContext(seed));
            if (!single.target.name().equals("runner.property fails")) throw new AssertionError(single.target);
            var all = (BloodTests.Config) producer.createLightConfiguration(new ConfigurationContext(psi));
            if (!all.target.name().isEmpty()) throw new AssertionError(all.target);
            var pkg = BloodTests.Producer.target(psi.getContainingDirectory());
            if (pkg == null || !pkg.path().equals(dir.getFileName().toString())) throw new AssertionError(pkg);
            return all;
        });
        var xml = new org.jdom.Element("configuration");
        config.writeExternal(xml);
        var restored = (BloodTests.Config) config.getFactory().createTemplateConfiguration(project);
        restored.readExternal(xml);
        if (!config.target.equals(restored.target)) throw new AssertionError("saved test configuration");
        try {
            new BloodTests.Target("../sample", "").command(project, List.of());
            throw new AssertionError("target outside project");
        } catch (RuntimeConfigurationError expected) {}
        var executor = DefaultRunExecutor.getRunExecutorInstance();
        var environment = ExecutionEnvironmentBuilder.create(executor, restored).build();
        var failed = check(restored, environment, 3);
        if (failed == null) throw new AssertionError("no rerun failed action");
        check(failed, environment, 1);
        var property = "test \"round trip\" { verify.property(seed: 1, trials: 4) { mut t => true } }";
        var nested = Files.writeString(dir.resolve("property_tests.blood"), property);
        var vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nested);
        ReadAction.runBlocking(() -> {
            var psi = PsiManager.getInstance(project).findFile(vFile);
            var leaf = psi.findElementAt(property.indexOf("property("));
            if (new BloodTests.Marker().getInfo(leaf) == null
                || !BloodTests.Producer.target(leaf).name().equals("round trip"))
                throw new AssertionError("verify.property test gutter");
        });
        System.out.println("PASS Blood test gutter, results, skip and rerun failed property");
    }

    private static RunConfiguration check(RunConfiguration config, ExecutionEnvironment env, int count) throws Exception {
        var app = ApplicationManager.getApplication();
        var handle = new AtomicReference<DefaultExecutionResult>();
        app.invokeAndWait(() -> {
            try {
                var state = config.getState(env.getExecutor(), env);
                var result = (DefaultExecutionResult) state.execute(env.getExecutor(), env.getRunner());
                handle.set(result);
                result.getProcessHandler().startNotify();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        var result = handle.get();
        var process = result.getProcessHandler();
        var console = (SMTRunnerConsoleView) result.getExecutionConsole();
        var failed = new AtomicReference<RunConfiguration>();
        try {
            if (!process.waitFor(60000)) {
                process.destroyProcess();
                throw new AssertionError("Blood tests timed out");
            }
            app.invokeAndWait(() -> {
                var viewer = console.getResultsViewer();
                var tests = viewer.getTestsRootNode().getChildren();
                if (tests.size() != count || viewer.getFailedTestCount() != 1
                    || viewer.getIgnoredTestCount() != (count == 3 ? 1 : 0))
                    throw new AssertionError("Unexpected test results " + tests + ", " + viewer.getTestsStatus());
                var failure = tests.stream().filter(t -> t.getName().equals("runner.property fails")).findFirst().orElseThrow();
                if (!failure.isDefect() || failure.getLocation(config.getProject(), viewer.getProperties().getScope()) == null)
                    throw new AssertionError("failed property navigation");
                var action = (AbstractRerunFailedTestsAction) result.getRestartActions()[0];
                failed.set(action.getRunProfileTestAccessor(env));
            });
            return failed.get();
        } finally {
            app.invokeAndWait(() -> Disposer.dispose(console));
        }
    }
}
