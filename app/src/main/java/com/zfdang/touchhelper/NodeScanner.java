package com.zfdang.touchhelper;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import com.zfdang.touchhelper.ActionExecutor.ClickSession;
import com.zfdang.touchhelper.ActionExecutor.ClickResult;
import static com.zfdang.touchhelper.ActionExecutor.canClick;
import static com.zfdang.touchhelper.ActionExecutor.clickKey;

/** Android tree traversal and candidate selection; scheduling, matching and actions are injected. */
final class NodeScanner {
    private static final String TAG = "TouchHelperServiceImpl";
    private static final String SelfPackageName = "开屏跳过";
    private final AccessibilityService service;
    private final RuleEvaluator ruleEvaluator;
    private final ActionExecutor actionExecutor;
    private final BooleanSupplier running;
    private final Supplier<ClickSession> sessionSupplier;
    private final Supplier<RuleEvaluator.KeywordMatcher> keywordSupplier;
    private final Supplier<List<String>> keywordSource;
    private RustActiveScan active;
    private ClickSession nativeFailed;
    private M4Rules.Snapshot guardedRules;
    synchronized void closeNative() {
        if(active!=null){active.close();active=null;}
    }
    private synchronized RustActiveScan active(ClickSession session,LiveTarget guard,M4Rules.Snapshot rules) {
        if(nativeFailed==session||!guard.current())return null;
        if(active!=null&&active.matches(session,guard,rules))return active;
        // The worker is serial. A fresh context and ticket namespace can be started
        // on the same compiled rule handle if the exact immutable snapshot is unchanged.
        NativeBatchMatcher reuse=null;
        if(active!=null&&active.sameRules(session,rules)){
            reuse=active.matcher;
            active=null; // transfer ownership; the new adapter closes it on failure
        } else closeNative();
        long prep=M5Metrics.start();
        try {
            active=new RustActiveScan(session,guard,rules,SelfPackageName,reuse);
            M5Metrics.prepare(prep,true,reuse==null?"ok":"reused");
            return active;
        } catch(RuntimeException|LinkageError e) {
            String reason=e.getMessage();
            if(!java.util.Arrays.asList("no_binding","abi","encode","create","probe_mismatch","fold_mismatch","separator_profile","invalid state reply","invalid state reply header","trailing state reply").contains(reason))
                reason="other";
            if(reason.contains(" "))reason="session_reply";
            M5Metrics.prepare(prep,false,reason);
            nativeFailed=session;RustActiveScan.fallbacks.incrementAndGet();
            return null;
        }
    }
    private synchronized void nativeFailure(ClickSession s,RustActiveScan failed) {
        nativeFailed=s;
        if(active==failed)closeNative();
    }

