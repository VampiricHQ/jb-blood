package blood;

import com.intellij.codeInsight.AutoPopupController;
import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate;
import com.intellij.openapi.editor.Editor;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import java.util.*;
import static blood.Declarations.*;

public final class SemanticCompletion extends CompletionContributor implements DumbAware {
    public static final class Dot extends TypedHandlerDelegate {
        @Override
        public Result checkAutoPopup(char typed, Project project, Editor editor, PsiFile file) {
            if (typed != '.' || file.getLanguage() != Blood.LANGUAGE) return Result.CONTINUE;
            AutoPopupController.getInstance(project).scheduleAutoPopup(editor, committed -> {
                int dot = editor.getCaretModel().getOffset() - 1;
                if (dot <= 0 || editor.getDocument().getCharsSequence().charAt(dot - 1) == '.') return false;
                var token = committed.findElementAt(dot);
                return token != null && token.getNode().getElementType() == Scan.OP && token.textMatches(".");
            });
            return Result.STOP;
        }
    }

    @Override
    public void fillCompletionVariants(CompletionParameters params, CompletionResultSet result) {
        var kind = params.getPosition().getNode().getElementType();
        if (kind == Scan.COMMENT || kind == Scan.STRING) return;
        var file = params.getOriginalFile();
        var source = file.getViewProvider().getContents();
        // Editing the prefix invalidates a pending compiler request. Re-run even if
        // some locally inferred candidates still match the new prefix.
        if (memberDot(source, params.getOffset()) >= 0) result.restartCompletionOnAnyPrefixChange();
        var answer = CompilerInsight.completion(params);
        for (var item : complete(file.getProject(), file.getVirtualFile(), source, params.getOffset(),
                answer == null ? null : answer.receiver(), answer == null ? CheckedTypes.EMPTY : answer.checked())) {
            String type = item.type().isEmpty() || item.path().equals(item.type()) ? item.kind() : item.type();
            result.addElement(LookupElementBuilder.create(item.name())
                .withTailText(item.signature(), true).withTypeText(type, true));
        }
    }

    static int memberDot(CharSequence source, int offset) {
        if (offset > source.length()) return -1;
        while (offset > 0 && (Character.isLetterOrDigit(source.charAt(offset - 1)) || source.charAt(offset - 1) == '_')) offset--;
        if (offset >= 2 && source.charAt(offset - 2) == 'r' && source.charAt(offset - 1) == '#') offset -= 2;
        if (offset < 2 || source.charAt(offset - 1) != '.' || source.charAt(offset - 2) == '.') return -1;
        return offset - 1;
    }

    static List<Symbol> complete(Project project, VirtualFile file, CharSequence source, int offset) {
        return complete(project, file, source, offset, null);
    }

    static List<Symbol> complete(Project project, VirtualFile file, CharSequence source, int offset, String compilerReceiverType) {
        return complete(project, file, source, offset, compilerReceiverType, CheckedTypes.EMPTY);
    }

    static List<Symbol> complete(Project project, VirtualFile file, CharSequence source, int offset,
            String compilerReceiverType, CheckedTypes checked) {
        return candidates(project, file, new BloodTokens(source), offset, compilerReceiverType, checked).symbols();
    }

    record Candidates(List<Symbol> symbols, boolean instance) {}

    static Candidates candidates(Project project, VirtualFile file, BloodTokens t, int offset,
                                 String compilerReceiverType, CheckedTypes checked) {
        var declarations = new Declarations(t);
        String namespace = declarations.namespaceAt(offset);
        var symbols = declarations.read();
        symbols.addAll(project.getService(CompletionIndex.class).project(project, file, namespace));
        int cut = t.at(offset);
        if (offset > 0 && (declarations.name(t.at(offset - 1)) || t.kind(t.at(offset - 1)) == Scan.NUMBER))
            cut = t.at(offset - 1);
        var query = new Query(t, declarations, namespace, symbols, Toolchains.selected(project, file));
        if (compilerReceiverType != null && !compilerReceiverType.isBlank() && t.text(cut - 1).equals(".")) {
            // An exact answer takes priority even if the declaration index knows no members.
            return new Candidates(query.compilerMembers(unborrow(compilerReceiverType), cut), true);
        }
        query.checked = checked;
        query.locals(cut);
        return query.suggestions(cut);
    }

