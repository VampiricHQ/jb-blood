package blood;

import com.intellij.execution.actions.*;
import com.intellij.execution.configurations.RuntimeConfigurationError;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiManager;
import java.util.List;

final class BloodRunTest {
    static void run(Project project, VirtualFile sample) throws Exception {
        var config = ReadAction.computeBlocking(() -> {
            var psi = PsiManager.getInstance(project).findFile(sample);
            var main = psi.findElementAt(psi.getText().indexOf("fn main"));
            if (new BloodRun.Marker().getInfo(main) == null || BloodTests.Producer.target(main) != null)
                throw new AssertionError("main gutter");
            var producer = RunConfigurationProducer.getInstance(BloodRun.Producer.class);
            return (BloodRun.Config)producer.createLightConfiguration(new ConfigurationContext(main));
        });
        if (!config.target.equals(new BloodRun.Target("sample", "effects.main"))) throw new AssertionError(config.target);
        config.arguments = "--release \"two words\"";
        var xml = new org.jdom.Element("configuration");
        config.writeExternal(xml);
        var restored = (BloodRun.Config)config.getFactory().createTemplateConfiguration(project);
        restored.readExternal(xml);
        if (!restored.command().getParametersList().getList().equals(
                List.of("run", "--no-color", "effects.main", "--", "--release", "two words")))
            throw new AssertionError(restored.command());
        var result = new CapturingProcessHandler(restored.command()).runProcess(60000);
        if (result.getExitCode() != 0 || !result.getStdout().contains("Private"))
            throw new AssertionError(result.getStderr() + result.getStdout());
        restored.verb = "bench";
        restored.target = new BloodRun.Target("sample", "sorting");
        restored.arguments = "--samples 3";
        if (!restored.command().getParametersList().getList().equals(List.of("bench", "--no-color", "-k=sorting", "--samples", "3"))
                || restored.debugPackage() != null) throw new AssertionError(restored.command());
        var benchmark = ReadAction.computeBlocking(() -> {
            var file = sample.getParent().findChild("timing.blood");
            var psi = PsiManager.getInstance(project).findFile(file);
            var fn = psi.findElementAt(psi.getText().indexOf("fn bench_"));
            if (new BloodRun.Marker().getInfo(fn) == null) throw new AssertionError("benchmark gutter");
            var producer = RunConfigurationProducer.getInstance(BloodRun.Producer.class);
            return (BloodRun.Config)producer.createLightConfiguration(new ConfigurationContext(fn));
        });
        if (!benchmark.verb.equals("bench") || !benchmark.target.entry().equals("effects.bench_increment"))
            throw new AssertionError(benchmark.command());
        benchmark.arguments = "--samples 3 --min-ms 1 --warmup-ms 1";
        var timing = new CapturingProcessHandler(benchmark.command()).runProcess(90000);
        if (timing.getExitCode() != 0 || !timing.getStdout().contains("effects.bench_increment"))
            throw new AssertionError(timing.getStderr() + timing.getStdout());
        restored.target = new BloodRun.Target("../", "");
        try {
            restored.checkConfiguration();
            throw new AssertionError("external run directory");
        } catch (RuntimeConfigurationError expected) {}
        String version = Toolchains.version(sample.getParent().toNioPath());
        String source = "Package { name: \"app\" }\n";
        String updated = Toolchains.pinned("package.blood", source, version);
        if (!Toolchains.pin(updated).equals(version) || !Toolchains.pin("// toolchain: \"9.9.9\"\n" + source).isEmpty())
            throw new AssertionError(updated);
        if (Toolchains.executionEnabled()) throw new AssertionError("MCP execution must be opt-in");
        System.out.println("PASS Blood run configuration, CLI arguments, benchmark and compiler " + version);
    }
}
