package blood;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.util.text.StringUtil;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Function;

/** A short-lived compiler session so speculative changes never reach the editor's LSP. */
final class ProjectSymbols implements LanguageClient {
    @FunctionalInterface
    interface Query<T> { T run(ProjectSymbols symbols) throws IOException; }

    private final long deadline;
    private final boolean inspectTypes;
    private volatile String error;
    private TextDocumentService service;

    private ProjectSymbols(long deadline, boolean inspectTypes) {
        this.inspectTypes = inspectTypes;
        this.deadline = deadline;
    }

    static <T> T query(Path root, long deadline, Query<T> query) throws IOException {
        return query(root, deadline, null, query);
    }

    static String types(Path helper, Path root, Path file, String text) throws IOException {
        var table = Files.createTempFile("jb-blood-types-", ".tsv");
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            query(root, deadline, new Inspection(helper, table), session -> {
                session.open(file, text);
                session.declarations(file); // A barrier after didOpen and its type-check pass.
                return null;
            });
            if (Files.size(table) > 16L * 1024 * 1024) throw new IOException("Blood type table is too large.");
            return Files.readString(table);
        } finally {
            Files.deleteIfExists(table);
        }
    }

    private record Inspection(Path helper, Path table) {}

    private static <T> T query(Path root, long deadline, Inspection inspection, Query<T> query) throws IOException {
        var session = new ProjectSymbols(deadline, inspection != null);
        var cache = Files.createTempDirectory("jb-blood-lsp-");
        try {
            String executable = inspection == null ? Server.executable() : inspection.helper().toString();
            var command = new ProcessBuilder(executable, "lsp")
                .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            LintSnapshot.offline(command, cache);
            if (inspection != null) {
                command.redirectError(inspection.table().toFile());
                command.environment().put("BLOOD_STD_STORE", inspection.helper().resolveSibling("std-store").toString());
            }
            var process = command.start();
            var workers = Executors.newVirtualThreadPerTaskExecutor();
            try {
                var launcher = LSPLauncher.createClientLauncher(session, process.getInputStream(),
                    process.getOutputStream(), workers, Function.identity());
                launcher.startListening();
                var server = launcher.getRemoteProxy();
                var params = new InitializeParams();
                params.setCapabilities(new ClientCapabilities());
                params.setWorkspaceFolders(List.of(new WorkspaceFolder(root.toUri().toString(), "Blood")));
                session.await(server.initialize(params));
                server.initialized(new InitializedParams());
                session.service = server.getTextDocumentService();
                T result = query.run(session);
                session.await(server.shutdown());
                server.exit();
                return result;
            } finally {
                try {
                    // EOF also handles early exits when a declaration proves to be local.
                    process.getOutputStream().close();
                    if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                    workers.shutdownNow();
                }
            }
        } finally {
            NioFiles.deleteRecursively(cache);
        }
    }

    private <T> T await(CompletableFuture<T> future) throws IOException {
        while (System.nanoTime() < deadline) {
            ProgressManager.checkCanceled();
            try {
                T result = future.get(100, TimeUnit.MILLISECONDS);
                if (!inspectTypes && error != null) throw new IOException("Blood reported an error. " + error);
                return result;
            } catch (TimeoutException pending) {
                // Poll for cancellation while the server is working.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Blood analysis interrupted.", e);
            } catch (ExecutionException e) {
                throw new IOException("Blood could not resolve references.", e);
            }
        }
        throw new IOException("Blood analysis timed out.");
    }

    void open(Path file, String source) {
        service.didOpen(new DidOpenTextDocumentParams(
            new TextDocumentItem(file.toUri().toString(), "blood", 1, source)));
    }

    void preview(Path file, String revised) {
        service.didChange(new DidChangeTextDocumentParams(
            new VersionedTextDocumentIdentifier(file.toUri().toString(), 2),
            List.of(new TextDocumentContentChangeEvent(revised))));
    }

    List<DocumentSymbol> declarations(Path file) throws IOException {
        var doc = new TextDocumentIdentifier(file.toUri().toString());
        var results = await(service.documentSymbol(new DocumentSymbolParams(doc)));
        var declarations = new ArrayList<DocumentSymbol>();
        if (results != null) for (var item : results) {
            if (item.isRight()) declarations.add(item.getRight());
        }
        return declarations;
    }

    String hover(Path file, String source, int at) throws IOException {
        var point = StringUtil.offsetToLineColumn(source, at);
        var doc = new TextDocumentIdentifier(file.toUri().toString());
        var reply = await(service.hover(new HoverParams(doc, new Position(point.line, point.column))));
        if (reply == null || reply.getContents() == null) return null;
        var contents = reply.getContents();
        if (contents.isRight()) return contents.getRight().getValue();
        var result = new java.util.StringJoiner("\n");
        for (var item : contents.getLeft()) result.add(item.isLeft() ? item.getLeft() : item.getRight().getValue());
        return result.toString();
    }

    Location definition(Path file, String source, int at) throws IOException {
        var point = StringUtil.offsetToLineColumn(source, at);
        var doc = new TextDocumentIdentifier(file.toUri().toString());
        var reply = await(service.definition(new DefinitionParams(doc, new Position(point.line, point.column))));
        if (reply == null || reply.isLeft() && reply.getLeft().isEmpty()) return null;
        if (!reply.isLeft() || reply.getLeft().size() != 1) throw new IOException("Ambiguous definition.");
        return reply.getLeft().getFirst();
    }

    static int offset(String source, Position position) throws IOException {
        int at = StringUtil.lineColToOffset(source, position.getLine(), position.getCharacter());
        if (at < 0 || at > source.length()) throw new IOException("Invalid location from Blood.");
        return at;
    }

    public void publishDiagnostics(PublishDiagnosticsParams report) {
        for (var diagnostic : report.getDiagnostics()) {
            if (diagnostic.getSeverity() != DiagnosticSeverity.Error) continue;
            var message = diagnostic.getMessage();
            error = message.isLeft() ? message.getLeft() : message.getRight().getValue();
        }
    }

    public void telemetryEvent(Object data) {}
    public void showMessage(MessageParams message) {}
    public void logMessage(MessageParams message) {}
    public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams message) {
        return CompletableFuture.completedFuture(null);
    }
}
