package blood;

import com.intellij.ide.hierarchy.*;
import com.intellij.ide.util.treeView.NodeDescriptor;
import com.intellij.openapi.actionSystem.*;
import com.intellij.psi.*;
import com.intellij.util.indexing.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import javax.swing.JTree;
import java.util.*;

public final class Calls implements HierarchyProvider {
    public PsiElement getTarget(DataContext context) {
        var d = PsiTreeUtil.getParentOfType(CommonDataKeys.PSI_ELEMENT.getData(context), Symbols.Declaration.class, false);
        return d != null && (d.getFirstChild().textMatches("fn") || d.getFirstChild().textMatches("test")) ? d : null;
    }
    public HierarchyBrowser createHierarchyBrowser(PsiElement element) { return new Browser(element); }
    public void browserActivated(HierarchyBrowser browser) {
        ((Browser)browser).changeView(CallHierarchyBrowserBase.getCallerType());
    }
    private static final class Browser extends CallHierarchyBrowserBase {
        Browser(PsiElement element) { super(element.getProject(), element); }
        protected void createTrees(Map<? super String, ? super JTree> trees) {
            trees.put(getCallerType(), createTree(false));
            trees.put(getCalleeType(), createTree(false));
        }
        protected PsiElement getElementFromDescriptor(HierarchyNodeDescriptor node) { return node.getPsiElement(); }
        protected boolean isApplicableElement(PsiElement element) { return element instanceof Symbols.Declaration; }
        protected Comparator<NodeDescriptor<?>> getComparator() { return Comparator.comparing(Object::toString); }
        protected HierarchyTreeStructure createHierarchyTreeStructure(String view, PsiElement element) {
            return new HierarchyTreeStructure(element.getProject(), new Node(null, element)) {
                protected Object[] buildChildren(HierarchyNodeDescriptor node) {
                    if (!(node.getPsiElement() instanceof Symbols.Declaration d)) return new Object[0];
                    return related(d, view.equals(getCallerType())).stream().map(child -> new Node(node, child)).toArray();
                }
            };
        }
    }
    private static final class Node extends HierarchyNodeDescriptor {
        Node(HierarchyNodeDescriptor parent, PsiElement element) { super(element.getProject(), parent, element, parent == null); }
        public boolean update() {
            if (!(getPsiElement() instanceof Symbols.Declaration d)) return invalidElement();
            if (d.getQualifiedName().equals(myName)) return false;
            myHighlightedText = new com.intellij.openapi.roots.ui.util.CompositeAppearance();
            myHighlightedText.getEnding().addText(d.getQualifiedName());
            myName = d.getQualifiedName();
            return true;
        }
    }

    // The hierarchy API runs under read access. Index direct calls without invoking
    // a compiler here. blood_callers handles receiver dispatch and interpolation.
    private record Edge(int callerStart, String callee) {}

    private static List<Edge> edges(CharSequence source) {
        var t = new BloodTokens(source);
        var reader = new Declarations(t);
        var edges = new ArrayList<Edge>();
        String namespace = "";
        for (int i = 0; i < t.size(); i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            if (t.text(i).equals("namespace") && reader.name(i + 1))
                namespace = t.span(i + 1, reader.pathEnd(i + 1) - 1);
            if (!t.text(i).equals("fn") && !t.text(i).equals("test")) continue;
            int body = i + 2;
            while (body < t.size() && !t.text(body).equals("{") && !t.text(body).equals("fn")
                    && !t.text(body).equals("test") && !t.text(body).equals(";")) {
                if (t.pair(body) > body) body = t.pair(body);
                body++;
            }
            while (t.pair(body) > body && Set.of("needs", "fails").contains(t.text(body - 1))) {
                body = t.pair(body) + 1;
                if (t.text(body).equals("fails") || t.text(body).equals("needs")) body++;
            }
            if (!t.text(body).equals("{") || t.pair(body) < 0) continue;
            for (int j = body + 1; j < t.pair(body); j++) {
                if (t.kind(j) != Scan.NAME || t.text(j - 1).equals(".")) continue;
                int end = reader.pathEnd(j);
                if (!t.text(reader.afterGenerics(end)).equals("(")) continue;
                String path = t.span(j, end - 1);
                edges.add(new Edge(t.start(i), end == j + 1 ? Declarations.qualify(namespace, path) : path));
            }
            i = t.pair(body);
        }
        return edges;
    }

    public static final class Index extends Symbols.Index {
        static final ID<String, Void> CALLS = ID.create("blood.calls");
        public ID<String, Void> getName() { return CALLS; }
        public DataIndexer<String, Void, FileContent> getIndexer() {
            return input -> {
                var names = new HashMap<String, Void>();
                for (var edge : edges(input.getContentAsText())) names.put(edge.callee(), null);
                return names;
            };
        }
    }

    private static Set<Symbols.Declaration> related(Symbols.Declaration d, boolean incoming) {
        var project = d.getProject();
        var root = Server.root(project, d.getContainingFile().getVirtualFile());
        var scope = GlobalSearchScope.projectScope(project);
        var result = new LinkedHashSet<Symbols.Declaration>();
        if (incoming) {
            String name = d.getQualifiedName();
            for (var file : FileBasedIndex.getInstance().getContainingFiles(Index.CALLS, name, scope)) {
                if (!Objects.equals(root, Server.root(project, file))) continue;
                var psi = PsiManager.getInstance(project).findFile(file);
                if (psi == null) continue;
                for (var edge : edges(psi.getViewProvider().getContents())) {
                    if (!edge.callee().equals(name)) continue;
                    var leaf = psi.findElementAt(edge.callerStart());
                    if (leaf != null && leaf.getParent() instanceof Symbols.Declaration caller) result.add(caller);
                }
            }
        } else {
            var contributor = new Symbols.Contributor();
            for (var edge : edges(d.getContainingFile().getViewProvider().getContents())) {
                if (edge.callerStart() != d.getTextRange().getStartOffset()) continue;
                String name = edge.callee();
                for (var item : contributor.getItemsByName(Declarations.simple(name), name, project, false)) {
                    if (item instanceof Symbols.Declaration target && target.getQualifiedName().equals(name)
                        && Objects.equals(root, Server.root(project, target.getContainingFile().getVirtualFile())))
                        result.add(target);
                }
            }
        }
        return result;
    }
}
