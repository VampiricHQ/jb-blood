package blood;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.vfs.VirtualFile;
import java.nio.file.Files;
import java.nio.file.Path;

/** Assert on raw, unmodified compiler output. The diagnostic fallback cannot satisfy these checks. */
final class CheckedTypesTest {
    private static final String CODE = """
        namespace effects
        pub struct Person { pub name: str }
        fn choose<T: std.Clone>(item: T) -> T { item.clone() }
        fn apply<T, U>(p: T, f: T -> U from { f }) -> U { f(p) }
        fn render(flag: bool, person: Person) -> str {
            let _label = "🍁"
            let picked = if flag { person } else { person.clone() }
            let record = choose(picked)
            let rendered = apply(record) { item => item.name }
            rendered
        }
        fn count() -> i16 { let total = 1; total + 2i16 }
        fn people() -> Vec<Person> { Vec.new() }
        fn summary(age: i16, p: Person) -> str { "🍁 $age ${p.name} ${age + 1i16}" }
        """;

    static void run(Project project, VirtualFile file) throws Exception {
        if (!CheckedTypes.supportsBundledChecker("Linux", "amd64")
                || !CheckedTypes.supportsBundledChecker("Linux", "x86_64")
                || CheckedTypes.supportsBundledChecker("Linux", "aarch64")
                || CheckedTypes.supportsBundledChecker("Mac OS X", "x86_64")
                || CheckedTypes.supportsBundledChecker("Windows 11", "amd64"))
            throw new AssertionError("Wrong native Blood checker platform");
        if (!CheckedTypes.available()) {
            if ("1".equals(System.getenv("JB_BLOOD_PORTABLE"))
                    || !Toolchains.version(file.getParent().toNioPath()).equals("0.0.24")) return;
            throw new AssertionError("Missing bundled native Blood compiler");
        }
        Path temp = Files.createTempDirectory("jb-blood-table-");
        try {
            Files.writeString(temp.resolve("package.blood"), "Package { name: \"effects\" }\n");
            Path target = Files.writeString(temp.resolve("main.blood"), CODE);
            var original = Files.getLastModifiedTime(target);
            var table = CheckedTypes.read(target, CODE);
            var tokens = new BloodTokens(CODE);
            String person = "effects.Person";
            expect("T", table.at(tokens, CODE.indexOf("item.clone")));
            expect("i16", table.at(tokens, CODE.indexOf("1;")));
            expect(person, table.local(CODE.indexOf("picked"), "picked"));
            expect(person, table.at(tokens, CODE.indexOf("record =")));
            expect(person, table.at(tokens, CODE.indexOf("item =>")));
            expect(person, table.receiver(CODE, CODE.indexOf(".name")));
            expect("str", table.at(tokens, CODE.indexOf(".name") + 2));
            exact(table, "if flag { person } else { person.clone() }", person);
            exact(table, "choose(picked)", person);
            exact(table, "apply(record) { item => item.name }", "str");
            exact(table, "total + 2i16", "i16");
            exact(table, "Vec.new()", "std.Vec<effects.Person>");
            int age = CODE.indexOf("$age") + 1;
            expect("i16", table.at(tokens, age));
            expect("i16", CompilerTypes.expression(target, table, age, age + 3));
            expect(person, table.at(tokens, CODE.indexOf("p.name")));
            expect("i16", table.at(tokens, CODE.indexOf("age +")));
            expect("str", table.at(tokens, CODE.indexOf("🍁 $age")));
            int caret = CODE.indexOf("rendered\n}");
            var items = ReadAction.computeBlocking(() ->
                SemanticCompletion.complete(project, file, CODE, caret, null, table));
            expect(person, items.stream().filter(item -> item.name().equals("picked")).findFirst().orElseThrow().type());
            if (!Files.getLastModifiedTime(target).equals(original) || !CODE.equals(Files.readString(target)))
                throw new AssertionError("The compiler table request modified the source");
            System.out.println("PASS native Blood expression and local types on unchanged source, Unicode spans and completion");
        } finally {
            NioFiles.deleteRecursively(temp);
        }
    }

    private static void exact(CheckedTypes table, String expression, String expected) {
        int start = CODE.indexOf(expression);
        expect(expected, table.expression(start, start + expression.length()));
    }

    private static void expect(String expected, String result) {
        if (!expected.equals(result)) throw new AssertionError("Native compiler expected " + expected + ", got " + result);
    }
}
