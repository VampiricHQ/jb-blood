package blood;

import com.google.gson.JsonParseException;
import com.intellij.codeInsight.intention.IntentionAction;
import blood.BloodWorkspace.Input;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.ExternalAnnotator;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Semaphore;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

public final class LiveLint extends ExternalAnnotator<Input, LiveLint.Result> implements DumbAware {
    private static final Logger LOG = Logger.getInstance(LiveLint.class);
    // A cold Blood compiler can use hundreds of MB. Don't fan out across editor tabs.
    private static final Semaphore COMPILER = new Semaphore(1, true);

    record Result(Input input, List<LintReport.Issue> issues) {}

    @Override
    public Input collectInformation(PsiFile psi) {
        if (!psi.isPhysical() || psi.getTextLength() == 0) return null;
        return BloodWorkspace.capture(psi.getProject(), psi.getVirtualFile());
    }

    @Override
    public Result doAnnotate(Input input) {
        try {
            // Only wait on the external annotator thread, never during the PSI read action.
            for (int i = 0; i < 6; i++) {
                input.checkCurrent();
                Thread.sleep(50);
            }
            while (!COMPILER.tryAcquire(50, MILLISECONDS)) input.checkCurrent();
            try {
                input.checkCurrent();
                return new Result(input, LintSnapshot.inspect(input));
            } finally {
                COMPILER.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProcessCanceledException(e);
        } catch (IOException | JsonParseException e) {
            // A missing tool or unusable JSON isn't a problem in the user's source.
            LOG.debug("Blood live lint unavailable", e);
            return null;
        }
    }

    @Override
    public void apply(PsiFile file, Result result, AnnotationHolder holder) {
        if (result == null || result.input.stale().getAsBoolean()) return;
        var document = file.getViewProvider().getDocument();
        if (document == null) return;
        for (var issue : result.issues) {
            var annotation = holder.newAnnotation(issue.severity(), issue.message()).range(issue.range());
            if (issue.unused() != null) {
                annotation.withFix(new IgnoreUnused(issue.unused(), issue.range().getStartOffset(),
                    document.getModificationStamp()));
            }
            annotation.create();
        }
    }

    record IgnoreUnused(String name, int start, long stamp) implements IntentionAction {
        public String getFamilyName() { return "Mark Blood binding as intentionally unused"; }
        public String getText() { return "Rename " + name + " to _" + name; }
        public boolean startInWriteAction() { return true; }

        public boolean isAvailable(Project project, Editor editor, PsiFile file) {
            var doc = file.getViewProvider().getDocument();
            return doc != null && doc.isWritable() && doc.getModificationStamp() == stamp
                && start + name.length() <= doc.getTextLength()
                && name.contentEquals(doc.getCharsSequence().subSequence(start, start + name.length()));
        }

        public void invoke(Project project, Editor editor, PsiFile file) {
            if (isAvailable(project, editor, file)) file.getViewProvider().getDocument().insertString(start, "_");
        }
    }
}
