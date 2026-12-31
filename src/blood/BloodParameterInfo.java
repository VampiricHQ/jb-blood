package blood;

import com.intellij.lang.parameterInfo.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;

import java.util.List;

/** Reuse the completion resolver so dot calls, free functions and static calls agree. */
public final class BloodParameterInfo implements ParameterInfoHandler<PsiElement, BloodParameterInfo.Signature>, DumbAware {
    record Signature(String name, List<String> arguments) {}
    record Call(int name, int open, int index) {}

    static Call call(BloodTokens t, int offset) {
        var reader = new Declarations(t);
        int end = t.at(offset);
        for (int i = end - 1; i >= 0; i--) {
            if (t.pair(i) >= 0 && t.pair(i) < i) { i = t.pair(i); continue; }
            if (!t.text(i).equals("(")) continue;
            int name = i - 1;
            if (t.text(name).equals(">")) {
                while (name >= 0 && i - name <= 256 && reader.afterGenerics(name) != i) name--;
                if (name < 0 || i - name > 256) continue;
                name--;
            }
            if (t.kind(name) != Scan.NAME && t.kind(name) != Scan.TYPE) continue;
            int start = name;
            while (t.text(start - 1).equals(".") && reader.name(start - 2)) start -= 2;
            if (t.text(start - 1).equals("fn")) return null;

            int index = 0;
            for (int j = i + 1; j < end; j++) {
                if (t.pair(j) > j) j = t.pair(j);
                else if (t.text(j).equals("<")) {
                    int next = reader.afterGenerics(j);
                    if (next > j && (t.text(next).equals("(") || t.text(next).equals("{"))) j = next - 1;
                } else if (t.text(j).equals(",")) index++;
            }
            return new Call(name, t.start(i), index);
        }
        return null;
    }

    static Signature resolve(Project project, VirtualFile file, BloodTokens tokens, Call call) {
        var candidates = SemanticCompletion.candidates(project, file, tokens, tokens.end(call.name()),
            null, CheckedTypes.EMPTY);
        String name = tokens.text(call.name());
        for (var item : candidates.symbols()) {
            if (!item.name().equals(name) || !item.kind().equals("fn")) continue;
            String signature = item.signature();
            int start = signature.startsWith("<") ? signature.indexOf(">(") + 1 : 0;
            if (start >= signature.length() || signature.charAt(start) != '(' || !signature.endsWith(")")) continue;
            var args = Declarations.splitTypes(signature.substring(start + 1, signature.length() - 1));
            if (candidates.instance() && !args.isEmpty()) args.remove(0);
            return new Signature(name + signature.substring(0, start), args);
        }
        return null;
    }

    public PsiElement findElementForParameterInfo(CreateParameterInfoContext context) {
        var file = context.getFile();
        var tokens = new BloodTokens(file.getViewProvider().getContents());
        var call = call(tokens, context.getOffset());
        if (call == null) return null;
        var signature = resolve(context.getProject(), file.getVirtualFile(), tokens, call);
        if (signature == null) return null;
        context.setItemsToShow(new Object[] { signature });
        return file.findElementAt(call.open());
    }

    public void showParameterInfo(PsiElement owner, CreateParameterInfoContext context) {
        context.showHint(owner, owner.getTextOffset(), this);
    }

    public PsiElement findElementForUpdatingParameterInfo(UpdateParameterInfoContext context) {
        var file = context.getFile();
        var call = call(new BloodTokens(file.getViewProvider().getContents()), context.getOffset());
        if (call == null || call.open() != context.getParameterListStart()) return null;
        context.setCurrentParameter(call.index());
        return file.findElementAt(call.open());
    }

    public void updateParameterInfo(PsiElement owner, UpdateParameterInfoContext context) {
        if (owner.getTextOffset() != context.getParameterListStart()) context.removeHint();
        else context.setParameterOwner(owner);
    }

    public void updateUI(Signature signature, ParameterInfoUIContext context) {
        var text = new StringBuilder(signature.name()).append('(');
        int start = -1, end = -1;
        for (int i = 0; i < signature.arguments().size(); i++) {
            if (i > 0) text.append(", ");
            if (i == context.getCurrentParameterIndex()) start = text.length();
            text.append(signature.arguments().get(i));
            if (i == context.getCurrentParameterIndex()) end = text.length();
        }
        context.setupUIComponentPresentation(text.append(')').toString(), start, end, false, false, false,
            context.getDefaultParameterColor());
    }
}
