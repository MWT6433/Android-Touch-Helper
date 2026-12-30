package com.zfdang.touchhelper;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

/** Queue ownership, deduplication, backpressure, and limited rescans. No rule or click decisions. */
final class ScanScheduler {
    private static final String TAG = "TouchHelperServiceImpl";
    interface Traversal { void scan(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets, boolean byKeyword, long generation); }
    private final Supplier<ScheduledExecutorService> executorSupplier;
    private final Supplier<Handler> handlerSupplier;
    private final BooleanSupplier running;
    private final Traversal traversal;
    private final Runnable rescan;
    private final LongSupplier generation;
    ScanScheduler(Supplier<ScheduledExecutorService> executorSupplier, Supplier<Handler> handlerSupplier,
                  BooleanSupplier running, Traversal traversal, Runnable rescan, LongSupplier generation) {
        this.executorSupplier=executorSupplier; this.handlerSupplier=handlerSupplier;
        this.running=running; this.traversal=traversal; this.rescan=rescan; this.generation=generation;
    }
    // back-pressure for node-tree traversals, see scheduleTraversal()
    static final int MAX_PENDING_TRAVERSALS = 3;
    private final Object scanLock = new Object();
    // guarded by scanLock: sub-trees waiting to be scanned, oldest first
    private final ArrayDeque<PendingScan> pendingScans = new ArrayDeque<>(MAX_PENDING_TRAVERSALS + 1);
    // guarded by scanLock: whether drainPendingScans() is queued or running on the executor
    private boolean drainScheduled;
    // guarded by scanLock: a content scan was evicted, so the whole window must be rescanned once
    // the queue drains; rescans are rate limited so a long burst costs at most one per interval
    private boolean rescanNeeded, rescanScheduled;
    private long lastRescanUptime, rescanNeededEpoch;
    private static final long RESCAN_MIN_INTERVAL_MS = 1000;

    private static final class PendingScan {
        /** latest snapshot of the sub-tree root; replaced when the same source view reports again */
        AccessibilityNodeInfo root;
        Set<PackageWidgetDescription> widgets;
        boolean byKeyword;
        /** window-state scans are never evicted by later content-changed events */
        boolean sticky;
        long generation;

        PendingScan(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets, boolean byKeyword, boolean sticky, long generation) {
            this.root = root;
            this.widgets = widgets;
            this.byKeyword = byKeyword;
            this.sticky = sticky;
            this.generation=generation;
        }
    }

