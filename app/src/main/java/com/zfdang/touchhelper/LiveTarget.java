package com.zfdang.touchhelper;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.BooleanSupplier;

/** A short-lived capability for one foreground generation. Never grants the Rust code access to Android. */
final class LiveTarget {
    final String pkg, activity;
    final int window,width,height,rotation;
    final long generation,deadline;
    final boolean productionPolicy;
    private final AccessibilityService service;
    private final BooleanSupplier current;
    LiveTarget(AccessibilityService service,String pkg,String activity,int window,long generation,long deadline,BooleanSupplier current) {
        this(service,pkg,activity,window,generation,deadline,current,false);
    }
    LiveTarget(AccessibilityService service,String pkg,String activity,int window,long generation,long deadline,
               BooleanSupplier current,boolean productionPolicy) {
        this.productionPolicy=productionPolicy;
        this.service=service;this.pkg=pkg;this.activity=activity;this.window=window;
        this.generation=generation;this.deadline=deadline;this.current=current;
        DisplayMetrics m=service.getResources().getDisplayMetrics();width=m.widthPixels;height=m.heightPixels;rotation=rotation();
    }
    private int rotation(){
        WindowManager wm=(WindowManager)service.getSystemService(Context.WINDOW_SERVICE);
        return wm==null?-1:wm.getDefaultDisplay().getRotation();
    }
    boolean current() {
        try {
            DisplayMetrics m=service.getResources().getDisplayMetrics();
            return pkg!=null && window>=0 && width>0 && height>0 && m.widthPixels==width && m.heightPixels==height
                    && rotation>=0 && rotation()==rotation && SystemClock.uptimeMillis()<deadline && current.getAsBoolean();
        } catch(RuntimeException unavailable){return false;}
    }
    boolean sameWindow(AccessibilityNodeInfo n) {
        try {
            if(pkg==null || n==null || n.getWindowId()!=window)return false;
            CharSequence p=n.getPackageName();
            return p!=null && pkg.contentEquals(p);
        } catch(RuntimeException stale){return false;}
    }
    boolean foreground() {
        if(!current())return false;
        AccessibilityNodeInfo root=null;
        try {root=service.getRootInActiveWindow();return sameWindow(root) && current();}
        catch(RuntimeException unavailable){return false;}
        finally {AccessibilityNodes.recycle(root);}
    }
    boolean onScreen(Rect r) {
        return !r.isEmpty() && r.left>=0 && r.top>=0 && r.right<=width && r.bottom<=height;
    }
    boolean validate(AccessibilityNodeInfo node,ActionExecutor.Recheck rule) {
        try {
            if(!current() || node==null || !node.refresh() || !sameWindow(node)
                    || !node.isVisibleToUser() || !node.isEnabled())return false;
            Rect r=new Rect();node.getBoundsInScreen(r);
            return onScreen(r) && (rule==null || rule.stillMatches(node)) && foreground();
        } catch(RuntimeException stale){return false;}
    }
    boolean position(int x,int y) {return x>=0 && y>=0 && x<width && y<height && foreground();}
}
