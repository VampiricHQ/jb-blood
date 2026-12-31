package blood;

import org.eclipse.lsp4j.SymbolKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static blood.RenamePlan.Edit;

/** Resolve captures against the original document, then validate the proposed edit in a mirror. */
record ExtractPlan(RenameChange change, String original, String revised) {
    static ExtractPlan create(BloodWorkspace.Input input, int start, int end, String name, boolean function)
            throws IOException {
        if (!RenamePlan.valid(name)) throw new IOException("Choose an unescaped Blood identifier.");
        var before = BloodWorkspace.read(input, true);
        var path = before.relative(input.file());
        String source = before.files().get(path);
        if (start < 0 || end > source.length()) throw invalid();
        while (start < end && Character.isWhitespace(source.charAt(start))) start++;
        while (start < end && Character.isWhitespace(source.charAt(end - 1))) end--;
        if (start >= end) throw invalid();
        var expression = new Expression(source, new BloodTokens(source), start, end);
        try (var copy = BloodWorkspace.mirror(input, before)) {
            var edits = expression.extract(copy, name, function);
            var updated = new StringBuilder(source);
            for (var edit : edits.reversed()) updated.replace(edit.start(), edit.end(), edit.text());
            input.checkCurrent();
            Files.writeString(copy.file(), updated);
            ProjectRename.check(copy.root());
            if (function) verifyHelper(copy, start, name);
            return new ExtractPlan(new RenameChange(before, Map.of(path, edits), true), source, updated.toString());
        } catch (ProjectRename.Local e) {
            throw new IOException("Cannot resolve the extracted function. Choose a different name.");
        }
    }

    private static void verifyHelper(BloodWorkspace.Mirror copy, int start, String name) throws IOException {
        // Private functions are visible by bare name in sibling files. Introducing
        // a helper must not redirect an existing caller away from a prelude symbol.
        var call = new ProjectReferences.Point(copy.file(), start);
        var refs = ProjectSymbols.query(copy.root(), System.nanoTime() + TimeUnit.SECONDS.toNanos(60),
            server -> new ProjectReferences(copy.root(), name, server).resolve(call, name));
        if (!refs.declaration().file().equals(copy.file()) || refs.edits().size() != 1
                || refs.edits().getOrDefault(copy.file(), List.of()).size() != 2)
            throw new IOException("The new function name changes how other references resolve.");
    }

    private static IOException invalid() {
        return new IOException("Select one complete value expression inside a Blood function or test.");
    }

    private record Capture(int use, int definition) {}
    private record Scope(int open, int close, Map<String, Capture> captures) {}

