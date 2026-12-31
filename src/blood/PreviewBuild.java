package blood;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.util.io.NioFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Compile just the editor buffer and the pinned UI adapter. No project build scripts or native window. */
final class PreviewBuild {
    private static byte[] resource(String name) throws IOException {
        try (var stream = PreviewBuild.class.getResourceAsStream("/preview/" + name)) {
            if (stream == null) throw new IOException("Missing preview resource " + name);
            return stream.readAllBytes();
        }
    }

    static String view(String source) throws IOException {
        var t = new BloodTokens(source);
        var reader = new Declarations(t);
        if (!t.text(0).equals("namespace") || !reader.name(1))
            throw new IOException("Choose a standalone view with a namespace, Model, Msg, draw and on.");
        var headers = Symbols.headers(source);
        for (String name : List.of("draw", "on")) {
            if (headers.stream().noneMatch(h -> h.name().equals(name)))
                throw new IOException("This preview needs a standalone view with draw and on functions.");
        }
        return "namespace preview" + source.substring(t.end(reader.pathEnd(1) - 1));
    }

    static final class MissingPackages extends IOException {
        MissingPackages(String detail) { super(detail); }
    }

    static Map<String, byte[]> compile(String source, String pin, boolean fetch) throws IOException {
        String view = view(source);
        var temp = Files.createTempDirectory("jb-blood-preview-");
        try {
            String version = pin.isEmpty() ? Toolchains.version(temp) : pin;
            if (!Set.of("0.0.24", "0.0.28").contains(version))
                throw new IOException("Choose Blood 0.0.24 or 0.0.28 to use the bundled UI adapter.");
            String lock = new String(resource(version + ".lock"), StandardCharsets.UTF_8);
            var cache = Path.of(LintSnapshot.packageCache(System.getenv()));
            var packages = new HashMap<String, Path>();
            var dep = Pattern.compile("name: \"([^\"]+)\"[^}]*?hash: \"blake3:([0-9a-f]{64})\"").matcher(lock);
            while (dep.find()) packages.put(dep.group(1), cache.resolve(dep.group(2)));
            String pkg = new String(resource("package.blood"), StandardCharsets.UTF_8);
            if (!pin.isEmpty()) pkg = pkg.replace("Package {", "Package {\n    toolchain: \"" + version + "\"");
            Files.writeString(temp.resolve("package.blood"), pkg);
            Files.writeString(temp.resolve("package.lock"), lock);
            Files.write(temp.resolve("frame.blood"), resource("frame.blood"));
            Files.writeString(temp.resolve("view.blood"), view);
            if (fetch) Toolchains.run(temp, "pkg", "fetch");
            else if (packages.values().stream().anyMatch(path -> !Files.isDirectory(path)))
                throw new MissingPackages("Download the pinned Blood " + version + " UI packages into the Blood cache?");
            Toolchains.run(temp, "build", "preview", "--frozen", "--cdylib", "--target", "wasm32-unknown-unknown",
                "--db", temp.resolve("store").toString(), "-o", "surface.wasm");
            ProgressManager.checkCanceled();
            var assets = new HashMap<String, byte[]>();
            assets.put("index.html", resource("index.html"));
            assets.put("surface.wasm", Files.readAllBytes(temp.resolve("surface.wasm")));
            Path js = packages.get("ui.web").resolve("js");
            for (String file : List.of("abi.js", "editor.js", "host.js", "render.js", "trap.js", "window.js"))
                assets.put(file, Files.readAllBytes(js.resolve(file)));
            assets.put("ui.wgsl", Files.readAllBytes(packages.get("ui").resolve("linux/shaders.wgsl.inc")));
            return Map.copyOf(assets);
        } finally { NioFiles.deleteRecursively(temp); }
    }
}
