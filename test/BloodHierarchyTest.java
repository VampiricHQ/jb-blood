package blood;

import com.intellij.ide.hierarchy.LanguageTypeHierarchy;
import com.intellij.openapi.project.Project;
import java.util.Set;

final class BloodHierarchyTest {
    static void run(Project project) {
        if (!(LanguageTypeHierarchy.INSTANCE.forLanguage(Blood.LANGUAGE) instanceof BloodHierarchy))
            throw new AssertionError("Missing Blood type hierarchy");
        var edges = BloodHierarchy.edges("""
            namespace timeline
            @derive(Named) pub struct Post<T> { pub item: T }
            impl<T> feed.Printable<T> for Post<T> {}
            // impl Fake for Post {}
            fn fake() -> str { "impl Fake for Post" }
            """);
        if (!edges.equals(Set.of(new BloodHierarchy.Edge("timeline.Named", "timeline.Post"),
                new BloodHierarchy.Edge("feed.Printable", "timeline.Post")))) throw new AssertionError(edges);
        var contributor = new Symbols.Contributor();
        var traits = contributor.getItemsByName("Publishable", "effects.Publishable", project, false);
        var structs = contributor.getItemsByName("Article", "effects.Article", project, false);
        if (traits.length != 1 || structs.length != 1
                || !BloodHierarchy.related((Symbols.Declaration)traits[0]).equals(Set.of(structs[0]))
                || !BloodHierarchy.related((Symbols.Declaration)structs[0]).equals(Set.of(traits[0])))
            throw new AssertionError("Missing trait/struct hierarchy");
        System.out.println("PASS Blood type hierarchy");
    }
}
