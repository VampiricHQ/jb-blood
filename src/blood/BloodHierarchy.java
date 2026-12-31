package blood;

import com.intellij.ide.hierarchy.*;
import com.intellij.ide.util.treeView.NodeDescriptor;
import com.intellij.openapi.actionSystem.*;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.util.indexing.*;

import javax.swing.JTree;
import java.util.*;

/** Blood's trait hierarchy is a relation between named types and their implementations. */
public final class BloodHierarchy implements HierarchyProvider {
    private static final Set<String> TYPES = Set.of("struct", "enum", "type", "trait");

    private static boolean type(PsiElement element) {
        return element instanceof Symbols.Declaration d && TYPES.contains(d.getFirstChild().getText());
    }

    public PsiElement getTarget(DataContext context) {
        var d = PsiTreeUtil.getParentOfType(CommonDataKeys.PSI_ELEMENT.getData(context), Symbols.Declaration.class, false);
        if (type(d)) return d;
        var editor = CommonDataKeys.EDITOR.getData(context);
        var file = CommonDataKeys.PSI_FILE.getData(context);
        if (editor == null || file == null || file.getLanguage() != Blood.LANGUAGE) return null;
        var leaf = file.findElementAt(editor.getCaretModel().getOffset());
        return leaf != null && type(leaf.getParent()) ? leaf.getParent() : null;
    }

    public HierarchyBrowser createHierarchyBrowser(PsiElement element) { return new Browser(element); }
    public void browserActivated(HierarchyBrowser browser) {
        var types = (Browser)browser;
        types.changeView(types.isInterface() ? Browser.getSubtypesHierarchyType() : Browser.getSupertypesHierarchyType());
    }

    private static final class Browser extends TypeHierarchyBrowserBase {
        Browser(PsiElement element) { super(element.getProject(), element); }

        protected void createTrees(Map<? super String, ? super JTree> trees) {
            createTreeAndSetupCommonActions(trees, getTypeHierarchyType());
            createTreeAndSetupCommonActions(trees, getSupertypesHierarchyType());
            createTreeAndSetupCommonActions(trees, getSubtypesHierarchyType());
        }
        protected boolean isInterface(PsiElement element) { return element.getFirstChild().textMatches("trait"); }
        protected javax.swing.JPanel createLegendPanel() { return null; }
        protected boolean canBeDeleted(PsiElement element) { return false; }
        protected String getQualifiedName(PsiElement element) { return ((Symbols.Declaration)element).getQualifiedName(); }
        protected PsiElement getElementFromDescriptor(HierarchyNodeDescriptor node) { return node.getPsiElement(); }
        protected boolean isApplicableElement(PsiElement element) { return type(element); }
        protected Comparator<NodeDescriptor<?>> getComparator() { return Comparator.comparing(Object::toString); }

        protected HierarchyTreeStructure createHierarchyTreeStructure(String view, PsiElement element) {
            boolean subtypes = view.equals(getSubtypesHierarchyType())
                || view.equals(getTypeHierarchyType()) && isInterface(element);
            return new HierarchyTreeStructure(element.getProject(), new Calls.Node(null, element)) {
                protected Object[] buildChildren(HierarchyNodeDescriptor node) {
                    if (!(node.getPsiElement() instanceof Symbols.Declaration d) || isInterface(d) != subtypes)
                        return new Object[0];
                    return related(d).stream().map(child -> new Calls.Node(node, child)).toArray();
                }
            };
        }
    }

    record Edge(String trait, String target) {}

    private static String qualify(String namespace, String type) {
        String raw = Declarations.raw(type);
        return raw.contains(".") ? raw : Declarations.qualify(namespace, raw);
    }

    static Set<Edge> edges(CharSequence source) {
        var edges = new LinkedHashSet<Edge>();
        for (var symbol : new Declarations(new BloodTokens(source)).read()) {
            if (symbol.kind().equals("impl"))
                edges.add(new Edge(qualify(symbol.owner(), symbol.type()), qualify(symbol.owner(), symbol.receiver())));
        }
        return edges;
    }

    public static final class Index extends Symbols.Index {
        static final ID<String, Void> IMPL = ID.create("blood.implementations");
        public ID<String, Void> getName() { return IMPL; }
        public DataIndexer<String, Void, FileContent> getIndexer() {
            return input -> {
                var keys = new HashMap<String, Void>();
                for (var edge : edges(input.getContentAsText())) {
                    keys.put(edge.trait(), null);
                    keys.put(edge.target(), null);
                }
                return keys;
            };
        }
    }

    static Set<Symbols.Declaration> related(Symbols.Declaration d) {
        var project = d.getProject();
        var root = Server.root(project, d.getContainingFile().getVirtualFile());
        var scope = GlobalSearchScope.projectScope(project);
        boolean trait = d.getFirstChild().textMatches("trait");
        String name = d.getQualifiedName();
        var names = new LinkedHashSet<String>();
        for (var file : FileBasedIndex.getInstance().getContainingFiles(Index.IMPL, name, scope)) {
            if (!Objects.equals(root, Server.root(project, file))) continue;
            var psi = PsiManager.getInstance(project).findFile(file);
            if (psi == null) continue;
            for (var edge : edges(psi.getViewProvider().getContents())) {
                if (trait && edge.trait().equals(name)) names.add(edge.target());
                if (!trait && edge.target().equals(name)) names.add(edge.trait());
            }
        }
        var result = new LinkedHashSet<Symbols.Declaration>();
        var contributor = new Symbols.Contributor();
        for (var other : names) {
            for (var item : contributor.getItemsByName(Declarations.simple(other), other, project, false)) {
                if (item instanceof Symbols.Declaration target && type(target)
                        && trait != target.getFirstChild().textMatches("trait")
                        && target.getQualifiedName().equals(other)
                        && Objects.equals(root, Server.root(project, target.getContainingFile().getVirtualFile())))
                    result.add(target);
            }
        }
        return result;
    }
}
