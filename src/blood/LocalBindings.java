package blood;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The compiler points references at the first binder in an or-pattern.
 * Blood does not give definition locations for the binder tokens themselves. */
final class LocalBindings {
    private final BloodTokens t;
    private final Declarations reader;

    LocalBindings(BloodTokens tokens) {
        t = tokens;
        reader = new Declarations(t);
    }

    /** Binder tokens and signature references omitted by the LSP, in source order. */
    List<Integer> declarations(int selected) {
        if (t.kind(selected) != Scan.NAME) return List.of();
        for (int i = selected - 1; i >= 0; i--) {
            switch (t.text(i)) {
                case "fn" -> {
                    int params = reader.afterGenerics(reader.pathEnd(i + 1));
                    var sites = functionParameter(params, selected);
                    if (!sites.isEmpty()) return sites;
                }
                case "loop" -> {
                    if (parameter(i + 1, selected)) return List.of(selected);
                }
                case "{" -> {
                    if (closure(i + 1, selected)) return List.of(selected);
                }
            }
            if (!Set.of("let", "for", "is", "{", ",").contains(t.text(i))) continue;
            int end = patternEnd(i + 1);
            if (end == i + 1) continue;
            while (t.text(end).equals("|") && !t.text(end + 1).equals("|")) {
                int next = patternEnd(end + 1);
                if (next == end + 1) break;
                end = next;
            }
            if (selected >= end) continue;
            boolean pattern = switch (t.text(i)) {
                case "let" -> t.text(end).equals("=") || t.text(end).equals(":");
                case "for" -> t.text(end).equals("in");
                // Distinguish "if x is .Blank { body }" from "if x is .Row { field } { body }".
                case "is" -> !t.text(end - 1).equals("}") || conditionContinues(t, end);
                default -> arrow(end) || t.text(end).equals("if");
            };
            if (!pattern) continue;
            var binders = new ArrayList<Integer>();
            for (int j = i + 1; j < end; j++) {
                if (t.text(j).equals(t.text(selected)) && !t.text(j - 1).equals(".")
                        && !t.text(j + 1).equals(".") && (j + 1 == end || !t.text(j + 1).equals(":"))) binders.add(j);
            }
            if (binders.contains(selected)) return binders;
        }
        return List.of();
    }

    static boolean conditionContinues(BloodTokens t, int end) {
        return Set.of("{", "&", "|").contains(t.text(end));
    }

    private int patternEnd(int start) {
        if (t.text(start).equals("(") && t.pair(start) > start) return t.pair(start) + 1;
        int path = t.text(start).equals(".") ? start + 1 : start;
        if (!reader.name(path)) return start;
        int end = reader.pathEnd(path);
        if (t.kind(end - 1) == Scan.TYPE) {
            end = reader.afterGenerics(end);
            if ((t.text(end).equals("(") || t.text(end).equals("{")) && t.pair(end) > end)
                return t.pair(end) + 1;
        }
        return end;
    }

    private boolean arrow(int i) {
        return t.text(i).equals("=") && t.text(i + 1).equals(">");
    }

    private boolean parameter(int open, int selected) {
        if (!t.text(open).equals("(") || open >= selected || t.pair(open) <= selected) return false;
        int before = selected - 1;
        if (t.text(before).equals("mut") || t.text(before).equals("move")) before--;
        if (before != open && !t.text(before).equals(",")) return false;
        for (int j = open + 1; j < selected; j++) if (t.pair(j) > selected) return false;
        return t.text(selected + 1).equals(":");
    }

    // The "from { f }" clause names a callback parameter, but Blood returns no
    // definition for that occurrence. Limit this lookup to the function header.
    private List<Integer> functionParameter(int open, int selected) {
        if (!t.text(open).equals("(") || open >= selected || selected >= t.pair(open)) return List.of();
        var sites = new ArrayList<Integer>();
        for (int i = open + 1; i < t.pair(open); i++) {
            if (t.text(i).equals(t.text(selected)) && parameter(open, i)) sites.add(i);
            if (t.text(i).equals("{") && t.text(i - 1).equals("from") && !sites.isEmpty()) {
                for (int j = i + 1; j < t.pair(i); j++) {
                    if (t.text(j).equals(t.text(selected)) && !t.text(j - 1).equals(".")
                            && !t.text(j + 1).equals(".")) sites.add(j);
                }
            }
            if (t.pair(i) > i) i = t.pair(i);
        }
        return sites.contains(selected) ? sites : List.of();
    }

    private boolean closure(int first, int selected) {
        if (t.text(first).equals("(") && t.text(t.pair(first) + 1).equals("-")
                && t.text(t.pair(first) + 2).equals(">")) return parameter(first, selected);
        boolean found = false;
        for (int i = first; i < t.size(); i += 2) {
            if (t.text(i).equals("mut") || t.text(i).equals("move")) i++;
            if (t.kind(i) != Scan.NAME) break;
            if (i == selected) found = true;
            if (arrow(i + 1)) return found;
            if (!t.text(i + 1).equals(",")) break;
        }
        return false;
    }
}
