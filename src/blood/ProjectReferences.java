package blood;

import com.intellij.openapi.progress.ProgressManager;
import org.eclipse.lsp4j.SymbolKind;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import static blood.RenamePlan.Edit;

/** Candidate spellings come from tokens, symbol identity from the Blood compiler. */
final class ProjectReferences {
    record Point(Path file, int at) {}
    record Resolution(Point declaration, Map<Path, List<Edit>> edits) {}

    private record Symbol(Point declaration, Point binding, SymbolKind kind, String qualified) {
        String name() { return Declarations.simple(qualified); }
        String owner() { return Declarations.parent(qualified); }
        boolean type() { return kind == SymbolKind.Struct || kind == SymbolKind.Enum || kind == SymbolKind.Class; }
    }

    private final Path root;
    private final String name;
    private final ProjectSymbols server;
    private final ProjectOperations operations;
    // This resolver owns one immutable workspace version. Never reuse these tables after an edit.
    private final Map<Path, CheckedTypes> types = new HashMap<>();
    private final Map<Path, String> sources = new TreeMap<>();
    private final Map<Path, List<Symbol>> declarations = new HashMap<>();

    ProjectReferences(Path root, String name, ProjectSymbols server) throws IOException {
        this.root = root;
        this.name = name;
        this.server = server;
        operations = new ProjectOperations(name);
        for (Path file : WorkspaceMembers.files(root)) {
            ProgressManager.checkCanceled();
            sources.put(file, Files.readString(file));
        }
    }

    Resolution resolve(Point selected, String replacement) throws IOException {
        if (!sources.containsKey(selected.file()))
            throw new IOException("The file is not in a declared workspace member.");
        var selectedWord = words(selected.file()).stream().filter(word -> word.at() == selected.at())
            .findFirst().orElseThrow(() -> new IOException("Choose a Blood identifier in code."));
        Symbol target = target(selected.file(), selectedWord);
        var edits = new TreeMap<Path, List<Edit>>();
        for (var entry : sources.entrySet()) {
            ProgressManager.checkCanceled();
            Path file = entry.getKey();
            String source = entry.getValue();
            if (!source.contains(name)) continue;
            var changes = new ArrayList<Edit>();
            if (file.getFileName().toString().equals("package.blood")) {
                entryPoint(source, target, replacement, changes);
            } else if (!file.getFileName().toString().equals("workspace.blood")) {
                for (var word : words(file)) {
                    if (!matches(target, file, word)) continue;
                    String change = replacement;
                    // A shorthand is both a label and a value. Preserve the other
                    // symbol even if the proposed name is another defaulted field.
                    if (word.shorthand()) {
                        change = target.kind() == SymbolKind.Field
                            ? replacement + ": " + name : name + ": " + replacement;
                    }
                    changes.add(new Edit(word.at(), word.at() + name.length(), change));
                }
            }
            if (!changes.isEmpty()) edits.put(file, List.copyOf(changes));
        }
        if (edits.getOrDefault(selected.file(), List.of()).stream().noneMatch(edit -> edit.start() == selected.at()))
            throw new IOException("Blood cannot establish a unique reference here.");
        return new Resolution(target.declaration(), edits);
    }

    // This is a compiler-owned reference, unlike arbitrary strings in source files.
    private static void entryPoint(String source, Symbol target, String replacement, List<Edit> changes) {
        if (target.kind() != SymbolKind.Function) return;
        var tokens = new BloodTokens(source);
        for (int i = 2; i < tokens.size(); i++) {
            if (tokens.text(i - 2).equals("entry") && tokens.text(i - 1).equals(":")
                    && tokens.text(i).equals("\"" + target.qualified() + "\"")) {
                int end = tokens.end(i) - 1;
                changes.add(new Edit(end - target.name().length(), end, replacement));
            }
        }
    }

    private Symbol target(Path file, Word word) throws IOException {
        for (var symbol : symbols(file)) {
            if (symbol.declaration().at() == word.at()) return symbol;
            if (symbol.binding().at() == word.at() && word.qualifies(symbol))
                return findType(symbol.owner());
        }
        // Selecting a shorthand still renames its local binding. Selecting an
        // explicit label, including one in .{ ... }, renames the field.
        if (word.aggregate() != null && !word.shorthand()) {
            var owner = aggregate(file, word.aggregate());
            if (owner != null) return member(findType(owner));
        }
        var binding = definition(file, word.at());
        if (binding != null) {
            Symbol symbol = declared(binding);
            if (symbol != null) {
                if (word.qualifies(symbol)) return findType(symbol.owner());
                if (symbol.name().equals(name)) return symbol;
                var signature = operations.signature(binding);
                if (signature != null)
                    return new Symbol(signature, binding, SymbolKind.Method, symbol.qualified() + "." + name);
                if (symbol.type()) return member(symbol);
                throw new IOException("Select the symbol name rather than its namespace.");
            }
        }
        if (word.dot() >= 0) {
            String owner = receiver(file, word);
            if (owner != null) return member(findType(owner));
        }
        throw new ProjectRename.Local();
    }

