package blood;

import org.eclipse.lsp4j.SymbolKind;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static blood.RenamePlan.Edit;

/** Resolve every caller first. Never assume that another occurrence of this name is a use. */
record FunctionChange(String name, int offset, int paramsStart, int paramsEnd, String parameters) {
    static FunctionChange at(String source, int caret) throws IOException {
        var t = new BloodTokens(source);
        int i = t.at(caret);
        if (i > 0 && t.end(i - 1) == caret && t.kind(i - 1) == Scan.NAME) i--;
        int open = i + 1, close = t.pair(open);
        if (!t.text(i - 1).equals("fn") || t.kind(i) != Scan.NAME || caret < t.start(i)
                || !RenamePlan.valid(t.text(i)) || !t.text(open).equals("(") || close < 0)
            throw new IOException("Place the caret on the declared name of a non-generic, top-level Blood function.");
        int before = i - 2;
        if (Set.of("pub", "priv").contains(t.text(before))) before--;
        if (t.text(before).equals(")")) before = t.pair(before) - 1;
        if (t.kind(before) == Scan.ANNOTATION || t.text(before).equals("extern") || t.text(i).equals("main"))
            throw new IOException("Entry points, annotated functions and external functions require manual review.");
        return new FunctionChange(t.text(i), t.start(i), t.end(open), t.start(close),
            source.substring(t.end(open), t.start(close)));
    }

    RenameChange plan(BloodWorkspace.Input input, String newParameters) throws IOException {
        var before = BloodWorkspace.read(input, true);
        var selected = before.relative(input.file());
        var source = before.files().get(selected);
        if (!equals(at(source, offset))) throw new IOException("The declaration changed. Try again.");
        var changes = new TreeMap<Path, List<Edit>>();
        var signature = newParameters == null ? null : new ParameterChange(parameters, newParameters);
        try (var copy = BloodWorkspace.mirror(input, before)) {
            var point = new ProjectReferences.Point(copy.file(), offset);
            var refs = ProjectSymbols.query(copy.root(), System.nanoTime() + TimeUnit.SECONDS.toNanos(120), server -> {
                var result = new ProjectReferences(copy.root(), name, server).resolve(point, name);
                if (!point.equals(result.declaration())) throw unsupported();
                for (var item : server.declarations(copy.file())) {
                    if (item.getKind() != SymbolKind.Function
                            || ProjectSymbols.offset(source, item.getSelectionRange().getStart()) != offset) continue;
                    int end = ProjectSymbols.offset(source, item.getRange().getEnd());
                    if (signature == null) {
                        int start = ProjectSymbols.offset(source, item.getRange().getStart());
                        changes.put(selected, List.of(deletion(source, start, end)));
                    } else signature.checkBody(source.substring(paramsEnd, end));
                    return result.edits();
                }
                throw unsupported();
            });
            for (var entry : refs.entrySet()) {
                Path path = copy.root().relativize(entry.getKey());
                String text = before.files().get(path);
                var edits = new ArrayList<Edit>();
                var tokens = new BloodTokens(text);
                for (var use : entry.getValue()) {
                    if (path.equals(selected) && use.start() == offset) {
                        if (signature != null) edits.add(new Edit(paramsStart, paramsEnd, signature.parameters()));
                    } else if (signature == null || path.getFileName().toString().equals("package.blood")) {
                        long line = 1 + text.substring(0, use.start()).chars().filter(c -> c == '\n').count();
                        throw new IOException("“" + name + "” is referenced at " + path + ":" + line + ".");
                    } else if (signature.changedOrder()) {
                        edits.add(signature.call(text, tokens, use));
                    }
                }
                if (!edits.isEmpty()) changes.put(path, List.copyOf(edits));
            }
            for (var entry : changes.entrySet()) {
                var updated = new StringBuilder(before.files().get(entry.getKey()));
                for (var edit : entry.getValue().reversed()) updated.replace(edit.start(), edit.end(), edit.text());
                Files.writeString(copy.root().resolve(entry.getKey()), updated);
            }
            input.checkCurrent();
            ProjectRename.check(copy.root());
        } catch (ProjectRename.Local e) {
            throw unsupported();
        }
        return new RenameChange(before, changes, false);
    }

    private static IOException unsupported() {
        return new IOException("Choose a top-level Blood function declaration.");
    }

    private static Edit deletion(String source, int start, int end) throws IOException {
        if (start >= end || source.charAt(end - 1) != '}') throw unsupported();
        int line = source.lastIndexOf('\n', start) + 1;
        if (source.substring(line, start).isBlank()) {
            start = line;
            while (start > 0) {
                int previous = source.lastIndexOf('\n', start - 2) + 1;
                if (!source.substring(previous, start).stripLeading().startsWith("///")) break;
                start = previous;
            }
            if (end < source.length() && source.charAt(end) == '\n') end++;
        }
        return new Edit(start, end, "");
    }
}
