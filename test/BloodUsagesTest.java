package blood;

import com.intellij.find.FindManager;
import com.intellij.find.findUsages.FindUsagesHandlerBase;
import com.intellij.find.findUsages.FindUsagesOptions;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.usages.PsiElementUsageTarget;
import com.intellij.usages.UsageTargetUtil;
import java.util.ArrayList;

final class BloodUsagesTest {
    static void run(Project project, VirtualFile file) {
        var psi = ReadAction.computeBlocking(() -> PsiManager.getInstance(project).findFile(file));
        var text = ReadAction.computeBlocking(psi::getText);
        var declaration = ReadAction.computeBlocking(() -> {
            var symbol = psi.findElementAt(text.indexOf("ready()")).getParent();
            if (!(symbol instanceof Symbols.Declaration) || !FindManager.getInstance(project).canFindUsages(symbol))
                throw new AssertionError("Find Usages not available at declaration");
            return symbol;
        });
        var scope = GlobalSearchScope.projectScope(project);
        ApplicationManager.getApplication().invokeAndWait(() -> {
            var factory = EditorFactory.getInstance();
            var editor = factory.createEditor(psi.getViewProvider().getDocument(), project);
            try {
                editor.getCaretModel().moveToOffset(text.lastIndexOf("ready()"));
                var targets = UsageTargetUtil.findUsageTargets(editor, psi);
                if (targets.length != 1 || !(targets[0] instanceof PsiElementUsageTarget target)
                    || !target.getElement().textMatches("ready")) throw new AssertionError("Find Usages at call");
            } finally {
                factory.releaseEditor(editor);
            }
        });
        var usages = ReferencesSearch.search(declaration, scope).findAll();
        if (usages.size() != 4) throw new AssertionError("ready references " + usages);
        ReadAction.runBlocking(() -> {
            for (var usage : usages) {
                if (!usage.isReferenceTo(declaration) || !usage.getElement().textMatches("ready"))
                    throw new AssertionError("unexpected reference " + usage);
            }
        });
        var local = ReadAction.computeBlocking(() -> psi.findElementAt(text.indexOf("result =")));
        var handler = ReadAction.computeBlocking(() -> new FindUsagesHandlerBase(local));
        var positions = new ArrayList<Integer>();
        var options = new FindUsagesOptions(scope);
        options.isUsages = true;
        options.isSearchForTextOccurrences = false;
        handler.processElementUsages(local, usage -> positions.add(usage.getNavigationOffset()), options);
        if (positions.size() != 1 || positions.getFirst() != text.lastIndexOf("result"))
            throw new AssertionError("local interpolation usage " + positions);
        System.out.println("PASS native Find Usages and local interpolation");
    }
}
