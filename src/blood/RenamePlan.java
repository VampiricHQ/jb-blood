package blood;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class RenamePlan {
    record Edit(int start, int end, String text) {}
    private record Name(int offset, boolean shorthand) {}

    private static final Pattern VALID = Pattern.compile("[a-z_][A-Za-z0-9_]{0,127}");

    static boolean valid(String name) {
        return VALID.matcher(name).matches() && !name.equals("_")
            && !Scan.WORDS.contains(name) && !Scan.TYPES.contains(name);
    }

    static List<Edit> collect(RenameSession server, String source, int at, String replacement) throws IOException {
        var fn = server.function(at);
        var text = fn.substring(source);
        var tokens = new BloodTokens(text);
        int first = fn.getStartOffset();
        int location = server.definition(at);
        if (location < 0) location = at;
        int index = tokens.at(location - first);
        if (index == tokens.size() || tokens.start(index) + first != location)
            throw new IOException("Select a binding in this function.");
        var declarations = new LocalBindings(tokens).declarations(index).stream()
            .map(i -> first + tokens.start(i)).toList();
        if (declarations.isEmpty()) throw new IOException("Select a local binding, pattern or parameter.");
        int declaration = declarations.getFirst();
        String name = tokens.text(index);
        if (!valid(name) || replacement != null && !valid(replacement))
            throw new IOException("Choose an unescaped local identifier.");
        var candidates = new ArrayList<Name>();
        names(text, tokens, first, name, replacement, candidates, 0);
        var edits = new ArrayList<Edit>();
        for (var candidate : candidates) {
            int offset = candidate.offset();
            if (declarations.contains(offset) || declarations.contains(server.definition(offset))) {
                // A shorthand field must retain the original field name.
                String change = name;
                if (replacement != null) change = candidate.shorthand() ? name + ": " + replacement : replacement;
                edits.add(new Edit(offset, offset + name.length(), change));
            }
        }
        if (edits.isEmpty() || edits.getFirst().start() != declaration
                || !edits.stream().map(Edit::start).toList().containsAll(declarations)
                || edits.stream().noneMatch(edit -> edit.start() == at))
            throw new IOException("The selected reference is ambiguous.");

        if (replacement == null) return edits; // A reference query needs no proposed edits or preview.
        StringBuilder revised = new StringBuilder(source);
        for (var edit : edits.reversed()) revised.replace(edit.start(), edit.end(), edit.text());
        server.preview(revised.toString());
        // A destructuring shorthand expands from "x" to "x: new", so even the
        // first declaration's offset may have moved in the compiler overlay.
        int renamed = declaration + edits.getFirst().text().length() - replacement.length();
        server.function(renamed);
        int shift = 0;
        for (var edit : edits) {
            shift += edit.text().length() - (edit.end() - edit.start());
            int reference = edit.end() + shift - replacement.length();
            if (!declarations.contains(edit.start()) && server.definition(reference) != renamed)
                throw new IOException("The new name changes how references resolve.");
        }
        return edits;
    }

    private static void names(String source, BloodTokens t, int base, String old, String replacement,
                              List<Name> result, int depth) throws IOException {
        if (depth > 32) throw new IOException("String interpolation is too deeply nested.");
        for (int i = 0; i < t.size(); i++) {
            if (t.kind(i) == Scan.STRING) {
                for (var expr : Interpolation.expressions(source, t.start(i), t.end(i))) {
                    String nested = source.substring(expr.start(), expr.end());
                    names(nested, new BloodTokens(nested), base + expr.start(), old, replacement, result, depth + 1);
                }
            } else if (t.kind(i) == Scan.NAME) {
                String token = t.text(i);
                if (token.equals("r#" + old) || replacement != null && token.equals("r#" + replacement))
                    throw new IOException("Escaped identifiers with these names require a manual rename.");
                if (token.equals(replacement) && !member(t, i))
                    throw new IOException("The name “" + replacement + "” is already used in this function.");
                if (token.equals(old) && !member(t, i))
                    result.add(new Name(base + t.start(i), shorthand(source, t, i, depth == 0)));
            }
        }
    }

    private static boolean member(BloodTokens t, int i) {
        return t.text(i - 1).equals(".") && !t.text(i - 2).equals(".");
    }

    // Blood accepts commas or newlines between fields. Even when both old and new
    // fields have defaults, a rename must never silently populate the wrong field.
    private static boolean shorthand(String source, BloodTokens t, int i, boolean function) {
        if (i == 0 || i + 1 == t.size() || t.text(i - 1).equals(":")) return false;
        if (!t.text(i - 1).equals("{") && !t.text(i - 1).equals(",")
                && !source.substring(t.end(i - 1), t.start(i)).contains("\n")) return false;
        if (!t.text(i + 1).equals("}") && !t.text(i + 1).equals(",")
                && !source.substring(t.end(i), t.start(i + 1)).contains("\n")) return false;
        for (int j = i - 1; j >= 0; j--) {
            if (t.pair(j) <= i) continue;
            if (!t.text(j).equals("{") || (function && t.pair(j) == t.size() - 1)) return false;
            if (t.text(j - 2).equals("if")) return false;
            if (t.text(j - 3).equals("is") && !LocalBindings.conditionContinues(t, t.pair(j) + 1)) return false;
            return t.kind(j - 1) == Scan.TYPE || t.text(j - 1).equals(".")
                || t.text(j - 1).equals(">") && !t.text(j - 2).equals("=");
        }
        return false;
    }
}
