package blood;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small error-tolerant declaration reader for source files and the toolchain's .sig format. */
final class Declarations {
    private static final Set<String> DEFINITIONS = Set.of("fn", "struct", "enum", "type", "const", "service", "trait", "layer");

    private static final Pattern IDENTIFIER = Pattern.compile("(?<![\\w.])[A-Za-z_][A-Za-z0-9_]*");

    record Symbol(String owner, String name, String kind, String type, String signature,
                  String receiver, boolean restricted, List<String> parameters) {
        Symbol(String owner, String name, String kind, String type, String signature,
               String receiver, boolean restricted) {
            this(owner, name, kind, type, signature, receiver, restricted, List.of());
        }

        String path() { return qualify(owner, name); }

        // Match the actual receiver against the declared first parameter. For example,
        // Map<str, Account> has get_str but Map<u64, Account> does not.
        Symbol forReceiver(String actual, BiPredicate<String, String> satisfies) {
            if (receiver.isEmpty() || parameters.contains(receiver)) return null;
            var bindings = new HashMap<String, String>();
            if (!match(receiver, actual, bindings, 0)) return null;
            return specialize(bindings, satisfies);
        }

        Symbol specialize(Map<String, String> bindings, BiPredicate<String, String> satisfies) {
            if (bindings.isEmpty()) return this;
            String args = signature;
            // Receiver parameters are fixed. Keep independent method parameters
            // (e.g. U on Vec<T>.map<U>) and their remaining constraints.
            if (args.startsWith("<")) {
                var remaining = new ArrayList<String>();
                int end = args.indexOf(">(");
                if (end < 0) end = args.length() - 1;
                for (String entry : splitTypes(args.substring(1, end))) {
                    String[] pair = entry.split(":", 2);
                    String actual = bindings.get(pair[0].strip());
                    if (actual == null) remaining.add(entry);
                    else if (pair.length == 2) {
                        for (String bound : pair[1].split("\\+"))
                            if (!satisfies.test(actual, substitute(bound.strip(), bindings))) return null;
                    }
                }
                args = (remaining.isEmpty() ? "" : "<" + String.join(", ", remaining) + ">") + args.substring(end + 1);
            }
            return new Symbol(owner, name, kind, substitute(type, bindings), substitute(args, bindings),
                substitute(receiver, bindings), restricted, parameters);
        }

        private boolean match(String pattern, String actual, Map<String, String> bindings, int depth) {
            if (depth > 32) return false;
            pattern = unborrow(pattern);
            actual = unborrow(actual);
            if (parameters.contains(pattern)) {
                var previous = bindings.putIfAbsent(pattern, actual);
                return previous == null || previous.equals(actual);
            }
            if (pattern.startsWith("[") && actual.startsWith("[")) {
                return match(sliceElement(pattern), sliceElement(actual), bindings, depth + 1);
            }
            if (pattern.equals("()") || actual.equals("()")) return pattern.equals(actual);
            if (pattern.startsWith("(") && actual.startsWith("(") && pattern.endsWith(")") && actual.endsWith(")"))
                return matchArgs(pattern.substring(1, pattern.length() - 1),
                    actual.substring(1, actual.length() - 1), bindings, depth);
            String base = raw(pattern);
            String concrete = raw(actual);
            if (!base.equals(concrete) && !base.equals(simple(concrete)) && !simple(base).equals(concrete))
                return false;
            return matchArgs(arguments(pattern), arguments(actual), bindings, depth);
        }

        private boolean matchArgs(String pattern, String actual, Map<String, String> bindings, int depth) {
            if (pattern.isEmpty() || actual.isEmpty()) return true;
            var formal = splitTypes(pattern);
            var concrete = splitTypes(actual);
            if (formal.size() != concrete.size()) return false;
            for (int i = 0; i < formal.size(); i++) {
                if (!match(formal.get(i), concrete.get(i), bindings, depth + 1)) return false;
            }
            return true;
        }

        private static String substitute(String text, Map<String, String> bindings) {
            return IDENTIFIER.matcher(text).replaceAll(m -> Matcher.quoteReplacement(
                bindings.getOrDefault(m.group(), m.group())));
        }
    }

