package com.zfdang.touchhelper;

import android.graphics.Rect;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Explicit M4 policy; does not mutate or migrate installed V1 settings. */
final class M4Rules {
    private M4Rules(){}
    static List<String> keywords(List<String> source) {
        ArrayList<String> result=new ArrayList<>();
        if(source!=null)for(String s:source)
            if(s!=null && !SkipAdRules.normalizeSeparators(SkipAdRules.stripInvisibleChars(s)).isEmpty())
                result.add(s);
        return result;
    }
    static Set<PackageWidgetDescription> widgets(Collection<PackageWidgetDescription> source,String pkg,String activity) {
        ArrayList<PackageWidgetDescription> result=new ArrayList<>();
        if(source!=null)for(PackageWidgetDescription w:source) {
            if(w==null || (set(w.packageName)&&!w.packageName.equals(pkg))
                    || (set(w.activityName)&&!w.activityName.equals(activity)))continue;
            if(!set(w.idName)&&!set(w.text)&&!set(w.description)&&(w.position==null||w.position.isEmpty()))continue;
            result.add(new PackageWidgetDescription(w));
        }
        // V1 widget sets have no meaningful insertion order. M4 uses a documented total order:
        // explicit ID first, then text, description, bounds; non-gesture wins exact ties.
        result.sort(Comparator.comparingInt(M4Rules::rank)
                .thenComparing(w->safe(w.idName)).thenComparing(w->safe(w.text))
                .thenComparing(w->safe(w.description)).thenComparing(w->bounds(w.position))
                .thenComparing(w->w.onlyClick).thenComparing(w->safe(w.packageName))
                .thenComparing(w->safe(w.activityName)).thenComparing(w->safe(w.className))
                .thenComparing(w->w.clickable));
        return new LinkedHashSet<>(result);
    }
    /** The settings service replaces immutable input collections wholesale. Reuse only
     * on identical sources, exact target scope and matching mode. No mutation of V1. */
    static final class Snapshot {
        private final List<String> source;
        private final Set<PackageWidgetDescription> widgetSource;
        final boolean byKeyword;
        private final String pkg,activity;
        final List<String> keywords;
        final Set<PackageWidgetDescription> widgets;
        final RuleEvaluator.KeywordMatcher matcher;
        Snapshot(List<String> source,Set<PackageWidgetDescription> widgetSource,boolean byKeyword,
                 String pkg,String activity,RuleEvaluator evaluator) {
            this.source=source;this.widgetSource=widgetSource;this.byKeyword=byKeyword;
            this.pkg=pkg;this.activity=activity;
            keywords=Collections.unmodifiableList(M4Rules.keywords(byKeyword?source:Collections.emptyList()));
            Set<PackageWidgetDescription> filtered=M4Rules.widgets(widgetSource,pkg,activity);
            widgets=filtered.isEmpty()?null:Collections.unmodifiableSet(filtered);
            matcher=byKeyword?evaluator.compileKeywords(keywords):null;
        }
        boolean matches(List<String> source,Set<PackageWidgetDescription> widgetSource,boolean byKeyword,
                        String pkg,String activity) {
            return this.source==source&&this.widgetSource==widgetSource&&this.byKeyword==byKeyword
                    &&Objects.equals(this.pkg,pkg)&&Objects.equals(this.activity,activity);
        }
    }

    private static boolean set(String s){return s!=null&&!s.isEmpty();}
    private static String safe(String s){return s==null?"":s;}
    private static String bounds(Rect r){return r==null?"":r.left+","+r.top+","+r.right+","+r.bottom;}
    private static int rank(PackageWidgetDescription w){return set(w.idName)?0:set(w.text)?1:set(w.description)?2:3;}
}