    NodeScanner(AccessibilityService service, RuleEvaluator ruleEvaluator, ActionExecutor actionExecutor,
                BooleanSupplier running, Supplier<ClickSession> sessionSupplier,
                Supplier<RuleEvaluator.KeywordMatcher> keywordSupplier, Supplier<List<String>> keywordSource) {
        this.service=service; this.ruleEvaluator=ruleEvaluator; this.actionExecutor=actionExecutor;
        this.running=running; this.sessionSupplier=sessionSupplier; this.keywordSupplier=keywordSupplier;
        this.keywordSource=keywordSource;
    }
    /**
     * 遍历节点跳过广告（广度优先）
     * @param root      根节点
     * @param widgets   非空时按控件规则匹配
     * @param byKeyword 为 true 时按关键词匹配；两种方式共用同一次遍历
     */
    void scan(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets, boolean byKeyword, LiveTarget guard) {
        if (root == null) return;

        // the process this scan belongs to; all click bookkeeping goes to this object only
        final ClickSession session = sessionSupplier.get();
        if (session.widgetRulesDone) {
            widgets = null;
        }
        final RuleEvaluator.KeywordMatcher keywords;
        if(guard!=null) {
            List<String> original=keywordSource.get();
            Set<PackageWidgetDescription> originalWidgets=widgets;
            M4Rules.Snapshot rules=guardedRules;
            if(rules==null||!rules.matches(original,originalWidgets,byKeyword,guard.pkg,guard.activity,guard.productionPolicy)) {
                rules=new M4Rules.Snapshot(original,originalWidgets,byKeyword,guard.pkg,guard.activity,ruleEvaluator,guard.productionPolicy);
                guardedRules=rules;
            }
            widgets=rules.widgets;
            keywords=rules.matcher;
            RustActiveScan nativeScan=BuildConfig.RUST_ACTIVE_ENABLED?active(session,guard,rules):null;
            if(nativeScan!=null) {
                // On failure, never replay an already-issued action in the same traversal.
                // A subsequent fresh traversal falls back to the guarded Java implementation.
                RustActiveScan.ScanResult result=nativeScan.scan(root,guard,actionExecutor);
                if(result!=RustActiveScan.ScanResult.COMPLETE) {
                    nativeFailure(session,nativeScan);
                    if(result==RustActiveScan.ScanResult.FAILED_BEFORE_ACTION&&guard.foreground()) {
                        AccessibilityNodeInfo fresh=service.getRootInActiveWindow();
                        if(fresh!=null) {
                            if(guard.sameWindow(fresh))scan(fresh,originalWidgets,byKeyword,guard);
                            else AccessibilityNodes.recycle(fresh);
                        }
                    }
                }
                return;
            }
        } else keywords=byKeyword?keywordSupplier.get():null;
        // The ordinary build never opens a native handle or extracts an extra snapshot.
        // Opt-in M3 is shadow-only; every decision and action below remains Java-owned.
        final RustShadowScan shadow = BuildConfig.RUST_SHADOW_ENABLED
                ? RustShadowScan.open(byKeyword ? keywordSource.get() : Collections.emptyList(), widgets, SelfPackageName)
                : null;
        final ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>(64);
        queue.add(root);
        final Rect bounds = new Rect();
        // While widget rules are active they keep priority over keywords, exactly like the
        // former two-pass search: the first keyword hit is only remembered and clicked at the
        // end if no widget rule matched anywhere in the tree.
        AccessibilityNodeInfo keywordCandidate = null;
        AccessibilityNodeInfo inFlight = null;
        boolean handled = false;
        int visited = 0;
        boolean[] fetched=guard==null?null:new boolean[1];
        int[] childReads=guard==null?null:new int[1];
        long scanStart=M5Metrics.start();
        try {
            while (running.getAsBoolean() && sessionSupplier.get() == session && (guard==null||guard.current())) {
                AccessibilityNodeInfo node = queue.poll();
                if (node == null) break;
                inFlight=node;
                if(guard!=null&&visited>=2048){AccessibilityNodes.recycle(node);inFlight=null;handled=true;break;}
                visited++;
                if (shadow != null) shadow.record(node);
                if (widgets != null && skipAdByTargetedWidget(node, widgets, bounds, session,guard)) {
                    handled = true;
                    AccessibilityNodes.recycle(node);inFlight=null;
                    break;
                }
                boolean isCandidate = false;
                // Reuse children only in the guarded path, where their later click
                // requires fresh live validation. Preserve ordinary Java traversal.
                if(fetched!=null)fetched[0]=false;
                if (keywords != null && keywordCandidate == null
                        && (matchesKeyword(node, keywords, session) || matchesCompositeKeyword(node, keywords, session,guard==null?null:queue,fetched,childReads))) {
                    if (widgets == null) {
                        ClickResult result=clickKeywordNode(node, keywords, session,guard);
                        if(guard==null||!guard.productionPolicy||result!=ClickResult.NONE) {
                            handled = true;
                            AccessibilityNodes.recycle(node);inFlight=null;
                            break;
                        }
                        // A stale/disabled/exhausted match is not a successful
                        // action. Continue looking for a valid node in this tree.
                    } else {
                        keywordCandidate = node;
                        isCandidate = true;
                    }
                }
                final int childCount = fetched!=null&&fetched[0]?0:node.getChildCount();
                for (int n = 0; n < childCount; n++) {
                    if(guard!=null&&queue.size()>=2048){handled=true;break;}
                    if(childReads!=null)childReads[0]++;
                    AccessibilityNodeInfo child = node.getChild(n);
                    if (child != null) {
                        queue.add(child);
                    }
                }
                if (!isCandidate) {
                    AccessibilityNodes.recycle(node);
                }
                inFlight=null;
                if(guard!=null&&handled)break;
            }
            if (!handled && keywordCandidate != null && running.getAsBoolean() && sessionSupplier.get() == session) {
                clickKeywordNode(keywordCandidate, keywords, session,guard);
            }
        } finally {
            if(inFlight!=keywordCandidate)AccessibilityNodes.recycle(inFlight);
            AccessibilityNodes.recycle(keywordCandidate);
            // ensure unprocessed nodes get recycled
            AccessibilityNodeInfo node;
            while ((node = queue.poll()) != null) {
                AccessibilityNodes.recycle(node);
            }
            if (shadow != null) shadow.close();
            if(guard!=null) M5Metrics.scan(BuildConfig.RUST_ACTIVE_ENABLED?"fallback":"java",scanStart,visited,0,0,"complete",childReads[0]);
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "traversal visited " + visited + " nodes");
            }
        }
    }

    /**
     * 判断节点的 Text / Description 是否包含关键字，且尚未在本轮跳过流程中被点击过
     */
    private boolean matchesKeyword(AccessibilityNodeInfo node, RuleEvaluator.KeywordMatcher keywords, ClickSession session) {
        CharSequence description = node.getContentDescription();
        CharSequence text = node.getText();
        if ((description == null || description.length() == 0) && (text == null || text.length() == 0)) {
            return false;
        }
        if (BuildConfig.DEBUG) {
            // labelled nodes only; helps to see what an ad screen exposes when no keyword matches
            Log.d(TAG, "labelled node text=" + text + " desc=" + description + " id=" + node.getViewIdResourceName());
        }
        String keyword = keywords.findKeyword(
                text == null ? null : text.toString(),
                description == null ? null : description.toString(),
                SelfPackageName);
        if (keyword == null) {
            return false;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "identify keyword = " + keyword);
        }
        return canClick(clickKey(node), session);
    }

    /**
     * 检查复合控件：当当前容器本身没有文本时，检查其直接子节点的文本拼接后是否匹配跳过关键字（如子控件1:"跳", 子控件2:"过"）。
     */
    private boolean matchesCompositeKeyword(AccessibilityNodeInfo node, RuleEvaluator.KeywordMatcher keywords, ClickSession session,
                                            ArrayDeque<AccessibilityNodeInfo> reuse,boolean[] fetched,int[] childReads) {
        if (node == null || keywords == null || keywords.isEmpty()) {
            return false;
        }
        int childCount = node.getChildCount();
        if (childCount < 2 || childCount > 5) {
            return false;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        DisplayMetrics metrics = service.getResources().getDisplayMetrics();
        int maxAllowedWidth = (int) (metrics.widthPixels * 0.7);
        int maxAllowedHeight = (int) (metrics.heightPixels * 0.25);
        if (bounds.width() <= 0 || bounds.height() <= 0
                || bounds.width() > maxAllowedWidth || bounds.height() > maxAllowedHeight) {
            return false;
        }

        List<CharSequence> childTexts = new ArrayList<>(childCount);
        java.util.function.Consumer<AccessibilityNodeInfo> readLabel=child->{
            CharSequence text=child.getText();
            if(text!=null&&text.length()>0)childTexts.add(text);
            else {
                CharSequence desc=child.getContentDescription();
                if(desc!=null&&desc.length()>0)childTexts.add(desc);
            }
        };
        if(reuse!=null&&reuse.size()+childCount<=2048) {
            ScanChildren.enqueue(childCount,i->{childReads[0]++;return node.getChild(i);},reuse,2048,readLabel);
            fetched[0]=true;
        } else {
            for(int i=0;i<childCount;i++){
                if(childReads!=null)childReads[0]++;
                AccessibilityNodeInfo child=node.getChild(i);
                if(child!=null)try{readLabel.accept(child);}finally{AccessibilityNodes.recycle(child);}
            }
        }
        if (childTexts.size() < 2) {
            return false;
        }
        String keyword = keywords.findCompositeKeyword(childTexts, SelfPackageName);
        if (keyword == null) {
            return false;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "identify composite keyword = " + keyword + " in container class=" + node.getClassName());
        }
        return canClick(clickKey(node), session);
    }

    /**
     * 点击包含关键字的控件
     */
    private ClickResult clickKeywordNode(AccessibilityNodeInfo node, final RuleEvaluator.KeywordMatcher keywords, ClickSession session,LiveTarget guard) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, Utilities.describeAccessibilityNode(node));
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        ActionExecutor.Recheck recheck=refreshed -> {
            CharSequence text = refreshed.getText();
            CharSequence description = refreshed.getContentDescription();
            if (keywords.findKeyword(text == null ? null : text.toString(),
                    description == null ? null : description.toString(), SelfPackageName) != null) {
                return true;
            }
            int childCount = refreshed.getChildCount();
            if (childCount >= 2 && childCount <= 5) {
                Rect freshBounds=new Rect();refreshed.getBoundsInScreen(freshBounds);
                if(guard!=null&&!RustActiveScan.compositeBounds(freshBounds,guard))return false;
                List<CharSequence> childTexts = new ArrayList<>(childCount);
                for (int i = 0; i < childCount; i++) {
                    AccessibilityNodeInfo child = refreshed.getChild(i);
                    if (child != null) {
                        CharSequence ct = child.getText();
                        if (ct != null && ct.length() > 0) {
                            childTexts.add(ct);
                        } else {
                            CharSequence cd = child.getContentDescription();
                            if (cd != null && cd.length() > 0) {
                                childTexts.add(cd);
                            }
                        }
                        AccessibilityNodes.recycle(child);
                    }
                }
                return keywords.findCompositeKeyword(childTexts, SelfPackageName) != null;
            }
            return false;
        };
        if(guard==null) return actionExecutor.clickNode(node,bounds,false,"正在根据关键字跳过广告...",session,recheck);
        else return actionExecutor.clickGuarded(node,false,"Keyword M4 fallback",session,recheck,guard,BuildConfig.RUST_ACTIVE_ENABLED?"fallback":"java");
    }

    /**
     * 查找并点击由 ActivityWidgetDescription 定义的控件
     */
    private boolean skipAdByTargetedWidget(AccessibilityNodeInfo node, Set<PackageWidgetDescription> set, Rect bounds, ClickSession session,LiveTarget guard) {
        node.getBoundsInScreen(bounds);
        CharSequence cId = node.getViewIdResourceName();
        CharSequence cDescribe = node.getContentDescription();
        CharSequence cText = node.getText();
        PackageWidgetDescription e = ruleEvaluator.findWidget(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                cId == null ? null : cId.toString(),
                cDescribe == null ? null : cDescribe.toString(),
                cText == null ? null : cText.toString(),
                set);
        if (e == null) {
            return false;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Find skip-ad by Widget " + e.toString());
        }
        final PackageWidgetDescription rule = e;
        ActionExecutor.Recheck recheck=refreshed -> {
            Rect r = new Rect();
            refreshed.getBoundsInScreen(r);
            CharSequence id = refreshed.getViewIdResourceName();
            CharSequence desc = refreshed.getContentDescription();
            CharSequence text = refreshed.getText();
            return ruleEvaluator.findWidget(r.left, r.top, r.right, r.bottom,
                    id == null ? null : id.toString(), desc == null ? null : desc.toString(),
                    text == null ? null : text.toString(), Collections.singleton(rule)) != null;
        };
        ClickResult result=guard==null
                ? actionExecutor.clickNode(node,bounds,e.onlyClick,"正在根据控件跳过广告...",session,recheck)
                : actionExecutor.clickGuarded(node,e.onlyClick,"Widget M4 fallback",session,recheck,guard,BuildConfig.RUST_ACTIVE_ENABLED?"fallback":"java");
        if (result == ClickResult.NONE) {
            // already handled in this process (or not clickable right now), keep looking
            return false;
        }
        if (result == ClickResult.FINAL) {
            // the widget got its last attempt: stop looking for widget rules in *this* process
            // (a newer process that reuses the same rule set keeps them)
            session.widgetRulesDone = true;
        }
        return true;
    }

}
