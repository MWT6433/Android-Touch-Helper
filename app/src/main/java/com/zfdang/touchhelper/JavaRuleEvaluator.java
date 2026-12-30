package com.zfdang.touchhelper;
import java.util.Collection;
import java.util.List;
/** Reference backend for later native parity checks. */
final class JavaRuleEvaluator implements RuleEvaluator {
    @Override public KeywordMatcher compileKeywords(List<String> keywords) { return SkipAdRules.compileKeywords(keywords); }
    @Override public PackageWidgetDescription findWidget(int left, int top, int right, int bottom,
            String id, String description, String text, Collection<PackageWidgetDescription> rules) {
        return SkipAdRules.findWidget(left, top, right, bottom, id, description, text, rules);
    }
}
