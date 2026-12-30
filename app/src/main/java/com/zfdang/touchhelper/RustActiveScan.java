package com.zfdang.touchhelper;

import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import com.zfdang.touchhelper.ActionExecutor.ClickSession;
import com.zfdang.touchhelper.ActionExecutor.ClickResult;

/** Experimental active Rust decisions. Java owns every live node and all device actions. */
final class RustActiveScan implements AutoCloseable {
    private static final int MAX_LIVE_NODES=2048, MAX_QUEUED_NODES=2048;
    // First screenfuls often have only a few nodes. Keep the initial batch small;
    // grow for deeper trees without one JNI round trip per node.
    static int batchLimit(int visited){return visited==0?4:visited<16?12:32;}
    static final AtomicLong nativeBatches=new AtomicLong(), candidates=new AtomicLong(), issued=new AtomicLong(), fallbacks=new AtomicLong();
    private static final AtomicLong IDS=new AtomicLong();
    final NativeBatchMatcher matcher;
    final NativeDecisionSession state;
    final ClickSession owner;
    final M4Rules.Snapshot rules;
    final boolean byKeyword;
    final long generation;
    final int window;
    private final String excluded;
    private long token;
    private final Map<Integer,RuleEvaluator.KeywordMatcher> keywordRechecks=new HashMap<>();
    private static long now(){return SystemClock.uptimeMillis();}
    RustActiveScan(ClickSession owner,LiveTarget guard,M4Rules.Snapshot rules,
                   String excluded,NativeBatchMatcher reuse) {
        this.owner=owner;this.rules=rules;
        this.byKeyword=rules.byKeyword;this.generation=guard.generation;this.window=guard.window;this.excluded=excluded;
        matcher=reuse!=null?reuse:new NativeBatchMatcher(rules.keywords,rules.widgets,excluded,RustNativeBridge.load());
        try {
            if(!matcher.nativeAvailable())throw new IllegalStateException(matcher.initStatus());
            state=new NativeDecisionSession(matcher,IDS.incrementAndGet(),guard.generation,
                    guard.pkg,guard.window,now(),guard.deadline);
        } catch(RuntimeException|LinkageError e){matcher.close();throw e;}
    }
    boolean sameRules(ClickSession owner,M4Rules.Snapshot rules) {
        return this.owner==owner&&this.rules==rules&&matcher.nativeAvailable();
    }
    boolean matches(ClickSession owner,LiveTarget guard,M4Rules.Snapshot rules) {
        return sameRules(owner,rules)&&this.generation==guard.generation&&this.window==guard.window;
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
    private static final class Retained {
        final AccessibilityNodeInfo node;
        String key;
        long batch;
        Retained(AccessibilityNodeInfo node){this.node=node;}
    }

    /** Each getChild is owned by queue immediately and reused for composite labels.
     * No borrowed node survives the scan even if extraction or JNI throws. */
    private NativeDecisionSession.Snapshot snapshot(Retained item,LiveTarget guard,
                                                     ArrayDeque<AccessibilityNodeInfo> queue,int[] reads) {
        AccessibilityNodeInfo n=item.node;
        Rect r=new Rect();n.getBoundsInScreen(r);
        String cls=text(n.getClassName()),id=n.getViewIdResourceName();
        item.key=ActionExecutor.clickKey(cls,id,r);
        boolean eligible=guard.sameWindow(n)&&n.isVisibleToUser()&&n.isEnabled()&&guard.onScreen(r)
                &&ActionExecutor.canClick(item.key,owner);
        int count=n.getChildCount();
        boolean collect=eligible&&byKeyword&&count>=2&&count<=5&&compositeBounds(r,guard);
        List<String> labels=collect?new ArrayList<>(count):Collections.emptyList();
        ScanChildren.enqueue(count,i->{reads[0]++;return n.getChild(i);},queue,MAX_QUEUED_NODES,collect?child->{
            String label=text(child.getText());
            if(label==null||label.isEmpty())label=text(child.getContentDescription());
            if(label!=null&&!label.isEmpty())labels.add(label);
        }:null);
        return new NativeDecisionSession.Snapshot(++token,cls,
                new NativeBatchMatcher.Node(r.left,r.top,r.right,r.bottom,id,
                        text(n.getContentDescription()),text(n.getText()),labels),count,eligible);
    }

    private static Retained find(ArrayList<Retained> retained,long first,long token) {
        long index=token-first;
        if(index<0||index>=retained.size())throw new IllegalStateException("lost candidate");
        return retained.get((int)index);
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
        RuleEvaluator.KeywordMatcher keyword=keywordRechecks.computeIfAbsent(d.index,i->SkipAdRules.compileKeywords(Collections.singletonList(matcher.keyword(i))));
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
        ArrayList<Retained> retained=new ArrayList<>();
        final long first=token+1;
        queue.add(root);
        boolean actionStarted=false;
        long scanStart=M5Metrics.start(),jniNanos=0;
        int localBatches=0,visited=0;
        int[] childReads={0};
        String scanStatus="complete";
        try {
            while(guard.current()) {
                int limit=batchLimit(visited);
                ArrayList<NativeDecisionSession.Snapshot> pending=new ArrayList<>(limit);
                while(!queue.isEmpty() && pending.size()<limit) {
                    if(retained.size()>=MAX_LIVE_NODES)throw new IllegalStateException("snapshot budget");
                    Retained item=new Retained(queue.remove());
                    // Own the node before reading it; sequential token maps to one retained row.
                    retained.add(item);
                    NativeDecisionSession.Snapshot snap=snapshot(item,guard,queue,childReads);
                    pending.add(snap);visited++;
                }
                boolean last=queue.isEmpty();
                do {
                    if(!guard.current())return ScanResult.COMPLETE;
                    long sendingBatch=state.nextBatch();
                    for(NativeDecisionSession.Snapshot n:pending)find(retained,first,n.token).batch=sendingBatch;
                    long jniAt=M5Metrics.start();
                    NativeDecisionSession.Decision d=state.evaluate(now(),pending,last,guard.width,guard.height);
                    jniNanos+=M5Metrics.elapsed(jniAt);localBatches++;
                    nativeBatches.incrementAndGet();
                    if(!d.hasCandidate())break;
                    candidates.incrementAndGet();
                    Retained item=find(retained,first,d.token);
                    if(d.batch!=item.batch)throw new IllegalStateException("lost candidate batch");
                    ActionExecutor.Recheck rule=recheck(d,guard);
                    // The executor validates the live node and expected key before confirming.
                    // It then revalidates before dispatch. Avoid the former third refresh/foreground
                    // check and repeated rule evaluation performed outside the executor.
                    boolean[] confirmed={false};
                    actionStarted=true; // conservative: exceptions may follow an accepted action
                    ClickResult result=executor.clickGuarded(item.node,d.mode==1,"Rust M4",owner,rule,guard,"rust",item.key,
                            ()->{state.confirm(now(),d);confirmed[0]=true;});
                    if(!confirmed[0]) {
                        state.reject(now(),d);
                        // We know the executor returned without confirmation or dispatch.
                        actionStarted=false;
                    } else {
                        if(result!=ClickResult.NONE) {
                            issued.incrementAndGet();
                            Log.i("RustActiveScan","issued native candidate kind="+d.kind+" mode="+d.mode);
                            if(d.kind==0&&result==ClickResult.FINAL)owner.widgetRulesDone=true;
                        }
                        int nativeResult=state.report(now(),d,result!=ClickResult.NONE);
                        if(d.kind==0&&nativeResult==2)owner.widgetRulesDone=true;
                        if(result!=ClickResult.NONE)return ScanResult.COMPLETE;
                        // An explicit NONE is guaranteed not to have dispatched.
                        actionStarted=false;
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
            for(Retained item:retained)AccessibilityNodes.recycle(item.node);
            while(!queue.isEmpty())AccessibilityNodes.recycle(queue.remove());
            M5Metrics.scan("rust",scanStart,visited,localBatches,jniNanos,scanStatus,childReads[0]);
        }
    }
    @Override public void close(){matcher.close();}
}
