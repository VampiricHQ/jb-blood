package blood;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.Map;

/** The Blood CLI reads a directory, not stdin. Never save or modify the editor's workspace. */
final class LintSnapshot {
    static List<LintReport.Issue> inspect(BloodWorkspace.Input input) throws IOException, InterruptedException {
        var sources = BloodWorkspace.read(input, false);
        try (var mirror = BloodWorkspace.mirror(input, sources)) {
            var output = BloodCli.run(mirror.file(), "lint", mirror.temp(), input::checkCurrent);
            input.checkCurrent();
            return LintReport.parse(output, sources.relative(input.file()), input.buffers().get(input.file()).toString());
        }
    }

    static void offline(ProcessBuilder command, Path cacheDir) {
        var env = command.environment();
        env.put("BLOOD_DAEMON", "0");
        env.put("BLOOD_OFFLINE", "1");
        // Neither the stock LSP nor the instrumented checker may reopen a user's store.
        env.remove("BLOOD_DB");
        // A random checkout path otherwise accumulates a permanent cache entry on every edit.
        env.putIfAbsent("BLOOD_PKG_CACHE", packageCache(env));
        env.put("BLOOD_CACHE_DIR", cacheDir.toString());
    }

    private static String packageCache(Map<String, String> env) {
        String root = env.get("BLOOD_CACHE_DIR");
        if (root == null) {
            var home = System.getProperty("user.home");
            var cache = env.getOrDefault("LOCALAPPDATA", env.getOrDefault("XDG_CACHE_HOME", home + "/.cache"));
            root = Path.of(cache, "blood").toString();
        }
        return Path.of(root, "v1", "pkgs").toString();
    }
}
