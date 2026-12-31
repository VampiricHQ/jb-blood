package blood;

import com.intellij.find.findUsages.FindUsagesOptions;
import com.intellij.find.findUsages.PsiElement2UsageTargetAdapter;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.psi.*;
import com.intellij.psi.search.PsiSearchScopeUtil;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.usages.UsageTarget;
import com.intellij.usages.UsageTargetProvider;
import com.intellij.util.Processor;
import com.intellij.util.QueryExecutor;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Find Usages and blood_references share the compiler's binding identity and snapshot semantics. */
public final class BloodUsages implements QueryExecutor<PsiReference, ReferencesSearch.SearchParameters> {
    static boolean supported(PsiElement element) {
        if (!element.isValid() || element.getLanguage() != Blood.LANGUAGE) return false;
        var node = element.getNode();
        if (node == null || !(element instanceof Symbols.Declaration)
            && node.getElementType() != Scan.NAME && node.getElementType() != Scan.TYPE) return false;
        var name = element instanceof Symbols.Declaration d ? d.getName() : element.getText();
        var psi = element.getContainingFile();
        var file = psi == null ? null : psi.getVirtualFile();
        var base = element.getProject().getBasePath();
        return ProjectRename.valid(name) && file != null && file.isInLocalFileSystem()
            && base != null && VfsUtilCore.isAncestorOrSelf(base, file)
            && TrustedProjects.isProjectTrusted(element.getProject());
    }

    /** Let Find Usages start at an identifier use as well as at a named declaration. */
    public static final class Targets implements UsageTargetProvider {
        public UsageTarget[] getTargets(Editor editor, PsiFile file) {
            if (file.getLanguage() != Blood.LANGUAGE) return null;
            int caret = editor.getCaretModel().getOffset();
            var leaf = file.findElementAt(caret);
            if ((leaf == null || !supported(leaf)) && caret > 0) leaf = file.findElementAt(caret - 1);
            if (leaf == null || !supported(leaf) || leaf.getParent() instanceof Symbols.Declaration) return null;
            var options = new FindUsagesOptions(file.getProject());
            options.isUsages = true;
            options.isSearchForTextOccurrences = false;
            return new UsageTarget[]{new PsiElement2UsageTargetAdapter(leaf, options, true)};
        }
    }

    static ProjectReferences.Resolution resolve(BloodWorkspace.Mirror copy, String text, int offset) throws IOException {
        if (offset < 0 || offset >= text.length() || !Character.isJavaIdentifierPart(text.charAt(offset)))
            throw new IOException("Choose a Blood identifier.");
        int start = offset, end = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
        String name = text.substring(start, end);
        if (!ProjectRename.valid(name)) throw new IOException("Choose an unescaped Blood identifier.");
        var point = new ProjectReferences.Point(copy.file(), start);
        return ProjectSymbols.query(copy.root(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30), server -> {
            try {
                return new ProjectReferences(copy.root(), name, server).resolve(point, name);
            } catch (ProjectRename.Local local) {
                var edits = RenameSession.references(server, point.file(), text, point.at());
                var declaration = new ProjectReferences.Point(point.file(), edits.getFirst().start());
                return new ProjectReferences.Resolution(declaration, Map.of(point.file(), edits));
            }
        });
    }

    private record Selection(BloodWorkspace.Input input, int offset) {}

    public boolean execute(ReferencesSearch.SearchParameters query, Processor<? super PsiReference> consumer) {
        // Background Find Usages runs without a read lock. Never start an external compiler
        // from synchronous UI lookups or automatic caret highlighting under a read lock.
        var app = ApplicationManager.getApplication();
        if (app.isDispatchThread() || app.isReadAccessAllowed()) return true;
        var target = query.getElementToSearch();
        var project = query.getProject();
        var selected = ReadAction.computeBlocking(() -> {
            if (!supported(target)) return null;
            var source = target.getContainingFile().getVirtualFile();
            if (FileDocumentManager.getInstance().getDocument(source) == null) return null;
            var input = BloodWorkspace.capture(project, source);
            return input == null ? null : new Selection(input, target.getTextOffset());
        });
        if (selected == null) return true;
        var input = selected.input;
        try {
            var sources = BloodWorkspace.read(input, false);
            try (var copy = BloodWorkspace.mirror(input, sources)) {
                var result = resolve(copy, sources.files().get(sources.relative(input.file())), selected.offset);
                for (var entry : result.edits().entrySet()) {
                    input.checkCurrent();
                    var relative = copy.root().relativize(entry.getKey());
                    var file = LocalFileSystem.getInstance().findFileByNioFile(sources.root().resolve(relative));
                    if (file == null) continue;
                    boolean more = ReadAction.computeBlocking(() -> {
                        if (!target.isValid()) return false;
                        var scope = query.getEffectiveSearchScope();
                        if (!scope.contains(file)) return true;
                        var psi = PsiManager.getInstance(project).findFile(file);
                        if (psi == null || !psi.textMatches(sources.files().get(relative))) return true;
                        for (var edit : entry.getValue()) {
                            if (entry.getKey().equals(result.declaration().file())
                                && edit.start() == result.declaration().at()) continue;
                            var leaf = psi.findElementAt(edit.start());
                            if (leaf == null || !PsiSearchScopeUtil.isInScope(scope, leaf)) continue;
                            var range = new TextRange(edit.start(), edit.end()).shiftLeft(leaf.getTextOffset());
                            var ref = PsiReferenceBase.createSelfReference(leaf, range, target);
                            if (!consumer.process(ref)) return false;
                        }
                        return true;
                    });
                    if (!more) return false;
                }
            }
        } catch (IOException ignored) {
            // A broken workspace, missing compiler or ambiguous binding has no verified references.
        }
        return true;
    }
}
