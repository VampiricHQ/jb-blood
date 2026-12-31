package blood;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static blood.Declarations.Symbol;

final class CompletionTest {
    private static final String SOURCE = """
        namespace effects
        pub struct Profile { pub name: str, pub age: u64 }
        pub fn Profile.label(p: Profile) -> str { p.name }
        pub fn Profile.new() -> Profile { Profile { name: "Alice", age: 42 } }
        pub fn get_profile() -> Profile { Profile.new() }
        enum Status { Ready, Offline }
        struct Envelope<Payload> { item: Payload }
        fn Envelope.value<T: std.Clone>(e: Envelope<T>) -> T { e.item.clone() }
        fn Envelope.text(e: Envelope<str>) -> str { e.item.clone() }
        fn earlier(unrelated: Profile) { let finished = false }
        fn render(person: Profile, profiles: Vec<Profile>) {
            let alias = person
            let value = get_profile()
            let created = Profile.new()
            if true { let finished = "nested" }
        """;

    static void run(Project project, VirtualFile file) {
        for (var prefix : List.of("person.", "person.n", "person.name_1", "person.r#let")) {
            if (SemanticCompletion.memberDot(prefix, prefix.length()) != 6) throw new AssertionError(prefix);
        }
        if (SemanticCompletion.memberDot("1..x", 4) >= 0) throw new AssertionError("Range mistaken for member");
        // Use a different path from main.blood so ready() must come from a sibling.
        var sibling = file.getParent().findChild("package.blood");
        if (sibling == null) throw new AssertionError("missing sample manifest");
        var names = complete(project, sibling, "");
        require(names, "person", "alias", "value", "Profile", "get_profile", "ready", "needs");
        reject(names, "unrelated", "finished", "name", "label");
        var fn = names.stream().filter(item -> item.name().equals("get_profile")).findFirst().orElseThrow();
        if (!fn.signature().equals("()") || !fn.type().equals("Profile")) throw new AssertionError(fn);
        for (String receiver : List.of("person.na", "alias.", "value.", "created.", "profiles[0].", "get_profile().")) {
            var members = complete(project, file, receiver);
            require(members, "name", "age", "label");
            reject(members, "new", "Profile", "get_profile", "person", "for", "fn");
        }
        require(complete(project, file, "Profile."), "new");
        require(complete(project, file, "Status."), "Ready", "Offline");
        require(complete(project, file, "for profile in profiles { profile."), "name", "age");
        reject(complete(project, file, "missing."), "name", "new", "let");
        for (String suffix : List.of("profiles.map { p => p.na", "(if true { person } else { alias }).",
                                      "match value { _ => person }.la", "possibly_generic().")) {
            var members = informed(project, file, suffix, "effects.Profile");
            require(members, "name", "age", "label");
            reject(members, "new", "get_profile", "for");
        }
        String generic = """
            namespace effects
            trait Named {
                fn key(x: Self) -> str
                fn create() -> Self
            }
            fn render<T: Named + std.Show>(x: T) -> str { x.
            """;
        var bound = SemanticCompletion.complete(project, file, generic, generic.length(), "T");
        require(bound, "key");
        reject(bound, "create");
        var envelope = informed(project, file, "unknown().", "effects.Envelope<effects.Profile>");
        assertType(envelope, "value", "effects.Profile");
        assertType(envelope, "item", "effects.Profile");
        reject(envelope, "text");
        var tuple = informed(project, file, "pair().", "(std.Map<str, effects.Profile>, (u64, u8))");
        assertType(tuple, "0", "std.Map<str, effects.Profile>");
        assertType(tuple, "1", "(u64, u8)");
        // A concrete answer must supersede a conflicting syntax guess.
        reject(informed(project, file, "person.", "bool"), "name", "age", "label");
        if (!CompletionIndex.library("std", "").isEmpty()) {
            require(bound, "show");
            var map = informed(project, file, "map().", "std.Map<str, std.Vec<effects.Profile>>");
            assertType(map, "get", "std.Vec<effects.Profile>");
            assertType(map, "get_str", "std.Vec<effects.Profile>");
            reject(informed(project, file, "map().", "std.Map<u64, str>"), "get_str", "get_view_str");
            require(informed(project, file, "something().", "u64"), "leading_zeros");
            require(informed(project, file, "something().", "str"), "eq", "show", "hash");
            require(informed(project, file, "something().", "std.NonZeroU64"), "leading_zeros");
            var vec = informed(project, file, "some().", "std.Vec<effects.Profile>");
            assertSignature(vec, "map", "<U: ?Discard>", "std.Vec<effects.Profile>", "effects.Profile -> U");
            reject(vec, "eq", "sort");
            require(informed(project, file, "some().", "std.Vec<str>"), "eq", "sort");
            require(informed(project, file, "something().", "view str"), "trim", "contains");
            require(informed(project, file, "array().", "[u8; 4]"), "len", "to_str", "to_vec");
            var profiles = informed(project, file, "array().", "[effects.Profile; 1]");
            assertType(profiles, "to_vec", "Vec<effects.Profile>");
            reject(profiles, "to_str", "copy_bytes", "sort_u64");
            assertType(informed(project, file, "some().", "std.Option<effects.Profile>"), "get", "effects.Profile");
            require(complete(project, file, "std.sys.Fs."), "read_text");
            require(complete(project, file, "Option."), "Some", "None");
            require(complete(project, file, "person.name.trim()."), "contains", "len");
            require(complete(project, file, "profiles."), "get", "len", "push");
            reject(complete(project, file, "profiles."), "push_byte", "to_str");
            require(complete(project, file, "profiles.get(0)?."), "name", "age");
            require(complete(project, file, "let list = Vec.new<Profile>()\nlist[0]."), "label");
        }
        System.out.println("PASS compiler-informed members, generic signatures, scope, namespaces and siblings");
    }

