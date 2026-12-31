package blood;

import com.intellij.execution.*;
import com.intellij.execution.actions.ConfigurationContext;
import com.intellij.execution.actions.LazyRunConfigurationProducer;
import com.intellij.execution.configurations.*;
import com.intellij.execution.lineMarker.RunLineMarkerContributor;
import com.intellij.execution.process.KillableProcessHandler;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil;
import com.intellij.icons.AllIcons;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.options.SettingsEditor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.InvalidDataException;
import com.intellij.openapi.util.Ref;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import org.jdom.Element;
import javax.swing.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/** Context runs and persistent run configurations share the same project-relative target. */
public final class BloodTests extends ConfigurationTypeBase {
    public BloodTests() {
        super("BloodTests", "Blood Tests", "Run tests with the Blood compiler", AllIcons.RunConfigurations.TestState.Run);
        addFactory(new ConfigurationFactory(this) {
            public String getId() { return "BloodTests"; }
            public RunConfiguration createTemplateConfiguration(Project project) {
                return new Config(project, this);
            }
        });
    }

    private static boolean manifest(VirtualFile file) {
        return file.getName().equals("package.blood") || file.getName().equals("workspace.blood");
    }

    private static boolean available(Project project, VirtualFile file) {
        return file != null && file.isInLocalFileSystem() && file.getFileType() == Blood.INSTANCE
            && project.getBasePath() != null && VfsUtilCore.isAncestorOrSelf(project.getBasePath(), file)
            && TrustedProjects.isProjectTrusted(project);
    }

    static String testName(Symbols.Declaration declaration) {
        if (!declaration.getFirstChild().textMatches("test")) return null;
        String literal = declaration.getName();
        if (literal.length() < 3 || !literal.startsWith("\"") || !literal.endsWith("\"")) return null;
        String qualified = declaration.getQualifiedName();
        return qualified.substring(0, qualified.length() - literal.length())
            + StringUtil.unescapeStringCharacters(literal.substring(1, literal.length() - 1));
    }

    public static final class Marker extends RunLineMarkerContributor {
        public Info getInfo(PsiElement element) {
            if (element.getParent() instanceof Symbols.Declaration declaration) {
                if (element != declaration.getFirstChild() || testName(declaration) == null
                    || !available(element.getProject(), element.getContainingFile().getVirtualFile())) return null;
            } else {
                // verify.property is executed by running the surrounding named test.
                if (!element.textMatches("property")) return null;
                var dot = PsiTreeUtil.prevVisibleLeaf(element);
                var receiver = dot == null ? null : PsiTreeUtil.prevVisibleLeaf(dot);
                var next = PsiTreeUtil.nextVisibleLeaf(element);
                if (receiver == null || !receiver.textMatches("verify") || !dot.textMatches(".")
                    || next == null || !next.textMatches("(")) return null;
                var target = Producer.target(element);
                if (target == null || target.name.isEmpty()) return null;
            }
            return withExecutorActions(AllIcons.RunConfigurations.TestState.Run);
        }
    }

    public static final class Producer extends LazyRunConfigurationProducer<Config> {
        public ConfigurationFactory getConfigurationFactory() {
            return ConfigurationTypeUtil.findConfigurationType(BloodTests.class).getConfigurationFactories()[0];
        }

        protected boolean setupConfigurationFromContext(Config config, ConfigurationContext context, Ref<PsiElement> source) {
            var target = target(context.getPsiLocation());
            if (target == null) return false;
            config.target = target;
            config.setName("Blood tests · " + (target.name.isEmpty() ? target.path : target.name));
            return true;
        }

        public boolean isConfigurationFromContext(Config config, ConfigurationContext context) {
            return config.target.equals(target(context.getPsiLocation()));
        }

        static Target target(PsiElement element) {
            if (element == null) return null;
            var project = element.getProject();
            var psi = element.getContainingFile();
            VirtualFile file;
            if (element instanceof PsiDirectory dir) {
                file = dir.getVirtualFile().findChild("workspace.blood");
                if (file == null) file = dir.getVirtualFile().findChild("package.blood");
            } else {
                if (psi == null || psi.getFileType() != Blood.INSTANCE) return null;
                file = psi.getVirtualFile();
            }
            if (!available(project, file)) return null;
            if (manifest(file)) return new Target(relative(project, file.getParent()), "");
            if (BloodRun.target(element) != null) return null;

            String path = relative(project, file);
            int offset = element.getTextOffset();
            boolean hasTests = false;
            BloodTokens tokens = null;
            for (var child : psi.getChildren()) {
                if (!(child instanceof Symbols.Declaration declaration)) continue;
                String name = testName(declaration);
                if (name == null) continue;
                hasTests = true;
                if (element == psi || offset < child.getTextRange().getStartOffset()) break;
                if (child.getTextRange().containsOffset(offset)) return new Target(path, name);
                if (tokens == null) tokens = new BloodTokens(psi.getViewProvider().getContents());
                int open = tokens.at(child.getTextRange().getEndOffset());
                if (tokens.text(open).equals("(") && tokens.pair(open) > open) open = tokens.pair(open) + 1;
                if (tokens.text(open).equals("{") && tokens.pair(open) > open
                    && offset < tokens.end(tokens.pair(open))) return new Target(path, name);
            }
            return hasTests ? new Target(path, "") : null;
        }