    private Symbol member(Symbol type) throws IOException {
        for (var symbol : symbols(type.declaration().file())) {
            if (symbol.owner().equals(type.qualified()) && symbol.name().equals(name)
                && (symbol.kind() == SymbolKind.Field || symbol.kind() == SymbolKind.EnumMember)) return symbol;
        }
        throw new IOException("Select a declared Blood field or variant.");
    }

    private Symbol findType(String qualified) throws IOException {
        String simple = Declarations.simple(qualified);
        for (var entry : sources.entrySet()) {
            if (!entry.getValue().contains(simple)) continue;
            var tokens = new BloodTokens(entry.getValue());
            boolean possible = false;
            for (int i = 1; i < tokens.size(); i++) {
                if (tokens.text(i).equals(simple) && Set.of("struct", "enum").contains(tokens.text(i - 1))) {
                    possible = true;
                    break;
                }
            }
            if (!possible) continue;
            for (var item : symbols(entry.getKey())) {
                if (item.type() && item.qualified().equals(qualified)) return item;
            }
        }
        throw new IOException("Type " + qualified + " is not declared in this workspace.");
    }

    private boolean matches(Symbol target, Path file, Word word) throws IOException {
        if (target.declaration().equals(new Point(file, word.at()))) return true;
        if (target.kind() == SymbolKind.Field && word.aggregate() != null)
            return target.owner().equals(aggregate(file, word.aggregate()));
        var binding = definition(file, word.at());
        if (target.kind() == SymbolKind.Field) {
            if (word.dot() < 0 || binding != null) return false;
            return target.owner().equals(receiver(file, word));
        }
        if (target.binding().equals(binding)) {
            // LSP returns the callee for the namespace segment too (e.g. app.app()).
            return !name.equals(word.next());
        }
        if (target.type() && word.next() != null) {
            // Both the owner in "fn Type.method" and the qualifier in "Type.method()"
            // resolve to the method's selection range, not to the owner declaration.
            var symbol = declared(binding == null ? new Point(file, word.at()) : binding);
            return symbol != null && word.qualifies(symbol) && target.qualified().equals(symbol.owner());
        }
        return false;
    }

    private CheckedTypes checked(Path file) {
        return types.computeIfAbsent(file, path -> CheckedTypes.read(path, sources.get(path)));
    }

    private String receiver(Path file, Word word) throws IOException {
        String type = checked(file).receiver(sources.get(file), word.dot());
        if (type == null) type = CompilerTypes.receiver(file, word.dot(), word.at() + name.length());
        return type == null ? null : Declarations.raw(type);
    }

    private String aggregate(Path file, Aggregate literal) throws IOException {
        if (literal.end() < 0) {
            var point = definition(file, literal.start());
            var owner = point == null ? null : declared(point);
            return owner != null && owner.type() ? owner.qualified() : null;
        }
        String type = CompilerTypes.expression(file, checked(file), literal.start(), literal.end());
        if (type == null) throw new IOException("Blood cannot infer a constructor containing " + name + ".");
        return Declarations.raw(type);
    }

    private Point definition(Path file, int at) throws IOException {
        symbols(file); // Blood only resolves references in open documents.
        var owner = operations.owner(file, at, (path, offset) -> {
            var result = definition(path, offset);
            if (result != null) symbols(result.file());
            return result;
        });
        if (owner != null) return owner;
        var location = server.definition(file, sources.get(file), at);
        if (location == null) return null;
        var uri = URI.create(location.getUri());
        if (!"file".equals(uri.getScheme())) return null;
        Path path = Path.of(uri).normalize();
        if (!path.startsWith(root) || !sources.containsKey(path)) return null;
        return new Point(path, ProjectSymbols.offset(sources.get(path), location.getRange().getStart()));
    }

    private Symbol declared(Point point) throws IOException {
        for (var item : symbols(point.file())) {
            if (item.declaration().equals(point) || item.binding().equals(point)) return item;
        }
        return null;
    }

