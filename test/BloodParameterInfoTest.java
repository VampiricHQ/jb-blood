package blood;

import com.intellij.lang.parameterInfo.LanguageParameterInfo;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import java.util.List;

final class BloodParameterInfoTest {
    static void run(Project project, VirtualFile file) {
        if (LanguageParameterInfo.INSTANCE.allForLanguage(Blood.LANGUAGE).stream()
                .noneMatch(BloodParameterInfo.class::isInstance)) throw new AssertionError("Blood parameter handler");
        String source = """
            namespace effects
            struct Item { id: i32 }
            fn Item.label(item: Item, text: str, flags: Map<str, bool>) -> str { text }
            fn pair<T, U>(left: T, right: U) -> U { right }
            fn run(item: Item) {
            """;
        check(project, file, source + "item.label(pair<i32, str>(1, \"a,b\"), ", 1, "text: str", "flags: Map<str, bool>");
        check(project, file, source + "Item.label(item, ", 1, "item: Item", "text: str", "flags: Map<str, bool>");
        check(project, file, source + "item.label(pair<i32, str>(1, ", 1, "left: T", "right: U");
        check(project, file, source + "should_run(", 0, "value: bool");
        for (String text : List.of("fn Item.label(item: ", "fn f<T>(a: ", "fn test() { should_run(true)", "// fn bad("))
            if (BloodParameterInfo.call(new BloodTokens(text), text.length()) != null) throw new AssertionError(text);
        System.out.println("PASS Blood call parameter info");
    }

    private static void check(Project project, VirtualFile file, String source, int index, String... expected) {
        var tokens = new BloodTokens(source);
        var call = BloodParameterInfo.call(tokens, source.length());
        if (call == null || call.index() != index) throw new AssertionError("Bad argument index in " + source);
        var signature = BloodParameterInfo.resolve(project, file, tokens, call);
        if (signature == null || !signature.arguments().equals(List.of(expected)))
            throw new AssertionError("Incorrect signature " + signature + " in " + source);
    }
}
