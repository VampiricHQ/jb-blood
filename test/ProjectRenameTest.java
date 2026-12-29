package blood;

import com.intellij.openapi.util.io.NioFiles;
import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.Map;

/** Exercise the installed compiler, not a mock index. Every operation starts on the same mirror. */
final class ProjectRenameTest {
    private static final String DEFINITIONS = """
        namespace catalog
        pub struct Item { pub price: u64 }
        pub fn Item.total(item: Item) -> u64 { item.price }
        pub fn make(price: u64) -> Item { Item { price } }
        pub const DEFAULT: u64 = 3
        pub enum State { Ready, Sent }
        pub struct Box<T> { pub contents: T }
        """;
    private static final String CALLER = """
        namespace app
        pub struct Other { pub price: u64 }
        pub fn Other.total(other: Other) -> u64 { other.price }
        pub fn make(price: u64) -> Other { Other { price } }
        pub fn describe() -> str {
            let row = catalog.make(catalog.DEFAULT)
            let fixed = catalog.Item { price: 1 }
            let local = make(1)
            let text = r#"catalog.make(2) row.price"#
            // catalog.make(3) row.total()
            "🍁 make ${row.total()} ${fixed.price} ${local.total()} ${catalog.Item.total(row)}"
        }
        pub fn current() -> catalog.State { .Ready }
        pub fn explicit() -> catalog.Box<u64> { catalog.Box<u64> { contents: 1 } }
        pub fn implicit() -> catalog.Box<u64> { .{ contents: 2 } }
        pub fn wrapped(contents: u64) -> catalog.Box<u64> { .{ contents } }
        pub fn local() -> Other { .{ price: 3 } }
        pub fn update(mut row: catalog.Item) {
            row.price = 10
            row.price += 3
        }
        """;

    static void run() throws Exception {
        Path root = Files.createTempDirectory("jb-blood rename ");
        try {
            Files.writeString(root.resolve("workspace.blood"), "Workspace { members: [\"catalog\", \"app\"] }");
            Path lib = Files.createDirectory(root.resolve("catalog"));
            Path app = Files.createDirectory(root.resolve("app"));
            Files.writeString(lib.resolve("package.blood"), "Package { name: \"catalog\" }");
            Files.writeString(app.resolve("package.blood"),
                "Package { name: \"app\", deps: [Dep { name: \"catalog\" }] }");
            Path defs = Files.writeString(lib.resolve("items.blood"), DEFINITIONS);
            Path caller = Files.writeString(app.resolve("main.blood"), CALLER);
            Path test = Files.writeString(lib.resolve("items_tests.blood"),
                "namespace catalog\ntest \"make an item\" { assert make(1).total() == 1 }\n");
            Path copy = Files.createDirectory(root.resolve("unrelated"));
            Files.writeString(copy.resolve("items.blood"), DEFINITIONS);

            var functions = ProjectRename.plan(root, caller, CALLER.indexOf("make(catalog"), "create");
            expect(functions, defs, DEFINITIONS.replace("fn make(", "fn create("));
            expect(functions, caller, CALLER.replace("catalog.make(catalog", "catalog.create(catalog"));
            expect(functions, test, Files.readString(test).replace("assert make", "assert create"));
            if (functions.size() != 3) throw new AssertionError("Affected unrelated files " + functions);

            var methods = ProjectRename.plan(root, defs, DEFINITIONS.indexOf("total"), "sum");
            expect(methods, caller, CALLER.replace("row.total()}", "row.sum()}").replace("Item.total(row)", "Item.sum(row)"));
            expect(methods, test, Files.readString(test).replace("total()", "sum()"));

            var types = ProjectRename.plan(root, defs, DEFINITIONS.indexOf("Item"), "Product");
            expect(types, defs, DEFINITIONS.replace("Item", "Product"));
            expect(types, caller, CALLER.replace("catalog.Item", "catalog.Product"));

            var fields = ProjectRename.plan(root, defs, DEFINITIONS.indexOf("price"), "cost");
            expect(fields, defs, DEFINITIONS.replace("pub price", "pub cost").replace("item.price", "item.cost")
                .replace("Item { price }", "Item { cost: price }"));
            expect(fields, caller, CALLER.replace("catalog.Item { price:", "catalog.Item { cost:")
                .replace("fixed.price", "fixed.cost").replace("row.price =", "row.cost =").replace("row.price +=", "row.cost +="));
            var generic = ProjectRename.plan(root, caller, CALLER.indexOf("contents: 2"), "value");
            expect(generic, defs, DEFINITIONS.replace("pub contents", "pub value"));
            expect(generic, caller, CALLER.replace("{ contents:", "{ value:").replace("{ contents }", "{ value: contents }"));
            var variants = ProjectRename.plan(root, caller, CALLER.indexOf("Ready"), "Prepared");
            expect(variants, defs, DEFINITIONS.replace("Ready", "Prepared"));
            expect(variants, caller, CALLER.replace("Ready", "Prepared"));

            try {
                ProjectRename.plan(root, defs, DEFINITIONS.indexOf("Ready"), "Sent");
                throw new AssertionError("Accepted duplicate variant");
            } catch (IOException expected) {
                if (expected instanceof ProjectRename.Local) throw expected;
            }
            if (!Files.readString(defs).equals(DEFINITIONS) || !Files.readString(caller).equals(CALLER))
                throw new AssertionError("Preview leaked edits");
            System.out.println("PASS project rename across packages, tests, interpolations, fields, variants and conflicts");
            operations(root, lib, app);
            shorthand(root, lib);
        } finally {
            NioFiles.deleteRecursively(root);
        }
    }