    private List<Symbol> symbols(Path file) throws IOException {
        if (declarations.containsKey(file)) return declarations.get(file);
        String source = sources.get(file);
        server.open(file, source);
        var items = new ArrayList<Symbol>();
        var tokens = new BloodTokens(source);
        var reader = new Declarations(tokens);
        for (var raw : server.declarations(file)) {
            if (raw.getDetail() != null && raw.getDetail().startsWith("test ")) continue;
            operations.index(file, source, tokens, raw);
            var selection = raw.getSelectionRange();
            int start = ProjectSymbols.offset(source, selection.getStart());
            // Blood uses the entire impl body as its synthetic selection range.
            if (raw.getKind() == SymbolKind.Module && tokens.text(tokens.at(start)).equals("impl")) continue;
            int end = ProjectSymbols.offset(source, selection.getEnd());
            String path = source.substring(start, end);
            int last = start + path.lastIndexOf('.') + 1;
            var item = new Symbol(new Point(file, last), new Point(file, start), raw.getKind(),
                Declarations.qualify(reader.namespaceAt(start), path));
            items.add(item);
            if (item.type()) {
                int open = reader.afterGenerics(tokens.at(end));
                if (tokens.text(open).equals("{")) members(tokens, open, item, items);
            }
        }
        declarations.put(file, items);
        return items;
    }

    private static void members(BloodTokens t, int open, Symbol owner, List<Symbol> result) {
        for (int i = open + 1; i < t.pair(open); i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            boolean variant = owner.kind() == SymbolKind.Enum;
            if (variant ? t.kind(i) != Scan.TYPE : !t.text(i + 1).equals(":")) continue;
            var point = new Point(owner.declaration().file(), t.start(i));
            result.add(new Symbol(point, owner.binding(), variant ? SymbolKind.EnumMember : SymbolKind.Field,
                Declarations.qualify(owner.qualified(), t.text(i))));
        }
    }

    // For an explicit constructor we need only the type's position. For .{ ... }
    // we need the complete expression to preserve the surrounding expected type.
    private record Aggregate(int start, int end) {}

    private static Aggregate aggregate(BloodTokens t, int open, int base) {
        int type = open - 1;
        if (t.text(type).equals(".")) return new Aggregate(base + t.start(type), base + t.end(t.pair(open)));
        if (t.text(type).equals(">")) {
            int depth = 1;
            while (--type >= 0) {
                if (t.text(type).equals(">") && !t.text(type - 1).equals("-")) depth++;
                if (t.text(type).equals("<") && --depth == 0) break;
            }
            type--;
        }
        if (t.kind(type) != Scan.TYPE) return null;
        int first = type;
        while (first >= 2 && t.text(first - 1).equals(".")) first -= 2;
        // A function returning T { value } has a body, not a shorthand constructor.
        if (Set.of(">", "struct", "enum", "if", "match", "while").contains(t.text(first - 1))) return null;
        return new Aggregate(base + t.start(type), -1);
    }

    private record Word(int at, int dot, String next, Aggregate aggregate, boolean shorthand) {
        boolean qualifies(Symbol symbol) {
            return next != null && symbol.kind() == SymbolKind.Function && next.equals(symbol.name());
        }
    }

    private List<Word> words(Path file) throws IOException {
        var result = new ArrayList<Word>();
        collect(sources.get(file), 0, 0, result);
        return result;
    }

    private void collect(String text, int base, int depth, List<Word> result) throws IOException {
        if (depth > 32) throw new IOException("String interpolation is too deeply nested.");
        var t = new BloodTokens(text);
        var blocks = new ArrayDeque<Integer>();
        for (int i = 0; i < t.size(); i++) {
            int start = base + t.start(i);
            if (t.pair(i) > i) blocks.push(i);
            if (!blocks.isEmpty() && i == t.pair(blocks.peek())) blocks.pop();
            if (t.kind(i) == Scan.STRING) {
                for (var exp : Interpolation.expressions(text, t.start(i), t.end(i))) {
                    collect(text.substring(exp.start(), exp.end()), base + exp.start(), depth + 1, result);
                }
            } else if (t.text(i).equals("r#" + name)) {
                throw new IOException("Escaped identifiers with this name require manual review.");
            } else if (t.text(i).equals(name)) {
                String next = t.text(i + 1).equals(".") ? t.text(i + 2) : null;
                int dot = t.text(i - 1).equals(".") && !t.text(i - 2).equals(".") ? base + t.start(i - 1) : -1;
                Aggregate aggregate = null;
                boolean shorthand = false;
                if (!blocks.isEmpty() && t.text(blocks.peek()).equals("{") && blocks.peek() > 0) {
                    int open = blocks.peek();
                    boolean begins = i == open + 1 || t.text(i - 1).equals(",")
                        || text.substring(t.end(i - 1), t.start(i)).contains("\n");
                    boolean ends = t.text(i + 1).equals("}") || t.text(i + 1).equals(",")
                        || text.substring(t.end(i), t.start(i + 1)).contains("\n");
                    if (begins && !t.text(i - 1).equals(":") && (ends || t.text(i + 1).equals(":"))) {
                        aggregate = aggregate(t, open, base);
                        shorthand = aggregate != null && !t.text(i + 1).equals(":");
                    }
                }
                result.add(new Word(start, dot, next, aggregate, shorthand));
            }
        }
    }
}
