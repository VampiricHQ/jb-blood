package blood;

import com.intellij.execution.*;
import com.intellij.execution.actions.*;
import com.intellij.execution.configurations.*;
import com.intellij.execution.executors.DefaultDebugExecutor;
import com.intellij.execution.lineMarker.RunLineMarkerContributor;
import com.intellij.execution.process.*;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.icons.AllIcons;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.options.SettingsEditor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.execution.ParametersListUtil;
import com.intellij.util.ui.FormBuilder;
import org.jdom.Element;
import javax.swing.*;
import java.nio.file.*;
import java.util.List;

public final class BloodRun extends ConfigurationTypeBase {
    public BloodRun() {
        super("BloodRun", "Blood", "Run, build or benchmark a Blood package", AllIcons.Actions.Execute);
        addFactory(new ConfigurationFactory(this) {
            public String getId() { return "BloodRun"; }
            public RunConfiguration createTemplateConfiguration(Project project) { return new Config(project, this); }
        });
    }

    static boolean validEntry(String name) {
        return name.matches("[A-Za-z_]\\w*(\\.[A-Za-z_]\\w*)*");
    }

    record Target(String directory, String entry) {
        String verbForGutter() { return Declarations.simple(entry).startsWith("bench_") ? "bench" : "run"; }
    }

    // Both executable entry points and benchmarks are public free functions.
    static Target target(PsiElement element) {
        var d = PsiTreeUtil.getParentOfType(element, Symbols.Declaration.class, false);
        if (d == null || !d.getFirstChild().textMatches("fn")) return null;
        boolean bench = d.getName().startsWith("bench_");
        if (!bench && !d.getName().equals("main")) return null;
        var file = d.getContainingFile();
        var folder = DebugBlood.packageRoot(d.getProject(), file.getVirtualFile());
        if (folder == null) return null;
        var tokens = new BloodTokens(file.getViewProvider().getContents());
        int i = tokens.at(d.getTextRange().getStartOffset());
        if (!tokens.text(i - 1).equals("pub") || !tokens.text(i + 2).equals("(")) return null;
        if (bench) {
            int close = tokens.pair(i + 2);
            if (close <= i + 3 || !tokens.span(i + 3, close - 1).replaceAll("\\s+", "")
                    .matches("mut[A-Za-z_]\\w*:std\\.perf\\.Bencher,?")) return null;
        } else if (!tokens.text(i + 3).equals(")")) return null;
        var path = Path.of(d.getProject().getBasePath()).relativize(folder.toNioPath()).toString();
        return new Target(path.isEmpty() ? "." : path, d.getQualifiedName());
    }

    public static final class Marker extends RunLineMarkerContributor {
        public Info getInfo(PsiElement element) {
            if (!(element.getParent() instanceof Symbols.Declaration d) || element != d.getFirstChild()
                    || target(element) == null) return null;
            return withExecutorActions(AllIcons.Actions.Execute);
        }
    }

    public static final class Producer extends LazyRunConfigurationProducer<Config> {
        public ConfigurationFactory getConfigurationFactory() {
            return ConfigurationTypeUtil.findConfigurationType(BloodRun.class).getConfigurationFactories()[0];
        }
        protected boolean setupConfigurationFromContext(Config config, ConfigurationContext context, Ref<PsiElement> source) {
            var target = target(context.getPsiLocation());
            if (target == null) return false;
            config.target = target;
            config.verb = target.verbForGutter();
            config.setName(target.entry);
            return true;
        }
        public boolean isConfigurationFromContext(Config config, ConfigurationContext context) {
            return config.verb.equals(config.target.verbForGutter()) && config.target.equals(target(context.getPsiLocation()));
        }
    }

    static final class Config extends RunConfigurationBase<Element> implements DebugBlood.Target {
        private static final List<String> VERBS = List.of("run", "build", "bench", "profile");
        Target target = new Target(".", "");
        String verb = "run";
        String arguments = "";

