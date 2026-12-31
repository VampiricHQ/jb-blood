package blood;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.command.UndoConfirmationPolicy;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;

import javax.swing.JComponent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static blood.RenamePlan.Edit;

record RenameChange(BloodWorkspace.Sources before, Map<Path, List<Edit>> changes, boolean local) {
    static RenameChange plan(BloodWorkspace.Input input, int offset, String name) throws IOException {
        var before = BloodWorkspace.read(input, true);
        try (var copy = BloodWorkspace.mirror(input, before)) {
            Map<Path, List<Edit>> plan;
            boolean local = false;
            try {
                plan = ProjectRename.plan(copy.root(), copy.file(), offset, name);
            } catch (ProjectRename.Local binding) {
                local = true;
                var source = before.files().get(before.relative(input.file()));
                plan = Map.of(copy.file(), RenameSession.plan(copy.file(), source, offset, name));
            }
            var files = new TreeMap<Path, List<Edit>>();
            for (var entry : plan.entrySet()) {
                Path relative = copy.root().relativize(entry.getKey().normalize());
                String text = before.files().get(relative);
                if (text == null || entry.getValue().isEmpty()) throw new IOException("Unknown rename target " + relative);
                int previous = 0;
                for (var edit : entry.getValue()) {
                    if (edit.start() < previous || edit.start() >= edit.end() || edit.end() > text.length())
                        throw new IOException("Invalid edit in " + relative);
                    previous = edit.end();
                }
                files.put(relative, List.copyOf(entry.getValue()));
            }
            if (files.isEmpty()) throw new IOException("No references resolved.");
            return new RenameChange(before, Collections.unmodifiableMap(files), local);
        }
    }

    String preview() {
        var out = new StringBuilder();
        changes.forEach((file, edits) -> {
            String text = before.files().get(file);
            out.append(file).append("  (").append(edits.size()).append(")\n");
            int line = 1, start = 0;
            for (var edit : edits) {
                while (start < edit.start()) if (text.charAt(start++) == '\n') line++;
                int left = Math.max(text.lastIndexOf('\n', edit.start()) + 1, edit.start() - 45);
                int next = text.indexOf('\n', edit.end());
                int right = Math.min(next < 0 ? text.length() : next, edit.end() + 45);
                out.append("  ").append(line).append("    ").append(text.substring(left, edit.start()).stripLeading())
                    .append('[').append(text, edit.start(), edit.end()).append(" → ").append(edit.text())
                    .append(']').append(text, edit.end(), right).append('\n');
            }
            out.append('\n');
        });
        return out.toString();
    }

    boolean confirm(Project project) {
        return confirm(project, "Rename Blood Symbol", "Rename");
    }

    boolean confirm(Project project, String title, String action) {
        int count = changes.values().stream().mapToInt(List::size).sum();
        var dialog = new DialogWrapper(project) {
            {
                setTitle(title + " — " + count + (count == 1 ? " edit" : " edits")
                    + " in " + changes.size() + (changes.size() == 1 ? " file" : " files"));
                setOKButtonText(action);
                init();
            }
            protected JComponent createCenterPanel() {
                var text = new JBTextArea(preview(), Math.min(20, count + 2 * changes.size()), 75);
                text.setEditable(false);
                text.setCaretPosition(0);
                text.getAccessibleContext().setAccessibleName("Proposed Blood edits");
                return new JBScrollPane(text);
            }
        };
        return dialog.showAndGet();
    }

    record Target(Path path, VirtualFile file, Document document, String original, List<Edit> edits) {
        void validate() throws IOException {
            if (!file.isValid() || !file.toNioPath().equals(path) || !file.isWritable() || !document.isWritable())
                throw new IOException("Cannot edit " + path);
            if (!original.contentEquals(document.getImmutableCharSequence()))
                throw new IOException("Source changed since the preview. Retry the refactoring.");
            for (var edit : edits) {
                if (document.getRangeGuard(edit.start(), edit.end()) != null
                        || edit.start() == edit.end() && document.getOffsetGuard(edit.start()) != null)
                    throw new IOException("A reference is read-only in " + path);
            }
        }
    }

    // Refresh closed files on a worker before entering the single undoable write command.
    List<Target> prepare(BloodWorkspace.Input input) throws IOException {
        if (!before.equals(BloodWorkspace.read(input, true)))
            throw new IOException("The Blood workspace changed. Retry the refactoring.");
        var targets = new ArrayList<Target>();
        for (var entry : changes.entrySet()) {
            ProgressManager.checkCanceled();
            var path = before.root().resolve(entry.getKey());
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            if (file == null) throw new IOException("Missing refactoring target " + path);
            Document document = ReadAction.computeBlocking(() -> FileDocumentManager.getInstance().getDocument(file));
            if (document == null) throw new IOException("Cannot open " + path);
            targets.add(new Target(path, file, document, before.files().get(entry.getKey()), entry.getValue()));
        }
        return targets;
    }

    static void apply(Project project, List<Target> targets, String name) throws IOException {
        applyCommand(project, targets, "Rename Blood symbol to " + name);
    }

    static void applyCommand(Project project, List<Target> targets, String title) throws IOException {
        var command = WriteCommandAction.writeCommandAction(project).withName(title);
        if (targets.size() > 1)
            command.withGlobalUndo().withUndoConfirmationPolicy(UndoConfirmationPolicy.DO_NOT_REQUEST_CONFIRMATION);
        command.<IOException>run(() -> {
            for (var target : targets) target.validate();
            var touched = new ArrayList<Target>();
            try {
                for (var target : targets) {
                    touched.add(target);
                    for (var edit : target.edits().reversed())
                        target.document().replaceString(edit.start(), edit.end(), edit.text());
                }
            } catch (RuntimeException e) {
                for (var target : touched.reversed()) target.document().setText(target.original());
                throw e;
            }
        });
    }
}
