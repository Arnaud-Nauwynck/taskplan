package org.taskplan.server.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;

/**
 * The {@code q=} full-text condition of a list (PRD.md, query surface): every term must occur as a whole token of the
 * type's {@code textFields}, case-insensitively. Terms are AND-ed; a term never matches part of a token.
 *
 * <p>Tokens are the maximal runs of letters and digits of the lowercased text. A query such as {@code "foo-bar"} therefore
 * contributes the two terms {@code foo} and {@code bar}.
 *
 * @param terms the query terms, lowercased tokens; empty means no full-text condition
 * @param fields the body paths searched, the type's {@code textFields}
 * @param relatedTokens tokens of related resources (for tasks, their comments) per resource key {@code plan/id}; a
 *     resource matches when the terms occur in its own tokens together with its related tokens
 */
public record TextSearch(List<String> terms, List<String> fields, Map<String, Set<String>> relatedTokens) {

    /** No full-text condition: every resource matches. */
    public static final TextSearch NONE = new TextSearch(List.of(), List.of(), Map.of());

    public TextSearch {
        terms = List.copyOf(terms);
        fields = List.copyOf(fields);
        relatedTokens = Map.copyOf(relatedTokens);
    }

    /**
     * Parses a {@code q} parameter for a type with the given text fields. A null or blank {@code q} means no condition.
     *
     * @throws InvalidException {@code invalid} (400) when {@code q} has no word, or the type declares no text field
     */
    public static TextSearch parse(String q, List<String> fields) {
        if (q == null || q.isBlank()) {
            return NONE;
        }
        List<String> terms = tokenize(q);
        if (terms.isEmpty()) {
            throw new InvalidException("q must contain at least one word");
        }
        if (fields.isEmpty()) {
            throw new InvalidException("q is not supported: the type declares no textFields");
        }
        return new TextSearch(terms, fields, Map.of());
    }

    /** True when there is no full-text condition. */
    public boolean isNone() {
        return terms.isEmpty();
    }

    /** The same condition with the tokens of related resources, keyed by {@code plan/id} of the searched resource. */
    public TextSearch withRelatedTokens(Map<String, Set<String>> related) {
        return new TextSearch(terms, fields, related);
    }

    /** Whether {@code resource} satisfies the condition. */
    public boolean matches(Resource resource) {
        if (isNone()) {
            return true;
        }
        Set<String> tokens = tokensOf(resource, fields);
        Set<String> extra = relatedTokens.get(resource.plan() + "/" + resource.id());
        if (extra != null) {
            tokens.addAll(extra);
        }
        return tokens.containsAll(terms);
    }

    /** The canonical text of the condition, without related tokens; part of a list's fingerprint. */
    public String canonical() {
        return isNone() ? "" : "q=" + terms + "@" + fields;
    }

    /** The distinct tokens of the text found at {@code fields} of {@code resource}. */
    public static Set<String> tokensOf(Resource resource, List<String> fields) {
        Set<String> tokens = new HashSet<>();
        for (String field : fields) {
            collect(Selectors.fieldValue(resource, field), tokens);
        }
        return tokens;
    }

    /** Lowercased letter-or-digit runs of {@code text}, in order, possibly repeated. */
    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String lower = text.toLowerCase(Locale.ROOT);
        // by code point: a supplementary-plane letter is two chars, neither of them a letter
        for (int i = 0; i < lower.length(); ) {
            int c = lower.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isLetterOrDigit(c)) {
                current.appendCodePoint(c);
            } else if (!current.isEmpty()) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            out.add(current.toString());
        }
        return out;
    }

    private static void collect(JsonNode node, Set<String> tokens) {
        if (node == null) {
            return;
        }
        if (node.isString()) {
            tokens.addAll(tokenize(node.stringValue()));
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                collect(item, tokens);
            }
        }
    }
}
