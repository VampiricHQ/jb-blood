package blood;

import com.google.gson.Gson;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.util.TextRange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

final class LintReport {
    private record Span(String file, int line, int col) {}
    private record Finding(String rule, String severity, String message, Span span) {}
    private record Report(List<Finding> findings) {}
    record Issue(HighlightSeverity severity, String message, TextRange range, String unused) {}

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern BINDING = Pattern.compile("let\\h+(?:mut\\h+)?([a-zA-Z][a-zA-Z_0-9]*)");

    static List<Issue> parse(String output, Path relative, String text) {
        var report = new Gson().fromJson(output, Report.class);
        if (report == null || report.findings == null || report.findings.isEmpty()) return List.of();

        var expected = relative.toString().replace('\\', '/');
        var lines = new ArrayList<Integer>();
        lines.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines.add(i + 1);
        }
        var issues = new ArrayList<Issue>();
        var occurrences = new HashMap<String, Integer>();
        for (var finding : report.findings) {
            if (finding == null || finding.span == null || finding.message == null || finding.rule == null) continue;
            var span = finding.span;
            if (span.file == null || !expected.equals(span.file.replace('\\', '/'))) continue;
            if (span.line < 1 || span.line > lines.size() || span.col < 1) continue;

            // Blood uses 1-based Unicode code points. JetBrains uses 0-based UTF-16 offsets.
            int lineStart = lines.get(span.line - 1);
            int lineEnd = span.line == lines.size() ? text.length() : lines.get(span.line) - 1;
            if (span.col > text.codePointCount(lineStart, lineEnd)) continue;
            int start = text.offsetByCodePoints(lineStart, span.col - 1);
            int end = text.offsetByCodePoints(start, 1);
            while (end < lineEnd && Character.isJavaIdentifierPart(text.charAt(end))) end++;

            // Blood's unused_local span often covers the whole rest of the function.
            String unused = null;
            if (finding.rule.equals("unused_local")) {
                var match = BINDING.matcher(text).region(start, lineEnd);
                if (match.lookingAt() && finding.message.contains("`" + match.group(1) + "`")) {
                    start = match.start(1);
                    end = match.end(1);
                    // "Never read" can still mean written again. Only edit a unique binding.
                    if (occurrences.isEmpty()) {
                        var identifiers = IDENTIFIER.matcher(text);
                        while (identifiers.find()) occurrences.merge(identifiers.group(), 1, Integer::sum);
                    }
                    String name = match.group(1);
                    if (name.length() < 128 && occurrences.getOrDefault(name, 0) == 1
                        && !occurrences.containsKey("_" + name)) unused = name;
                }
            }
            var severity = switch (finding.severity) {
                case "error" -> HighlightSeverity.ERROR;
                case "warning" -> HighlightSeverity.WARNING;
                case null, default -> HighlightSeverity.WEAK_WARNING;
            };
            issues.add(new Issue(severity, "Blood [" + finding.rule + "] " + finding.message,
                new TextRange(start, end), unused));
        }
        return issues;
    }
}