    static void compiler(Project project, VirtualFile file) throws Exception {
        Path dir = Files.createTempDirectory("jb-blood-completion-");
        try {
            Files.writeString(dir.resolve("package.blood"), "Package { name: \"effects\" }\n");
            var temp = dir.resolve("main.blood");
            probe(project, file, temp, "fn render(person: Person) -> str { let x = if true { person } else { person }\nx.na<caret> }",
                "name", "str");
            probe(project, file, temp, "fn show<T: Named>(x: T) -> str { x.la<caret> }", "label", "str");
            probe(project, file, temp, "fn choose(profiles: Vec<Person>) { profiles.map { row => row.na<caret> } }",
                "name", "str");
            probe(project, file, temp, "fn demo(x: Envelope<Person>) { x.pe<caret> }", "peek", "effects.Person");
            probe(project, file, temp, "fn demo(x: Map<str, Vec<Person>>) { x.ge<caret> }", "get_str", "std.Vec<effects.Person>");
            var concrete = probe(project, file, temp, "fn again(x: Person) -> Person { x.ag<caret>() }", "again", "effects.Person");
            require(concrete, "label", "size", "eq");
            reject(concrete, "make", "pair");
            assertSignature(concrete, "again", "(x: effects.Person)");
            var abstractType = probe(project, file, temp, "fn again<T: Named + std.Clone>(x: T) -> T { x.ag<caret>() }",
                "again", "T");
            require(abstractType, "label", "size", "clone");
            reject(abstractType, "make", "eq");
            var generic = probe(project, file, temp,
                "fn render(x: Envelope<Person>) -> u64 { x.pa<caret>(x.value) }", "pair", "u64");
            assertSignature(generic, "pair", "x: effects.Envelope<effects.Person>", "other: effects.Person");
            require(generic, "describe");
            var unbound = probe(project, file, temp,
                "fn render(x: Envelope<str>) -> str { x.pe<caret>() }", "peek", "str");
            reject(unbound, "pair", "describe");
            var bounded = probe(project, file, temp,
                "fn render<X: Has<Person>>(x: X, p: Person) -> u64 { x.pa<caret>(p) }", "pair", "u64");
            assertSignature(bounded, "pair", "x: X", "other: Person");
            var refined = probe(project, file, temp, "fn bits(x: Percent) -> u64 { x.le<caret>() }", "leading_zeros", "u64");
            reject(refined, "eq");
            var self = probe(project, file, temp, """
                trait Example<Value> {
                    fn orig(x: Self, value: Value) -> u64
                    fn extra(x: Self, value: Value) -> u64 { x.or<caret>(value) }
                }
                """, "orig", "u64");
            assertSignature(self, "orig", "x: Self", "value: Value");
            String check = "namespace effects\ntype Percent = u64 where self <= 100\nfn f() { Percent.";
            var checked = ReadAction.computeBlocking(() -> SemanticCompletion.complete(project, file, check, check.length()));
            assertType(checked, "check", "std.Option<effects.Percent>");
        } finally {
            NioFiles.deleteRecursively(dir);
        }
        workspace(project);
        System.out.println("PASS Blood compiler to member completion for branches, closures, generic impls, refinements and workspace traits");
    }

    private static List<Symbol> probe(Project project, VirtualFile file, Path temp, String expression,
                                      String name, String expected) throws Exception {
        String marked = """
            namespace effects
            @derive(Eq)
            struct Person { name: str, age: u64 }
            struct Envelope<T> { value: T }
            fn Envelope.peek<T: std.Clone>(v: Envelope<T>) -> T { v.value.clone() }
            trait Named {
                fn label(x: Self) -> str
                fn again(x: Self) -> Self from {}
                fn size(x: Self) -> u64 { x.label().len() }
                fn make() -> Self
            }
            impl Named for Person {
                fn label(x: Self) -> str { x.name.clone() }
                fn again(x: Self) -> Self { x.clone() }
                fn make() -> Self { Person { name: "hi", age: 1 } }
            }
            trait Has<Value> { fn pair(x: Self, other: Value) -> u64 }
            impl<T: Named> Has<T> for Envelope<T> {
                fn pair(x: Self, other: T) -> u64 { x.value.size() + other.size() }
            }
            fn Envelope.describe<T: Named>(v: Envelope<T>) -> str { v.value.label() }
            type Percent = u64 where self <= 100
            """ + expression;
        var members = probeSource(project, file, temp, marked);
        assertType(members, name, expected);
        return members;
    }

