package blood;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressManager;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A single Blood check of one unmodified editor snapshot. All published positions are UTF-16. */
final class CheckedTypes {
    private static final Logger LOG = Logger.getInstance(CheckedTypes.class);
    static final CheckedTypes EMPTY = new CheckedTypes();
    private record Expression(int start, int end, String type) {}
    private record Definition(int start, int end, Map<String, String> locals) {}
    private final List<Expression> expressions = new ArrayList<>();
    private final List<Definition> definitions = new ArrayList<>();

    /** Loading the native tooling and validating its version happens on a worker only. */
    private static final class Native {
        private static volatile Path helper;
        private static volatile boolean detected;
        static synchronized Path helper() {
            if (!detected) {
                helper = locate();
                detected = true;
            }
            return helper;
        }

        private static Path locate() {
            if (ApplicationManager.getApplication() == null ||
                    !supportsBundledChecker(System.getProperty("os.name"), System.getProperty("os.arch"))) return null;
            // Resolve the sibling native directory only for our packaged lib/blood.jar.
            var jar = PathManager.getJarForClass(CheckedTypes.class);
            if (jar == null || !jar.endsWith("lib/blood.jar") || !Files.isRegularFile(jar)) return null;
            var path = jar.getParent().resolveSibling("native").resolve("blood-insight");
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(path.resolveSibling("std-store/sysroot.k2"))) return null;
            // Install Plugin from Disk can discard the executable mode in a ZIP.
            if (!Files.isExecutable(path) && !path.toFile().setExecutable(true, true)) return null;
            try {
                if (!"blood 0.0.24 (store vintage #e480e909)".equals(version(Server.executable()))) return null;
                // The Linux loader can reject the executable on an older libc.
                String bundled = version(path.toString());
                return bundled != null && bundled.startsWith("blood 0.0.24 ") ? path : null;
            } catch (IOException e) {
                LOG.debug("Unable to identify the Blood toolchain", e);
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        private static String version(String executable) throws IOException, InterruptedException {
            var process = new ProcessBuilder(executable, "-V").redirectErrorStream(true).start();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0) return null;
                try (var output = process.inputReader()) {
                    return output.readLine();
                }
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    static boolean supportsBundledChecker(String os, String arch) {
        return "Linux".equals(os) && ("amd64".equals(arch) || "x86_64".equals(arch));
    }

    static void invalidate() { Native.detected = false; }

    static boolean available() { return Native.helper() != null; }

    static CheckedTypes read(Path file, String source) {
        Path helper = Native.helper();
        if (helper == null) return EMPTY;
        try {
            Path root = root(file);
            var manifest = root.resolve("workspace.blood");
            if (!Files.isRegularFile(manifest)) manifest = root.resolve("package.blood");
            if (Files.isRegularFile(manifest)) {
                String pin = Toolchains.effective(Toolchains.pin(Files.readString(manifest)));
                if (!pin.isEmpty() && !pin.equals("0.0.24")) return EMPTY;
            }
            return parse(source, ProjectSymbols.types(helper, root, file, source));
        } catch (IOException e) {
            LOG.debug("Blood type table unavailable", e);
            return EMPTY;
        }
    }

    private static Path root(Path file) {
        Path pkg = null;
        for (Path p = file.getParent(); p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("workspace.blood"))) return p;
            if (pkg == null && Files.isRegularFile(p.resolve("package.blood"))) pkg = p;
            if (p.getParent() != null && p.getFileName().toString().equals("src") && p.getParent().getFileName() != null
                    && p.getParent().getFileName().toString().startsWith("jb-blood-")) break;
        }
        return pkg != null ? pkg : file.getParent();
    }

    // The compiler uses UTF-8 byte offsets. Index once for all spans, including astral characters.
    private static int[] byteOffsets(String text) {
        int[] bytes = new int[text.length() + 1];
        for (int i = 0; i < text.length(); i++) {
            int cp = text.codePointAt(i);
            int before = bytes[i];
            if (cp > 0xffff) bytes[++i] = before + 1;
            bytes[i + 1] = before + (cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4);
        }
        return bytes;
    }

