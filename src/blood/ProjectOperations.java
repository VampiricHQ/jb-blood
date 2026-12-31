package blood;

import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.SymbolKind;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static blood.ProjectReferences.Point;

/**
 * Blood navigation resolves trait and service calls to the interface itself.
 * For a single requested operation name, connect its signature and each
 * implementation to that same interface using the impl/layer header's types.
 */
final class ProjectOperations {
    @FunctionalInterface
    interface Lookup { Point resolve(Path file, int offset) throws IOException; }

    private final String name;
    private final Map<Point, Point> signatures = new HashMap<>();
    private final Map<Point, Point> owners = new HashMap<>();
    private final Map<Point, List<Integer>> implementations = new HashMap<>();

    ProjectOperations(String name) { this.name = name; }

    void index(Path file, String source, BloodTokens t, DocumentSymbol item) throws IOException {
        if (item.getKind() != SymbolKind.Interface && item.getKind() != SymbolKind.Module) return;
        int start = ProjectSymbols.offset(source, item.getSelectionRange().getStart());
        // Blood 0.0.24 reports impl as Module and 0.0.28 as Interface.
        boolean contract = item.getKind() == SymbolKind.Interface && !t.text(t.at(start)).equals("impl");
        int close = t.at(ProjectSymbols.offset(source, item.getRange().getEnd()) - 1);
        if (!t.text(close).equals("}") || t.pair(close) < 0) return;
        int open = t.pair(close);
        for (int i = open + 1; i < close; i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            if (!t.text(i).equals("fn") || !t.text(i + 1).equals(name)) continue;
            var member = new Point(file, t.start(i + 1));
            if (contract) {
                var owner = new Point(file, start);
                signatures.put(owner, member);
                owners.put(member, owner);
            } else {
                var header = interfaces(t, t.at(start), open);
                if (!header.isEmpty()) implementations.put(member, header);
            }
        }
    }

    private static List<Integer> interfaces(BloodTokens t, int start, int open) {
        var reader = new Declarations(t);
        boolean impl = t.text(start).equals("impl");
        int i;
        if (impl) {
            // impl<T> Trait<...> for Type { ... }
            i = reader.afterGenerics(start + 1);
        } else {
            // layer Service.Handler(args): A, B needs { C } { ... }
            i = reader.afterGenerics(reader.pathEnd(start));
            if (t.text(i).equals("(") && t.pair(i) > i) i = t.pair(i) + 1;
            if (!t.text(i).equals(":")) return List.of();
            i++;
        }
        var sites = new ArrayList<Integer>();
        while (i < open && reader.name(i)) {
            int end = reader.pathEnd(i);
            sites.add(t.start(end - 1));
            i = reader.afterGenerics(end);
            if (impl || !t.text(i).equals(",")) break;
            i++;
        }
        return sites;
    }

    Point signature(Point owner) { return signatures.get(owner); }

    Point owner(Path file, int offset, Lookup lookup) throws IOException {
        var member = new Point(file, offset);
        var header = implementations.get(member);
        if (header == null) return owners.get(member);
        Point found = null;
        for (int site : header) {
            var contract = lookup.resolve(file, site);
            if (contract == null || !signatures.containsKey(contract)) continue;
            if (found != null && !found.equals(contract)) throw new IOException("Ambiguous implementation of " + name + ".");
            found = contract;
        }
        return found;
    }
}