    private static final Set<String> PRELUDE = Set.of("Vec", "Map", "Set", "Option", "Result", "Box",
        "Eq", "Ord", "Show", "Hash", "Default", "Copy", "Clone", "Discard");
    private record Value(String type, boolean instance) {}
    private static final class Query {
        private final BloodTokens t;
        private CheckedTypes checked;
        private final Declarations declarations;
        private final String namespace;
        private final String version;
        private final Map<String, List<Symbol>> owners = new HashMap<>();
        private final Map<String, List<Symbol>> implementations = new HashMap<>();
        private final Map<String, List<String>> bounds = new HashMap<>();
        private final Set<String> checking = new HashSet<>();
        private final Map<String, Symbol> locals = new LinkedHashMap<>();
        private final Set<String> libraries = new HashSet<>(Set.of("std"));

        Query(BloodTokens t, Declarations declarations, String namespace, List<Symbol> symbols, String version) {
            this.t = t;
            this.declarations = declarations;
            this.namespace = namespace;
            this.version = version;
            for (var item : symbols) {
                if (item.kind().equals("impl")) {
                    String target = qualifyType(item.receiver(), item.owner());
                    implementations.computeIfAbsent(owner(target), key -> new ArrayList<>()).add(item);
                    continue;
                }
                if (item.kind().equals("namespace") && item.owner().isEmpty()) libraries.add(item.name());
                owners.computeIfAbsent(item.owner(), key -> new ArrayList<>()).add(item);
            }
        }

        private List<Symbol> owned(String owner) {
            if (owners.containsKey(owner)) return owners.get(owner);
            int dot = owner.indexOf('.');
            if (!libraries.contains(dot < 0 ? owner : owner.substring(0, dot))) return List.of();
            return CompletionIndex.library(owner, version);
        }

        private String qualifyType(String type, String context) {
            type = unborrow(type);
            String base = raw(type);
            if (base.isEmpty() || !Character.isUpperCase(base.charAt(0)) || base.contains(".") || bounds.containsKey(base))
                return type;
            if (PRELUDE.contains(base)) return "std." + type;
            return qualify(context, type);
        }

        private String owner(String type) {
            String base = raw(type);
            if (type.startsWith("[")) return "std.slice";
            if (base.equals("str")) return "std.text";
            if (Scan.TYPES.contains(base)) return "std." + base;
            return base;
        }

        private void bind(int i, String kind, String type) {
            if (!declarations.name(i) || t.text(i).equals("_")) return;
            String inferred = checked.local(t.start(i), t.text(i));
            locals.put(t.text(i), new Symbol("", t.text(i), kind,
                inferred == null ? qualifyType(type, namespace) : inferred, "", "", false));
        }

        private int body(int start, int cut) {
            for (int j = start; j < cut; j++) {
                if (t.text(j).equals("{") && !Set.of("needs", "fails", "from", "ensures").contains(t.text(j - 1))) return j;
                if (t.pair(j) > j) j = t.pair(j);
            }
            return -1;
        }

