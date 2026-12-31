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

        int code = waitFor(command, report, workspace ? 60 : 20, checkCurrent);
        // Both findings and type errors use exit code 1 with a JSON report.
        return code > 1 ? "" : Files.readString(report);
    }

    static String execute(BloodWorkspace.Mirror copy, String verb, List<String> options, Runnable check)
            throws IOException, InterruptedException {
        Path dir = copy.file().getParent();
        while (!dir.equals(copy.root()) && !Files.isRegularFile(dir.resolve("package.blood"))) dir = dir.getParent();
        var args = new ArrayList<>(List.of(Server.executable(), verb, "--frozen", "--no-color",
            "--db", copy.temp().resolve("store").toString()));
        if (verb.equals("test")) {
            args.add("--json");
            if (!Files.exists(dir.resolve("workspace.blood"))) args.add(".");
        } else if (verb.equals("build")) {
            args.add("-o");
            args.add(copy.temp().resolve("program").toString());
        }
        args.addAll(options);
        var report = copy.temp().resolve("output.txt");
        var command = new ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true)
            .redirectOutput(report.toFile());
        LintSnapshot.offline(command, copy.temp().resolve("cache"));
        int code = waitFor(command, report, 120, check);
        String output = Files.readString(report).replace(copy.root() + "/", "").replace(copy.temp().toString(), ".");
        if (code != 0) throw new IOException("Blood " + verb + " exited with " + code + "\n" + output);
        return output.isBlank() ? "Blood " + verb + " exited successfully." : output;
    }

    private static int waitFor(ProcessBuilder command, Path report, int seconds, Runnable checkCurrent)
            throws IOException, InterruptedException {
        checkCurrent.run();
        var process = command.start();
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                checkCurrent.run();
                if (System.nanoTime() > deadline || Files.size(report) > MAX_OUTPUT_BYTES) {
                    throw new IOException("Blood exceeded its time or output limit");
                }
            }
            if (Files.size(report) > MAX_OUTPUT_BYTES) throw new IOException("Blood exceeded its output limit");
            return process.exitValue();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
            }
        }
    }
}
