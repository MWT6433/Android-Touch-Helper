package com.zfdang.touchhelper;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import static org.junit.Assert.*;

/** Differential check against the exact M0 matching algorithm, including odd imported rules. */
public class CompiledKeywordParityTest {
    private static final class Legacy {
        static final int KEYWORD_MAX_EXTRA_LENGTH = 6;
        public static String findKeyword(String text, String description, List<String> keywords, String excludedText) {
            boolean hasText = text != null && !text.isEmpty();
            boolean hasDescription = description != null && !description.isEmpty();
            if (!hasText && !hasDescription) {
                return null;
            }
            if (keywords == null) {
                return null;
            }
            for (int i = 0, n = keywords.size(); i < n; i++) {
                String keyword = keywords.get(i);
                if (keyword == null || keyword.isEmpty()) {
                    continue;
                }
                if ((hasText && matchesKeyword(text, keyword, excludedText))
                        || (hasDescription && matchesKeyword(description, keyword, excludedText))) {
                    return keyword;
                }
            }
            return null;
        }

        static boolean matchesKeyword(String label, String keyword, String excludedText) {
            if (label == null || keyword == null) {
                return false;
            }
            String cleanLabel = stripInvisibleChars(label);
            String cleanKeyword = stripInvisibleChars(keyword);

            // 1. Direct or substring match (fast path)
            if (containsIgnoreCase(cleanLabel, cleanKeyword)) {
                if (cleanLabel.length() <= cleanKeyword.length() + KEYWORD_MAX_EXTRA_LENGTH) {
                    return excludedText == null || !cleanLabel.equalsIgnoreCase(excludedText);
                }
            }

            // 2. Normalized separator matching for split text like "跳 过", "跳\n过", "跳·过", "[跳过]"
            String compressedLabel = normalizeSeparators(cleanLabel);
            String compressedKeyword = normalizeSeparators(cleanKeyword);
            if (!compressedKeyword.isEmpty() && containsIgnoreCase(compressedLabel, compressedKeyword)) {
                if (compressedLabel.length() <= compressedKeyword.length() + KEYWORD_MAX_EXTRA_LENGTH) {
                    return excludedText == null || !cleanLabel.equalsIgnoreCase(excludedText);
                }
            }
            return false;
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

        static String stripInvisibleChars(String text) {
            if (text == null) {
                return "";
            }
            return text.replaceAll("[\u200B-\u200D\uFEFF]", "");
        }

        static String normalizeSeparators(String text) {
            if (text == null) {
                return "";
            }
            return text.replaceAll("[\\s\\p{Z}·\\-_|/•\\[\\]()（）]+", "");
        }

    }

    @Test public void randomizedParityWithM0() {
        String[] labels = {null, "", "skip", "SKIP 5s", "sk ip", "s-k_i|p", "\u200Bskip", "\u200B", "[skip]", "skip long non-ad label", "\u8df3\u8fc7", "\u8df3\u00b7\u8fc7", "\u8df3\u3000\u8fc7", "\u5f00\u5c4f\u8df3\u8fc7", "\u0130", "\u0131", "i", "ß", "\u2028", "  ", "skip\n5s", "(skip)", "abc"};
        Random random = new Random(0x4d31L);
        RuleEvaluator evaluator = new JavaRuleEvaluator();
        for (int n=0; n<10000; n++) {
            List<String> rules=new ArrayList<>();
            for(int k=0;k<random.nextInt(10);k++) rules.add(labels[random.nextInt(labels.length)]);
            String text=labels[random.nextInt(labels.length)], desc=labels[random.nextInt(labels.length)], excluded=labels[random.nextInt(labels.length)];
            String expected=Legacy.findKeyword(text,desc,rules,excluded);
            assertEquals("case "+n,expected,evaluator.compileKeywords(rules).findKeyword(text,desc,excluded));
        }
    }
    @Test public void compiledSnapshotPreservesPriorityAndDoesNotObserveLaterMutations() {
        List<String> mutable=new ArrayList<>(Arrays.asList("first", "second"));
        RuleEvaluator.KeywordMatcher snapshot=new JavaRuleEvaluator().compileKeywords(mutable);
        mutable.clear(); mutable.add("second");
        assertEquals("first",snapshot.findKeyword("second", "first", null));
        assertEquals("second",snapshot.findKeyword("second", null, null));
        assertNull(snapshot.findKeyword("first", null, "first"));
        assertEquals("first",snapshot.findCompositeKeyword(Arrays.asList("fi", "rst"),null));
    }
}