    static CheckedTypes parse(String text, String report) throws IOException {
        int start = report.indexOf("JB-BLOOD-1\n");
        int end = report.indexOf("JB-END\n", start);
        if (start < 0 || end < start) return EMPTY;
        var result = new CheckedTypes();
        int[] bytes = byteOffsets(text);
        Definition current = null;
        try {
            for (String row : report.substring(start + "JB-BLOOD-1\n".length(), end).split("\n")) {
                ProgressManager.checkCanceled();
                if (row.isEmpty()) continue;
                String[] fields = row.split("\t");
                int lo = Integer.parseInt(fields[1]), number = Integer.parseInt(fields[2]);
                int left = Arrays.binarySearch(bytes, lo);
                if (left < 0 || number < 0) throw new IOException("Invalid Blood source position");
                switch (fields[0]) {
                    case "D" -> {
                        int right = Arrays.binarySearch(bytes, number);
                        if (right <= left) throw new IOException("Invalid Blood definition");
                        current = new Definition(left, right, new HashMap<>());
                        result.definitions.add(current);
                    }
                    case "E" -> {
                        int right = Arrays.binarySearch(bytes, Math.addExact(lo, number));
                        if (current == null || current.start > left || current.end < right || right <= left)
                            throw new IOException("Invalid Blood expression range");
                        result.expressions.add(new Expression(left, right, fields[3]));
                    }
                    case "L" -> {
                        if (current == null || current.start != left) throw new IOException("Invalid Blood local");
                        // Repeated names with distinct types must be resolved at their exact use site.
                        current.locals.merge(fields[3], fields[4], (a, b) -> a.equals(b) ? a : "");
                    }
                    default -> throw new IOException("Unknown Blood type row");
                }
            }
        } catch (IndexOutOfBoundsException | ArithmeticException | NumberFormatException bad) {
            throw new IOException("Malformed Blood type table", bad);
        }
        return result;
    }

    boolean hasLocals(int offset) {
        return definitions.stream().anyMatch(d -> d.start <= offset && offset < d.end && !d.locals.isEmpty());
    }

    String local(int offset, String name) {
        for (var def : definitions) if (def.start <= offset && offset < def.end) {
            String type = def.locals.get(name);
            if (type != null && !type.isBlank()) return type;
        }
        return null;
    }

    String expression(int start, int end) {
        for (var expr : expressions) if (expr.start == start && expr.end == end) return expr.type;
        return null;
    }

    String receiver(String source, int dot) {
        int end = dot;
        while (end > 0 && Character.isWhitespace(source.charAt(end - 1))) end--;
        Expression shortest = null;
        for (var expr : expressions) {
            if (expr.end == end && (shortest == null || expr.start > shortest.start)) shortest = expr;
        }
        return shortest == null ? null : shortest.type;
    }

    String at(BloodTokens tokens, int offset) {
        int i = tokens.at(offset);
        if (i > 0 && tokens.end(i - 1) == offset && tokens.kind(i - 1) == Scan.NAME) i--;
        if (i >= tokens.size() || offset < tokens.start(i)) return null;
        if (tokens.kind(i) == Scan.NAME && !new LocalBindings(tokens).declarations(i).isEmpty())
            return local(tokens.start(i), tokens.text(i));
        // A quoted token includes its interpolations. The checker's source map
        // contains smaller expressions inside it, including the $name shorthand.
        int start = tokens.kind(i) == Scan.STRING ? offset : tokens.start(i);
        int end = tokens.kind(i) == Scan.STRING ? offset + 1 : tokens.end(i);
        Expression shortest = null;
        for (var expr : expressions) {
            if (expr.start <= start && expr.end >= end
                    && (shortest == null || expr.end - expr.start < shortest.end - shortest.start)) shortest = expr;
        }
        // A let expression spans the remainder of the function. Its type belongs to the body,
        // never to a declaration, an annotation or an intervening comment.
        if (shortest == null || tokens.text(tokens.at(shortest.start)).equals("let")) return null;
        return shortest.type;
    }
}
