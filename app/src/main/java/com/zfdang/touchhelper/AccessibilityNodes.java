package com.zfdang.touchhelper;
import android.view.accessibility.AccessibilityNodeInfo;
/** Shared node-lifetime helper used by scanner, overlay, and action executor. */
final class AccessibilityNodes {
    private AccessibilityNodes() {}
    @SuppressWarnings("deprecation")
    static void recycle(AccessibilityNodeInfo node) {
        if (node == null) return;
        try {
            node.recycle();
        } catch (IllegalStateException ignored) {
            // already recycled
        }
    }

}
