package blood;

import com.intellij.extapi.psi.*;
import com.intellij.lang.*;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.fileTypes.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.tree.*;
import static com.intellij.openapi.editor.DefaultLanguageHighlighterColors.*;

public final class Syntax implements ParserDefinition {
    private static final IFileElementType ROOT = new IFileElementType(Blood.LANGUAGE);
    public IFileElementType getFileNodeType() { return ROOT; }
    public Lexer createLexer(Project project) { return new Scan(); }
    public TokenSet getCommentTokens() { return TokenSet.create(Scan.COMMENT); }
    public TokenSet getStringLiteralElements() { return TokenSet.create(Scan.STRING); }
    public PsiElement createElement(ASTNode node) { return new Symbols.Declaration(node); }
    public PsiFile createFile(FileViewProvider provider) {
        return new PsiFileBase(provider, Blood.LANGUAGE) {
            public FileType getFileType() { return Blood.INSTANCE; }
        };
    }

    public PsiParser createParser(Project project) {
        return (root, builder) -> {
            var file = builder.mark();
            for (var header : Symbols.headers(builder.getOriginalText())) {
                while (!builder.eof() && builder.getCurrentOffset() < header.start()) builder.advanceLexer();
                var declaration = builder.mark();
                while (!builder.eof() && builder.getCurrentOffset() < header.end()) builder.advanceLexer();
                declaration.done(Symbols.DECLARATION);
            }
            while (!builder.eof()) builder.advanceLexer();
            file.done(root);
            return builder.getTreeBuilt();
        };
    }

    public static final class Colors extends SyntaxHighlighterFactory {
        public SyntaxHighlighter getSyntaxHighlighter(Project project, VirtualFile file) {
            return new SyntaxHighlighterBase() {
                public Lexer getHighlightingLexer() { return StringLayer.highlighter(); }
                public TextAttributesKey[] getTokenHighlights(IElementType token) {
                    if (token == Scan.WORD) return pack(KEYWORD);
                    if (token == Scan.TYPE) return pack(CLASS_NAME);
                    if (token == Scan.COMMENT) return pack(LINE_COMMENT);
                    if (token == Scan.STRING) return pack(STRING);
                    if (token == StringLayer.MARKER) return pack(VALID_STRING_ESCAPE);
                    if (token == Scan.NUMBER) return pack(NUMBER);
                    if (token == Scan.ANNOTATION) return pack(METADATA);
                    if (token == Scan.OP) return pack(OPERATION_SIGN);
                    return TextAttributesKey.EMPTY_ARRAY;
                }
            };
        }
    }

    public static final class Comments implements Commenter {
        public String getLineCommentPrefix() { return "//"; }
        public String getBlockCommentPrefix() { return null; }
        public String getBlockCommentSuffix() { return null; }
        public String getCommentedBlockCommentPrefix() { return null; }
        public String getCommentedBlockCommentSuffix() { return null; }
    }

    public static final class Braces implements PairedBraceMatcher {
        public BracePair[] getPairs() {
            var b = Scan.BRACKETS;
            return new BracePair[]{new BracePair(b[0], b[1], false),
                new BracePair(b[2], b[3], false), new BracePair(b[4], b[5], true)};
        }
        public boolean isPairedBracesAllowedBeforeType(IElementType left, IElementType context) {
            return context == null || context == TokenType.WHITE_SPACE || context == Scan.OP
                || context == Scan.BRACKETS[1] || context == Scan.BRACKETS[3] || context == Scan.BRACKETS[5];
        }
        public int getCodeConstructStart(PsiFile file, int offset) { return offset; }
    }
}
