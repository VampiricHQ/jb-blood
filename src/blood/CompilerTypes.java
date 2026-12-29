package blood;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.util.io.NioFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Read the native checker's expression table first. If an incomplete edit prevents
 * the compiler from producing a checked graph, ask the stock compiler for the
 * same information with a uniquely identified diagnostic in the private copy.
 *
 * Paths must point into a private BloodWorkspace mirror. Offsets are UTF-16.
 */
final class CompilerTypes {
    private record Report(List<String> diagnostics) {}

    private final Path file;
    private final String text;
    private final BloodTokens tokens;
    private final Declarations declarations;
    private final String id = UUID.randomUUID().toString().replace("-", "");
    private final String method = "__jb_type_" + id;

    private CompilerTypes(Path file) throws IOException {
        this.file = file;
        text = Files.readString(file);
        tokens = new BloodTokens(text);
        declarations = new Declarations(tokens);
    }

    static String receiver(Path file, int dotOffset) throws IOException {
        return receiver(file, CheckedTypes.read(file, Files.readString(file)), dotOffset);
    }

    static String receiver(Path file, CheckedTypes checked, int dotOffset) throws IOException {
        var source = new CompilerTypes(file);
        if (dotOffset < 0 || dotOffset >= source.text.length() || source.text.charAt(dotOffset) != '.') return null;
        var actual = checked.receiver(source.text, dotOffset);
        return actual != null ? actual : source.receiverAt(dotOffset);
    }

    // A rename may already have resolved the member token inside an interpolation.
    static String receiver(Path file, int dotOffset, int nameEnd) throws IOException {
        var source = new CompilerTypes(file);
        if (dotOffset < 0 || nameEnd <= dotOffset || nameEnd > source.text.length()
            || source.text.charAt(dotOffset) != '.') return null;
        return source.member(dotOffset, nameEnd);
    }

    static String at(Path file, int caretOffset) throws IOException {
        var source = new CompilerTypes(file);
        if (caretOffset < 0 || caretOffset > source.text.length()) return null;
        var actual = CheckedTypes.read(file, source.text).at(source.tokens, caretOffset);
        return actual != null ? actual : source.atCaret(caretOffset);
    }

    static String expression(Path file, int start, int end) throws IOException {
        var source = new CompilerTypes(file);
        return source.selected(CheckedTypes.read(file, source.text), start, end);
    }

    static String expression(Path file, CheckedTypes checked, int start, int end) throws IOException {
        return new CompilerTypes(file).selected(checked, start, end);
    }

    private String selected(CheckedTypes checked, int start, int end) throws IOException {
        if (start < 0 || end > text.length() || start >= end) return null;
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        while (start < end && Character.isWhitespace(text.charAt(end - 1))) end--;
        if (start == end) return null;
        String actual = checked.expression(start, end);
        if (actual != null) return actual;
        int token = tokens.at(start);
        if (tokens.kind(token) == Scan.STRING && start > tokens.start(token) && text.charAt(start - 1) == '$') {
            String shorthand = checked.expression(start - 1, end);
            if (shorthand != null) return shorthand;
        }
        if (tokens.kind(token) == Scan.NAME && tokens.start(token) == start && tokens.end(token) == end) {
            String binding = checked.at(tokens, start);
            return binding != null ? binding : atCaret(start);
        }
        return selection(start, end);
    }

    private String receiverAt(int dot) throws IOException {
        int i = tokens.at(dot);
        if (!tokens.text(i).equals(".") || tokens.start(i) != dot || i == 0
            || tokens.text(i - 1).equals(".") || tokens.text(i + 1).equals(".")) return null;
        int end = dot + 1;
        // Replace a partial name, and any argument list already present when editing a call.
        if (i + 1 < tokens.size() && tokens.start(i + 1) == end && declarations.name(i + 1))
            end = callEnd(i + 1);
        return member(dot, end);
    }

    private int callEnd(int name) {
        int open = declarations.afterGenerics(name + 1);
        if (!tokens.text(open).equals("(") || tokens.pair(open) < 0) return tokens.end(name);
        int end = tokens.pair(open);
        // Include a trailing closure in the call, without swallowing a following if-body.
        int brace = end + 1;
        if (tokens.text(brace).equals("{")) {
            for (int j = brace + 1; j < tokens.pair(brace); j++) {
                if (tokens.text(j).equals("=") && tokens.text(j + 1).equals(">")) return tokens.end(tokens.pair(brace));
                if (tokens.pair(j) > j) j = tokens.pair(j);
            }
        }
        return tokens.end(end);
    }

