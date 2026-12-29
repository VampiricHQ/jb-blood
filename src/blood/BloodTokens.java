package blood;

import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Offsets are UTF-16 editor offsets. Quoted strings are opaque and comments are skipped. */
final class BloodTokens {
    private static final class Token {
        final IElementType kind;
        final int start, end;
        int pair = -1;

        Token(IElementType kind, int start, int end) {
            this.kind = kind;
            this.start = start;
            this.end = end;
        }
    }

    private final CharSequence source;
    private final List<Token> tokens = new ArrayList<>();

    BloodTokens(CharSequence source) {
        this.source = source;
        var open = new ArrayDeque<Integer>();
        var lexer = new Scan();
        lexer.start(source);
        for (; lexer.getTokenType() != null; lexer.advance()) {
            var kind = lexer.getTokenType();
            if (kind == TokenType.WHITE_SPACE || kind == Scan.COMMENT) continue;
            var token = new Token(kind, lexer.getTokenStart(), lexer.getTokenEnd());
            int i = size();
            tokens.add(token);
            if (token.end - token.start != 1) continue;
            int bracket = Scan.PAIRS.indexOf(source.charAt(token.start));
            if (bracket < 0) continue;
            if (bracket % 2 == 0) {
                open.push(i);
            } else if (!open.isEmpty() && kind(open.peek()) == Scan.BRACKETS[bracket - 1]) {
                token.pair = open.pop();
                tokens.get(token.pair).pair = i;
            }
        }
    }

    String span(int first, int last) { return source.subSequence(start(first), end(last)).toString(); }
    int size() { return tokens.size(); }
    int start(int i) { return tokens.get(i).start; }
    int end(int i) { return tokens.get(i).end; }
    int pair(int i) { return i < 0 || i >= size() ? -1 : tokens.get(i).pair; }
    IElementType kind(int i) { return i < 0 || i >= size() ? null : tokens.get(i).kind; }
    String text(int i) {
        return i < 0 || i >= size() ? "" : source.subSequence(start(i), end(i)).toString();
    }

    /** First token whose end is after offset, or size() at EOF. */
    int at(int offset) {
        int low = 0, high = size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (end(mid) <= offset) low = mid + 1;
            else high = mid;
        }
        return low;
    }
}
