package blood;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupEvent;
import com.intellij.codeInsight.lookup.LookupListener;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.util.ProgressIndicatorBase;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Compiler work must never hold the editor's read lock or delay typing. */
@Service(Service.Level.PROJECT)
public final class CompilerInsight implements Disposable {
    private static final Logger LOG = Logger.getInstance(CompilerInsight.class);
    private final ScheduledExecutorService jobs = AppExecutorUtil.createBoundedScheduledExecutorService("Blood inference", 1);
    private final Project project;
    private volatile Request current;

    record Answer(String receiver, CheckedTypes checked) {}

    private static final class Request {
        final BloodWorkspace.Input input;
        final int dot;
        final ProgressIndicatorBase progress = new ProgressIndicatorBase();
        volatile Answer answer;

        Request(BloodWorkspace.Input input, int dot) {
            this.input = input;
            this.dot = dot;
        }
    }

    public CompilerInsight(Project project) {
        this.project = project;
        EditorFactory.getInstance().getEventMulticaster().addDocumentListener(new DocumentListener() {
            public void documentChanged(DocumentEvent change) {
                var file = FileDocumentManager.getInstance().getFile(change.getDocument());
                if (file != null && file.isInLocalFileSystem()) invalidate(file.getPath());
            }
        }, this);
        project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            public void after(List<? extends VFileEvent> events) {
                for (var event : events) {
                    if (current == null) break;
                    invalidate(event.getPath());
                }
            }
        });
    }

    private void invalidate(String path) {
        var last = current;
        if (last != null && path.startsWith(last.input.base().toString() + "/")
                && BloodWorkspace.includes(path.substring(path.lastIndexOf('/') + 1))) cancel();
    }

    private synchronized void cancel() {
        if (current != null) current.progress.cancel();
        current = null;
    }

    public void dispose() {
        cancel();
        jobs.shutdownNow();
    }

    static Answer completion(CompletionParameters params) {
        var file = params.getOriginalFile();
        var text = file.getViewProvider().getContents();
        int dot = SemanticCompletion.memberDot(text, params.getOffset());
        var service = file.getProject().getService(CompilerInsight.class);
        // The platform may restart an explicit lookup as an auto-popup. Reuse the
        // checked file without starting a compiler for every ordinary keystroke.
        if (dot < 0 && params.isAutoPopup()) {
            var last = service.current;
            var original = file.getVirtualFile();
            return last != null && last.dot < 0 && original != null && original.isInLocalFileSystem()
                && last.input.file().equals(original.toNioPath()) && !last.input.stale().getAsBoolean()
                ? last.answer : null;
        }
        var input = BloodWorkspace.capture(file.getProject(), file.getVirtualFile());
        return input == null ? null : service.request(params.getEditor(), input, dot, params.getOffset());
    }

    private synchronized Answer request(Editor editor, BloodWorkspace.Input input, int dot, int offset) {
        if (current != null && current.dot == dot && current.input.file().equals(input.file())
                && !current.input.stale().getAsBoolean()) return current.answer;
        cancel();
        if (project.isDisposed() || jobs.isShutdown()) return null;
        Request request = new Request(input, dot);
        current = request;
        ApplicationManager.getApplication().invokeLater(() -> {
            if (current != request || editor.isDisposed()) return;
            var lookup = LookupManager.getActiveLookup(editor);
            if (lookup != null) lookup.addLookupListener(new LookupListener() {
                public void lookupCanceled(LookupEvent event) {
                    if (event.isCanceledExplicitly() && current == request) cancel();
                }
            });
        });
        // Coalesce prefix edits before copying a workspace or starting a compiler.
        jobs.schedule(() -> {
            if (current != request) return;
            try {
                ProgressManager.getInstance().runProcess(() -> infer(request, editor, offset), request.progress);
            } catch (ProcessCanceledException ignored) {
                // A newer source or completion request won.
            }
        }, 150, TimeUnit.MILLISECONDS);
        return null;
    }

    private void infer(Request request, Editor editor, int offset) {
        if (current != request) return;
        try {
            var sources = BloodWorkspace.read(request.input, false);
            try (var copy = BloodWorkspace.mirror(request.input, sources)) {
                String source = sources.files().get(sources.relative(request.input.file()));
                var checked = CheckedTypes.read(copy.file(), source);
                if (request.dot < 0) {
                    request.answer = new Answer(null, checked);
                    if (!checked.hasLocals(offset)) return;
                } else {
                    String type = CompilerTypes.receiver(copy.file(), checked, request.dot);
                    if (type == null) return;
                    request.answer = new Answer(type, checked);
                }
            }
            if (current != request) return;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (editor.isDisposed() || project.isDisposed() || current != request
                        || request.input.stale().getAsBoolean() || editor.getCaretModel().getOffset() != offset
                        || !editor.getContentComponent().isFocusOwner()) return;
                var lookup = LookupManager.getActiveLookup(editor);
                if (lookup == null) {
                    if (request.dot < 0) return;
                    // A manual lookup with no immediate matches suppresses the normal typed-character
                    // scheduler. Start an asynchronous popup without auto-inserting a single match.
                    new CodeCompletionHandlerBase(CompletionType.BASIC, false, true, false)
                        .invokeCompletion(project, editor, 0);
                } else if (!lookup.isSelectionTouched() && CompletionService.getCompletionService().getCurrentCompletion()
                        instanceof CompletionProgressIndicator process && process.getEditor() == editor) {
                    process.scheduleRestart();
                }
            });
        } catch (IOException e) {
            LOG.debug("No compiler type available for this expression", e);
        }
    }
}