    // A method call cannot be an assignment target. Read the same place in a
    // comparison so the checker resolves the receiver before reporting errors.
    private String memberSuffix(int end) {
        int i = tokens.at(end);
        while (i < tokens.size()) {
            if (tokens.text(i).equals(".") && declarations.name(i + 1)) i += 2;
            else if (tokens.text(i).equals("[") && tokens.pair(i) > i) i = tokens.pair(i) + 1;
            else break;
        }
        int op = i;
        if (Set.of("+", "-", "*", "/", "%", "&", "|", "^").contains(tokens.text(i))) i++;
        if (tokens.text(i).equals("=") && !Set.of("=", ">").contains(tokens.text(i + 1)))
            return text.substring(end, tokens.start(op)) + "==" + text.substring(tokens.end(i));
        return text.substring(end);
    }

    private String member(int start, int end) throws IOException {
        String probe = text.substring(0, start) + "." + method + "()" + memberSuffix(end);
        // A static service's diagnostic prints 'method' rather than '.method'. Do not
        // treat the service name as the type of an instance, even when fully qualified.
        var typed = Pattern.compile("^\\[check\\] rejected dot_call: no method `\\."
            + method + "` on `([^`\\r\\n]+)`");
        var diagnostics = query(close(probe));
        for (String diagnostic : diagnostics) {
            var match = typed.matcher(diagnostic);
            if (match.find()) return match.group(1);
        }
        // Tuple receivers lack a Ty in Code.DotCall. Use the checker's source span
        // to put exactly its receiver into a mismatched slot instead.
        var bare = Pattern.compile("^\\[check\\] rejected dot_call: " + method
            + " .* at .*:(\\d+):(\\d+) \\(expr ");
        for (String diagnostic : diagnostics) {
            var match = bare.matcher(diagnostic);
            if (!match.find()) continue;
            int begin = location(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)));
            if (begin >= 0 && begin < start)
                return mismatch(begin, begin, end, method + "((" + text.substring(begin, start) + "))");
        }
        return null;
    }

    private int location(int line, int column) {
        int start = 0;
        for (int n = 1; n < line; n++) {
            start = text.indexOf('\n', start) + 1;
            if (start == 0) return -1;
        }
        int end = text.indexOf('\n', start);
        if (column < 1 || column > text.codePointCount(start, end < 0 ? text.length() : end)) return -1;
        return text.offsetByCodePoints(start, column - 1);
    }

    private String atCaret(int offset) throws IOException {
        if (offset < 0 || offset > text.length()) return null;
        int i = tokens.at(offset);
        if (tokens.text(i).equals(".") && tokens.start(i) == offset) return receiverAt(offset);
        if (i > 0 && tokens.end(i - 1) == offset && (tokens.kind(i - 1) == Scan.NAME
            || tokens.kind(i - 1) == Scan.NUMBER || tokens.kind(i - 1) == Scan.STRING)) i--;
        if (i >= tokens.size() || offset < tokens.start(i)) return null;
        if (tokens.kind(i) == Scan.NAME) {
            int insertion = bindingSite(i);
            if (insertion >= 0) return mismatch(tokens.start(i), insertion, insertion,
                "\n" + method + "(" + tokens.text(i) + ")\n");
        }
        if (tokens.kind(i) == Scan.NUMBER || tokens.kind(i) == Scan.STRING
            || tokens.text(i).equals("true") || tokens.text(i).equals("false"))
            return selection(tokens.start(i), tokens.end(i));
        if (!declarations.name(i) || tokens.text(i - 1).equals("fn")) return null;
        if (tokens.text(i + 1).equals(".")) {
            if (!declarations.name(i + 2)) return receiverAt(tokens.start(i + 1));
            if (tokens.kind(i) == Scan.TYPE) i += 2;
        }
        int end = callEnd(i);
        // Include the full path so Vec.new() and .Some(x) retain their expected type.
        // More complex left-hand expressions are delimited by the compiler itself.
        int first = i;
        while (tokens.text(first - 1).equals(".")) {
            if (tokens.kind(first - 2) == Scan.NAME || tokens.kind(first - 2) == Scan.TYPE)
                first -= 2;
            else if (tokens.kind(first) == Scan.TYPE && !tokens.text(first - 2).equals(")")) {
                first--;
                break;
            } else return member(end, end);
        }
        return selection(tokens.start(first), end);
    }

    // Probe a declaration by reading the binding inside its own scope. This preserves
    // declared types and constraints from the initializer and later uses.
    private int bindingSite(int i) {
        if (letBinding(i)) {
            int j = i + 1;
            while (j < tokens.size() && !tokens.text(j).equals("=")) {
                if (tokens.text(j).equals("}")) return -1;
                j++;
            }
            if (++j >= tokens.size()) return -1;
            for (; j < tokens.size(); j++) {
                if (tokens.pair(j) > j) j = tokens.pair(j);
                if (j + 1 == tokens.size() || tokens.text(j + 1).equals("}")) return tokens.end(j);
                if (tokens.text(j + 1).equals(";")) return tokens.end(j + 1);
                if (text.substring(tokens.end(j), tokens.start(j + 1)).contains("\n")
                    && !tokens.text(j + 1).equals(".") && !tokens.text(j + 1).equals("else")) return tokens.end(j);
            }
        }
        if (tokens.text(i - 1).equals("for") && tokens.text(i + 1).equals("in")) return body(i + 3);
        if (tokens.text(i - 1).equals("{") && tokens.text(i + 1).equals("=") && tokens.text(i + 2).equals(">"))
            return tokens.end(i + 2);
        if (tokens.text(i + 1).equals(":")) {
            for (int j = i - 1; j >= 0; j--) {
                if (tokens.text(j).equals("{")) break;
                if (tokens.text(j).equals("(") && tokens.pair(j) > i) {
                    int after = tokens.pair(j) + 1;
                    if (tokens.text(after).equals("=") && tokens.text(after + 1).equals(">"))
                        return tokens.end(after + 1);
                    return body(after);
                }
            }
        }
        return -1;
    }

    private boolean letBinding(int i) {
        // Tuple, slice, and variant patterns may introduce multiple names in one let.
        for (int j = i - 1; j >= 0; j--) {
            switch (tokens.text(j)) {
                case "let" -> { return true; }
                case "=", ";", "{", "}", "fn", "for", ":" -> { return false; }
            }
        }
        return false;
    }

    private static final Set<String> CLAUSES = Set.of("needs", "fails", "from", "ensures");

    private int body(int start) {
        for (int j = start; j < tokens.size(); j++) {
            if (tokens.text(j).equals("{") && !CLAUSES.contains(tokens.text(j - 1))) return tokens.end(j);
            if (tokens.text(j).equals("}") || tokens.text(j).equals("fn")) break;
            if (tokens.pair(j) > j) j = tokens.pair(j);
        }
        return -1;
    }

    private String selection(int start, int end) throws IOException {
        if (start < 0 || end > text.length() || start >= end) return null;
        // An identity preserves the expected type of the selected expression. This matters
        // for numeric literals, .Some(...) and constructors with inferred type arguments.
        String observe = method + "_through(move (" + text.substring(start, end) + ")) { value => "
            + method + "(value) }";
        return mismatch(start, start, end, observe);
    }

    private String mismatch(int site, int start, int end, String replacement) throws IOException {
        String namespace = declarations.namespaceAt(site);
        String marker = "JbExpected" + id;
        String helper = "\n" + (namespace.isEmpty() ? "" : "namespace " + namespace + "\n")
            + "priv struct " + marker + " {}\n"
            + "priv fn " + method + "(value: " + marker + ") {}\n"
            + "priv fn " + method + "_through<T>(move x: T, f: T -> () from { f }) -> T { f(x); x }\n";
        String probe = text.substring(0, start) + replacement + text.substring(end);
        var expected = Pattern.compile("^\\[check\\] rejected type_mismatch: expected `"
            + "(?:[^`\\r\\n]+\\.)?" + marker + "`, found `([^`\\r\\n]+)`");
        for (String diagnostic : query(close(probe) + helper)) {
            var match = expected.matcher(diagnostic);
            if (match.find()) return match.group(1);
        }
        return null;
    }

    // A completion request often arrives before the closing parenthesis or brace was typed.
    private static String close(String source) {
        BloodTokens t = new BloodTokens(source);
        var suffix = new StringBuilder();
        for (int i = t.size() - 1; i >= 0; i--) {
            if (t.pair(i) >= 0) continue;
            if (t.kind(i) == Scan.BRACKETS[0]) suffix.append(')');
            if (t.kind(i) == Scan.BRACKETS[2]) suffix.append(']');
            if (t.kind(i) == Scan.BRACKETS[4]) suffix.append('}');
        }
        return suffix.isEmpty() ? source : source + "\n" + suffix;
    }

    private List<String> query(String probe) throws IOException {
        ProgressManager.checkCanceled();
        Path temp = Files.createTempDirectory("jb-blood-type-");
        try {
            Files.writeString(file, probe);
            String json = BloodCli.run(file, "check", temp, ProgressManager::checkCanceled);
            var report = new Gson().fromJson(json, Report.class);
            return report == null || report.diagnostics() == null ? List.of() : report.diagnostics();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProcessCanceledException(e);
        } catch (JsonParseException e) {
            throw new IOException("Unexpected Blood compiler response", e);
        } finally {
            try {
                Files.writeString(file, text);
            } finally {
                NioFiles.deleteRecursively(temp);
            }
        }
    }
}