        private static String relative(Project project, VirtualFile file) {
            String path = Path.of(project.getBasePath()).relativize(file.toNioPath()).toString();
            return path.isEmpty() ? "." : path;
        }
    }

    record Target(String path, String name) {
        VirtualFile resolve(Project project) throws RuntimeConfigurationError {
            if (project.getBasePath() == null || !TrustedProjects.isProjectTrusted(project))
                throw new RuntimeConfigurationError("Open a trusted local project to run Blood tests.");
            try {
                Path base = Path.of(project.getBasePath());
                Path relative = Path.of(path);
                Path resolved = base.resolve(relative).normalize();
                if (!path.isBlank() && !relative.isAbsolute() && resolved.startsWith(base)) {
                    var file = LocalFileSystem.getInstance().findFileByNioFile(resolved);
                    if (file != null && file.getPath().equals(file.getCanonicalPath())) {
                        if (available(project, file)) return manifest(file) ? file.getParent() : file;
                        if (file.isDirectory() && (file.findChild("package.blood") != null
                            || file.findChild("workspace.blood") != null)) return file;
                    }
                }
            } catch (InvalidPathException ignored) {}
            throw new RuntimeConfigurationError("Choose a Blood file or package/workspace directory inside this project.");
        }

        GeneralCommandLine command(Project project, List<String> tests) throws RuntimeConfigurationError {
            VirtualFile file = resolve(project);
            var root = file.isDirectory() ? file : Server.root(project, file);
            var command = new GeneralCommandLine(Server.executable(), "test", "--json", "--no-color", "--show-output")
                .withWorkDirectory(root.getPath()).withCharset(StandardCharsets.UTF_8);
            // With no target Blood runs the entire workspace, even from a member directory.
            if (!file.isDirectory()) command.addParameter(file.getPath());
            else if (file.findChild("workspace.blood") == null) command.addParameter(".");
            if (!tests.isEmpty()) {
                command.addParameter("--exact");
                for (String test : tests) command.addParameter("-k=" + test);
            }
            return command;
        }
    }

    static final class Config extends RunConfigurationBase<Element> {
        Target target = new Target(".", "");
        Config(Project project, ConfigurationFactory factory) { super(project, factory, "Blood tests"); }
        public void checkConfiguration() throws RuntimeConfigurationError { target.resolve(getProject()); }
        public void readExternal(Element element) throws InvalidDataException {
            super.readExternal(element);
            target = new Target(element.getAttributeValue("target", "."), element.getAttributeValue("test", ""));
        }
        public void writeExternal(Element element) {
            super.writeExternal(element);
            element.setAttribute("target", target.path);
            element.setAttribute("test", target.name);
        }

        public SettingsEditor<Config> getConfigurationEditor() {
            return new SettingsEditor<>() {
                private final JBTextField path = new JBTextField();
                private final JBTextField name = new JBTextField();
                protected void resetEditorFrom(Config config) {
                    path.setText(config.target.path);
                    name.setText(config.target.name);
                }
                protected void applyEditorTo(Config config) {
                    config.target = new Target(path.getText(), name.getText());
                }
                protected JComponent createEditor() {
                    path.getEmptyText().setText("Project-relative file or directory");
                    name.getEmptyText().setText("Leave empty to run all tests in the target");
                    return FormBuilder.createFormBuilder().addLabeledComponent("Test target", path)
                        .addLabeledComponent("Exact test name", name).getPanel();
                }
            };
        }

        public RunProfileState getState(Executor executor, ExecutionEnvironment environment) {
            return state(target, target.name.isEmpty() ? List.of() : List.of(target.name));
        }

        RunProfileState state(Target selection, List<String> tests) {
            return (executor, runner) -> {
                try {
                    var command = selection.command(getProject(), tests);
                    var properties = new BloodTestConsole(this, selection, executor);
                    var console = SMTestRunnerConnectionUtil.createConsole(properties);
                    KillableProcessHandler handler;
                    try {
                        handler = new KillableProcessHandler(command);
                    } catch (ExecutionException e) {
                        Disposer.dispose(console);
                        throw e;
                    }
                    console.attachToProcess(handler);
                    var result = new DefaultExecutionResult(console, handler);
                    result.setRestartActions(properties.createRerunFailedTestsAction(console));
                    return result;
                } catch (RuntimeConfigurationError e) {
                    throw new ExecutionException(e.getMessageHtml().toString(), e);
                }
            };
        }
    }
}
