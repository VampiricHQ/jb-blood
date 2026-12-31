package blood;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import static blood.RenamePlan.Edit;

/** Parameter names identify slots. A new slot needs a literal at each call, not a default in the definition. */
final class ParameterChange {
    private record Parameter(String name, String type, String value) {}
    private final List<String> oldNames;
    private final List<Parameter> proposed;

    ParameterChange(String current, String replacement) throws IOException {
        var original = parse(current, null);
        oldNames = names(original);
        proposed = parse(replacement, oldNames);
        if (original.equals(proposed)) throw new IOException("The parameter list is unchanged.");
    }

    private static List<String> names(List<Parameter> parameters) {
        return parameters.stream().map(Parameter::name).toList();
    }

    boolean changedOrder() { return !oldNames.equals(names(proposed)); }

    void checkBody(String body) throws IOException {
        // A removed parameter can silently rebind to a same-named constant.
        // Adding a parameter can capture a global reference in the opposite direction.
        var changed = new HashSet<>(oldNames);
        for (var parameter : proposed) if (!changed.add(parameter.name())) changed.remove(parameter.name());
        for (var name : changed) {
            if (Pattern.compile("(?<![\\w.])" + Pattern.quote(name) + "(?!\\w)").matcher(body).find())
                throw new IOException("The function body mentions “" + name + "”. Review it before adding or removing this parameter.");
        }
    }

    String parameters() {
        var result = new StringJoiner(", ");
        for (var parameter : proposed) result.add(parameter.name() + ": " + parameter.type());
        return result.toString();
    }

    private static List<Parameter> parse(String text, List<String> previous) throws IOException {
        var tokens = new BloodTokens(text);
        var reader = new Declarations(tokens);
        var result = new ArrayList<Parameter>();
        var names = new HashSet<String>();
        if (text.contains("//")) throw new IOException("Comments in the parameter list require manual review.");
        for (int i = 0; i < tokens.size();) {
            String name = tokens.text(i);
            if (!RenamePlan.valid(name) || !names.add(name) || !tokens.text(i + 1).equals(":")) throw invalid();
            int first = i + 2;
            i = reader.afterGenerics(reader.pathEnd(first));
            if (Set.of("[", "(").contains(tokens.text(first))) i = tokens.pair(first) + 1;
            if (i <= first) throw invalid();
            String type = tokens.span(first, i - 1);
            String value = null;
            if (previous != null && !previous.contains(name)) {
                if (!tokens.text(i).equals("=")) throw new IOException("Supply a literal for new parameter “" + name + "”.");
                int start = ++i;
                i = literal(tokens, i);
                if (i == start) throw new IOException("Use a number, boolean or non-interpolated string as the new argument.");
                value = tokens.span(start, i - 1);
            }
            result.add(new Parameter(name, type, value));
            if (i < tokens.size() && !tokens.text(i++).equals(",")) throw invalid();
        }
        return result;
    }

    private static IOException invalid() {
        return new IOException("Use unique, ordinary parameters such as “count: u64, enabled: bool”.");
    }

    private static int literal(BloodTokens tokens, int i) {
        if (tokens.text(i).equals("-") && tokens.kind(i + 1) == Scan.NUMBER) return i + 2;
        if (tokens.kind(i) == Scan.NUMBER || Set.of("true", "false").contains(tokens.text(i))) return i + 1;
        if (tokens.kind(i) == Scan.STRING) {
            String s = tokens.text(i);
            if (Interpolation.expressions(s, 0, s.length()).isEmpty()) return i + 1;
        }
        return i;
    }

    Edit call(String text, BloodTokens tokens, Edit use) throws IOException {
        int base = 0, index = tokens.at(use.start());
        if (tokens.kind(index) == Scan.STRING) {
            // ProjectReferences has already resolved this exact offset inside an interpolation.
            base = use.start();
            tokens = new BloodTokens(text.substring(base, tokens.end(index)));
            index = 0;
        }
        int open = index + 1, close = tokens.pair(open);
        if (!tokens.text(open).equals("(") || close < 0)
            throw new IOException("Only direct calls with positional arguments can be updated.");
        int start = base + tokens.end(open), end = base + tokens.start(close);
        if (text.substring(start, end).contains("//")) throw new IOException("A call contains comments. Review it manually.");
        var values = new ArrayList<String>();
        // Reordering or dropping a call, interpolation or arithmetic expression can
        // change observable effects, including traps. Only plain values are safe.
        for (int i = open + 1; i < close;) {
            int first = i;
            i = tokens.kind(i) == Scan.NAME ? i + 1 : literal(tokens, i);
            if (i == first || i < close && !tokens.text(i).equals(","))
                throw new IOException("Bind complex call arguments to local variables before changing the signature.");
            values.add(tokens.span(first, i - 1));
            i++;
        }
        if (values.size() != oldNames.size()) throw new IOException("A call does not match the original parameter list.");
        var args = new StringJoiner(", ");
        for (var parameter : proposed) {
            int old = oldNames.indexOf(parameter.name());
            args.add(old >= 0 ? values.get(old) : parameter.value());
        }
        return new Edit(start, end, args.toString());
    }
}
