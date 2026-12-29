package blood;

import com.intellij.lexer.LayeredLexer;
import com.intellij.lexer.Lexer;
import com.intellij.lexer.LexerBase;
import com.intellij.psi.tree.IElementType;
import java.util.ArrayList;
import java.util.List;

/** Split interpolations only for painting. The parser and formatter still see one literal. */
final class StringLayer extends LexerBase {
    static final IElementType MARKER = new IElementType("interpolation", Blood.LANGUAGE);

    static Lexer highlighter() {
        var lexer = new LayeredLexer(new Scan());
        lexer.registerLayer(new StringLayer(), Scan.STRING);
        return lexer;
    }

    private record Piece(int start, IElementType type) {}
    private final List<Piece> pieces = new ArrayList<>();
    private CharSequence text;
    private int current, limit;

    @Override
    public void start(CharSequence source, int start, int end, int state) {
        current = 0;
        limit = end;
        text = source;
        pieces.clear();
        int cursor = start;
        for (var expression : Interpolation.expressions(source, start, end)) {
            int marker = expression.start() - (expression.shorthand() ? 1 : 2);
            if (marker > cursor) pieces.add(new Piece(cursor, Scan.STRING));
            pieces.add(new Piece(marker, MARKER));
            cursor = expression.end();
            if (expression.shorthand()) continue;
            var code = new Scan();
            code.start(source, expression.start(), cursor, 0);
            while (code.getTokenType() != null) {
                pieces.add(new Piece(code.getTokenStart(), code.getTokenType()));
                code.advance();
            }
            if (cursor < end) pieces.add(new Piece(cursor++, MARKER));
        }
        if (cursor < end) pieces.add(new Piece(cursor, Scan.STRING));
    }

    public int getState() { return 0; }
    public IElementType getTokenType() { return current < pieces.size() ? pieces.get(current).type() : null; }
    public int getTokenStart() { return current < pieces.size() ? pieces.get(current).start() : limit; }
    public int getTokenEnd() { return current + 1 < pieces.size() ? pieces.get(current + 1).start() : limit; }
    public CharSequence getBufferSequence() { return text; }
    public int getBufferEnd() { return limit; }
    public void advance() { current++; }
}
