package blood;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class BloodCli {
    private static final long MAX_OUTPUT_BYTES = 8L * 1024 * 1024;

    static String run(Path target, String verb, Path temp, Runnable checkCurrent) throws IOException, InterruptedException {
        return run(target, verb, temp, checkCurrent, List.of());
    }

    static String run(Path target, String verb, Path temp, Runnable checkCurrent, List<String> options)
            throws IOException, InterruptedException {
        var report = temp.resolve("report.json");
        var args = new ArrayList<>(List.of(Server.executable(), verb, "--json", "--frozen",
            "--db", temp.resolve("store").toString()));
        if (verb.equals("check")) args.add("--all-errors");
        args.addAll(options);
        boolean workspace = Files.isDirectory(target);
        if (!workspace) args.add(target.toString());
        var command = new ProcessBuilder(args)
            .directory((workspace ? target : target.getParent()).toFile())
            .redirectOutput(report.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        LintSnapshot.offline(command, temp.resolve("cache"));

        var process = command.start();
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(workspace ? 60 : 20);
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                checkCurrent.run();
                if (System.nanoTime() > deadline || Files.size(report) > MAX_OUTPUT_BYTES) {
                    throw new IOException("Blood " + verb + " exceeded time or output limit");
                }
            }
            // Both findings and type errors use exit code 1 with a JSON report.
            if (process.exitValue() > 1 || Files.size(report) > MAX_OUTPUT_BYTES) return "";
            return Files.readString(report);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
            }
        }
    }
}
