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
    private final AccessibilityService service;
    private final BooleanSupplier current;
    LiveTarget(AccessibilityService service,String pkg,String activity,int window,long generation,long deadline,BooleanSupplier current) {
        this.service=service;this.pkg=pkg;this.activity=activity;this.window=window;
        this.generation=generation;this.deadline=deadline;this.current=current;
        DisplayMetrics m=service.getResources().getDisplayMetrics();width=m.widthPixels;height=m.heightPixels;rotation=rotation();
    }
    private int rotation(){
        WindowManager wm=(WindowManager)service.getSystemService(Context.WINDOW_SERVICE);
        return wm==null?-1:wm.getDefaultDisplay().getRotation();
    }
    boolean current() {
        DisplayMetrics m=service.getResources().getDisplayMetrics();
        return pkg!=null && window>=0 && width>0 && height>0 && m.widthPixels==width && m.heightPixels==height
                && rotation>=0 && rotation()==rotation && SystemClock.uptimeMillis()<deadline && current.getAsBoolean();
    }
    boolean sameWindow(AccessibilityNodeInfo n) {
        if(pkg==null || n==null || n.getWindowId()!=window)return false;
        CharSequence p=n.getPackageName();
        return p!=null && pkg.equals(p.toString());
    }
    boolean foreground() {
        if(!current())return false;
        AccessibilityNodeInfo root=service.getRootInActiveWindow();
        try {return sameWindow(root) && current();}
        finally {AccessibilityNodes.recycle(root);}
    }
    boolean onScreen(Rect r) {
        return !r.isEmpty() && r.left>=0 && r.top>=0 && r.right<=width && r.bottom<=height;
    }
    boolean validate(AccessibilityNodeInfo node,ActionExecutor.Recheck rule) {
        if(!current() || node==null || !node.refresh() || !sameWindow(node)
                || !node.isVisibleToUser() || !node.isEnabled())return false;
        Rect r=new Rect();node.getBoundsInScreen(r);
        return onScreen(r) && (rule==null || rule.stillMatches(node)) && foreground();
    }
    boolean position(int x,int y) {return x>=0 && y>=0 && x<width && y<height && foreground();}
}