        void locals(int cut) {
            for (int i = 0; i < cut; i++) {
                // Skip finished blocks, including nested shadowing and earlier function bodies.
                if (t.pair(i) > i && t.pair(i) < cut) { i = t.pair(i); continue; }
                if (t.text(i).equals("fn")) {
                    int open = declarations.afterGenerics(declarations.pathEnd(i + 1));
                    if (!t.text(open).equals("(") || t.pair(open) < open) continue;
                    int brace = body(t.pair(open) + 1, cut);
                    if (brace < 0 || t.pair(brace) > 0 && t.pair(brace) < cut) continue;
                    for (int j = open + 1; j < t.pair(open); j++) {
                        if (t.pair(j) > j) j = t.pair(j);
                        else if (t.text(j + 1).equals(":")) bind(j, "parameter", declarations.typeAt(j + 2));
                    }
                } else if (t.text(i).equals("let") && i + 1 < cut) {
                    if (t.text(i + 2).equals(":")) bind(i + 1, "local", declarations.typeAt(i + 3));
                    else if (t.text(i + 2).equals("=")) {
                        Value value = expression(i + 3, cut);
                        bind(i + 1, "local", value.instance() ? value.type() : "");
                    }
                } else if (t.text(i).equals("for") && t.text(i + 2).equals("in")) {
                    int brace = body(i + 3, cut);
                    if (brace >= 0 && (t.pair(brace) < 0 || t.pair(brace) >= cut)) {
                        bind(i + 1, "loop variable", element(expression(i + 3, brace).type()));
                    }
                }
            }
        }

        private String element(String type) {
            if (type.startsWith("[") && type.endsWith("]")) return type.substring(1, type.length() - 1).split(";")[0];
            return arguments(type);
        }

        private Symbol find(String owner, String name) {
            for (var symbol : owned(owner)) if (symbol.name().equals(name)) return symbol;
            return null;
        }

        private Value resolve(Symbol symbol, String receiver) {
            if (symbol == null) return new Value("", false);
            if (symbol.kind().equals("type")) return new Value(symbol.path(), false);
            if (!receiver.isEmpty() && !symbol.receiver().isEmpty()) {
                var specialized = match(symbol, receiver);
                if (specialized != null) symbol = specialized;
            }
            String type = symbol.type();
            String context = symbol.owner();
            if (!receiver.isEmpty() && arguments(receiver).equals(type))
                return new Value(qualifyType(type, namespace), true);
            if (!context.isEmpty() && Character.isUpperCase(simple(context).charAt(0))) context = parent(context);
            boolean instance = switch (symbol.kind()) {
                case "fn", "const", "field", "variant", "parameter", "local", "loop variable" -> true;
                default -> false;
            };
            return new Value(qualifyType(type, context), instance);
        }

        private Value expression(int start, int limit) {
            int i = start;
            if (t.text(i).equals("move") || t.text(i).equals("mut")) i++;
            String name = t.text(i);
            Value value;
            if (t.kind(i) == Scan.STRING) value = new Value("str", true);
            else if (locals.containsKey(name)) value = resolve(locals.get(name), "");
            else if (libraries.contains(name) || name.equals(namespace)) value = new Value(name, false);
            else if (PRELUDE.contains(name)) value = new Value("std." + name, false);
            else value = resolve(find(namespace, name), "");
            i++;
            while (i < limit && !value.type().isEmpty()) {
                String op = t.text(i);
                if (op.equals(".") && declarations.name(i + 1) && i + 1 < limit) {
                    String member = t.text(i + 1);
                    if (!(member.equals("clone") && value.instance())) {
                        value = resolve(find(owner(value.type()), member), value.type());
                    }
                    i += 2;
                } else if (op.equals("?") && !t.text(i + 1).equals("?")) i++;
                else if (op.equals("<") && declarations.afterGenerics(i) > i) {
                    int end = declarations.afterGenerics(i);
                    if (arguments(value.type()).equals("T") && i + 2 < end) {
                        value = new Value(raw(value.type()) + t.span(i, end - 1), value.instance());
                    }
                    i = end;
                } else if (t.pair(i) > i && t.pair(i) < limit) {
                    if (op.equals("[")) value = new Value(qualifyType(element(value.type()), namespace), true);
                    else if (op.equals("{") && !value.instance()) value = new Value(value.type(), true);
                    else if (!op.equals("(")) break;
                    i = t.pair(i) + 1;
                } else break;
            }
            return value;
        }