    private record Expression(String source, BloodTokens t, int start, int end) {
        List<Edit> extract(BloodWorkspace.Mirror copy, String name, boolean function) throws IOException {
            int first = t.at(start), last = t.at(end - 1);
            if (first >= t.size() || last >= t.size() || t.start(first) != start || t.end(last) != end
                    || Set.of(".", "mut", "move").contains(t.text(first - 1))
                    || Set.of(".", "[").contains(t.text(last + 1)) || assignment(t, last + 1)) throw invalid();
            for (int i = first; i <= last; i++) {
                int pair = t.pair(i);
                if (pair != -1 && (pair < first || pair > last)) throw invalid();
            }
            var scope = ProjectSymbols.query(copy.root(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
                server -> resolve(server, copy.file(), name, function));
            var checked = CheckedTypes.read(copy.file(), source);
            String type = checked.expression(start, end);
            if (type == null) {
                // A successful standalone type probe would also accept part of a binary
                // expression and silently regroup it. Require syntactic boundaries first.
                if (!delimited(first, last)) throw invalid();
                type = CompilerTypes.expression(copy.file(), checked, start, end);
            }
            if (type == null || type.isBlank() || type.equals("!") || type.equals("()")) throw invalid();
            if (!function) return variable(scope, first, name, type);
            var parameters = new StringJoiner(", ");
            for (var entry : scope.captures().entrySet()) {
                int offset = entry.getValue().use();
                String captured = checked.expression(offset, offset + entry.getKey().length());
                if (captured == null) captured = CompilerTypes.at(copy.file(), entry.getValue().definition());
                if (captured == null || captured.isBlank())
                    throw new IOException("Cannot determine the type of " + entry.getKey() + ".");
                parameters.add(entry.getKey() + ": " + captured);
            }
            String call = name + "(" + String.join(", ", scope.captures().keySet()) + ")";
            String helper = "priv fn " + name + "(" + parameters + ") -> " + type + " {\n    "
                + source.substring(start, end) + "\n}";
            int insert = t.end(scope.close());
            int lineEnd = source.indexOf('\n', insert);
            if (lineEnd == -1) lineEnd = source.length();
            if (source.substring(insert, lineEnd).stripLeading().startsWith("//")) insert = lineEnd;
            return List.of(new Edit(start, end, call), new Edit(insert, insert, "\n\n" + helper));
        }

        private Scope resolve(ProjectSymbols server, Path file, String name, boolean function) throws IOException {
            server.open(file, source);
            for (var item : server.declarations(file)) {
                if (item.getKind() != SymbolKind.Function) continue;
                int left = ProjectSymbols.offset(source, item.getRange().getStart());
                int right = ProjectSymbols.offset(source, item.getRange().getEnd());
                if (left >= start || end >= right) continue;
                int close = t.at(right) - 1, open = t.pair(close);
                if (open < 0 || !t.text(close).equals("}") || t.end(open) > start || end > t.start(close)) throw invalid();
                var captures = new LinkedHashMap<String, Capture>();
                inspect(t, t.at(left), close, 0, 0, name, (at, identifier) -> {
                    if (!function || captures.containsKey(identifier)) return;
                    var definition = server.definition(file, source, at);
                    if (definition == null || !definition.getUri().equals(file.toUri().toString())) return;
                    int binding = ProjectSymbols.offset(source, definition.getRange().getStart());
                    if (binding >= start || binding < left) return;
                    if (t.text(t.at(binding) - 1).equals("fn")) return; // recursive call
                    captures.put(identifier, new Capture(at, binding));
                });
                return new Scope(open, close, captures);
            }
            throw invalid();
        }

        @FunctionalInterface private interface Reference { void use(int at, String name) throws IOException; }

        // Interpolated identifiers are captures too. Literal text, labels and method
        // names must never become parameters, even if a local has the same spelling.
        private void inspect(BloodTokens tokens, int first, int last, int base, int depth, String name, Reference reference)
                throws IOException {
            if (depth > 32) throw new IOException("String interpolation is too deeply nested.");
            for (int i = first; i <= last; i++) {
                int at = base + tokens.start(i);
                if (tokens.kind(i) == Scan.STRING) {
                    for (var part : Interpolation.expressions(source, at, base + tokens.end(i))) {
                        var inner = new BloodTokens(source.substring(part.start(), part.end()));
                        inspect(inner, 0, inner.size() - 1, part.start(), depth + 1, name, reference);
                    }
                    continue;
                }
                String word = tokens.text(i);
                boolean selected = start <= at && at < end;
                if (selected && (Set.of("return", "break", "continue", "fail", "let", "mut", "move",
                        "defer", "errdefer", ";").contains(word) || assignment(tokens, i))) throw invalid();
                if (tokens.kind(i) != Scan.NAME || tokens.text(i - 1).equals(".")) continue;
                if (word.equals(name) || word.equals("r#" + name))
                    throw new IOException("The name “" + name + "” is already used in this function.");
                if (selected && !tokens.text(i + 1).equals(":")) reference.use(at, word);
            }
        }

        private static boolean assignment(BloodTokens tokens, int i) {
            if (Set.of("+", "-", "*", "/", "%", "&", "|", "^").contains(tokens.text(i))
                    && tokens.text(i + 1).equals("=")) return true;
            return tokens.text(i).equals("=") && !Set.of("=", "!", "<", ">").contains(tokens.text(i - 1))
                && !Set.of("=", ">").contains(tokens.text(i + 1));
        }

        private boolean startsStatement(int i) {
            if (Set.of("{", ";").contains(t.text(i - 1))) return true;
            if (i < 1 || !source.substring(t.end(i - 1), t.start(i)).contains("\n")) return false;
            return t.kind(i - 1) == Scan.NAME || t.kind(i - 1) == Scan.NUMBER || t.kind(i - 1) == Scan.STRING
                || Set.of(")", "}", "]", "true", "false").contains(t.text(i - 1));
        }

        private boolean delimited(int first, int last) {
            if (first == last && (t.kind(first) == Scan.NAME || t.kind(first) == Scan.NUMBER
                    || t.kind(first) == Scan.STRING || Set.of("true", "false").contains(t.text(first)))) return true;
            if (t.kind(first) == Scan.NAME || t.kind(first) == Scan.TYPE) {
                int open = new Declarations(t).pathEnd(first);
                if (t.text(open).equals("(") && t.pair(open) == last) return true;
            }
            if (t.pair(first - 1) == last + 1 && t.text(first - 1).equals("(")) return true;
            if (!Set.of(";", "}").contains(t.text(last + 1)) && !startsStatement(last + 1)) return false;
            return startsStatement(first) || t.text(first - 1).equals("return") || initializer(first) >= 0;
        }

        private int initializer(int first) {
            if (!t.text(first - 1).equals("=")) return -1;
            if (t.text(first - 3).equals("let")) return first - 3;
            if (t.text(first - 3).equals(":") && t.text(first - 5).equals("let")) return first - 5;
            return -1;
        }

        private List<Edit> variable(Scope scope, int first, String name, String type) {
            String binding = "let " + name + ": " + type + " = " + source.substring(start, end);
            int statement = initializer(first);
            if (statement < 0) statement = t.text(first - 1).equals("return") ? first - 1 : first;
            // Hoist only at the start of a statement directly inside the body. In
            // arguments, branches and short-circuit operands, bind at the original
            // evaluation site to preserve evaluation order and conditional execution.
            boolean direct = startsStatement(statement);
            for (int i = scope.open() + 1; i < first && direct; i++) {
                if (t.pair(i) >= first) direct = false;
            }
            if (!direct) return List.of(new Edit(start, end, "({ " + binding + "; " + name + " })"));
            int insert = t.start(statement);
            String indent = source.substring(source.lastIndexOf('\n', insert) + 1, insert);
            String separator = indent.isBlank() ? "\n" + indent : "; ";
            return List.of(new Edit(insert, insert, binding + separator), new Edit(start, end, name));
        }
    }
}
