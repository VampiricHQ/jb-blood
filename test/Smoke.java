package blood;

import com.intellij.openapi.application.*;
import com.intellij.openapi.fileTypes.*;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.psi.PsiFileFactory;
import com.intellij.execution.process.CapturingProcessHandler;
import java.util.List;
import java.nio.file.*;

public final class Smoke implements ApplicationStarter {
    public int getRequiredModality() { return NOT_IN_EDT; }
    public boolean isHeadless() { return java.awt.GraphicsEnvironment.isHeadless(); }
    public void main(List<String> args) {
        try {
            Path path = Path.of(args.get(1));
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            if (file == null || file.getFileType() != Blood.INSTANCE) throw new AssertionError("file type");
            var project = ProjectManager.getInstance().getDefaultProject();
            var providers = com.intellij.openapi.extensions.ExtensionPointName
                .<com.intellij.platform.lsp.api.LspIntegrationProvider>create("com.intellij.platform.lsp.integrationProvider");
            if (providers.findExtension(Server.class) == null) throw new AssertionError("LSP registration");
            String source = Files.readString(path);
            ReadAction.run(() -> {
                var psi = PsiFileFactory.getInstance(project).createFileFromText("main.blood", Blood.INSTANCE, source);
                if (psi.getLanguage() != Blood.LANGUAGE || !psi.getText().equals(source)) throw new AssertionError("PSI");
                var colors = SyntaxHighlighterFactory.getSyntaxHighlighter(Blood.LANGUAGE, project, file);
                HighlightTest.run(colors);
                var lexer = colors.getHighlightingLexer();
                lexer.start(source);
                int words = 0;
                while (lexer.getTokenType() != null) {
                    if (lexer.getTokenType() == Scan.WORD && colors.getTokenHighlights(Scan.WORD).length > 0) words++;
                    lexer.advance();
                }
                if (words < 3) throw new AssertionError("highlighting");
            });
            var output = new CapturingProcessHandler(Lint.command(file)).runProcess(30000);
            String report = output.getStdout() + output.getStderr();
            if (output.getExitCode() != 1 || !report.contains("unused_local")) throw new AssertionError(report);
            if (Lint.locations(project, file).applyFilter(report, report.length()) == null)
                throw new AssertionError("missing diagnostic link");
            RenameTest.run(path);
            LiveLintTest.run(path);
            CompilerTypesTest.run();
            ProjectRenameTest.run();
            WorkspaceMembersTest.run();
            EditorTest.run(path.getParent().getParent(), file);
            System.out.println("BLOOD PASS " + report);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
