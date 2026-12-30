package com.zfdang.touchhelper;

import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import com.zfdang.touchhelper.ActionExecutor.ClickSession;
import com.zfdang.touchhelper.ActionExecutor.ClickResult;

/** Experimental active Rust decisions. Java owns every live node and all device actions. */
final class RustActiveScan implements AutoCloseable {
    private static final int BATCH=16, MAX_LIVE_NODES=2048, MAX_QUEUED_NODES=2048;
    static final AtomicLong nativeBatches=new AtomicLong(), candidates=new AtomicLong(), issued=new AtomicLong(), fallbacks=new AtomicLong();
    private static final AtomicLong IDS=new AtomicLong();
    final NativeBatchMatcher matcher;
    final NativeDecisionSession state;
    final ClickSession owner;
    final Object keywordsSource, widgetsSource;
    final boolean byKeyword;
    final long generation;
    final int window;
    private final String excluded;
    private long token;
    private static long now(){return SystemClock.uptimeMillis();}
    RustActiveScan(ClickSession owner,LiveTarget guard,Object keywordsSource,Object widgetsSource,
                   List<String> keywords,Collection<PackageWidgetDescription> widgets,
                   boolean byKeyword,String excluded) {
        this.owner=owner;this.keywordsSource=keywordsSource;this.widgetsSource=widgetsSource;
        this.byKeyword=byKeyword;this.generation=guard.generation;this.window=guard.window;this.excluded=excluded;
        matcher=new NativeBatchMatcher(keywords,widgets,excluded,RustNativeBridge.load());
        try {
            if(!matcher.nativeAvailable())throw new IllegalStateException(matcher.initStatus());
            state=new NativeDecisionSession(matcher,IDS.incrementAndGet(),guard.generation,
                    guard.pkg,guard.window,now(),guard.deadline);
        } catch(RuntimeException|LinkageError e){matcher.close();throw e;}
    }
    boolean matches(ClickSession owner,LiveTarget guard,Object ks,Object ws,boolean byKeyword) {
        return this.owner==owner && this.generation==guard.generation && this.window==guard.window
                && this.keywordsSource==ks && this.widgetsSource==ws && this.byKeyword==byKeyword && matcher.nativeAvailable();
    }
    static String text(CharSequence s){return s==null?null:s.toString();}
    static List<String> children(AccessibilityNodeInfo node,int count) {
        ArrayList<String> labels=new ArrayList<>();
        if(count<2||count>5)return labels;
        for(int i=0;i<count;i++){
            AccessibilityNodeInfo child=node.getChild(i);
            if(child==null)continue;
            try {
                String s=text(child.getText());
                if(s==null||s.isEmpty())s=text(child.getContentDescription());
                if(s!=null&&!s.isEmpty())labels.add(s);
            } finally {AccessibilityNodes.recycle(child);}
        }
        return labels;
    }
    private NativeDecisionSession.Snapshot snapshot(AccessibilityNodeInfo n,LiveTarget guard) {
        Rect r=new Rect();n.getBoundsInScreen(r);
        boolean eligible=guard.sameWindow(n)&&n.isVisibleToUser()&&n.isEnabled()&&guard.onScreen(r)
                &&ActionExecutor.canClick(ActionExecutor.clickKey(n),owner);
        int count=n.getChildCount();
        List<String> labels=eligible && byKeyword && compositeBounds(r,guard) ? children(n,count):Collections.emptyList();
        return new NativeDecisionSession.Snapshot(++token,text(n.getClassName()),
                new NativeBatchMatcher.Node(r.left,r.top,r.right,r.bottom,n.getViewIdResourceName(),
                        text(n.getContentDescription()),text(n.getText()),labels),count,eligible);
    }
    static boolean compositeBounds(Rect r,LiveTarget guard) {
        return !r.isEmpty() && (long)r.width()*10<=(long)guard.width*7
                && (long)r.height()*4<=guard.height;
    }
    private ActionExecutor.Recheck recheck(NativeDecisionSession.Decision d,LiveTarget guard) {
        if(d.kind==0) {
            PackageWidgetDescription rule=matcher.widget(d.index);
            return n->{Rect r=new Rect();n.getBoundsInScreen(r);
                return SkipAdRules.findWidget(r.left,r.top,r.right,r.bottom,n.getViewIdResourceName(),
                        text(n.getContentDescription()),text(n.getText()),Collections.singleton(rule))!=null;};
        }
        RuleEvaluator.KeywordMatcher keyword=SkipAdRules.compileKeywords(Collections.singletonList(matcher.keyword(d.index)));
        return n->{
            if(d.kind==1)return keyword.findKeyword(text(n.getText()),text(n.getContentDescription()),excluded)!=null;
            Rect r=new Rect();n.getBoundsInScreen(r);
            return compositeBounds(r,guard) && keyword.findCompositeKeyword(children(n,n.getChildCount()),excluded)!=null;
        };
    }
    enum ScanResult { COMPLETE, FAILED_BEFORE_ACTION, FAILED_AFTER_ACTION }
    /** Root ownership is always consumed. A failed dispatch may have side effects. */
    ScanResult scan(AccessibilityNodeInfo root,LiveTarget guard,ActionExecutor executor) {
        ArrayDeque<AccessibilityNodeInfo> queue=new ArrayDeque<>();
        HashMap<Long,AccessibilityNodeInfo> retained=new HashMap<>();
        HashMap<Long,Long> tokenBatches=new HashMap<>();
        HashMap<Long,String> keys=new HashMap<>();
        queue.add(root);
        boolean actionStarted=false;
        long scanStart=M5Metrics.start(),jniNanos=0;
        int localBatches=0,visited=0;
        String scanStatus="complete";
        try {
            while(guard.current()) {
                ArrayList<NativeDecisionSession.Snapshot> pending=new ArrayList<>(BATCH);
                while(!queue.isEmpty() && pending.size()<BATCH) {
                    if(retained.size()>=MAX_LIVE_NODES)throw new IllegalStateException("snapshot budget");
                    AccessibilityNodeInfo n=queue.remove();
                    // Transfer ownership before reading node properties, including exceptional paths.
                    long expected=token+1;retained.put(expected,n);
                    NativeDecisionSession.Snapshot snap=snapshot(n,guard);
                    pending.add(snap);visited++;
                    keys.put(snap.token,ActionExecutor.clickKey(n));
                    int children=snap.childCount;
                    for(int i=0;i<children;i++){
                        if(queue.size()>=MAX_QUEUED_NODES)throw new IllegalStateException("queue budget");
                        AccessibilityNodeInfo child=n.getChild(i);
                        if(child!=null)queue.add(child);
                    }
                }
                boolean last=queue.isEmpty();
                do {
                    if(!guard.current())return ScanResult.COMPLETE;
                    long sendingBatch=state.nextBatch();
                    for(NativeDecisionSession.Snapshot n:pending)tokenBatches.put(n.token,sendingBatch);
                    long jniAt=M5Metrics.start();
                    NativeDecisionSession.Decision d=state.evaluate(now(),pending,last,guard.width,guard.height);
                    jniNanos+=M5Metrics.elapsed(jniAt);localBatches++;
                    nativeBatches.incrementAndGet();
                    if(!d.hasCandidate())break;
                    candidates.incrementAndGet();
                    AccessibilityNodeInfo n=retained.get(d.token);
                    if(n==null||!Long.valueOf(d.batch).equals(tokenBatches.get(d.token)))throw new IllegalStateException("lost candidate");
                    ActionExecutor.Recheck rule=recheck(d,guard);
                    if(!guard.validate(n,rule)||!ActionExecutor.clickKey(n).equals(keys.get(d.token))||!ActionExecutor.canClick(ActionExecutor.clickKey(n),owner)) {
                        state.reject(now(),d);
                    } else {
                        state.confirm(now(),d);
                        actionStarted=true;
                        ClickResult result=executor.clickGuarded(n,d.mode==1,"Rust M4",owner,rule,guard,"rust");
                        if(result!=ClickResult.NONE){
                            issued.incrementAndGet();
                            Log.i("RustActiveScan","issued native candidate kind="+d.kind+" mode="+d.mode);
                            // Attempt ledger already recorded by Java even if JNI report fails.
                            if(d.kind==0 && result==ClickResult.FINAL)owner.widgetRulesDone=true;
                        }
                        int nativeResult=state.report(now(),d,result!=ClickResult.NONE);
                        if(d.kind==0&&nativeResult==2)owner.widgetRulesDone=true;
                        if(result!=ClickResult.NONE)return ScanResult.COMPLETE;
                    }
                    if(d.kind!=0){state.abandon(now());return ScanResult.COMPLETE;}
                    pending=new ArrayList<>(pending.subList(d.consumed,pending.size()));
                } while(true);
                if(last)return ScanResult.COMPLETE;
            }
            return ScanResult.COMPLETE;
        } catch(LinkageError|RuntimeException e) {
            scanStatus="failed";
            fallbacks.incrementAndGet();
            Log.w("RustActiveScan","Native scan aborted; Java fallback on next fresh traversal");
            return actionStarted?ScanResult.FAILED_AFTER_ACTION:ScanResult.FAILED_BEFORE_ACTION;
        } finally {
            M5Metrics.scan("rust",scanStart,visited,localBatches,jniNanos,scanStatus);
            for(AccessibilityNodeInfo n:retained.values())AccessibilityNodes.recycle(n);
            while(!queue.isEmpty())AccessibilityNodes.recycle(queue.remove());
        }
    }
    @Override public void close(){matcher.close();}
}
