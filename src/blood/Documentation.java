package blood;

import com.intellij.model.Pointer;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.platform.backend.documentation.*;
import com.intellij.platform.backend.presentation.TargetPresentation;
import com.intellij.psi.PsiFile;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Headless clients can ask for documentation without ever opening an LSP editor. */
public final class Documentation implements DocumentationTargetProvider {
    public List<DocumentationTarget> documentationTargets(PsiFile file, int offset) {
        if (file.getLanguage() != Blood.LANGUAGE) return List.of();
        var leaf = file.findElementAt(offset);
        if (leaf != null && leaf.getParent() instanceof Symbols.Declaration declaration) {
            leaf = declaration.getNameIdentifier();
            offset = leaf.getTextOffset();
        }
        if (leaf == null || leaf.getNode().getElementType() != Scan.NAME
            && leaf.getNode().getElementType() != Scan.TYPE) return List.of();
        var input = BloodWorkspace.capture(file.getProject(), file.getVirtualFile());
        return input == null ? List.of() : List.of(new Target(input, offset, leaf.getText()));
    }

    private record Target(BloodWorkspace.Input input, int offset, String name) implements DocumentationTarget {
        public Pointer<Target> createPointer() { return () -> input.stale().getAsBoolean() ? null : this; }
        public TargetPresentation computePresentation() { return TargetPresentation.builder(name).presentation(); }
        public DocumentationResult computeDocumentation() {
            return DocumentationResult.asyncDocumentation(() -> {
                var text = input.buffers().get(input.file()).toString();
                try (var copy = BloodWorkspace.mirror(input, BloodWorkspace.read(input, false))) {
                    String hover = ProjectSymbols.query(copy.root(), System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                        session -> {
                            session.open(copy.file(), text);
                            return session.hover(copy.file(), text, offset);
                        });
                    input.checkCurrent();
                    return hover == null ? null : DocumentationResult.documentation(
                        "<pre>" + StringUtil.escapeXmlEntities(hover) + "</pre>");
                } catch (IOException unavailable) {
                    return null;
                }
            });
        }
    }
}
