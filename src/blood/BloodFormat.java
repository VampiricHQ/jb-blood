package blood;

import com.intellij.formatting.*;
import com.intellij.lang.ASTNode;
import com.intellij.psi.TokenType;
import com.intellij.psi.formatter.common.AbstractBlock;

import java.util.ArrayList;
import java.util.List;

/** Indent balanced delimiters and normalize unambiguous spacing without rewriting expressions. */
public final class BloodFormat implements FormattingModelBuilder {
    @Override
    public FormattingModel createModel(FormattingContext context) {
        var file = context.getContainingFile();
        var settings = context.getCodeStyleSettings();
        int width = settings.getIndentOptionsByFile(file).INDENT_SIZE;
        return FormattingModelProvider.createFormattingModelForPsiFile(file,
            new Part(file.getNode(), width, 0, true), settings);
    }

    private static final class Part extends AbstractBlock {
        private final int width, depth;
        private final boolean root;
        private final char symbol;

        Part(ASTNode node, int width, int depth, boolean root) {
            super(node, null, null);
            this.width = width;
            this.depth = depth;
            this.root = root;
            symbol = node.getTextLength() == 1 ? node.getChars().charAt(0) : 0;
        }

        @Override
        protected List<Block> buildChildren() {
            if (!root) return List.of();
            List<Block> blocks = new ArrayList<>();
            int level = 0;
            for (var node = getNode().getFirstChildNode(); node != null; node = node.getTreeNext()) {
                if (node.getElementType() == TokenType.WHITE_SPACE || node.getTextLength() == 0) continue;
                var part = new Part(node, width, Math.max(0, level - (closing(node) ? 1 : 0)), false);
                blocks.add(part);
                level = part.childDepth();
            }
            return blocks;
        }

        private static boolean closing(ASTNode node) {
            var token = node.getElementType();
            return token == Scan.BRACKETS[1] || token == Scan.BRACKETS[3] || token == Scan.BRACKETS[5];
        }

        private int childDepth() {
            return depth + ("([{".indexOf(symbol) >= 0 ? 1 : 0);
        }

        public boolean isLeaf() { return !root; }
        public Indent getIndent() { return indent(depth); }
        private Indent indent(int levels) {
            return levels == 0 ? Indent.getNoneIndent() : Indent.getSpaceIndent(width * Math.min(levels, 128));
        }
        public ChildAttributes getChildAttributes(int index) {
            int levels = index == 0 ? depth : ((Part)getSubBlocks().get(index - 1)).childDepth();
            return new ChildAttributes(indent(levels), null);
        }

        public Spacing getSpacing(Block left, Block right) {
            if (!(left instanceof Part a) || !(right instanceof Part b)) return null;
            int spaces = spaces(a, b);
            if (spaces == -1) return Spacing.createSpacing(0, Integer.MAX_VALUE, 0, true, 2);
            return Spacing.createSpacing(spaces, spaces, 0, true, 2);
        }

        private static int spaces(Part left, Part right) {
            char a = left.symbol, b = right.symbol;
            if (left.getNode().getElementType() == Scan.COMMENT) return -1;
            if (right.getNode().getElementType() == Scan.COMMENT) return 1;
            if (b == ',' || b == ':' || b == ')' || b == ']' || a == '(' || a == '[') return 0;
            if (a == '{' && b == '}') return 0;
            if (a == ',' || a == ':' || a == '{' || b == '}') return 1;
            if (b == '{' && a != '.') return 1;

            // The lexer keeps operator characters separate. Never split a multi-character operator.
            if (left.getNode().getElementType() == Scan.OP && right.getNode().getElementType() == Scan.OP)
                return -1;
            if (a == '=' && left.follows(".")) return -1; // Inclusive range, as in 0..=n.
            if (a == '=' || b == '=') return 1;
            if (a == '>' && (left.follows("-") || left.follows("="))) return 1;
            if (b == '-' && right.beforeArrow()) return 1;
            return -1;
        }

        private boolean follows(String symbol) {
            var previous = getNode().getTreePrev();
            return previous != null && symbol.contentEquals(previous.getChars());
        }

        private boolean beforeArrow() {
            var next = getNode().getTreeNext();
            return next != null && next.getText().equals(">");
        }
    }
}
