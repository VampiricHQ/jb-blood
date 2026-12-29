package blood;

import com.intellij.lexer.LexerBase;
import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import java.util.Set;
import java.util.regex.Pattern;

final class Scan extends LexerBase {
    static final Set<String> WORDS = Set.of(("needs fails fail provide service layer resume try catch " +
        "defer errdefer from requires ensures handle pub priv fn struct enum trait impl type namespace " +
        "const mut move view linear region match let in for is if else loop while continue return break as " +
        "where extern default assert test unsafe union self true false None").split(" "));
    static final Set<String> TYPES = Set.of("u8 u16 u32 u64 i8 i16 i32 i64 f32 f64 bool str buf".split(" "));
    private static IElementType token(String name) { return new IElementType(name, Blood.LANGUAGE); }
    static final IElementType WORD = token("keyword"), NAME = token("name"), TYPE = token("type"),
        COMMENT = token("comment"), STRING = token("string"), NUMBER = token("number"),
        OP = token("operator"), ANNOTATION = token("annotation");
    static final String PAIRS = "()[]{}";
    static final IElementType[] BRACKETS = PAIRS.chars().mapToObj(c -> token(Character.toString(c)))
        .toArray(IElementType[]::new);
    private static final Pattern RAW = Pattern.compile("b?r#*\"");
    private static final Pattern NUMBER_PATTERN = Pattern.compile(
        "(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|0[oO][0-7_]+|[0-9_]+(?:\\.[0-9_]+)?(?:[eE][-+]?[0-9_]+)?)(?:[uif][0-9]+)?");

    private final int depth;
    Scan() { this(0); }
    Scan(int depth) { this.depth = depth; }

    private CharSequence text;
    private int start, end, limit;
    private IElementType kind;

    public void start(CharSequence s, int offset, int stop, int state) {
        text = s;
        end = offset;
        limit = stop;
        advance();
    }
    public int getState() { return 0; }
    public IElementType getTokenType() { return kind; }
    public int getTokenStart() { return start; }
    public int getTokenEnd() { return end; }
    public CharSequence getBufferSequence() { return text; }
    public int getBufferEnd() { return limit; }
    public void advance() {
        start = end;
        kind = start == limit ? null : next();
    }
    private char peek() { return end < limit ? text.charAt(end) : 0; }

    private IElementType next() {
        char c = text.charAt(end++);
        int bracket = PAIRS.indexOf(c);
        if (bracket >= 0) return BRACKETS[bracket];
        if (Character.isWhitespace(c)) {
            while (Character.isWhitespace(peek())) end++;
            return TokenType.WHITE_SPACE;
        }
        if (c == '/' && peek() == '/') {
            while (end < limit && peek() != '\n') end++;
            return COMMENT;
        }
        if (c == 'b' && (peek() == '"' || peek() == '\'')) {
            end = Interpolation.scan(text, end, limit, 32, null);
            return STRING;
        }
        if (c == 'b' || c == 'r') {
            var raw = RAW.matcher(text).region(start, limit);
            if (raw.lookingAt()) {
                int hashes = raw.end() - start - (c == 'b' ? 3 : 2);
                end = raw.end();
                while (end < limit) {
                    if (text.charAt(end++) != '"') continue;
                    int count = 0;
                    while (count < hashes && peek() == '#') { count++; end++; }
                    if (count == hashes) break;
                }
                return STRING;
            }
        }
        if (c == '"' || c == '\'') {
            end = Interpolation.scan(text, start, limit, depth, null);
            return STRING;
        }
        if (c >= '0' && c <= '9') {
            var number = NUMBER_PATTERN.matcher(text).region(start, limit);
            if (number.lookingAt()) end = number.end();
            return NUMBER;
        }
        if (Character.isLetter(c) || c == '_' || c == '@') {
            boolean escaped = c == 'r' && peek() == '#';
            if (escaped) end++;
            while (Character.isLetterOrDigit(peek()) || peek() == '_') end++;
            if (escaped) return NAME;
            if (c == '@') return ANNOTATION;
            String word = text.subSequence(start, end).toString();
            if (WORDS.contains(word)) return WORD;
            return TYPES.contains(word) || Character.isUpperCase(c) ? TYPE : NAME;
        }
        return OP;
    }
}