        private int receiverStart(int dot) {
            int i = dot - 1;
            while (i >= 0) {
                while (t.text(i).equals("?")) i--;
                while (t.pair(i) >= 0 && t.pair(i) < i) i = t.pair(i) - 1;
                if (!t.text(i - 1).equals(".")) return i;
                i -= 2;
            }
            return i;
        }

        private List<Symbol> compilerMembers(String type, int cut) {
            // The checker keeps generic parameters abstract. The nearest enclosing
            // fn, trait or impl supplies the bounds on T (including in Vec<T>).
            boolean foundFunction = false;
            for (int i = cut - 1; i >= 0; i--) {
                if (t.pair(i) >= 0 && t.pair(i) < i) { i = t.pair(i); continue; }
                String kind = t.text(i);
                if (!kind.equals("fn") && !kind.equals("impl") && !kind.equals("trait")) continue;
                if (kind.equals("fn") && foundFunction) continue;
                int start = kind.equals("impl") ? i + 1 : declarations.pathEnd(i + 1);
                int open = declarations.afterGenerics(start);
                int brace = body(open, cut);
                if (brace < 0 || t.pair(brace) >= 0 && t.pair(brace) < cut) break;
                var parameters = new ArrayList<String>();
                if (open - start > 2) {
                    for (String declaration : splitTypes(t.span(start + 1, open - 2))) {
                        String[] param = declaration.split(":", 2);
                        var traits = new ArrayList<String>();
                        if (param.length == 2) {
                            for (String bound : param[1].split("\\+")) traits.add(qualifyType(bound, namespace));
                        }
                        parameters.add(param[0].strip());
                        bounds.putIfAbsent(param[0].strip(), traits);
                    }
                }
                if (kind.equals("trait")) {
                    // Inside a default method Blood prints Self as the next free
                    // type slot, T0 for trait A and T1 for trait A<Value>.
                    if (type.equals("T" + parameters.size()) && !bounds.containsKey(type)) type = "Self";
                    String args = parameters.isEmpty() ? "" : "<" + String.join(", ", parameters) + ">";
                    bounds.put("Self", List.of(qualifyType(t.text(i + 1) + args, namespace)));
                }
                if (!kind.equals("fn")) break;
                foundFunction = true;
            }
            return instanceMembers(qualifyType(type, namespace));
        }

        private List<Symbol> impls(String type) {
            var result = new ArrayList<>(implementations.getOrDefault(owner(type), List.of()));
            if (type.startsWith("std.") || type.startsWith("[") || type.startsWith("(") ||
                    Scan.TYPES.contains(type) || libraries.contains(type.split("\\.", 2)[0]))
                result.addAll(CompletionIndex.implementations(type, version));
            return result;
        }

        private Symbol match(Symbol candidate, String type) {
            String context = candidate.kind().equals("impl") ? candidate.owner() : parent(candidate.owner());
            return candidate.forReceiver(type, (arg, bound) -> satisfies(arg, qualifyType(bound, context)));
        }

        private boolean satisfies(String type, String trait) {
            if (trait.startsWith("?")) return true;
            if (bounds.containsKey(type)) return bounds.get(type).contains(trait)
                || trait.equals("std.Clone") && bounds.get(type).contains("std.Copy");
            // Ownership and marker traits are supplied by the compiler. There is
            // no source-level impl to enumerate for them in the signature catalog.
            if (Set.of("std.Clone", "std.Copy", "std.Discard", "std.Storable", "std.Portable", "std.Shareable").contains(trait))
                return true;
            String head = raw(trait);
            if (find(parent(head), simple(head)) == null) return true;
            String target = qualifyType(type, namespace);
            String key = target + ":" + trait;
            if (checking.size() >= 16 || !checking.add(key)) return false;
            try {
                for (var impl : impls(target)) {
                    if (!raw(qualifyType(impl.type(), impl.owner())).equals(head)) continue;
                    var matched = match(impl, target);
                    if (matched != null && qualifyType(matched.type(), matched.owner()).equals(trait)) return true;
                }
                return false;
            } finally {
                checking.remove(key);
            }
        }