    /**
     * Queue one traversal of the sub-tree rooted at {@code root}.
     *
     * <p>Ad screens emit window-content-changed events at tens of events per second, while a
     * traversal costs Binder round-trips per node. Without back-pressure the worker accumulates
     * a backlog of stale sub-trees and the newest content, where the skip button just appeared,
     * is scanned last. The pending scans are therefore kept in a small queue of our own:
     * <ol>
     *   <li>an event whose source sub-tree is already queued replaces the queued snapshot with
     *       the newer one (an AccessibilityNodeInfo caches text/bounds at fetch time, children
     *       are fetched live), so only one scan of that sub-tree runs and it sees the latest
     *       state;</li>
     *   <li>when more than {@link #MAX_PENDING_TRAVERSALS} sub-trees are waiting, the oldest
     *       (most stale) one is evicted in favour of the new event, and a single rate-limited
     *       scan of the whole window is scheduled to make up for whatever was evicted.</li>
     * </ol>
     * A full-window scan requested by a window-state change is never evicted; repeated requests
     * for the same window collapse into one entry as well.
     *
     * @param mustRun true for window-state changes, whose full-window scan always runs
     */
    void scheduleTraversal(final AccessibilityNodeInfo root, final Set<PackageWidgetDescription> widgets,
                                   final boolean byKeyword, boolean mustRun) {
        if (root == null) return;
        final ScheduledExecutorService executor = executorSupplier.get();
        if (executor == null || (!byKeyword && widgets == null)) {
            AccessibilityNodes.recycle(root);
            return;
        }
        final boolean startDrain;
        final long epoch=generation.getAsLong();
        synchronized (scanLock) {
            if(epoch!=generation.getAsLong()){AccessibilityNodes.recycle(root);return;}
            // A newer epoch invalidates every old sticky and content scan alike.
            // Recycle stale work now, rather than submitting harmless but costly drain tasks.
            for(Iterator<PendingScan> it=pendingScans.iterator();it.hasNext();) {
                PendingScan queued=it.next();
                if(queued.generation!=epoch){it.remove();AccessibilityNodes.recycle(queued.root);}
            }
            for (PendingScan queued : pendingScans) {
                // AccessibilityNodeInfo.equals() compares the source view id and window id
                if (root.equals(queued.root)) {
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "traversal deduplicated, same sub-tree already queued");
                    }
                    // keep the newest snapshot of the node and the newest matching options
                    AccessibilityNodes.recycle(queued.root);
                    queued.root = root;
                    queued.widgets = widgets;
                    queued.byKeyword = byKeyword;
                    queued.sticky |= mustRun;
                    queued.generation=epoch;
                    return;
                }
            }
            if (!mustRun && pendingScans.size() >= MAX_PENDING_TRAVERSALS) {
                evictOldestContentScanLocked();
            }
            pendingScans.addLast(new PendingScan(root, widgets, byKeyword, mustRun, epoch));
            startDrain = !drainScheduled;
            drainScheduled = true;
        }
        if (startDrain) {
            submitDrain(executor);
        }
    }

    private void submitDrain(ScheduledExecutorService executor) {
        try {
            executor.execute(this::drainPendingScans);
        } catch (RuntimeException e) {
            // executor shut down between the null check and execute()
            clearPendingScans();
        }
    }

    private void evictOldestContentScanLocked() {
        for (Iterator<PendingScan> it = pendingScans.iterator(); it.hasNext(); ) {
            PendingScan scan = it.next();
            if (!scan.sticky) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "traversal coalesced, stale sub-tree evicted");
                }
                it.remove();
                AccessibilityNodes.recycle(scan.root);
                rescanNeeded = true;
                rescanNeededEpoch = generation.getAsLong();
                scheduleRescanIfNeededLocked();
                return;
            }
        }
    }

    /**
     * Runs on the executor thread. Scans one queued sub-tree, then re-submits itself while the
     * queue is not empty, so that other executor tasks (the scheduled position clicks) get
     * their turn between two scans instead of waiting for the whole backlog.
     */
    private void drainPendingScans() {
        PendingScan scan;
        synchronized (scanLock) {
            long epoch=generation.getAsLong();
            while((scan=pendingScans.pollFirst())!=null&&scan.generation!=epoch)
                AccessibilityNodes.recycle(scan.root);
            if (scan == null) {
                drainScheduled = false;
                return;
            }
        }
        try {
            if(scan.generation==generation.getAsLong()) traversal.scan(scan.root, scan.widgets, scan.byKeyword,scan.generation);
            else AccessibilityNodes.recycle(scan.root);
        } catch (Throwable e) {
            Log.e(TAG, Utilities.getTraceStackInString(e));
        }
        final ScheduledExecutorService executor = executorSupplier.get();
        synchronized (scanLock) {
            if (pendingScans.isEmpty() || executor == null) {
                drainScheduled = false;
                if (executor == null) clearPendingScansLocked();
                return;
            }
        }
        submitDrain(executor);
    }

    void clearPendingScans() {
        synchronized (scanLock) {
            clearPendingScansLocked();
        }
    }

    private void clearPendingScansLocked() {
        PendingScan scan;
        while ((scan = pendingScans.pollFirst()) != null) {
            AccessibilityNodes.recycle(scan.root);
        }
        drainScheduled = false;
        rescanNeeded = false;
    }

    /** Called with scanLock held after an eviction; posts one rate-limited full-window rescan. */
    private void scheduleRescanIfNeededLocked() {
        if (!rescanNeeded || rescanScheduled || !running.getAsBoolean()) return;
        if(rescanNeededEpoch!=generation.getAsLong()) {
            rescanNeeded=false;
            return;
        }
        final Handler handler = handlerSupplier.get();
        if (handler == null) {
            return;
        }
        rescanNeeded = false;
        rescanScheduled = true;
        long now = SystemClock.uptimeMillis();
        long at = Math.max(now, lastRescanUptime + RESCAN_MIN_INTERVAL_MS);
        lastRescanUptime = at;
        final long epoch=generation.getAsLong();
        if(!handler.postAtTime(()->rescanActiveWindow(epoch), at)) {
            rescanScheduled=false;rescanNeeded=true;
        }
    }

    private void rescanActiveWindow(long epoch) {
        synchronized (scanLock) {
            rescanScheduled=false;
            if(epoch!=generation.getAsLong()){
                scheduleRescanIfNeededLocked();
                return;
            }
            // The scheduled full-window scan covers further evictions in this epoch.
            if(rescanNeededEpoch==epoch)rescanNeeded=false;
        }
        if (running.getAsBoolean()&&epoch==generation.getAsLong()) rescan.run();
    }

    int pendingScanCount() { synchronized (scanLock) { return pendingScans.size(); } }
}
