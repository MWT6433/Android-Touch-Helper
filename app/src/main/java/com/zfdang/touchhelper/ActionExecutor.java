package com.zfdang.touchhelper;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Owns click attempts, parent fallback, gesture checks and dispatch. Preserves M0 behavior. */
final class ActionExecutor {
    private static final String TAG = "TouchHelperServiceImpl";
    private final AccessibilityService service;
    private final Predicate<String> isTarget;
    private final Consumer<String> toastSink;
    ActionExecutor(AccessibilityService service, Predicate<String> isTarget, Consumer<String> toastSink) {
        this.service=service; this.isTarget=isTarget; this.toastSink=toastSink;
    }
    static final class ClickSession {
        /** widgets clicked in this process, keyed by clickKey() */
        final Map<String, ClickAttempt> clickedWidgets = new ConcurrentHashMap<>();
        /** set once a widget rule got its final attempt; widget matching then stops for this process */
        volatile boolean widgetRulesDone;
        // Production safety budget is independent of node identity. Layout changes can
        // produce a new class/id/bounds key for the same on-screen control.
        private int productionAttempts;
        private long productionLastUptime;
        synchronized boolean productionAvailable() {
            return productionAttempts < MAX_CLICK_ATTEMPTS &&
                    (productionAttempts == 0 || SystemClock.uptimeMillis() - productionLastUptime >= CLICK_RETRY_MIN_INTERVAL_MS);
        }
        synchronized boolean reserveProductionAction() {
            if (!productionAvailable()) return false;
            productionAttempts++;
            productionLastUptime = SystemClock.uptimeMillis();
            return true;
        }
    }

    /**
     * A widget is clicked at most {@link #MAX_CLICK_ATTEMPTS} times per skip-ad process. The
     * first attempt uses ACTION_CLICK, which cannot hit anything but the widget itself but is
     * ignored by some ad SDKs (performAction() returns true although nothing happens). If the
     * same widget is still on screen {@link #CLICK_RETRY_MIN_INTERVAL_MS} later, the second
     * attempt is a real touch gesture at the widget's centre.
     */
    private static final int MAX_CLICK_ATTEMPTS = 2;
    private static final long CLICK_RETRY_MIN_INTERVAL_MS = 500;

    private static final class ClickAttempt {
        int attempts;
        long lastUptime;
    }
    /**
     * Identity of a widget within one skip-ad process: class, view id and screen bounds. The
     * text is left out on purpose so that a countdown label ("跳过 5" → "跳过 4") stays the same
     * widget and its click attempts are counted together.
     */
    static String clickKey(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return clickKey(node.getClassName(),node.getViewIdResourceName(),bounds);
    }

    /** Identical ledger key from an already-read snapshot; no second node lookup. */
    static String clickKey(CharSequence className,String id,Rect bounds) {
        StringBuilder key = new StringBuilder(96);
        key.append(className).append('|').append(id).append('|')
                .append(bounds.left).append(',').append(bounds.top).append(',')
                .append(bounds.right).append(',').append(bounds.bottom);
        return key.toString();
    }

    /** whether the widget may be clicked now: not exhausted, and not clicked again too soon */
    static boolean canClick(String key, ClickSession session) {
        ClickAttempt attempt = session.clickedWidgets.get(key);
        if (attempt == null) return true;
        return attempt.attempts < MAX_CLICK_ATTEMPTS
                && SystemClock.uptimeMillis() - attempt.lastUptime >= CLICK_RETRY_MIN_INTERVAL_MS;
    }

    /** Re-evaluates a rule against a node that was just refreshed from the app. */
    interface Recheck {
        boolean stillMatches(AccessibilityNodeInfo refreshed);
    }

    enum ClickResult {
        /** nothing was issued: exhausted, too soon, or the gesture was refused by the checks */
        NONE,
        /** a click was issued and the widget may get one more attempt later */
        CLICKED,
        /** a click was issued and this was the last attempt for the widget */
        FINAL
    }

    /**
     * Traverses up the node hierarchy (up to maxLevels) to find a clickable ancestor container.
     * Often TextView labels have isClickable=false, while an enclosing FrameLayout / ViewGroup
     * is the actual click listener target.
     *
     * @param node starting node
     * @param maxLevels maximum upward steps (e.g. 5)
     * @return the clickable ancestor node (caller must recycle), or null if none found
     */
    AccessibilityNodeInfo findClickableAncestor(AccessibilityNodeInfo node, int maxLevels) {
        if (node == null) return null;
        DisplayMetrics metrics = service.getResources().getDisplayMetrics();
        int maxAllowedWidth = (int) (metrics.widthPixels * 0.85);
        int maxAllowedHeight = (int) (metrics.heightPixels * 0.35);

        AccessibilityNodeInfo current = node;
        Rect bounds = new Rect();
        for (int i = 0; i < maxLevels; i++) {
            AccessibilityNodeInfo parent = current.getParent();
            if (current != node) {
                AccessibilityNodes.recycle(current);
            }
            if (parent == null) {
                break;
            }
            if (parent.isClickable()) {
                parent.getBoundsInScreen(bounds);
                // Ensure the clickable ancestor is a button-like container and not the full screen
                if (bounds.width() > 0 && bounds.height() > 0
                        && bounds.width() <= maxAllowedWidth && bounds.height() <= maxAllowedHeight) {
                    return parent;
                }
            }
            current = parent;
        }
        if (current != null && current != node) {
            AccessibilityNodes.recycle(current);
        }
        return null;
    }

