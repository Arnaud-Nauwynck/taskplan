package org.taskplan.server.core;

import java.util.ArrayList;
import java.util.List;
import org.taskplan.server.core.ApiExceptions.InvalidException;

/**
 * The tokens of a label or field selector (PRD.md, List queries): words, double-quoted strings with {@code \} escapes,
 * operators and punctuation. Whitespace separates tokens and is otherwise ignored. A comma or parenthesis inside a quoted
 * string is part of the string.
 */
final class SelectorTokens {

    enum Type {
        WORD,
        QUOTED,
        OPERATOR,
        NOT,
        COMMA,
        OPEN,
        CLOSE,
        END
    }

    record Token(Type type, String text, int position) {

        boolean isValue() {
            return type == Type.WORD || type == Type.QUOTED;
        }
    }

    private static final String DELIMITERS = ",()=!<>\"";

    private final String selector;
    private final List<Token> tokens = new ArrayList<>();
    private int next;

    SelectorTokens(String selector) {
        this.selector = selector;
        int i = 0;
        while (i < selector.length()) {
            char c = selector.charAt(i);
            boolean equalsFollows = i + 1 < selector.length() && selector.charAt(i + 1) == '=';
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == ',') {
                add(Type.COMMA, ",", i++);
            } else if (c == '(') {
                add(Type.OPEN, "(", i++);
            } else if (c == ')') {
                add(Type.CLOSE, ")", i++);
            } else if (c == '"') {
                i = quoted(i);
            } else if (c == '=' || c == '<' || c == '>' || c == '!' && equalsFollows) {
                int length = equalsFollows ? 2 : 1;
                add(Type.OPERATOR, selector.substring(i, i + length), i);
                i += length;
            } else if (c == '!') {
                add(Type.NOT, "!", i++);
            } else {
                int end = i;
                while (end < selector.length()
                        && !Character.isWhitespace(selector.charAt(end))
                        && DELIMITERS.indexOf(selector.charAt(end)) < 0) {
                    end++;
                }
                add(Type.WORD, selector.substring(i, end), i);
                i = end;
            }
        }
        add(Type.END, "", selector.length());
    }

    Token peek() {
        return tokens.get(next);
    }

    /** The next token; the final {@link Type#END} is returned for ever. */
    Token next() {
        Token token = tokens.get(next);
        if (token.type() != Type.END) {
            next++;
        }
        return token;
    }

    /** True, and consumed, when the next token is of {@code type}. */
    boolean take(Type type) {
        if (peek().type() != type) {
            return false;
        }
        next();
        return true;
    }

    /**
     * Ends a requirement: true when another follows, false at the end of the selector.
     *
     * @throws InvalidException {@code invalid} (400) when something else follows
     */
    boolean another() {
        Token token = next();
        if (token.type() == Type.COMMA) {
            return true;
        }
        if (token.type() == Type.END) {
            return false;
        }
        throw error("expected ',' or the end", token);
    }

    InvalidException error(String detail, Token at) {
        return new InvalidException(
                ErrorCode.INVALID,
                "invalid selector '" + selector + "': " + detail + " (at position " + (at.position() + 1) + ")",
                List.of());
    }

    private void add(Type type, String text, int position) {
        tokens.add(new Token(type, text, position));
    }

    /** Reads the quoted string starting at {@code start} and returns the index after its closing quote. */
    private int quoted(int start) {
        StringBuilder text = new StringBuilder();
        for (int i = start + 1; i < selector.length(); i++) {
            char c = selector.charAt(i);
            if (c == '"') {
                add(Type.QUOTED, text.toString(), start);
                return i + 1;
            }
            if (c == '\\' && i + 1 < selector.length()) {
                c = selector.charAt(++i);
            }
            text.append(c);
        }
        throw error("unterminated quoted value", new Token(Type.QUOTED, "", start));
    }
}