    static String unborrow(String type) {
        type = type.strip();
        if (type.startsWith("view ") || type.startsWith("move ") || type.startsWith("mut "))
            return type.substring(type.indexOf(' ') + 1).stripLeading();
        return type;
    }

    static String sliceElement(String type) {
        if (!type.startsWith("[") || !type.endsWith("]")) return "";
        return splitTypes(type.substring(1, type.length() - 1)).stream().findFirst().orElse("");
    }

    // Commas inside nested type arguments, tuples and array sizes do not split the outer type.
    static List<String> splitTypes(String text) {
        var result = new ArrayList<String>();
        int depth = 0, first = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ("<([".indexOf(c) >= 0) depth++;
            else if (">)]".indexOf(c) >= 0 && !(c == '>' && i > 0 && text.charAt(i - 1) == '-')) depth--;
            else if ((c == ',' || c == ';') && depth == 0) {
                result.add(text.substring(first, i).strip());
                first = i + 1;
            }
        }
        String last = text.substring(first).strip();
        if (!last.isEmpty()) result.add(last);
        return result;
    }

    static String qualify(String owner, String name) { return owner.isEmpty() ? name : owner + "." + name; }
    static String parent(String path) { return path.substring(0, Math.max(0, path.lastIndexOf('.'))); }
    static String simple(String path) { return path.substring(path.lastIndexOf('.') + 1); }
    static String raw(String type) {
        int i = type.indexOf('<');
        return i < 0 ? type : type.substring(0, i).stripTrailing();
    }

    static String arguments(String type) {
        int start = type.indexOf('<');
        return start >= 0 && type.endsWith(">") ? type.substring(start + 1, type.length() - 1) : "";
    }

    private final BloodTokens t;
    private final List<Symbol> symbols = new ArrayList<>();
    private String namespace = "";

    Declarations(BloodTokens tokens) { t = tokens; }

    boolean name(int i) { return t.kind(i) == Scan.NAME || t.kind(i) == Scan.TYPE || t.kind(i) == Scan.WORD; }

    int pathEnd(int i) {
        if (!name(i)) return i;
        while (t.text(i + 1).equals(".") && name(i + 2)) i += 2;
        return i + 1;
    }

    int afterGenerics(int i) {
        if (!t.text(i).equals("<")) return i;
        int depth = 1;
        for (int j = i + 1; j < t.size() && j < i + 256; j++) {
            if (t.text(j).equals("<")) depth++;
            if (t.text(j).equals(">") && !t.text(j - 1).equals("-") && --depth == 0) return j + 1;
        }
        return i;
    }

    String typeAt(int i) {
        if (t.text(i).equals("view")) i++;
        int end = afterGenerics(pathEnd(i));
        if ((t.text(i).equals("[") || t.text(i).equals("(")) && t.pair(i) > i) end = t.pair(i) + 1;
        return i < end ? t.span(i, end - 1).strip() : "";
    }

    private List<String> parameters(int start, int end) {
        if (end - start <= 2) return List.of();
        return splitTypes(t.span(start + 1, end - 2)).stream()
            .map(arg -> arg.split(":", 2)[0].strip()).toList();
    }

    String namespaceAt(int offset) {
        String value = "";
        for (int i = 0; i < t.size() && t.start(i) < offset; i++) {
            if (t.text(i).equals("namespace") && name(i + 1)) value = t.span(i + 1, pathEnd(i + 1) - 1);
            if (t.pair(i) > i) i = t.pair(i);
        }
        return value;
    }

    List<Symbol> read() {
        for (int i = 0; i < t.size(); i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            if (t.text(i).equals("impl")) {
                int next = afterGenerics(i + 1);
                int separator = afterGenerics(pathEnd(next));
                if (!t.text(separator).equals("for")) continue;
                String trait = typeAt(next);
                String target = typeAt(separator + 1);
                String signature = next == i + 1 ? "" : t.span(i + 1, next - 1);
                if (!trait.isEmpty() && !target.isEmpty())
                    symbols.add(new Symbol(namespace, "", "impl", trait, signature, target, false, parameters(i + 1, next)));
                continue;
            }
            if (t.kind(i) != Scan.WORD || !name(i + 1)) continue;
            String kind = t.text(i);
            if (kind.equals("namespace")) {
                namespace = t.span(i + 1, pathEnd(i + 1) - 1);
                // A package's source may export a different, dotted namespace.
                for (String scope = namespace; !scope.isEmpty(); scope = parent(scope)) {
                    symbols.add(new Symbol(parent(scope), simple(scope), "namespace", scope, "", "", false));
                }
            } else if (DEFINITIONS.contains(kind)) {
                int end = pathEnd(i + 1);
                String path = qualify(namespace, t.span(i + 1, end - 1));
                boolean restricted = t.text(i - 1).equals("priv");
                if (kind.equals("fn")) {
                    function(path, end, restricted);
                } else {
                    int body = afterGenerics(end);
                    var params = parameters(end, body);
                    String type = kind.equals("const") || kind.equals("type") && t.text(end).equals("=")
                        ? typeAt(end + 1) : path;
                    symbols.add(new Symbol(parent(path), simple(path), kind, type, "", "", restricted, params));
                    if (kind.equals("type") && !type.isEmpty() && !type.equals(path))
                        symbols.add(new Symbol(path, "check", "fn", "std.Option<" + path + ">", "(value: " + type + ")", "", restricted));
                    if (kind.equals("struct") || kind.equals("enum")) derives(i, path, restricted, params);
                    if (t.text(body).equals("default")) body = pathEnd(body + 1);
                    if (t.text(body).equals("{")) {
                        int close = t.pair(body) < 0 ? t.size() : t.pair(body);
                        members(path, kind, body + 1, close, restricted, params);
                        i = close;
                    }
                }
            }
        }
        return symbols;
    }

    private void derives(int index, String path, boolean restricted, List<String> params) {
        int i = index - 1;
        while (Set.of("priv", "pub", "linear").contains(t.text(i))) i--;
        while (t.text(i).equals(")") && t.pair(i) > 0 && t.kind(t.pair(i) - 1) == Scan.ANNOTATION) {
            int open = t.pair(i);
            if (t.text(open - 1).equals("@derive") && open + 1 < i) {
                String target = params.isEmpty() ? path : path + "<" + String.join(",", params) + ">";
                for (String trait : splitTypes(t.span(open + 1, i - 1)))
                    symbols.add(new Symbol(namespace, "", "impl", trait, "", target, restricted, params));
            }
            i = open - 2;
        }
    }

    private void function(String path, int end, boolean restricted) {
        int open = afterGenerics(end);
        if (!t.text(open).equals("(") || t.pair(open) < 0) return;
        int close = t.pair(open);
        String type = t.text(close + 1).equals("-") && t.text(close + 2).equals(">") ? typeAt(close + 3) : "()";
        int first = open + 1;
        if (t.text(first).equals("mut") || t.text(first).equals("move")) first++;
        String receiver = t.text(first + 1).equals(":") ? typeAt(first + 2) : "";
        String generics = open > end ? t.span(end, open - 1) : "";
        String signature = (generics + t.span(open, close)).replaceAll("\\s+", " ");
        symbols.add(new Symbol(parent(path), simple(path), "fn", type, signature, receiver,
            restricted, parameters(end, open)));
    }

    private void members(String owner, String kind, int start, int end, boolean restricted, List<String> params) {
        String receiver = params.isEmpty() ? owner : owner + "<" + String.join(",", params) + ">";
        for (int i = start; i < end; i++) {
            if (t.pair(i) > i) { i = t.pair(i); continue; }
            if (kind.equals("struct") && name(i) && t.text(i + 1).equals(":")) {
                symbols.add(new Symbol(owner, t.text(i), "field", typeAt(i + 2), "", receiver,
                    restricted || t.text(i - 1).equals("priv"), params));
            } else if (kind.equals("enum") && (t.kind(i) == Scan.TYPE || t.text(i).equals("None"))) {
                symbols.add(new Symbol(owner, t.text(i), "variant", owner, "", "", restricted));
            } else if (t.text(i).equals("fn") && name(i + 1)) {
                function(qualify(owner, t.text(i + 1)), i + 2, restricted);
            }
        }
    }
}
