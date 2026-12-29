package blood;

import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.extensions.ExtensionPointName;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.refactoring.rename.RenameHandler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class RenameTest {
    public static void run(Path path) throws Exception {
        String onDisk = Files.readString(path);
        String source = """
            namespace effects
            pub struct Row { n: u64 }
            fn value(n: u64, other: u64) -> u64 {
                let a = Row { n }
                let b = Row { n: n }
                let show = "🩸 n $n $$n ${n} ${a.n}"
                // keep n
                if n > 0 {
                    let n = n + 1
                    return n
                }
                for n in 0..n {
                    let c = n
                }
                n + other
            }
            fn next(n: u64) -> u64 { n }
            """;
        String expected = """
            namespace effects
            pub struct Row { n: u64 }
            fn value(count: u64, other: u64) -> u64 {
                let a = Row { n: count }
                let b = Row { n: count }
                let show = "🩸 n $count $$n ${count} ${a.n}"
                // keep n
                if count > 0 {
                    let n = count + 1
                    return n
                }
                for n in 0..count {
                    let c = n
                }
                count + other
            }
            fn next(n: u64) -> u64 { n }
            """;
        String actual = rename(path, source, source.indexOf("n + other"), "count");
        if (!expected.equals(actual)) throw new AssertionError(actual);
        String changed = rename(path, source, source.indexOf("let n") + 4, "inside");
        if (!source.replace("let n =", "let inside =").replace("return n", "return inside").equals(changed))
            throw new AssertionError(changed);
        String loop = rename(path, source, source.indexOf("for n") + 4, "i");
        if (!source.replace("for n in", "for i in").replace("let c = n", "let c = i").equals(loop))
            throw new AssertionError(loop);
        String body = rename(path, source, source.indexOf("next(n:") + 5, "amount");
        if (!body.endsWith("fn next(amount: u64) -> u64 { amount }\n")) throw new AssertionError(body);
        String fields = """
            namespace effects
            pub struct Row { a: u64, b: u64 = 0, alias: u64 = 1 }
            fn make(b: u64, a: u64) -> Row {
                Row {
                    a
                    b
                }
            }
            """;
        String expanded = rename(path, fields, fields.indexOf("make(b:") + 5, "alias");
        if (!expanded.contains("b: alias")) throw new AssertionError(expanded);
        try {
            rename(path, source, source.indexOf("n + other"), "other");
            throw new AssertionError("Accepted a parameter collision");
        } catch (IOException expectedError) {
            if (!expectedError.getMessage().contains("already used")) throw expectedError;
        }
        try {
            rename(path, source, source.indexOf("Row { n:") + 6, "field");
            throw new AssertionError("Accepted a field declaration");
        } catch (IOException expectedError) {
            if (!expectedError.getMessage().contains("Select")) throw expectedError;
        }
        if (ProjectRename.valid("region") || RenamePlan.valid("_") || RenamePlan.valid("let") || RenamePlan.valid("n.n"))
            throw new AssertionError("Invalid identifiers accepted");
        if (!Files.readString(path).equals(onDisk)) throw new AssertionError("Rename changed disk");
        patterns();
        System.out.println("PASS rename, shadowing, interpolation, shorthand fields and conflicts");
    }

    private static void patterns() throws Exception {
        String source = """
            namespace effects
            pub struct Row { pub amount: u64 }
            pub enum Shape { One(u64), Two(u64), Blank }
            pub fn apply(n: u64, f: u64 -> u64 from { f }) -> u64 { f(n) }
            pub fn mutate(mut n: u64, f: (mut u64) -> () from { f }) { f(mut n) }
            pub fn update(mut n: u64) { mutate(mut n) { mut part => part += 3 } }
            pub fn closures(value: u64) -> u64 {
                let first = apply(value) { value => value + 1 }
                apply(first) { (item: u64) -> u64 => item + value }
            }
            pub fn nested(row: Row) -> Row {
                let Row { amount } = row
                let show = "🍁 $amount"
                Row { amount }
            }
            pub fn pattern(kind: Shape) -> u64 {
                match kind {
                    .One(count) | .Two(count) if count > 1 => { count },
                    .One(count) => count,
                    _ => 0
                }
            }
            pub fn unpack(value: Option<u64>) -> u64 {
                if value is .Some(found) { return found }
                let .Some(single) = value else { return 0 }
                let (left, (middle, right)) = (single, (2u64, 3u64))
                left + middle + right
            }
            pub fn each() -> u64 {
                for (key, val) in [(1u64, 2u64)] { return key + val }
                0
            }
            pub fn sum(n: u64) -> u64 {
                loop (i: u64 = 0, acc: u64 = 0) {
                    if i > n { break acc }
                    continue(i + 1, acc + i)
                }
            }
            """;
        Path root = Files.createTempDirectory("jb-blood locals ");
        try {
            Files.writeString(root.resolve("package.blood"), "Package { name: \"effects\" }");
            Path path = Files.writeString(root.resolve("main.blood"), source);
            local(path, source, "f(n)", "callback", source.replace("f: u64 -> u64 from { f }", "callback: u64 -> u64 from { callback }")
                .replace("{ f(n) }", "{ callback(n) }"));
            local(path, source, "part +=", "piece", source.replace("part", "piece"));
            local(path, source, "value + 1", "part", source.replace("value => value", "part => part"));
            local(path, source, "item + value", "entry", source.replace("item", "entry"));
            local(path, source, "amount\"", "quantity",
                source.replace("Row { amount }", "Row { amount: quantity }").replace("$amount", "$quantity"));
            String guarded = source.replace(".One(count) | .Two(count) if count > 1 => { count }",
                ".One(size) | .Two(size) if size > 1 => { size }");
            local(path, source, "count > 1", "size", guarded);
            local(path, source, "count) if", "size", guarded);
            local(path, source, "found }", "value_if", source.replace("found", "value_if"));
            local(path, source, "single,", "only", source.replace("single", "only"));
            local(path, source, "middle +", "center", source.replace("middle", "center"));
            local(path, source, "key +", "index", source.replace("key", "index"));
            local(path, source, "acc +", "total", source.replace("acc", "total"));
            try {
                local(path, source, "middle +", "right", source);
                throw new AssertionError("Accepted a destructuring collision");
            } catch (IOException collision) {
                if (!collision.getMessage().contains("already used")) throw collision;
            }
            if (!Files.readString(path).equals(source)) throw new AssertionError("Pattern edits leaked to disk");
            System.out.println("PASS local rename from closures, guards, or-patterns, loops and destructuring");
        } finally {
            NioFiles.deleteRecursively(root);
        }
    }

    private static void local(Path path, String source, String sample, String name, String expected) throws IOException {
        int at = source.indexOf(sample);
        if (at < 0) throw new AssertionError(sample);
        try {
            ProjectRename.plan(path.getParent(), path, at, name);
            throw new AssertionError("Treated local as a workspace declaration " + sample);
        } catch (ProjectRename.Local binding) {
            String revised = rename(path, source, at, name);
            if (!expected.equals(revised)) throw new AssertionError(sample + "\n" + revised);
        }
    }

    public static void editor(Project project, Editor editor) {
        var doc = editor.getDocument();
        String source = doc.getText();
        try {
            editor.getCaretModel().moveToOffset(source.indexOf("let result") + 5);
            var context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, editor).build();
            var handler = ExtensionPointName.<RenameHandler>create("com.intellij.renameHandler")
                .findExtension(Rename.class);
            if (handler == null || !handler.isAvailableOnDataContext(context))
                throw new AssertionError("Rename handler unavailable");
            try {
                Rename.perform(project, editor, doc.getModificationStamp() - 1, "stale");
                throw new AssertionError("Accepted stale document");
            } catch (IOException stale) {
                if (!doc.getText().equals(source)) throw new AssertionError("Modified stale document");
            }
            Rename.perform(project, editor, doc.getModificationStamp(), "published");
            if (!source.replace("result", "published").equals(doc.getText()))
                throw new AssertionError(doc.getText());
            System.out.println("PASS registered editor rename and interpolation");
        } catch (IOException error) {
            throw new AssertionError(error);
        } finally {
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, () -> doc.setText(source));
            com.intellij.psi.PsiDocumentManager.getInstance(project).commitDocument(doc);
        }
    }

    private static String rename(Path path, String source, int offset, String name) throws IOException {
        StringBuilder result = new StringBuilder(source);
        for (var edit : RenameSession.plan(path, source, offset, name).reversed())
            result.replace(edit.start(), edit.end(), edit.text());
        return result.toString();
    }
}
