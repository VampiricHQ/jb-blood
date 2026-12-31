package blood;

import com.intellij.mcpserver.*;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import kotlin.coroutines.Continuation;
import kotlinx.serialization.json.*;
import static kotlinx.serialization.json.JsonElementKt.JsonPrimitive;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Optional MCP adapter. All compiler queries run on disposable editor snapshots. */
public final class BloodTools implements McpToolsProvider {
    private static final McpToolCategory CATEGORY = new McpToolCategory("Blood", "blood.BloodTools",
        false, false, "Blood", "Query the Blood compiler");

    private static final McpToolCategory EXECUTION = new McpToolCategory("Blood execution", "blood.BloodTools.Execution",
        false, false, "Blood execution", "Run code in trusted Blood projects");

    public List<McpTool> getTools() {
        return List.of(
            new Tool("blood_show", "Get a qualified Blood symbol's compiler signature and documentation.", "symbol"),
            new Tool("blood_callers", "List direct callers of a qualified Blood symbol.", "symbol"),
            new Tool("blood_map", "List Blood workspace signatures and call counts."),
            new Tool("blood_diagnostics", "Check and lint a Blood source file."),
            new Tool("blood_type", "Infer a Blood binding's type at a UTF-16 offset.", "offset"),
            new Tool("blood_references", "Find workspace references including the declaration at a UTF-16 offset.", "offset"),
            new Tool("blood_test", "Execute package tests on an offline snapshot. Optional substring filter.", "?filter"),
            new Tool("blood_build", "Compile a disposable binary on an offline snapshot. May run project build tools.", "?entry"),
            new Tool("blood_run", "Execute a Blood program on an offline snapshot with the IDE user's permissions.", "?entry", "?args"));
    }

    private static final class Tool implements McpTool {
        private final McpToolDescriptor descriptor;
        Tool(String name, String description, String... additional) {
            var properties = new LinkedHashMap<String, JsonElement>();
            properties.put("projectPath", property("string", "Absolute path to the open IDE project"));
            properties.put("file", property("string", "Project-relative .blood file selecting the workspace"));
            var required = new LinkedHashSet<>(properties.keySet());
            for (String arg : additional) {
                String key = arg.startsWith("?") ? arg.substring(1) : arg;
                if (key.equals(arg)) required.add(key);
                properties.put(key, switch (key) {
                    case "offset" -> property("integer", "Zero-based UTF-16 offset in LF-normalized source");
                    case "filter" -> property("string", "Substring of the test name");
                    case "args" -> new JsonObject(Map.of("type", JsonPrimitive("array"),
                        "items", property("string", "Program argument")));
                    case "entry" -> property("string", "Qualified entry, defaults to the package entry");
                    default -> property("string", "Qualified name, e.g. archive.animate");
                });
            }
            var schema = new McpToolSchema(new JsonObject(properties), required, Map.of(), "$defs");
            var category = name.matches("blood_(test|build|run)") ? EXECUTION : CATEGORY;
            descriptor = new McpToolDescriptor(name, name, description, description, category,
                "blood.BloodTools." + name, schema, null, category == CATEGORY ? null :
                    new io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations(name, false, true, false, true));
        }
        private static JsonObject property(String type, String description) {
            return new JsonObject(Map.of("type", JsonPrimitive(type), "description", JsonPrimitive(description)));
        }
        public boolean isUserConfigurable() { return true; }
        public McpToolDescriptor getDescriptor() { return descriptor; }
        public Object call(JsonObject args, Continuation<? super McpToolCallResult> continuation) {
            try {
                var project = McpCallInfoKt.getProject(continuation.getContext());
                if (descriptor.getCategory() == EXECUTION && !Toolchains.executionEnabled())
                    throw new IOException("Enable MCP execution in Settings → Languages & Frameworks → Blood.");
                var input = capture(project, argument(args, "file"));
                var answer = query(input, descriptor.getName(), args);
                input.checkCurrent();
                return McpToolCallResult.Companion.text(answer, null);
            } catch (IOException | IllegalArgumentException e) {
                return McpToolCallResult.Companion.error(Objects.toString(e.getMessage(), "Cannot resolve Blood symbol"), null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return McpToolCallResult.Companion.error("Blood query interrupted", null);
            }
        }
    }

