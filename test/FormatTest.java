package blood;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFileFactory;
import com.intellij.psi.codeStyle.CodeStyleManager;

final class FormatTest {
    static void run(Project project) {
        String raw = """
            namespace store
            fn check(x:str,y: u8)->str{
            let msg="Hi ${x.replace("}", "{")}"
            if y >= 1 && y != 2{
              return msg // keep } and {
            }
            for i in 0..=y { assert i <= y }
            let fallback = r#"a
             { still raw }"#
            fallback
            }
            """;
        String expected = """
            namespace store
            fn check(x: str, y: u8) -> str {
                let msg = "Hi ${x.replace("}", "{")}"
                if y >= 1 && y != 2 {
                    return msg // keep } and {
                }
                for i in 0..=y { assert i <= y }
                let fallback = r#"a
             { still raw }"#
                fallback
            }
            """;
        var file = PsiFileFactory.getInstance(project).createFileFromText("format.blood", Blood.INSTANCE, raw);
        WriteCommandAction.runWriteCommandAction(project, () -> {
            for (int pass = 0; pass < 2; pass++) {
                CodeStyleManager.getInstance(project).reformatText(file, 0, file.getTextLength());
                if (!file.getText().equals(expected)) throw new AssertionError("format pass " + pass + "\n" + file.getText());
            }
        });
        System.out.println("PASS Reformat Code, nested interpolation, multiline raw strings and idempotence");
    }
}
