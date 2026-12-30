package com.zfdang.touchhelper;
import java.util.Collection;
import java.util.List;
/** Pure matching boundary. Traversal and execution stay in the Android service. */
interface RuleEvaluator {
    interface KeywordMatcher {
        boolean isEmpty();
        String findKeyword(String text, String description, String excludedText);
        String findCompositeKeyword(List<? extends CharSequence> children, String excludedText);
    }
    KeywordMatcher compileKeywords(List<String> keywords);
    PackageWidgetDescription findWidget(int left, int top, int right, int bottom, String id,
                                        String description, String text, Collection<PackageWidgetDescription> rules);
}