        private void traitMembers(Map<String, Symbol> items, String type, String trait) {
            String head = raw(trait);
            var bindings = new HashMap<String, String>();
            bindings.put("Self", type);
            if (head.equals("std.Clone") || head.equals("std.Copy")) {
                for (String op : List.of("clone", "to_owned"))
                    items.putIfAbsent(op, new Symbol(head, op, "fn", type, "()", type, false));
            }
            if (trait.contains("<")) {
                var declaration = find(parent(head), simple(head));
                var args = splitTypes(arguments(trait));
                if (declaration == null || declaration.parameters().size() != args.size()) return;
                for (int i = 0; i < args.size(); i++) bindings.put(declaration.parameters().get(i), args.get(i));
            }
            for (var op : owned(head)) {
                if (!op.receiver().equals("Self")) continue;
                var specialized = op.specialize(bindings, this::satisfies);
                if (specialized != null) items.putIfAbsent(op.name(), specialized);
            }
        }

        private List<Symbol> instanceMembers(String type) {
            var items = new LinkedHashMap<String, Symbol>();
            if (type.startsWith("(") && type.endsWith(")")) {
                for (String field : splitTypes(type.substring(1, type.length() - 1))) {
                    String index = Integer.toString(items.size());
                    items.put(index, new Symbol(type, index, "field", field, "", "", false));
                }
            } else {
                String owner = owner(type);
                addMembers(items, type, owner);
                if (owner.equals("std.slice") && sliceElement(type).equals("u8")) addMembers(items, type, "std.bytes");
                // A refinement inherits the base type's companion operations,
                // but traits are implemented for the nominal type separately.
                var definition = find(parent(owner), simple(owner));
                if (definition != null && definition.kind().equals("type")) {
                    var base = qualifyType(definition.type(), definition.owner());
                    addMembers(items, base, owner(base));
                }
            }
            for (var trait : bounds.getOrDefault(type, List.of())) traitMembers(items, type, trait);
            for (var impl : impls(type)) {
                var matched = match(impl, type);
                if (matched != null) traitMembers(items, type, qualifyType(matched.type(), matched.owner()));
            }
            return List.copyOf(items.values());
        }

        private void addMembers(Map<String, Symbol> items, String type, String owner) {
            for (var item : owned(owner)) {
                var member = match(item, type);
                if (member != null) items.putIfAbsent(member.name(), member);
            }
        }

        Candidates suggestions(int cut) {
            var items = new LinkedHashMap<String, Symbol>();
            if (t.text(cut - 1).equals(".")) {
                int dot = cut - 1;
                Value target = expression(receiverStart(dot), dot);
                if (target.type().isEmpty()) return new Candidates(List.of(), false);
                if (target.instance()) return new Candidates(instanceMembers(target.type()), true);
                for (var item : owned(owner(target.type()))) {
                    if (!item.kind().equals("field")) items.putIfAbsent(item.name(), item);
                }
            } else {
                items.putAll(locals);
                for (var item : owned(namespace)) items.putIfAbsent(item.name(), item);
                for (var lib : libraries) items.putIfAbsent(lib, CompletionIndex.namespace(lib));
                for (var name : PRELUDE) items.putIfAbsent(name, new Symbol("std", name, "type", "", "", "", false));
                for (var name : Scan.WORDS) items.putIfAbsent(name, new Symbol("", name, "keyword", "", "", "", false));
                for (var name : Scan.TYPES) items.putIfAbsent(name, new Symbol("", name, "type", "", "", "", false));
            }
            return new Candidates(List.copyOf(items.values()), false);
        }
    }
}