    private static void workspace(Project project) throws Exception {
        var root = Files.createTempDirectory(Path.of(project.getBasePath()), "jb-blood-traits-");
        try {
            var app = Files.createDirectories(root.resolve("app"));
            var catalog = Files.createDirectories(root.resolve("modules/catalog"));
            Files.writeString(root.resolve("workspace.blood"), "Workspace { members: [\"app\", \"modules/*\"] }");
            Files.writeString(app.resolve("package.blood"), "Package { name: \"app\", deps: [Dep { caps: [], name: \"library\" }] }");
            Files.writeString(catalog.resolve("package.blood"), "Package { name: \"library\" }");
            Files.writeString(catalog.resolve("customer.blood"), """
                namespace catalog.data
                pub struct Person { pub name: str }
                pub struct Envelope<T> { pub value: T }
                pub trait Named {
                    fn title(x: Self) -> str
                    fn repeat(x: Self) -> Self from {}
                }
                impl Named for Person {
                    fn title(x: Self) -> str { x.name.clone() }
                    fn repeat(x: Self) -> Self { x.clone() }
                }
                pub fn Envelope.describe<T: Named>(v: Envelope<T>) -> str { v.value.title() }
                """);
            var temp = Files.writeString(app.resolve("main.blood"), "namespace app\n");
            var vfs = LocalFileSystem.getInstance();
            var file = vfs.refreshAndFindFileByNioFile(temp);
            if (file == null) throw new AssertionError("Missing completion workspace");
            var person = probeSource(project, file, temp,
                "namespace app\nfn see(x: catalog.data.Person) -> catalog.data.Person { x.re<caret>() }");
            assertType(person, "repeat", "catalog.data.Person");
            require(person, "name", "title");
            var envelope = probeSource(project, file, temp,
                "namespace app\nfn see(x: catalog.data.Envelope<catalog.data.Person>) -> str { x.de<caret>() }");
            assertType(envelope, "value", "catalog.data.Person");
            require(envelope, "describe");
            var other = probeSource(project, file, temp,
                "namespace app\nfn see(x: catalog.data.Envelope<str>) -> str { x.va<caret>.clone() }");
            reject(other, "describe");
            ReadAction.runBlocking(() -> {
                String prefix = "namespace app\nfn see() { catalog.data.";
                var members = SemanticCompletion.complete(project, file, prefix, prefix.length());
                require(members, "Envelope", "Person", "Named");
            });
        } finally {
            NioFiles.deleteRecursively(root);
        }
    }

    private static List<Symbol> probeSource(Project project, VirtualFile file, Path temp, String marked) throws Exception {
        int offset = marked.indexOf("<caret>");
        String source = marked.replace("<caret>", "");
        Files.writeString(temp, source);
        String type = CompilerTypes.receiver(temp, SemanticCompletion.memberDot(source, offset));
        if (type == null) throw new AssertionError("Missing compiler type in " + source);
        return ReadAction.computeBlocking(() -> SemanticCompletion.complete(project, file, source, offset, type));
    }

    private static void assertSignature(List<Symbol> items, String name, String... parts) {
        var member = items.stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow();
        for (String part : parts) if (!member.signature().contains(part)) throw new AssertionError(member + " expected " + part);
    }

    private static void assertType(List<Symbol> items, String name, String type) {
        require(items, name);
        var member = items.stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow();
        if (!member.type().equals(type)) throw new AssertionError(member + " expected " + type);
    }

    private static List<Symbol> informed(Project project, VirtualFile file, String suffix, String type) {
        String source = SOURCE + suffix;
        return SemanticCompletion.complete(project, file, source, source.length(), type);
    }

    private static List<Symbol> complete(Project project, VirtualFile file, String suffix) {
        String source = SOURCE + suffix;
        return SemanticCompletion.complete(project, file, source, source.length());
    }

    private static void require(List<Symbol> items, String... expected) {
        for (var name : expected) if (items.stream().noneMatch(item -> item.name().equals(name)))
            throw new AssertionError("Missing " + name + " in " + items.stream().map(Symbol::name).toList());
    }

    private static void reject(List<Symbol> items, String... excluded) {
        for (var name : excluded) if (items.stream().anyMatch(item -> item.name().equals(name)))
            throw new AssertionError("Unexpected " + name);
    }
}
