package blood;

import com.intellij.openapi.util.io.NioFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** All expected types below come from blood check, without the completion declaration cache. */
final class CompilerTypesTest {
    private static final String SOURCE = """
        namespace effects
        pub struct Profile { name: str }
        fn id<T: std.Clone>(p: T) -> T { p.clone() }
        fn apply<T, U>(p: T, f: T -> U from { f }) -> U { f(p) }
        fn render(flag: bool, person: Profile) -> str {
            let picked = if flag { person } else { person.clone() }
            let record = id(picked)
            let rendered = apply(record) { item => item.name }
            rendered
        }
        fn count() -> i16 { let total = 1; total + 2i16 }
        fn people() -> Vec<Profile> { Vec.new() }
        fn maybe() -> i16 {
            let key: Option<i16> = .Some(1)
            let .Some(found) = key else { return 0 }
            let (flag, amount) = (true, found)
            if flag { amount } else { 0 }
        }
        """;

    static void run() throws Exception {
        Path root = Files.createTempDirectory("jb-blood-types-");
        try {
            var pkg = root.resolve("package.blood");
            Files.writeString(pkg, "Package { name: \"effects\" }\n");
            var file = Files.writeString(root.resolve("main.blood"), SOURCE);
            String profile = "effects.Profile";
            expect(profile, CompilerTypes.at(file, SOURCE.indexOf("person:") + 2));
            expect(profile, CompilerTypes.at(file, SOURCE.indexOf("record =") + 1));
            expect(profile, CompilerTypes.at(file, SOURCE.indexOf("item =>") + 1));
            expect("str", CompilerTypes.at(file, SOURCE.indexOf("apply(record)")));
            expect("i16", CompilerTypes.at(file, SOURCE.indexOf("total =") + 1));
            expect("i16", CompilerTypes.at(file, SOURCE.indexOf("1;")));
            String constructor = "Vec.new()";
            int from = SOURCE.indexOf(constructor);
            expect("std.Vec<effects.Profile>", CompilerTypes.expression(file, from, from + constructor.length()));
            expect("std.Vec<effects.Profile>", CompilerTypes.at(file, SOURCE.indexOf("new()")));
            expect("std.Option<i16>", CompilerTypes.at(file, SOURCE.indexOf("Some(1)")));
            expect("i16", CompilerTypes.at(file, SOURCE.indexOf("found)")));
            expect("i16", CompilerTypes.at(file, SOURCE.indexOf("amount)")));
            expect(SOURCE, Files.readString(file));

            receiver(file, SOURCE.replace("item.name", "item.na"), "item.", profile);
            receiver(file, SOURCE.replace("item.name", "item."), "item.", profile);
            receiver(file, SOURCE.replace("item.name", "id(item)."), "id(item).", profile);
            receiver(file, SOURCE.replace("item.name", "item.name."), "item.name.", "str");
            receiver(file, SOURCE + "fn unfinished() { people().", "people().", "std.Vec<effects.Profile>");
            receiver(file, SOURCE + "fn pair() { let values = (true, 3i16); values. }", "values.", "(bool, i16)");
            receiver(file, SOURCE + "fn unknown() { missing. }", "missing.", null);
            receiver(file, SOURCE + "fn static_type() { Profile. }", "Profile.", null);

            var app = Files.createDirectory(root.resolve("app"));
            var lib = Files.createDirectory(root.resolve("lib"));
            Files.move(pkg, lib.resolve("package.blood"));
            Files.move(file, lib.resolve("main.blood"));
            Files.writeString(lib.resolve("main.blood"), SOURCE);
            Files.writeString(root.resolve("workspace.blood"), "Workspace { members: [\"app\", \"lib\"] }\n");
            Files.writeString(app.resolve("package.blood"), "Package { name: \"app\", deps: [Dep { name: \"effects\" }] }\n");
            receiver(app.resolve("main.blood"), """
                namespace app
                fn earlier() -> bool { "an unrelated type error" }
                fn example(p: effects.Profile) -> str {
                    let _label = "🍁"; let selected = if true { p } else { p.clone() }
                    selected.
                }
                """, "selected.", profile);
        } finally {
            NioFiles.deleteRecursively(root);
        }
        System.out.println("PASS compiler inference for context, generics, closures, branches and workspace receivers");
    }

    private static void receiver(Path file, String code, String prefix, String expected) throws Exception {
        Files.writeString(file, code);
        int dot = code.lastIndexOf(prefix) + prefix.length() - 1;
        expect(expected, CompilerTypes.receiver(file, dot));
        expect(code, Files.readString(file));
    }

    private static void expect(String expected, String actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
