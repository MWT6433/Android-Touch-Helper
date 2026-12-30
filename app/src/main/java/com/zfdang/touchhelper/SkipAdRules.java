package com.zfdang.touchhelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Pure-Java matching rules used by {@link TouchHelperServiceImpl}.
 *
 * <p>This class deliberately avoids every Android framework call so the hot matching logic
 * can be unit tested on the JVM and so the accessibility traversal can call it once per node
 * with already-extracted strings instead of re-reading {@code CharSequence}s per keyword.
 */
public final class SkipAdRules {

    /** A node text may be at most this many characters longer than the keyword it contains. */
    static final int KEYWORD_MAX_EXTRA_LENGTH = 6;

    private SkipAdRules() {
    }

    /**
     * Splits the user-entered keyword string on whitespace and drops blank entries.
     * Supports Unicode whitespace (e.g. full-width spaces).
     * A blank keyword would otherwise match every short label on screen.
     */
    public static List<String> parseKeywords(String text) {
        if (text == null) {
            return Collections.emptyList();
        }
        // Android ICU rejects the JDK inline (?U) flag. Unicode White_Space is
        // separators (Z) plus U+0009..000D and U+0085, on both runtimes.
        String[] parts = text.split("[\\p{Z}\\u0009-\\u000D\\u0085]+");
        ArrayList<String> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            String clean = stripInvisibleChars(part).trim();
            if (!clean.isEmpty() && !result.contains(clean)) {
                result.add(clean);
            }
        }
        return result;
    }

    /**
     * Finds the first keyword contained in either the node text or its content description.
     *
     * @param text         node text, may be null
     * @param description  node content description, may be null
     * @param keywords     keywords in priority order
     * @param excludedText a label that must never be treated as a match (this app's own name)
     * @return the matched keyword, or null when nothing matches
     */
    public static String findKeyword(String text, String description, List<String> keywords, String excludedText) {
        return compileKeywords(keywords).findKeyword(text, description, excludedText);
    }

    /** Compile a stable rule snapshot; normalization of every keyword happens once. */
    public static CompiledKeywords compileKeywords(List<String> keywords) { return new CompiledKeywords(keywords); }

    private static final class CompiledKeyword {
        final String original, clean, compressed;
        CompiledKeyword(String keyword) {
            original = keyword;
            clean = stripInvisibleChars(keyword);
            compressed = normalizeSeparators(clean);
        }
    }

    /** A node label is normalized at most once, even when hundreds of rules miss. */
    private static final class NormalizedLabel {
        final String clean;
        private String compressed;
        final boolean excluded;
        NormalizedLabel(String label, String excludedText) {
            clean = stripInvisibleChars(label);
            excluded = excludedText != null && clean.equalsIgnoreCase(excludedText);
        }
        boolean matches(CompiledKeyword keyword) {
            if (excluded) return false;
            if (clean.length() <= keyword.clean.length() + KEYWORD_MAX_EXTRA_LENGTH
                    && containsIgnoreCase(clean, keyword.clean)) return true;
            if (keyword.compressed.isEmpty()) return false;
            if (compressed == null) compressed = normalizeSeparators(clean);
            return compressed.length() <= keyword.compressed.length() + KEYWORD_MAX_EXTRA_LENGTH
                    && containsIgnoreCase(compressed, keyword.compressed);
        }
    }

    /** Immutable matcher in original priority order. No Android nodes cross this boundary. */
    public static final class CompiledKeywords implements RuleEvaluator.KeywordMatcher {
        private final List<CompiledKeyword> rules;
        private CompiledKeywords(List<String> keywords) {
            ArrayList<CompiledKeyword> compiled = new ArrayList<>();
            if (keywords != null) for (String keyword : keywords) {
                if (keyword != null && !keyword.isEmpty()) compiled.add(new CompiledKeyword(keyword));
            }
            rules = Collections.unmodifiableList(compiled);
        }
        @Override public boolean isEmpty() { return rules.isEmpty(); }
        @Override public String findKeyword(String text, String description, String excludedText) {
            if (rules.isEmpty()) return null;
            NormalizedLabel label = text == null || text.isEmpty() ? null : new NormalizedLabel(text, excludedText);
            NormalizedLabel desc = description == null || description.isEmpty() ? null : new NormalizedLabel(description, excludedText);
            if (label == null && desc == null) return null;
            for (CompiledKeyword rule : rules) {
                // Rule order precedes text/description priority, exactly as in the original matcher.
                if ((label != null && label.matches(rule)) || (desc != null && desc.matches(rule))) return rule.original;
            }
            return null;
        }
        @Override public String findCompositeKeyword(List<? extends CharSequence> childTexts, String excludedText) {
            if (childTexts == null || childTexts.size() < 2 || rules.isEmpty()) return null;
            StringBuilder sb = new StringBuilder(32);
            for (CharSequence seq : childTexts) if (seq != null && seq.length() > 0) sb.append(seq);
            return sb.length() == 0 ? null : findKeyword(sb.toString(), null, excludedText);
        }
    }

    static boolean matchesKeyword(String label, String keyword, String excludedText) {
        return label != null && keyword != null && new NormalizedLabel(label, excludedText).matches(new CompiledKeyword(keyword));
    }

    public static String findCompositeKeyword(List<? extends CharSequence> childTexts,
                                            List<String> keywords, String excludedText) {
        return compileKeywords(keywords).findCompositeKeyword(childTexts, excludedText);
    }

    static boolean containsIgnoreCase(String src, String what) {
        if (src == null || what == null) {
            return false;
        }
        final int length = what.length();
        if (length == 0) {
            return true;
        }
        for (int i = 0; i <= src.length() - length; i++) {
            if (src.regionMatches(true, i, what, 0, length)) {
                return true;
            }
        }
        return false;
    }

    private static final Pattern INVISIBLE = Pattern.compile("[\u200B-\u200D\uFEFF]");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\p{Z}·\\-_|/•\\[\\]()（）]+");

    static String stripInvisibleChars(String text) {
        if (text == null) {
            return "";
        }
        return INVISIBLE.matcher(text).replaceAll("");
    }

    static String normalizeSeparators(String text) {
        if (text == null) {
            return "";
        }
        return SEPARATORS.matcher(text).replaceAll("");
    }

    /**
     * Finds the first widget rule matching a node. Rules are compared in the same order as
     * before: exact screen bounds, then view id, then content description, then text.
     * All rule fields are null-safe because rules imported from JSON may omit fields.
     *
     * @return the matching rule, or null
     */
    public static PackageWidgetDescription findWidget(int left, int top, int right, int bottom,
                                                      String id, String description, String text,
                                                      Collection<PackageWidgetDescription> rules) {
        if (rules == null || rules.isEmpty()) {
            return null;
        }
        for (PackageWidgetDescription rule : rules) {
            if (rule == null) {
                continue;
            }
            if (boundsEqual(rule, left, top, right, bottom)) {
                return rule;
            }
            if (id != null && isSet(rule.idName) && id.equals(rule.idName)) {
                return rule;
            }
            if (description != null && isSet(rule.description) && description.contains(rule.description)) {
                return rule;
            }
            if (text != null && isSet(rule.text) && text.contains(rule.text)) {
                return rule;
            }
        }
        return null;
    }

    private static boolean boundsEqual(PackageWidgetDescription rule, int left, int top, int right, int bottom) {
        return rule.position != null
                && (rule.position.left < rule.position.right && rule.position.top < rule.position.bottom)
                && rule.position.left == left
                && rule.position.top == top
                && rule.position.right == right
                && rule.position.bottom == bottom;
    }

    private static boolean isSet(String s) {
        return s != null && !s.isEmpty();
    }
}
