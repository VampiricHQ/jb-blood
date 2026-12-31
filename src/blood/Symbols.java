package blood;

import com.intellij.extapi.psi.ASTWrapperPsiElement;
import com.intellij.lang.ASTNode;
import com.intellij.navigation.*;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.*;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.util.indexing.*;
import com.intellij.util.io.*;
import com.intellij.util.IncorrectOperationException;
import java.util.*;

public final class Symbols {
    static final IElementType DECLARATION = new IElementType("BLOOD_DECLARATION", Blood.LANGUAGE);

    // Shared by the parser and the index. Neither starts a compiler during indexing.
    record Header(int start, int end, String name, String qualified) {}

    static List<Header> headers(CharSequence text) {
        var tokens = new BloodTokens(text);
        var reader = new Declarations(tokens);
        var result = new ArrayList<Header>();
        String namespace = "";
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.pair(i) > i) { i = tokens.pair(i); continue; }
            String kind = tokens.text(i);
            if (kind.equals("test") && tokens.kind(i + 1) == Scan.STRING) {
                String name = tokens.text(i + 1);
                result.add(new Header(tokens.start(i), tokens.end(i + 1), name,
                    Declarations.qualify(namespace, name)));
                i++;
                continue;
            }
            if (!reader.name(i + 1)) continue;
            if (!kind.equals("namespace") && !Declarations.DEFINITIONS.contains(kind)) continue;
            int last = reader.pathEnd(i + 1) - 1;
            String path = tokens.span(i + 1, last);
            if (kind.equals("namespace")) namespace = path;
            else result.add(new Header(tokens.start(i), tokens.end(last), tokens.text(last),
                Declarations.qualify(namespace, path)));
            i = last;
        }
        return result;
    }

    static final class Declaration extends ASTWrapperPsiElement implements PsiNameIdentifierOwner, PsiQualifiedNamedElement {
        Declaration(ASTNode node) { super(node); }
        public PsiElement getNameIdentifier() { return getLastChild(); }
        public String getName() { return getNameIdentifier().getText(); }
        public int getTextOffset() { return getNameIdentifier().getTextOffset(); }
        public String getQualifiedName() {
            var file = getContainingFile();
            Map<Integer, String> names = CachedValuesManager.getCachedValue(file, () -> {
                var table = new HashMap<Integer, String>();
                for (var header : headers(file.getViewProvider().getContents()))
                    table.put(header.start(), header.qualified());
                return CachedValueProvider.Result.create(table, file);
            });
            return names.getOrDefault(getTextRange().getStartOffset(), getName());
        }
        public PsiElement setName(String name) { throw new IncorrectOperationException("Use Blood Rename"); }
        public ItemPresentation getPresentation() {
            return new ItemPresentation() {
                public String getPresentableText() { return getName(); }
                public String getLocationString() { return getQualifiedName(); }
                public javax.swing.Icon getIcon(boolean unused) { return Blood.INSTANCE.getIcon(); }
            };
        }
    }

    public static final class Usages implements com.intellij.lang.findUsages.FindUsagesProvider {
        public boolean canFindUsagesFor(PsiElement element) { return BloodUsages.supported(element); }
        public String getHelpId(PsiElement element) { return null; }
        public String getType(PsiElement element) { return element instanceof Declaration d ? d.getFirstChild().getText() : "identifier"; }
        public String getDescriptiveName(PsiElement element) { return getNodeText(element, true); }
        public String getNodeText(PsiElement element, boolean full) {
            if (!(element instanceof Declaration d)) return element.getText();
            String name = full ? d.getQualifiedName() : d.getName();
            if (d.getFirstChild().textMatches("test")) return name + "()";
            if (!d.getFirstChild().textMatches("fn")) return name;
            var t = new BloodTokens(d.getContainingFile().getViewProvider().getContents());
            int open = new Declarations(t).afterGenerics(t.at(d.getTextRange().getEndOffset()));
            return t.text(open).equals("(") && t.pair(open) > open ? name + t.span(open, t.pair(open)) : name;
        }
    }

    public static class Index extends ScalarIndexExtension<String> {
        static final ID<String, Void> ID_KEY = ID.create("blood.declarations");
        public ID<String, Void> getName() { return ID_KEY; }
        public int getVersion() { return 1; }
        public boolean dependsOnFileContent() { return true; }
        public KeyDescriptor<String> getKeyDescriptor() { return EnumeratorStringDescriptor.INSTANCE; }
        public FileBasedIndex.InputFilter getInputFilter() { return file -> file.getFileType() == Blood.INSTANCE; }
        public DataIndexer<String, Void, FileContent> getIndexer() {
            return input -> {
                var names = new HashMap<String, Void>();
                for (var header : headers(input.getContentAsText())) names.put(header.name(), null);
                return names;
            };
        }
    }

    public static final class Contributor implements ChooseByNameContributor {
        public String[] getNames(Project project, boolean libraries) {
            return FileBasedIndex.getInstance().getAllKeys(Index.ID_KEY, project).toArray(String[]::new);
        }
        public NavigationItem[] getItemsByName(String name, String pattern, Project project, boolean libraries) {
            var result = new ArrayList<NavigationItem>();
            var scope = libraries ? GlobalSearchScope.allScope(project) : GlobalSearchScope.projectScope(project);
            for (var file : FileBasedIndex.getInstance().getContainingFiles(Index.ID_KEY, name, scope)) {
                var psi = PsiManager.getInstance(project).findFile(file);
                if (psi == null) continue;
                for (var child : psi.getChildren())
                    if (child instanceof Declaration d && name.equals(d.getName())) result.add(d);
            }
            return result.toArray(NavigationItem[]::new);
        }
    }
}
