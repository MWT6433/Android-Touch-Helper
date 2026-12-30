package com.zfdang.touchhelper;

import java.util.*;
import android.graphics.Rect;

/** Same production Java state codec and actual JNI library; synthetic nodes only. */
public final class M4SessionHarness {
    private static int assertions;
    static void check(boolean v){assertions++;if(!v)throw new AssertionError("check "+assertions);}
    static void fails(Runnable r){boolean failed=false;try{r.run();}catch(RuntimeException|LinkageError e){failed=true;}check(failed);}
    static NativeDecisionSession.Snapshot node(long i,String id,String text,boolean eligible) {
        return new NativeDecisionSession.Snapshot(i,"Button",new NativeBatchMatcher.Node(0,0,10,10,id,null,text,null),0,eligible);
    }
    public static int run() {
        assertions=0;
        RustNativeBridge.Binding binding=RustNativeBridge.load();check(binding!=null);
        PackageWidgetDescription w=new PackageWidgetDescription();
        w.idName="target";w.position=null;
        try(NativeBatchMatcher m=new NativeBatchMatcher(Collections.singletonList("Skip"),Collections.singletonList(w),null,binding)){
            check(m.nativeAvailable());
            NativeDecisionSession s=new NativeDecisionSession(m,1,4,"synthetic.app",7,100,3000);
            NativeDecisionSession.Decision d=s.evaluate(101,Collections.singletonList(node(1,"a","Skip",true)),false,100,100);
            check(!d.hasCandidate()&&d.consumed==1);
            d=s.evaluate(102,Collections.singletonList(node(2,"target","OK",true)),true,100,100);
            check(d.hasCandidate()&&d.kind==0&&d.token==2&&d.index==0&&d.mode==0);
            final NativeDecisionSession.Decision widget=d;
            fails(()->s.report(102,widget,true));
            check(s.confirm(103,d)==0);
            fails(()->s.confirm(103,widget));
            check(s.report(104,d,true)==1);
            fails(()->s.report(104,widget,true));
            d=s.evaluate(200,Collections.singletonList(node(3,"target","OK",true)),true,100,100);
            check(!d.hasCandidate());
            d=s.evaluate(604,Collections.singletonList(node(4,"target","OK",true)),true,100,100);
            check(d.hasCandidate()&&d.mode==1);
            check(s.confirm(605,d)==1&&s.report(606,d,true)==2);
            d=s.evaluate(700,Arrays.asList(node(5,"target","OK",true),node(6,"x","Skip",false),node(7,"x","Skip",true)),true,100,100);
            check(d.hasCandidate()&&d.kind==1&&d.token==7);
            final NativeDecisionSession.Decision old=d;
            NativeDecisionSession newer=new NativeDecisionSession(m,2,5,"synthetic.app",8,710,800);
            fails(()->s.confirm(711,old));
            d=newer.evaluate(712,Collections.singletonList(node(1,"a","Skip",true)),false,100,100);
            check(!d.hasCandidate()); // widget still has priority
            d=newer.evaluate(713,Collections.emptyList(),true,100,100);
            check(d.hasCandidate()&&d.token==1&&d.batch==1);
            final NativeDecisionSession.Decision expires=d;
            fails(()->newer.confirm(800,expires));
            fails(()->newer.confirm(801,expires));
            NativeDecisionSession third=new NativeDecisionSession(m,3,6,"synthetic.app",9,900,2000);
            d=third.evaluate(901,Collections.singletonList(node(1,"target","OK",true)),true,100,100);
            check(d.hasCandidate());
            third.cancel(902);
            final NativeDecisionSession.Decision cancelled=d;
            fails(()->third.confirm(903,cancelled));
        }
        return assertions;
    }
    public static void main(String[] args){System.out.println("M4 actual JNI checks="+run());}
}