    private static String argument(JsonObject args, String key) throws IOException {
        if (args.get(key) instanceof JsonPrimitive value && !value.getContent().isBlank()) return value.getContent();
        throw new IOException("Missing " + key);
    }

    private static BloodWorkspace.Input capture(Project project, String relative) throws IOException {
        if (project.getBasePath() == null) throw new IOException("Open a local Blood project");
        var base = Path.of(project.getBasePath());
        var path = base.resolve(relative).normalize();
        if (Path.of(relative).isAbsolute() || !path.startsWith(base) || !relative.endsWith(".blood")
            || !path.toRealPath().equals(base.toRealPath().resolve(base.relativize(path))))
            throw new IOException("Expected a project-relative Blood file without links");
        var file = LocalFileSystem.getInstance().findFileByNioFile(path);
        var input = ReadAction.computeBlocking(() -> {
            if (file == null || FileDocumentManager.getInstance().getDocument(file) == null) return null;
            return BloodWorkspace.capture(project, file);
        });
        if (input == null) throw new IOException("Expected a Blood file in a trusted local project");
        return input;
    }

    private static String query(BloodWorkspace.Input input, String tool, JsonObject args)
            throws IOException, InterruptedException {
        var sources = BloodWorkspace.read(input, false);
        try (var copy = BloodWorkspace.mirror(input, sources)) {
            if (tool.equals("blood_test") || tool.equals("blood_build") || tool.equals("blood_run")) {
                if (sources.loose()) throw new IOException("Choose a file in a Blood package.");
                var options = new ArrayList<String>();
                if (args.containsKey("entry")) {
                    String entry = argument(args, "entry");
                    if (!BloodRun.validEntry(entry)) throw new IOException("Expected a qualified Blood entry.");
                    options.add(entry);
                }
                if (tool.equals("blood_test") && args.containsKey("filter"))
                    options.add("-k=" + argument(args, "filter"));
                if (tool.equals("blood_run") && args.containsKey("args")) {
                    if (!(args.get("args") instanceof JsonArray list)) throw new IOException("Expected an argument list.");
                    options.add("--");
                    for (var arg : list) {
                        if (!(arg instanceof JsonPrimitive text) || !text.isString()) throw new IOException("Expected string arguments.");
                        options.add(text.getContent());
                    }
                }
                return BloodCli.execute(copy, tool.substring(6), options, input::checkCurrent);
            }
            if (tool.equals("blood_diagnostics")) {
                var check = run(input, copy, "check");
                var lint = run(input, copy, "lint");
                return "{\"check\":" + check + ",\"lint\":" + lint + "}";
            }
            if (tool.equals("blood_map")) return run(input, copy, "map", "--sig", "--all");
            if (tool.equals("blood_show") || tool.equals("blood_callers")) {
                String symbol = argument(args, "symbol");
                if (!symbol.matches("[A-Za-z_]\\w*(\\.[A-Za-z_]\\w*)*")) throw new IOException("Invalid Blood name");
                return tool.equals("blood_show") ? run(input, copy, "show", "--sig", "--docs", symbol)
                    : run(input, copy, "show", "--callers", "--kind", "calls", symbol);
            }
            int offset = Integer.parseInt(argument(args, "offset"));
            String text = sources.files().get(sources.relative(input.file()));
            if (offset < 0 || offset >= text.length()) throw new IOException("Offset outside file");
            if (tool.equals("blood_type")) {
                String type = CompilerTypes.at(copy.file(), offset);
                if (type == null) throw new IOException("Cannot infer a type here");
                return type;
            }
            var result = BloodUsages.resolve(copy, text, offset);
            var lines = new StringBuilder();
            result.edits().forEach((file, edits) -> {
                for (var edit : edits) lines.append(copy.root().relativize(file)).append(':').append(edit.start()).append('\n');
            });
            return lines.toString();
        }
    }

    private static String run(BloodWorkspace.Input input, BloodWorkspace.Mirror copy, String verb, String... options)
            throws IOException, InterruptedException {
        String result = BloodCli.run(options.length == 0 ? copy.file() : copy.root(), verb, copy.temp(),
            input::checkCurrent, List.of(options));
        if (result.isBlank()) throw new IOException("Blood " + verb + " returned no report");
        return result.replace(copy.root().toString() + "/", "");
    }
}
