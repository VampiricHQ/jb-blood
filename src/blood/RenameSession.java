package blood;

import com.intellij.openapi.util.TextRange;
import org.eclipse.lsp4j.SymbolKind;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Resolve a local binding and preview its edits against the exact unsaved buffer. */
final class RenameSession {
    private final ProjectSymbols symbols;
    private final Path file;
    private String source;

    private RenameSession(ProjectSymbols symbols, Path file, String source) {
        this.symbols = symbols;
        this.file = file;
        this.source = source;
    }

    static List<RenamePlan.Edit> references(ProjectSymbols symbols, Path file, String source, int at) throws IOException {
        return RenamePlan.collect(new RenameSession(symbols, file, source), source, at, null);
    }

    static List<RenamePlan.Edit> plan(Path path, String source, int at, String replacement) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        return ProjectSymbols.query(path.getParent(), deadline, symbols -> {
            symbols.open(path, source);
            return RenamePlan.collect(new RenameSession(symbols, path, source), source, at, replacement);
        });
    }

    TextRange function(int at) throws IOException {
        for (var item : symbols.declarations(file)) {
            if (item.getKind() != SymbolKind.Function) continue;
            var range = item.getRange();
            var span = new TextRange(ProjectSymbols.offset(source, range.getStart()),
                                     ProjectSymbols.offset(source, range.getEnd()));
            if (span.containsOffset(at)) return span;
        }
        throw new IOException("Select a local variable or parameter inside a function or test.");
    }

    int definition(int at) throws IOException {
        var target = symbols.definition(file, source, at);
        if (target == null || !file.toUri().toString().equals(target.getUri())) return -1;
        return ProjectSymbols.offset(source, target.getRange().getStart());
    }

    void preview(String revised) {
        source = revised;
        symbols.preview(file, source);
    }
}
