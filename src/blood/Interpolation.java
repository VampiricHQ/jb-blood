package blood;

import java.util.ArrayList;
import java.util.List;

/** Offsets are UTF-16 document offsets, excluding the dollar sign and braces. */
final class Interpolation {
    record Expression(int start, int end, boolean shorthand) {}

    static List<Expression> expressions(CharSequence text, int start, int limit) {
        if (start >= limit || text.charAt(start) != '"') return List.of();
        List<Expression> result = new ArrayList<>();
        scan(text, start, limit, 0, result);
        return result;
    }

    static int scan(CharSequence text, int start, int limit, int depth, List<Expression> result) {
        char quote = text.charAt(start);
        int i = start + 1;
        while (i < limit) {
            char ch = text.charAt(i++);
            if (ch == quote) break;
            if (ch == '\\' && i < limit) {
                i++;
                continue;
            }
            if (ch != '$' || quote != '"' || i == limit) continue;
            char next = text.charAt(i);
            if (next == '$') {
                i++;
            } else if (next == '{' && depth < 32) {
                int first = ++i;
                i = closingBrace(text, first, limit, depth + 1);
                if (result != null) result.add(new Expression(first, i, false));
                if (i < limit) i++;
            } else if (next == '_' || Character.isLetter(next)) {
                int first = i++;
                while (i < limit && (text.charAt(i) == '_' || Character.isLetterOrDigit(text.charAt(i)))) i++;
                if (result != null) result.add(new Expression(first, i, true));
            }
        }
        return i;
    }

    // Reuse the Blood lexer so braces in raw strings, nested quotes and comments are inert.
    private static int closingBrace(CharSequence text, int first, int limit, int depth) {
        Scan lexer = new Scan(depth);
        lexer.start(text, first, limit, 0);
        int braces = 0;
        while (lexer.getTokenType() != null) {
            if (lexer.getTokenType() == Scan.BRACKETS[4]) braces++;
            if (lexer.getTokenType() == Scan.BRACKETS[5]) {
                if (braces == 0) return lexer.getTokenStart();
                braces--;
            }
            lexer.advance();
        }
        return limit;
    }
}
