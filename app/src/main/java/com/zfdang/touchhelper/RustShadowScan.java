package com.zfdang.touchhelper;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

/** Opt-in, advisory-only shadow scan: native decisions never drive Java click policy. */
final class RustShadowScan implements AutoCloseable {
    private static final int BATCH = 32;
    private static final String TAG = "RustShadowScan";
    static final AtomicLong batches = new AtomicLong(), nodes = new AtomicLong(),
            mismatches = new AtomicLong(), fallbacks = new AtomicLong();
    private static final AtomicBoolean quarantined = new AtomicBoolean();
    private final NativeBatchMatcher matcher;
    private final ArrayList<NativeBatchMatcher.Node> pending = new ArrayList<>(BATCH);

    private RustShadowScan(NativeBatchMatcher matcher) { this.matcher = matcher; }

    static RustShadowScan open(List<String> keywords, Collection<PackageWidgetDescription> widgets, String excluded) {
        if (quarantined.get()) return null;
        try {
            RustNativeBridge.Binding binding = RustNativeBridge.load();
            if (binding == null) return null;
            NativeBatchMatcher matcher = new NativeBatchMatcher(keywords, widgets, excluded, binding);
            if (!matcher.nativeAvailable()) {
                matcher.close();
                fallbacks.incrementAndGet();
                return null;
            }
            return new RustShadowScan(matcher);
        } catch (LinkageError | RuntimeException ignored) {
            fallbacks.incrementAndGet();
            return null;
        }
    }

    private static String string(CharSequence s) { return s == null ? null : s.toString(); }

    void record(AccessibilityNodeInfo node) {
        if (!matcher.nativeAvailable()) return;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            // Shadow only: no extra child traversal; the JNI supports composite fields in host tests.
            pending.add(new NativeBatchMatcher.Node(r.left, r.top, r.right, r.bottom,
                    node.getViewIdResourceName(), string(node.getContentDescription()), string(node.getText()), null));
            if (pending.size() >= BATCH) flush();
        } catch (LinkageError | RuntimeException ignored) {
            fail();
        }
    }

    private void flush() {
        if (pending.isEmpty()) return;
        try {
            NativeBatchMatcher.Result result = matcher.evaluate(pending);
            if (!result.nativeUsed) {
                fallbacks.incrementAndGet();
            } else {
                batches.incrementAndGet();
                nodes.addAndGet(pending.size());
                if (!matcher.agreesWithReference(pending, result)) {
                    mismatches.incrementAndGet();
                    quarantined.set(true);
                    Log.w(TAG, "Shadow result mismatch; native shadow quarantined for this process");
                }
            }
        } catch (LinkageError | RuntimeException ignored) {
            fail();
        } finally {
            pending.clear();
        }
    }

    private void fail() {
        pending.clear();
        fallbacks.incrementAndGet();
        matcher.close();
    }

    @Override public void close() {
        try { flush(); } finally { matcher.close(); }
    }
}
