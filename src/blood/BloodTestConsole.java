package blood;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.intellij.execution.*;
import com.intellij.execution.configurations.RunProfileState;
import com.intellij.execution.configurations.RuntimeConfigurationError;
import com.intellij.execution.process.ProcessOutputTypes;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.execution.testframework.TestConsoleProperties;
import com.intellij.execution.testframework.actions.AbstractRerunFailedTestsAction;
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing;
import com.intellij.execution.testframework.sm.runner.*;
import com.intellij.execution.testframework.sm.runner.events.*;
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView;
import com.intellij.execution.ui.ConsoleView;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiManager;
import com.intellij.util.indexing.FileBasedIndex;
import java.util.*;

final class BloodTestConsole extends SMTRunnerConsoleProperties implements SMCustomMessagesParsing {
    private final BloodTests.Config config;
    private final BloodTests.Target target;

    BloodTestConsole(BloodTests.Config config, BloodTests.Target target, Executor executor) {
        super(config, "Blood", executor);
        this.config = config;
        this.target = target;
    }

    public AbstractRerunFailedTestsAction createRerunFailedTestsAction(ConsoleView console) {
        var action = new AbstractRerunFailedTestsAction(console) {
            protected MyRunProfile getRunProfile(ExecutionEnvironment environment) {
                // --failed would use the most recent CLI report, possibly from a different run.
                var names = getFailedTests(config.getProject()).stream()
                    .filter(test -> test.isLeaf() && test.getLocationUrl() != null)
                    .map(test -> test.getName()).distinct().toList();
                if (names.isEmpty()) return null;
                return new MyRunProfile(config) {
                    public RunProfileState getState(Executor executor, ExecutionEnvironment env) {
                        return config.state(target, names);
                    }
                };
            }
        };
        action.init(this);
        action.setModelProvider(() -> ((SMTRunnerConsoleView) console).getResultsViewer());
        return action;
    }

    public SMTestLocator getTestLocator() {
        return (protocol, name, project, scope) -> {
            if (!protocol.equals("blood-test")) return List.of();
            try {
                var file = target.resolve(project);
                var result = new ArrayList<Location>();
                if (!file.isDirectory()) {
                    findTest(project, file, name, result);
                } else if (!DumbService.isDumb(project)) {
                    // Names can contain dots. Try each possible namespace, then check the full name.
                    for (int dot = -1; dot < name.length(); ) {
                        var key = "\"" + StringUtil.escapeStringCharacters(name.substring(dot + 1)) + "\"";
                        for (var source : FileBasedIndex.getInstance().getContainingFiles(Symbols.Index.ID_KEY, key, scope))
                            if (VfsUtilCore.isAncestor(file, source, true)) findTest(project, source, name, result);
                        dot = name.indexOf('.', dot + 1);
                        if (dot < 0 || !result.isEmpty()) break;
                    }
                }
                return result;
            } catch (RuntimeConfigurationError ignored) {
                return List.of();
            }
        };
    }

    private static void findTest(Project project, VirtualFile file, String name, List<Location> result) {
        var psi = PsiManager.getInstance(project).findFile(file);
        if (psi == null) return;
        for (var child : psi.getChildren()) {
            if (child instanceof Symbols.Declaration declaration && name.equals(BloodTests.testName(declaration)))
                result.add(PsiLocation.fromPsiElement(declaration));
        }
    }

    public OutputToGeneralTestEventsConverter createTestEventsConverter(String framework, TestConsoleProperties properties) {
        return new OutputToGeneralTestEventsConverter(framework, properties) {
            private static final int LIMIT = 16 * 1024 * 1024;
            private final StringBuilder report = new StringBuilder();
            private boolean oversized;

            // Blood emits one JSON object at exit. Never interpret test output as service messages.
            public synchronized void process(String text, Key type) {
                if (type != ProcessOutputTypes.STDOUT) fireOnUncapturedOutput(text, type);
                else if (text.length() > LIMIT - report.length()) oversized = true;
                else if (!oversized) report.append(text);
            }

            public synchronized void flushBufferOnProcessTermination(int exitCode) {
                var processor = getProcessor();
                if (processor == null) return;
                if (oversized) error(processor, "Blood test output exceeded 16 MiB.");
                else publish(processor, report.toString(), exitCode);
            }
        };
    }

    private record Observation(String stop, String detail, String stdout, String stderr, String rerun) {}
    private record Choice(String name, String refusal, Observation observation) {}
    private record Notice(String name, String why) {}
    private record Report(boolean ok, List<Choice> choices, List<Notice> exclusions, List<Notice> refusals) {}

    private static void publish(GeneralTestEventsProcessor events, String json, int exitCode) {
        Report report;
        try {
            report = new Gson().fromJson(json, Report.class);
        } catch (JsonParseException e) {
            report = null;
        }
        if (report == null || report.choices == null || report.refusals == null || report.exclusions == null
            || report.choices.stream().anyMatch(c -> c == null || c.name == null
                || c.observation != null && c.observation.stop == null)
            || report.exclusions.stream().anyMatch(n -> n == null || n.name == null)
            || report.refusals.contains(null)) {
            error(events, "No valid Blood test report (exit " + exitCode + ").\n" + json);
            return;
        }
        boolean failed = false;
        for (var choice : report.choices) {
            String name = choice.name;
            var obs = choice.observation;
            events.onTestStarted(new TestStartedEvent(name, "blood-test://" + name));
            if (obs != null) {
                if (!StringUtil.isEmpty(obs.stdout)) events.onTestOutput(new TestOutputEvent(name, obs.stdout, true));
                if (!StringUtil.isEmpty(obs.stderr) && !obs.stderr.equals(obs.detail))
                    events.onTestOutput(new TestOutputEvent(name, obs.stderr, false));
            }
            if (obs == null || !"Complete".equals(obs.stop)) {
                failed = true;
                String message = obs == null ? "Not executed" : obs.stop;
                String details = obs == null ? choice.refusal : obs.detail;
                if (obs != null && !StringUtil.isEmpty(obs.rerun)) details += "\n" + obs.rerun;
                events.onTestFailure(new TestFailedEvent(name, message, details, false, null, null));
            }
            events.onTestFinished(new TestFinishedEvent(name, null));
        }
        for (var item : report.exclusions) {
            events.onTestStarted(new TestStartedEvent(item.name, "blood-test://" + item.name));
            events.onTestIgnored(new TestIgnoredEvent(item.name, item.why, null));
            events.onTestFinished(new TestFinishedEvent(item.name, null));
        }
        for (var item : report.refusals) {
            error(events, (StringUtil.isEmpty(item.name) ? "" : item.name + " · ") + item.why);
            failed = true;
        }
        if (!failed && (!report.ok || exitCode != 0)) error(events, "Blood test exited with code " + exitCode);
    }

    private static void error(GeneralTestEventsProcessor events, String message) {
        events.onTestStarted(new TestStartedEvent("Blood test", (String) null));
        events.onTestFailure(new TestFailedEvent("Blood test", message, null, true, null, null));
        events.onTestFinished(new TestFinishedEvent("Blood test", null));
    }
}
