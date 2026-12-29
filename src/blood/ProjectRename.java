package blood;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.util.io.NioFiles;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import static blood.RenamePlan.Edit;

/** Plan and re-resolve the whole refactoring in a disposable package or workspace mirror. */
final class ProjectRename {
    static final class Local extends IOException {}
    private static final Pattern VALID = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]{0,127}");

    static boolean valid(String name) {
        return VALID.matcher(name).matches() && !name.equals("_")
            && !Scan.WORDS.contains(name) && !Scan.TYPES.contains(name);
    }

    private static void progress(String message) {
        if (com.intellij.openapi.application.ApplicationManager.getApplication() == null) return;
        var indicator = ProgressManager.getInstance().getProgressIndicator();
        if (indicator != null) indicator.setText(message);
    }

    static Map<Path, List<Edit>> plan(Path root, Path file, int offset, String replacement) throws IOException {
        if (!valid(replacement)) throw new IOException("Choose an unescaped Blood identifier.");
        if (!file.startsWith(root)) throw new IOException("Source is outside the Blood workspace.");
        String source = Files.readString(file);
        if (offset < 0 || offset > source.length()) throw new IOException("Invalid rename position.");
        int start = offset, end = offset;
        while (start > 0 && word(source.charAt(start - 1))) start--;
        while (end < source.length() && word(source.charAt(end))) end++;
        String name = source.substring(start, end);
        if (!valid(name) || name.equals(replacement)) throw new IOException("Choose a different identifier.");
        var tokens = new BloodTokens(source);
        int i = tokens.at(start);
        if (i < tokens.size() && tokens.start(i) == start && Set.of("let", "for").contains(tokens.text(i - 1))) throw new Local();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
        var selected = new ProjectReferences.Point(file, start);
        progress("Resolving references to " + name);
        var before = ProjectSymbols.query(root, deadline, server ->
            new ProjectReferences(root, name, server).resolve(selected, replacement));
        var revised = new TreeMap<Path, String>();
        var originals = new TreeMap<Path, String>();
        var expected = new TreeMap<Path, List<Integer>>();
        for (var entry : before.edits().entrySet()) {
            Path path = entry.getKey();
            var text = Files.readString(path);
            originals.put(path, text);
            var updated = new StringBuilder();
            var positions = new ArrayList<Integer>();
            int previous = 0;
            for (var edit : entry.getValue()) {
                updated.append(text, previous, edit.start());
                // A value rename can expand a shorthand to "field: newValue".
                int value = edit.text().endsWith(": " + replacement)
                    ? edit.text().length() - replacement.length() : 0;
                positions.add(updated.length() + value);
                updated.append(edit.text());
                previous = edit.end();
            }
            revised.put(path, updated.append(text, previous, text.length()).toString());
            expected.put(path, positions);
        }

        var declaration = before.declaration();
        int ordinal = before.edits().getOrDefault(declaration.file(), List.of()).stream().map(Edit::start).toList()
            .indexOf(declaration.at());
        if (ordinal < 0) throw new IOException("Cannot locate the renamed declaration.");
        var renamed = new ProjectReferences.Point(declaration.file(), expected.get(declaration.file()).get(ordinal));
        try {
            for (var entry : revised.entrySet()) Files.writeString(entry.getKey(), entry.getValue());
            progress("Running blood check on the proposed workspace");
            check(root);
            progress("Verifying references to " + replacement);
            // Compare the entire new reference set. A compiling edit can still capture an
            // existing name or silently bind one of our callers to a different declaration.
            var after = ProjectSymbols.query(root, deadline, server ->
                new ProjectReferences(root, replacement, server).resolve(renamed, name));
            var actual = new TreeMap<Path, List<Integer>>();
            after.edits().forEach((path, edits) -> actual.put(path, edits.stream().map(Edit::start).toList()));
            if (!renamed.equals(after.declaration()) || !expected.equals(actual))
                throw new IOException("The rename changes which references resolve to this declaration.");
            return before.edits();
        } catch (Local unexpectedBinding) {
            throw new IOException("The proposed name resolves to a local variable.");
        } finally {
            // Callers can reuse the snapshot for presenting a preview and checking editor stamps.
            for (var entry : originals.entrySet()) Files.writeString(entry.getKey(), entry.getValue());
        }
    }

    private static boolean word(char c) { return c == '_' || Character.isLetterOrDigit(c); }

    private record Check(boolean ok, List<String> diagnostics) {}

    private static void check(Path root) throws IOException {
        var cache = Files.createTempDirectory("jb-blood-check-");
        try {
            String json = BloodCli.run(root, "check", cache, ProgressManager::checkCanceled);
            var report = new Gson().fromJson(json, Check.class);
            if (report == null || !report.ok()) {
                String reason = report == null || report.diagnostics() == null || report.diagnostics().isEmpty()
                    ? "See the project diagnostics." : report.diagnostics().getFirst().lines().findFirst().orElse("");
                throw new IOException("The renamed workspace failed blood check. " + reason);
            }
        } catch (JsonParseException e) {
            throw new IOException("Invalid blood check output.", e);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Blood check interrupted.", interrupted);
        } finally {
            NioFiles.deleteRecursively(cache);
        }
    }
}
