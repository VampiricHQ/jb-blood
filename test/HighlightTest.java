package blood;

import com.intellij.openapi.fileTypes.SyntaxHighlighter;
import java.util.ArrayList;
import java.util.List;

final class HighlightTest {
    static void run(SyntaxHighlighter colors) {
        String code = """
            let message = "Hi $name $$cash ${format("}", r#"{"#)}"
            let raw = br#"$skip"#
            let icon = b"$skip"
            // $skip
            """;
        var markers = new ArrayList<String>();
        var lexer = colors.getHighlightingLexer();
        // The editor can stop anywhere, including inside an interpolation or a raw delimiter.
        for (int limit = 0; limit <= code.length(); limit++) {
            lexer.start(code, 0, limit, 0);
            int end = 0;
            while (lexer.getTokenType() != null) {
                if (lexer.getTokenStart() != end || lexer.getTokenEnd() <= end || lexer.getTokenEnd() > limit)
                    throw new AssertionError("Invalid lexer interval at " + end + " of " + limit);
                end = lexer.getTokenEnd();
                if (limit == code.length() && lexer.getTokenType() == StringLayer.MARKER)
                    markers.add(code.substring(lexer.getTokenStart(), end));
                lexer.advance();
            }
            if (end != limit) throw new AssertionError("Lost text after " + end);
        }
        if (!markers.equals(List.of("$name", "${", "}"))) throw new AssertionError(markers);
        System.out.println("PASS interpolation highlighting on full and incomplete input");
    }
}