        Config(Project project, ConfigurationFactory factory) { super(project, factory, "Blood"); }
        public void readExternal(Element element) throws InvalidDataException {
            super.readExternal(element);
            target = new Target(element.getAttributeValue("directory", "."), element.getAttributeValue("entry", ""));
            verb = element.getAttributeValue("command", "run");
            arguments = element.getAttributeValue("arguments", "");
        }
        public void writeExternal(Element element) {
            super.writeExternal(element);
            element.setAttribute("directory", target.directory).setAttribute("entry", target.entry)
                .setAttribute("command", verb).setAttribute("arguments", arguments);
        }
        public SettingsEditor<Config> getConfigurationEditor() {
            return new SettingsEditor<>() {
                private final JComboBox<String> command = new JComboBox<>(VERBS.toArray(String[]::new));
                private final JBTextField directory = new JBTextField(), entry = new JBTextField(), args = new JBTextField();
                protected void resetEditorFrom(Config config) {
                    command.setSelectedItem(config.verb);
                    directory.setText(config.target.directory);
                    entry.setText(config.target.entry);
                    args.setText(config.arguments);
                }
                protected void applyEditorTo(Config config) {
                    config.verb = (String)command.getSelectedItem();
                    config.target = new Target(directory.getText().strip(), entry.getText().strip());
                    config.arguments = args.getText();
                }
                protected JComponent createEditor() {
                    entry.getEmptyText().setText("Default entry or all benchmarks");
                    args.getEmptyText().setText("Program arguments for run, compiler flags for other commands");
                    return FormBuilder.createFormBuilder().addLabeledComponent("Command", command)
                        .addLabeledComponent("Package directory relative to project", directory)
                        .addLabeledComponent("Entry or benchmark filter", entry)
                        .addLabeledComponent("Arguments", args).getPanel();
                }
            };
        }

        private Path directory() throws RuntimeConfigurationError {
            var project = getProject();
            if (!TrustedProjects.isProjectTrusted(project) || project.getBasePath() == null)
                throw new RuntimeConfigurationError("Open a trusted local project.");
            if (!VERBS.contains(verb) || !verb.equals("bench") && !target.entry.isEmpty() && !validEntry(target.entry))
                throw new RuntimeConfigurationError("Choose a Blood command and a qualified entry name.");
            try {
                Path base = Path.of(project.getBasePath()), relative = Path.of(target.directory);
                Path dir = base.resolve(relative).normalize();
                if (!relative.isAbsolute() && dir.startsWith(base)) {
                    var file = LocalFileSystem.getInstance().findFileByNioFile(dir);
                    if (file != null && file.isDirectory() && file.getPath().equals(file.getCanonicalPath())
                            && (file.findChild("package.blood") != null || file.findChild("workspace.blood") != null))
                        return dir;
                }
            } catch (InvalidPathException ignored) {}
            throw new RuntimeConfigurationError("Choose a Blood package or workspace directory inside this project.");
        }
        public void checkConfiguration() throws RuntimeConfigurationError { directory(); }
        public Path debugPackage() {
            if (!verb.equals("run")) return null;
            try { return directory(); } catch (RuntimeConfigurationError ignored) { return null; }
        }
        public String debugEntry() { return target.entry; }
        public List<String> debugArgs() { return ParametersListUtil.parse(arguments); }
        GeneralCommandLine command() throws RuntimeConfigurationError {
            var command = new GeneralCommandLine(Server.executable(), verb, "--no-color").withWorkDirectory(directory().toFile());
            if (!target.entry.isEmpty()) command.addParameter(verb.equals("bench") ? "-k=" + target.entry : target.entry);
            if (verb.equals("run") && !arguments.isBlank()) command.addParameter("--");
            return command.withParameters(debugArgs());
        }
        public RunProfileState getState(Executor executor, ExecutionEnvironment environment) throws ExecutionException {
            if (DefaultDebugExecutor.EXECUTOR_ID.equals(executor.getId())) return DebugBlood.state(environment, this);
            return new CommandLineState(environment) {
                protected ProcessHandler startProcess() throws ExecutionException {
                    try { return new KillableProcessHandler(command()); }
                    catch (RuntimeConfigurationError e) { throw new ExecutionException(e.getMessageHtml().toString(), e); }
                }
            };
        }
    }
}