    /**
     * Click a matched widget, escalating from ACTION_CLICK to a touch gesture when the widget
     * is still on screen at the next sighting (see {@link #MAX_CLICK_ATTEMPTS}). Only clicks
     * that are actually issued count as attempts.
     *
     * @param gestureOnly skip ACTION_CLICK altogether (the "onlyClick" flag of widget rules)
     * @param session     the process this click belongs to; attempts are recorded there only
     * @param recheck     confirms the rule still matches after the node has been refreshed
     */
    ClickResult clickNode(AccessibilityNodeInfo node, Rect bounds, boolean gestureOnly, String toast,
                                  ClickSession session, Recheck recheck) {
        String key = clickKey(node);
        if (!canClick(key, session)) {
            return ClickResult.NONE;
        }
        ClickAttempt attempt = session.clickedWidgets.get(key);
        int done = attempt == null ? 0 : attempt.attempts;
        boolean useGesture = gestureOnly || done > 0;
        boolean issued;
        if (!useGesture) {
            boolean clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            if (!clicked) {
                // The label itself is often not clickable (or performAction failed):
                // bubble up through ancestors to find an enclosing clickable container
                AccessibilityNodeInfo ancestor = findClickableAncestor(node, 5);
                if (ancestor != null) {
                    clicked = ancestor.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "clickable ancestor (" + ancestor.getClassName() + ") clicked = " + clicked);
                    }
                    AccessibilityNodes.recycle(ancestor);
                }
            }
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "self/ancestor clicked = " + clicked);
            }
            // ACTION_CLICK was issued either way; a rejected one is retried as a gesture now
            issued = true;
            if (!clicked) {
                clickByGesture(node, bounds, recheck);
            }
        } else {
            issued = clickByGesture(node, bounds, recheck);
        }
        if (!issued) {
            return ClickResult.NONE;
        }
        // recorded in the session this scan started under: if a new process began while the
        // click was in flight, this lands in the old, discarded session and never in the new one
        if (attempt == null) {
            attempt = new ClickAttempt();
            session.clickedWidgets.put(key, attempt);
        }
        attempt.attempts = done + 1;
        attempt.lastUptime = SystemClock.uptimeMillis();
        toastSink.accept(toast);
        return attempt.attempts >= MAX_CLICK_ATTEMPTS ? ClickResult.FINAL : ClickResult.CLICKED;
    }

    /** M4 only: fresh target validation for every attempted action; never blindly click.
     * Java ledger is retained as a second hard cap, also across a native failure/window change.
     */
    ClickResult clickGuarded(AccessibilityNodeInfo node, boolean gestureOnly, String toast,
                             ClickSession session, Recheck rule, LiveTarget guard) {
        return clickGuarded(node,gestureOnly,toast,session,rule,guard,"java");
    }
    ClickResult clickGuarded(AccessibilityNodeInfo node, boolean gestureOnly, String toast,
                             ClickSession session, Recheck rule, LiveTarget guard,String route) {
        return clickGuarded(node,gestureOnly,toast,session,rule,guard,route,null,null);
    }

    /** For a native ticket, bind the first live validation to its exact snapshot key and
     * confirm only after that validation. The second live validation and final foreground
     * check still run after the native authorization, immediately before dispatch. */
    ClickResult clickGuarded(AccessibilityNodeInfo node, boolean gestureOnly, String toast,
                             ClickSession session, Recheck rule, LiveTarget guard,String route,
                             String expectedKey,Runnable authorize) {
        long actionStart=M5Metrics.start();
        if (guard.productionPolicy && !session.productionAvailable()) return ClickResult.NONE;
        if (!guard.validate(node,rule)) return ClickResult.NONE;
        String key=clickKey(node);
        if ((expectedKey!=null&&!expectedKey.equals(key)) || !canClick(key,session)) return ClickResult.NONE;
        if(authorize!=null)authorize.run();
        ClickAttempt attempt=session.clickedWidgets.get(key);
        int done=attempt==null ? 0 : attempt.attempts;
        long priorTime=attempt==null?0:attempt.lastUptime;
        // Reserve before invoking Android: an exception might occur after a real action
        // was accepted. Never replay it as though nothing happened.
        AccessibilityNodeInfo target=node;
        boolean gesture=gestureOnly||done>0;
        if(!gesture&&!node.isClickable()) {
            AccessibilityNodeInfo parent=findClickableAncestor(node,5);
            if(parent!=null)target=parent;
        }
        try {
            if(!guard.validate(node,rule)||!key.equals(clickKey(node)))return ClickResult.NONE;
            if(target!=node) {
                Rect childBounds=new Rect(),parentBounds=new Rect();
                if(!guard.validate(target,null))return ClickResult.NONE;
                node.getBoundsInScreen(childBounds);target.getBoundsInScreen(parentBounds);
                if(!parentBounds.contains(childBounds))return ClickResult.NONE;
                if(guard.productionPolicy&&!isLiveClickableAncestor(node,target,guard))return ClickResult.NONE;
            }
            Rect r=new Rect();node.getBoundsInScreen(r);
            if(gesture?!guard.position(r.centerX(),r.centerY()):!guard.foreground())return ClickResult.NONE;
            // A changed bounds/id key must never grant extra attempts. Reserve immediately
            // before dispatch. Even an explicitly rejected/ambiguous Android action consumes
            // this conservative production budget; no exception may reopen it.
            if(guard.productionPolicy&&!session.reserveProductionAction())return ClickResult.NONE;
            if(attempt==null){attempt=new ClickAttempt();session.clickedWidgets.put(key,attempt);}
            attempt.attempts=done+1;attempt.lastUptime=SystemClock.uptimeMillis();
            if(gesture) {
                if(!click(r.centerX(),r.centerY(),0,20)) {
                    // Explicit rejection is known not to dispatch. Keep earlier attempt intact.
                    attempt.attempts=done;attempt.lastUptime=priorTime;
                    if(done==0)session.clickedWidgets.remove(key);
                    return ClickResult.NONE;
                }
            } else target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } finally {if(target!=node)AccessibilityNodes.recycle(target);}
        M5Metrics.action(route,actionStart,gesture);
        toastSink.accept(toast);
        return attempt.attempts>=MAX_CLICK_ATTEMPTS ? ClickResult.FINAL : ClickResult.CLICKED;
    }

    /** A declared coordinate rule shares the same production per-session action budget. */
    boolean clickGuardedPosition(int x,int y,ClickSession session,LiveTarget guard) {
        if(!guard.position(x,y))return false;
        if(guard.productionPolicy&&!session.reserveProductionAction())return false;
        return click(x,y,0,40);
    }

    /** Confirm parent identity again after fresh node validation. Geometry
     * containment alone cannot prove the parent relationship survived a UI change. */
    private boolean isLiveClickableAncestor(AccessibilityNodeInfo node,AccessibilityNodeInfo target,LiveTarget guard) {
        AccessibilityNodeInfo parent=null;
        try {
            parent=node.getParent();
            for(int step=0;step<5&&parent!=null;step++) {
                if(!guard.sameWindow(parent))return false;
                if(parent.equals(target))return parent.isClickable()&&guard.current();
                AccessibilityNodeInfo next=parent.getParent();
                AccessibilityNodes.recycle(parent);
                parent=next;
            }
            return false;
        } catch(RuntimeException stale){return false;}
        finally {AccessibilityNodes.recycle(parent);}
    }

    /**
     * Touch gesture at the centre of the widget. The node may be a snapshot taken before an
     * earlier click closed the ad, so it is refreshed first and the gesture is only dispatched
     * when the widget still exists in a window we handle, still matches its rule, and its
     * centre is a visible spot on screen.
     *
     * @return true when a gesture was dispatched
     */
    private boolean clickByGesture(AccessibilityNodeInfo node, Rect bounds, Recheck recheck) {
        if (!node.refresh()) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "gesture click skipped, widget is gone");
            }
            return false;
        }
        CharSequence pkg = node.getPackageName();
        if (pkg == null || !isTarget.test(pkg.toString())) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "gesture click skipped, widget now belongs to " + pkg);
            }
            return false;
        }
        if (recheck != null && !recheck.stillMatches(node)) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "gesture click skipped, widget no longer matches the rule");
            }
            return false;
        }
        node.getBoundsInScreen(bounds);
        DisplayMetrics metrics = service.getResources().getDisplayMetrics();
        int x = bounds.centerX(), y = bounds.centerY();
        boolean onScreen = !bounds.isEmpty() && x >= 0 && y >= 0
                && (metrics.widthPixels <= 0 || x < metrics.widthPixels)
                && (metrics.heightPixels <= 0 || y < metrics.heightPixels);
        if (!onScreen || !node.isVisibleToUser()) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "gesture click skipped, widget not on screen: " + bounds.toShortString());
            }
            return false;
        }
        boolean dispatched = click(x, y, 0, 20);
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "gesture clicked at (" + x + ", " + y + ") dispatched = " + dispatched);
        }
        return dispatched;
    }

    /**
     * 模拟点击
     */
    boolean click(int X, int Y, long start_time, long duration) {
        Path path = new Path();
        path.moveTo(X, Y);
        GestureDescription.Builder builder = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, start_time, duration));
        return service.dispatchGesture(builder.build(), null, null);
    }

}