    private static void shorthand(Path root, Path lib) throws IOException {
        String source = """
            namespace catalog
            pub const amount: u64 = 3
            pub struct Row { pub amount: u64 = 0, pub cost: u64 = 0 }
            pub fn value() -> Row { Row { amount } }
            pub fn inferred() -> Row { .{ amount } }
            pub fn explicit_value() -> Row {
                Row {
                    amount: // keep this label
                        amount
                }
            }
            """;
        Path file = Files.writeString(lib.resolve("shorthand.blood"), source);
        var edits = ProjectRename.plan(root, file, source.indexOf("amount"), "cost");
        expect(edits, file, source.replace("const amount", "const cost")
            .replace("{ amount }", "{ amount: cost }").replace("        amount\n", "        cost\n"));
        System.out.println("PASS constant rename preserves explicit and shorthand field labels with defaults");
    }

    private static void operations(Path root, Path lib, Path app) throws IOException {
        String api = """
            namespace catalog
            pub service Clock { fn read() -> u64 }
            pub service Counter { fn read() -> u64 }
            pub service Reset { fn reset() }
            pub trait Reading { fn read(it: Self) -> u64 }
            pub trait Size { fn read(it: Self) -> u64 }
            """;
        String bodies = """
            namespace app
            pub layer Fixed: catalog.Clock { fn read() -> u64 { 1 } }
            pub layer Both: catalog.Reset, catalog.Clock {
                fn reset() {}
                fn read() -> u64 { 2 }
            }
            pub layer Latest: catalog.Counter { fn read() -> u64 { 3 } }
            pub struct Tag {}
            pub struct Line {}
            pub struct Spare { pub read: u64 }
            pub struct Extra {}
            pub fn Extra.read(x: Extra) -> u64 { 10 }
            impl catalog.Reading for Tag { fn read(x: Tag) -> u64 { 4 } }
            impl catalog.Size for Line { fn read(x: Line) -> u64 { 5 } }
            pub fn measure() -> u64 needs { catalog.Clock, catalog.Counter } {
                catalog.Clock.read() + catalog.Counter.read()
            }
            pub fn sample(t: Tag, l: Line, x: Extra, y: Spare) -> u64 {
                t.read() + catalog.Reading.read(t) + l.read() + x.read() + y.read
            }
            pub fn generic<T: catalog.Reading>(it: T) -> u64 { it.read() }
            """;
        Path contracts = Files.writeString(lib.resolve("ports.blood"), api);
        Path implementations = Files.writeString(app.resolve("operations.blood"), bodies);
        var service = ProjectRename.plan(root, contracts, api.indexOf("read()"), "now");
        expect(service, contracts, api.replace("Clock { fn read", "Clock { fn now"));
        expect(service, implementations, bodies.replace("Clock { fn read", "Clock { fn now")
            .replace("read() -> u64 { 2", "now() -> u64 { 2").replace("Clock.read()", "Clock.now()"));
        if (!service.equals(ProjectRename.plan(root, implementations, bodies.indexOf("read() -> u64 { 2"), "now")))
            throw new AssertionError("The second service on a layer resolved to a different signature");
        var trait = ProjectRename.plan(root, implementations, bodies.indexOf("read(x: Tag"), "inspect");
        expect(trait, contracts, api.replace("Reading { fn read", "Reading { fn inspect"));
        expect(trait, implementations, bodies.replace("fn read(x: Tag", "fn inspect(x: Tag")
            .replace("t.read()", "t.inspect()").replace("Reading.read(t)", "Reading.inspect(t)"));
        if (!trait.equals(ProjectRename.plan(root, implementations, bodies.indexOf("read(t)"), "inspect")))
            throw new AssertionError("The qualified trait call and implementation resolved differently");
        if (service.size() != 2 || trait.size() != 2) throw new AssertionError("Changed unrelated files");
        System.out.println("PASS trait and service rename from signature, impl, multi-service layer and qualified call");
    }

    private static void expect(Map<Path, List<RenamePlan.Edit>> plan, Path file, String expected) throws IOException {
        var text = new StringBuilder(Files.readString(file));
        for (var change : plan.getOrDefault(file, List.of()).reversed()) {
            text.replace(change.start(), change.end(), change.text());
        }
        if (!expected.contentEquals(text)) throw new AssertionError(file + "\nExpected:\n" + expected + "\nActual:\n" + text);
    }
}
