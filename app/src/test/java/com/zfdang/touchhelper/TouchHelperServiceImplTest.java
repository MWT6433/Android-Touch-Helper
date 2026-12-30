package com.zfdang.touchhelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drives {@link TouchHelperServiceImpl} with real {@link AccessibilityEvent}s and
 * {@link AccessibilityNodeInfo} trees under Robolectric.
 */
@RunWith(RobolectricTestRunner.class)
@Config(qualifiers = "w1080dp-h2400dp-mdpi")
public class TouchHelperServiceImplTest {

    private static final String AD_PKG = "com.example.ad";
    private static final String AD_ACTIVITY = "com.example.ad.SplashActivity";
    private static final String IME_PKG = "com.example.keyboard";

    /** Lets a test decide what the active window looks like. */
    public static class RootService extends TouchHelperService {
        AccessibilityNodeInfo activeRoot;
        int rootReads;
        /**
         * when set, the gesture path blocks (inside its screen-size lookup, right before
         * dispatching) until released: simulates a slow gesture on the worker thread
         */
        volatile CountDownLatch gestureGate, gestureEntered;

        @Override
        public AccessibilityNodeInfo getRootInActiveWindow() {
            rootReads++;
            return activeRoot == null ? null : AccessibilityNodeInfo.obtain(activeRoot);
        }

        @Override
        public android.content.res.Resources getResources() {
            if (Thread.currentThread().getName().startsWith("pool-")) {
                CountDownLatch entered = gestureEntered, gate = gestureGate;
                if (entered != null) entered.countDown();
                if (gate != null) {
                    try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            }
            return super.getResources();
        }
    }

    private RootService service;
    private TouchHelperServiceImpl impl;
    private ScheduledExecutorService executor;

    @Before
    public void setUp() throws Exception {
        service = Robolectric.setupService(RootService.class);
        // the in-app disclosure has been confirmed for all tests but the ones about it
        Settings.getInstance().setDisclosureAccepted(true);
        // Historical service contract tests exercise LEGACY even when the Gradle
        // candidate is compiled with the production guard. The M63/M64 guarded
        // event tests explicitly select PRODUCTION/PRODUCTION_FIXTURE below;
        // M63PolicyTest separately checks BuildConfig-to-GuardMode selection.
        Field backend=TouchHelperService.class.getDeclaredField("serviceImpl");
        backend.setAccessible(true);
        backend.set(service,new TouchHelperServiceImpl(service,GuardMode.LEGACY));
        service.onServiceConnected();
        impl = (TouchHelperServiceImpl) getFrom(TouchHelperService.class, service, "serviceImpl");
        assertNotNull(impl);
        assertNotNull("service init failed, see logcat", impl.receiverHandler);
        executor = (ScheduledExecutorService) get(impl, "taskExecutorService");
        assertNotNull(executor);
        // pretend the ad app is an installed, non-whitelisted launcher app
        set(impl, "setPackages", new HashSet<>(Collections.singleton(AD_PKG)));
        set(impl, "setIMEApps", new HashSet<>(Collections.singleton(IME_PKG)));
        set(impl, "keyWordList", Collections.singletonList("跳过"));
    }

    @After
    public void tearDown() {
        service.onUnbind(new Intent());
    }

    // ------------------------------------------------------------------ helpers

    private static Object get(Object target, String name) throws Exception {
        return getFrom(target.getClass(), target, name);
    }

    private static Object getFrom(Class<?> type, Object target, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private Object activeWidgetRules() throws Exception {
        java.lang.reflect.Method m = TouchHelperServiceImpl.class.getDeclaredMethod("activeWidgetRules");
        m.setAccessible(true);
        return m.invoke(impl);
    }

    private boolean skipAdRunning() throws Exception {
        return (Boolean) get(impl, "skipAdRunning");
    }

    private int pendingTraversals() {
        return impl.pendingScanCount();
    }

    /**
     * Waits until every traversal queued so far has finished. The drain processes one sub-tree
     * per executor task and re-submits itself, so keep waiting until the queue is empty and
     * then once more for the scan that may still be running.
     */
    private void awaitExecutor() throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (pendingTraversals() > 0 && System.currentTimeMillis() < deadline) {
            executor.submit(() -> { }).get(5, TimeUnit.SECONDS);
        }
        executor.submit(() -> { }).get(5, TimeUnit.SECONDS);
        assertEquals("traversal backlog did not drain in time", 0, pendingTraversals());
    }

    private static AccessibilityEvent stateChanged(String pkg, String cls) {
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        e.setPackageName(pkg);
        e.setClassName(cls);
        return e;
    }

    private static AccessibilityEvent contentChanged(String pkg, AccessibilityNodeInfo source) {
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        e.setPackageName(pkg);
        e.setClassName("android.widget.FrameLayout");
        shadowOf(e).setSourceNode(source);
        return e;
    }

    /** A node whose clicks are counted in {@code clicks}. */
    private static AccessibilityNodeInfo node(String cls, String text, String id, Rect bounds, AtomicInteger clicks) {
        return node(AD_PKG, cls, text, id, bounds, clicks);
    }

    private static AccessibilityNodeInfo node(String pkg, String cls, String text, String id, Rect bounds, AtomicInteger clicks) {
        AccessibilityNodeInfo n = AccessibilityNodeInfo.obtain();
        n.setPackageName(pkg);
        n.setClassName(cls);
        n.setText(text);
        n.setViewIdResourceName(id);
        n.setBoundsInScreen(bounds);
        n.setClickable(true);
        n.setVisibleToUser(true);
        if (clicks != null) {
            shadowOf(n).setOnPerformActionListener((action, args) -> {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) clicks.incrementAndGet();
                return true;
            });
        }
        return n;
    }

    /** root -> [ "确定" , "跳过广告" ]; returns the root, click counters via the arguments. */
    private static AccessibilityNodeInfo keywordTree(AtomicInteger otherClicks, AtomicInteger skipClicks) {
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        AccessibilityNodeInfo other = node("android.widget.TextView", "确定", "com.example.ad:id/ok", new Rect(0, 0, 200, 100), otherClicks);
        AccessibilityNodeInfo skip = node("android.widget.TextView", "跳过广告", "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), skipClicks);
        shadowOf(root).addChild(other);
        shadowOf(root).addChild(skip);
        return root;
    }

    private void startSkipAdProcess() throws Exception {
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertTrue(skipAdRunning());
        // the window-state scan above reads the active window once; tests count reads after it
        service.rootReads = 0;
    }

    // ------------------------------------------------------------------ tests

    @Test
    public void stateChanged_forTargetPackageStartsSkipAdProcess() throws Exception {
        assertFalse(skipAdRunning());
        startSkipAdProcess();
    }

    @Test
    public void stateChanged_forUnknownPackageDoesNotStartProcess() throws Exception {
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        assertFalse(skipAdRunning());
    }

    @Test
    public void stateChanged_switchingToAnotherPackageStopsProcess() throws Exception {
        startSkipAdProcess();
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        assertFalse(skipAdRunning());
    }

    @Test
    public void contentChanged_clicksTheNodeContainingKeyword() throws Exception {
        startSkipAdProcess();
        AtomicInteger other = new AtomicInteger(), skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(other, skip)));
        awaitExecutor();
        assertEquals(1, skip.get());
        assertEquals(0, other.get());
        assertEquals(0, pendingTraversals());
    }

    @Test
    public void contentChanged_sameWidgetIsClickedOnlyOncePerProcess() throws Exception {
        startSkipAdProcess();
        AtomicInteger skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        assertEquals(1, skip.get());

        // a new skip-ad process forgets the clicked widgets
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        startSkipAdProcess();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        assertEquals(2, skip.get());
    }

    @Test
    public void contentChanged_isIgnoredWhileNoProcessIsRunning() throws Exception {
        AtomicInteger skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        assertEquals(0, skip.get());
        assertEquals(0, pendingTraversals());
    }

    @Test
    public void contentChanged_fromOtherPackageIsIgnored() throws Exception {
        startSkipAdProcess();
        AtomicInteger skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged("com.android.systemui", keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        assertEquals(0, skip.get());
    }

    @Test
    public void contentChanged_afterDurationExpiresIsIgnored() throws Exception {
        startSkipAdProcess();
        int duration = Settings.getInstance().getSkipAdDuration();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(duration + 1));
        assertFalse(skipAdRunning());

        AtomicInteger skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), skip)));
        awaitExecutor();
        assertEquals(0, skip.get());
    }

    @Test
    public void widgetRule_clicksMatchingNodeAndStopsLookingForWidgets() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.activityName = AD_ACTIVITY;
        rule.idName = "com.example.ad:id/close";
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));

        startSkipAdProcess();
        assertNotNull(get(impl, "setTargetedWidgets"));

        AtomicInteger closeClicks = new AtomicInteger();
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), closeClicks);
        shadowOf(root).addChild(close);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, root));
        awaitExecutor();

        assertEquals(1, closeClicks.get());
        assertNotNull("widget rules stay active until the widget got its final attempt", activeWidgetRules());
        assertTrue("keyword matching keeps running", skipAdRunning());
    }

    @Test
    public void backPressure_keepsOnlyTheNewestSubTreesWhenWorkerIsBusy() throws Exception {
        startSkipAdProcess();

        // block the single worker so queued traversals pile up
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });

        int maxPending = ScanScheduler.MAX_PENDING_TRAVERSALS;
        AtomicInteger oldClicks = new AtomicInteger(), newClicks = new AtomicInteger();
        for (int i = 0; i < maxPending; i++) {
            impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), oldClicks)));
        }
        for (int i = 0; i < maxPending; i++) {
            impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), newClicks)));
        }
        assertEquals(maxPending, pendingTraversals());

        release.countDown();
        awaitExecutor();
        assertEquals(0, pendingTraversals());
        // the stale sub-trees were evicted, the newest ones scanned, the button clicked once
        assertEquals(0, oldClicks.get());
        assertEquals(1, newClicks.get());
        // ... and one full-window rescan was posted to make up for the evicted sub-trees
        assertTrue((Boolean) get(get(impl, "scanScheduler"), "rescanScheduled"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertFalse((Boolean) get(get(impl, "scanScheduler"), "rescanScheduled"));
    }

    @Test
    public void backPressure_neverEvictsTheFullWindowScan() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });

        // a window-state scan queued directly, then a flood of content events
        AtomicInteger stickyClicks = new AtomicInteger();
        java.lang.reflect.Method m = TouchHelperServiceImpl.class.getDeclaredMethod("scheduleTraversal",
                AccessibilityNodeInfo.class, Set.class, boolean.class, boolean.class);
        m.setAccessible(true);
        m.invoke(impl, keywordTree(new AtomicInteger(), stickyClicks), null, true, true);
        int maxPending = ScanScheduler.MAX_PENDING_TRAVERSALS;
        for (int i = 0; i < maxPending * 2; i++) {
            impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), new AtomicInteger())));
        }
        assertEquals(maxPending, pendingTraversals());

        release.countDown();
        awaitExecutor();
        assertEquals("the full-window scan ran first and found the button", 1, stickyClicks.get());
    }

    @Test
    public void backPressure_collapsesEventsForTheSameSourceAndKeepsTheNewestSnapshot() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });

        // the same label reports three times while the worker is busy; only the last
        // snapshot carries the keyword (e.g. a countdown that turns into "跳过")
        AtomicInteger clicks = new AtomicInteger();
        AccessibilityNodeInfo label = node("android.widget.TextView", "3s", "com.example.ad:id/count", new Rect(800, 100, 1000, 180), clicks);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, label));
        AccessibilityNodeInfo again = AccessibilityNodeInfo.obtain(label);
        again.setText("2s");
        impl.onAccessibilityEvent(contentChanged(AD_PKG, again));
        AccessibilityNodeInfo latest = AccessibilityNodeInfo.obtain(label);
        latest.setText("跳过");
        impl.onAccessibilityEvent(contentChanged(AD_PKG, latest));

        assertEquals("identical sub-trees must be queued once", 1, pendingTraversals());
        assertFalse("dedup is lossless and must not trigger a rescan", (Boolean) get(get(impl, "scanScheduler"), "rescanNeeded"));

        release.countDown();
        awaitExecutor();
        assertEquals("the queued scan must see the newest snapshot", 1, clicks.get());
        assertEquals(0, pendingTraversals());
    }

    @Test
    public void backPressure_collapsesRepeatedFullWindowScansOfTheSameWindow() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });
        java.lang.reflect.Method m = TouchHelperServiceImpl.class.getDeclaredMethod("scheduleTraversal",
                AccessibilityNodeInfo.class, Set.class, boolean.class, boolean.class);
        m.setAccessible(true);
        AtomicInteger clicks = new AtomicInteger();
        AccessibilityNodeInfo window = keywordTree(new AtomicInteger(), clicks);
        for (int i = 0; i < 5; i++) {
            m.invoke(impl, AccessibilityNodeInfo.obtain(window), null, true, true);
        }
        assertEquals("one pending scan per window", 1, pendingTraversals());
        release.countDown();
        awaitExecutor();
        assertEquals(1, clicks.get());
    }

    @Test
    public void drain_yieldsTheWorkerBetweenTwoScans() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });
        for (int i = 0; i < 3; i++) {
            impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), new AtomicInteger())));
        }
        assertEquals(3, pendingTraversals());
        // a task submitted after the events (like a scheduled position click) must not have to
        // wait for the whole backlog: the drain processes one sub-tree per executor task
        AtomicInteger pendingWhenRun = new AtomicInteger(-1);
        executor.execute(() -> pendingWhenRun.set(pendingTraversals()));

        release.countDown();
        awaitExecutor();
        assertEquals(2, pendingWhenRun.get());
        assertEquals(0, pendingTraversals());
    }

    @Test
    public void widgetRule_keepsPriorityOverAnEarlierKeywordMatchInTheSameTree() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.activityName = AD_ACTIVITY;
        rule.idName = "com.example.ad:id/close";
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();

        // keyword node comes first in BFS order, the user-defined close button later
        AtomicInteger keywordClicks = new AtomicInteger(), closeClicks = new AtomicInteger();
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        AccessibilityNodeInfo skipText = node("android.widget.TextView", "跳过", "com.example.ad:id/skip_text", new Rect(0, 0, 200, 100), keywordClicks);
        AccessibilityNodeInfo container = node("android.view.ViewGroup", null, null, new Rect(0, 100, 1080, 1920), null);
        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), closeClicks);
        shadowOf(root).addChild(skipText);
        shadowOf(root).addChild(container);
        shadowOf(container).addChild(close);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, root));
        awaitExecutor();

        assertEquals("the widget rule wins", 1, closeClicks.get());
        assertEquals("the keyword node is not clicked when a widget rule matched", 0, keywordClicks.get());

        // a later tree without the widget: the keyword path clicks
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), keywordClicks)));
        awaitExecutor();
        assertEquals(1, keywordClicks.get());
    }

    @Test
    public void keywordMatch_isClickedWhenNoWidgetRuleMatchesTheTree() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.idName = "com.example.ad:id/does_not_exist";
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();

        AtomicInteger other = new AtomicInteger(), skip = new AtomicInteger();
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(other, skip)));
        awaitExecutor();
        assertEquals(1, skip.get());
        assertEquals(0, other.get());
        assertNotNull("no widget matched, so widget matching stays active", activeWidgetRules());
    }

    private void evictBySpamming(int count) {
        for (int i = 0; i < count; i++) {
            impl.onAccessibilityEvent(contentChanged(AD_PKG,
                    node("android.widget.TextView", "Loading", "com.example.ad:id/label" + i, new Rect(0, i * 10, 100, i * 10 + 10), null)));
        }
    }

    @Test
    public void rescan_neverScansAnInputMethodWindow() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });
        AtomicInteger keyboardClicks = new AtomicInteger();
        evictBySpamming(5);
        // the keyboard pops up over the ad: IME window-state events keep the process running
        service.activeRoot = node(IME_PKG, "android.widget.TextView", "跳过", "ime:id/suggestion", new Rect(0, 1500, 300, 1600), keyboardClicks);
        impl.onAccessibilityEvent(stateChanged(IME_PKG, "android.inputmethodservice.SoftInputWindow"));
        assertTrue(skipAdRunning());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        release.countDown();
        awaitExecutor();
        assertTrue("the rescan did look at the active window", service.rootReads > 0);
        assertEquals("a window of an excluded package must never be clicked", 0, keyboardClicks.get());
    }

    @Test
    public void rescan_coversAnEvictedSubTreeOfTheTargetApp() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });
        AtomicInteger skipClicks = new AtomicInteger();
        AccessibilityNodeInfo skip = node("android.widget.TextView", "跳过", "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), skipClicks);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, skip));
        evictBySpamming(4); // pushes the skip sub-tree out of the queue
        service.activeRoot = skip;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertTrue("the rescan is scheduled without waiting for the worker", service.rootReads > 0);
        release.countDown();
        awaitExecutor();
        assertEquals(1, skipClicks.get());
    }

    @Test
    public void rescan_isNotPerformedOnceTheProcessStopped() throws Exception {
        startSkipAdProcess();
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        });
        AtomicInteger clicks = new AtomicInteger();
        evictBySpamming(5);
        service.activeRoot = node("android.widget.TextView", "跳过", "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), clicks);
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        release.countDown();
        awaitExecutor();
        assertEquals(0, clicks.get());
        assertEquals(0, service.rootReads);
    }

    @Test
    public void stateChanged_fullWindowScanIgnoresAWindowOfAnotherPackage() throws Exception {
        AtomicInteger clicks = new AtomicInteger();
        // the active window already moved on to the launcher when the event is handled
        service.activeRoot = node("com.example.launcher", "android.widget.TextView", "跳过", "launcher:id/x", new Rect(0, 0, 100, 100), clicks);
        startSkipAdProcess();
        awaitExecutor();
        assertEquals(0, clicks.get());
    }

    @Test
    public void stateChanged_toAnotherActivityOfTheSamePackageScansTheNewWindow() throws Exception {
        startSkipAdProcess();
        // the ad activity shows up after the main activity; its window holds the skip button
        AtomicInteger clicks = new AtomicInteger();
        service.activeRoot = keywordTree(new AtomicInteger(), clicks);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, "com.example.ad.SplashAdActivity"));
        assertTrue("the process keeps running across activities of the same package", skipAdRunning());
        awaitExecutor();
        assertEquals(1, service.rootReads);
        assertEquals(1, clicks.get());
    }

    @Test
    public void stateChanged_activityChangeInAnUnhandledPackageDoesNotScan() throws Exception {
        service.activeRoot = keywordTree(new AtomicInteger(), new AtomicInteger());
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Second"));
        assertFalse(skipAdRunning());
        awaitExecutor();
        assertEquals(0, service.rootReads);
    }

    // ------------------------------------------------------------------ click escalation

    private int gestures() {
        return shadowOf((android.accessibilityservice.AccessibilityService) service).getGesturesDispatched().size();
    }

    /** A "跳过" button that swallows ACTION_CLICK (returns true) but never goes away. */
    private static AccessibilityNodeInfo stubbornSkipButton(String text, AtomicInteger actionClicks) {
        return node("android.widget.TextView", text, "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), actionClicks);
    }

    @Test
    public void click_escalatesToAGestureWhenTheWidgetSurvivesActionClick() throws Exception {
        startSkipAdProcess();
        AtomicInteger actionClicks = new AtomicInteger();

        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过 5", actionClicks), null, true);
        assertEquals(1, actionClicks.get());
        assertEquals("first attempt is ACTION_CLICK only", 0, gestures());

        // the countdown label changed but it is the same widget; too soon for a retry
        ShadowSystemClock.advanceBy(Duration.ofMillis(200));
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过 4", actionClicks), null, true);
        assertEquals(1, actionClicks.get());
        assertEquals(0, gestures());

        // still there half a second later: ACTION_CLICK was a fake success, use a real touch
        ShadowSystemClock.advanceBy(Duration.ofMillis(400));
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过 4", actionClicks), null, true);
        assertEquals(1, actionClicks.get());
        assertEquals(1, gestures());

        // and then give up on this widget for the rest of the process
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过 3", actionClicks), null, true);
        assertEquals(1, actionClicks.get());
        assertEquals(1, gestures());
    }

    @Test
    public void click_fallsBackToAGestureImmediatelyWhenActionClickIsRejected() throws Exception {
        startSkipAdProcess();
        AccessibilityNodeInfo n = node("android.widget.TextView", "跳过", "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), null);
        shadowOf(n).setOnPerformActionListener((action, args) -> false);
        impl.iterateNodesToSkipAd(n, null, true);
        assertEquals(1, gestures());
    }

    @Test
    public void click_triesTheParentBeforeAGesture() throws Exception {
        startSkipAdProcess();
        AtomicInteger parentClicks = new AtomicInteger();
        AccessibilityNodeInfo container = node("android.widget.FrameLayout", null, "com.example.ad:id/skip_container", new Rect(790, 90, 1010, 190), parentClicks);
        AccessibilityNodeInfo label = node("android.widget.TextView", "跳过", null, new Rect(800, 100, 1000, 180), null);
        shadowOf(label).setOnPerformActionListener((action, args) -> false);
        shadowOf(container).addChild(label);
        impl.iterateNodesToSkipAd(container, null, true);
        assertEquals(1, parentClicks.get());
        assertEquals(0, gestures());
    }

    @Test
    public void click_neverDispatchesAGestureAtInvalidCoordinates() throws Exception {
        startSkipAdProcess();
        // not laid out yet: empty bounds at the origin, and ACTION_CLICK is rejected
        AccessibilityNodeInfo n = node("android.widget.TextView", "跳过", "com.example.ad:id/skip", new Rect(0, 0, 0, 0), null);
        shadowOf(n).setOnPerformActionListener((action, args) -> false);
        impl.iterateNodesToSkipAd(n, null, true);
        assertEquals("a tap at (0,0) would hit the status bar", 0, gestures());
    }

    @Test
    public void click_widgetRuleWithOnlyClickUsesAGestureRightAway() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.idName = "com.example.ad:id/close";
        rule.onlyClick = true;
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();

        AtomicInteger actionClicks = new AtomicInteger();
        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), actionClicks);
        impl.iterateNodesToSkipAd(close, (Set<PackageWidgetDescription>) get(impl, "setTargetedWidgets"), true);
        assertEquals(0, actionClicks.get());
        assertEquals(1, gestures());
    }

    @Test
    public void click_gestureIsNotDispatchedWhenTheWidgetIsGone() throws Exception {
        startSkipAdProcess();
        AtomicInteger actionClicks = new AtomicInteger();
        AccessibilityNodeInfo n = stubbornSkipButton("跳过", actionClicks);
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(n), null, true);
        assertEquals(1, actionClicks.get());

        // the ad closed in the meantime; a queued snapshot of the button is scanned later
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        AccessibilityNodeInfo stale = AccessibilityNodeInfo.obtain(n);
        shadowOf(stale).setRefreshReturnValue(false);
        impl.iterateNodesToSkipAd(stale, null, true);
        assertEquals("no gesture at the old coordinates", 0, gestures());
    }

    @Test
    public void click_gestureIsNotDispatchedIntoAnotherPackagesWindow() throws Exception {
        startSkipAdProcess();
        AtomicInteger actionClicks = new AtomicInteger();
        AccessibilityNodeInfo n = stubbornSkipButton("跳过", actionClicks);
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(n), null, true);
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        // after refresh the spot belongs to the launcher
        n.setPackageName("com.example.launcher");
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(n), null, true);
        assertEquals(0, gestures());
    }

    @Test
    public void click_widgetRuleGetsItsGestureEscalationToo() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.idName = "com.example.ad:id/close";
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();
        Set<PackageWidgetDescription> targets = (Set<PackageWidgetDescription>) get(impl, "setTargetedWidgets");

        // ACTION_CLICK is swallowed and the close button (no keyword on it) stays
        AtomicInteger actionClicks = new AtomicInteger();
        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), actionClicks);
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(close), targets, true);
        assertEquals(1, actionClicks.get());
        assertNotNull("rules must stay active so the button can be found again", activeWidgetRules());

        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(close), targets, true);
        assertEquals(1, actionClicks.get());
        assertEquals("second sighting escalates to a gesture", 1, gestures());
        assertNull("final attempt made, widget rules are done", activeWidgetRules());
    }

    @Test
    public void click_finalAttemptOfAnOlderProcessDoesNotDisableTheNewProcessRules() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.idName = "com.example.ad:id/close";
        rule.onlyClick = true;
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();

        // first attempt in the old process
        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), null);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, close));
        awaitExecutor();
        assertEquals(1, gestures());
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));

        // the final attempt of the old process blocks inside dispatchGesture ...
        service.gestureEntered = new CountDownLatch(1);
        service.gestureGate = new CountDownLatch(1);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, close));
        assertTrue(service.gestureEntered.await(5, TimeUnit.SECONDS));

        // ... while the user leaves and re-enters the app: new process, same rule set
        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        startSkipAdProcess();
        service.gestureGate.countDown();
        awaitExecutor();
        assertEquals("the old final gesture went out", 2, gestures());

        assertNotNull("the old FINAL must not switch off the new process' widget rules", activeWidgetRules());
        // the button of the new ad is still handled by the rule
        impl.onAccessibilityEvent(contentChanged(AD_PKG, close));
        awaitExecutor();
        assertEquals(3, gestures());
    }

    @Test
    public void click_refusedGesturesDoNotConsumeAttempts() throws Exception {
        PackageWidgetDescription rule = new PackageWidgetDescription();
        rule.packageName = AD_PKG;
        rule.idName = "com.example.ad:id/close";
        rule.onlyClick = true;
        Map<String, Set<PackageWidgetDescription>> rules = new HashMap<>();
        rules.put(AD_PKG, new HashSet<>(Collections.singleton(rule)));
        set(impl, "mapPackageWidgets", TouchHelperServiceImpl.snapshotWidgets(rules));
        startSkipAdProcess();
        Set<PackageWidgetDescription> targets = (Set<PackageWidgetDescription>) get(impl, "setTargetedWidgets");

        AccessibilityNodeInfo close = node("android.widget.ImageView", null, "com.example.ad:id/close", new Rect(900, 50, 1000, 150), null);
        close.setVisibleToUser(false);
        for (int i = 0; i < 3; i++) {
            impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(close), targets, true);
            ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        }
        assertEquals(0, gestures());

        // the button becomes visible: it must still get its click
        close.setVisibleToUser(true);
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(close), targets, true);
        assertEquals(1, gestures());
    }

    @Test
    public void click_finishedUnderAnOlderProcessDoesNotCountForTheNewOne() throws Exception {
        startSkipAdProcess();
        // ACTION_CLICK blocks (slow app) while the user leaves and re-enters the app
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger actionClicks = new AtomicInteger();
        AccessibilityNodeInfo slow = node("android.widget.TextView", "跳过", "com.example.ad:id/skip", new Rect(800, 100, 1000, 180), null);
        shadowOf(slow).setOnPerformActionListener((action, args) -> {
            actionClicks.incrementAndGet();
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return true;
        });
        impl.onAccessibilityEvent(contentChanged(AD_PKG, slow));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Object oldSession = get(impl, "session");

        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        startSkipAdProcess();               // new process, fresh attempt table
        Object newSession = get(impl, "session");
        release.countDown();                // old click returns now
        awaitExecutor();
        assertEquals(1, actionClicks.get());
        // whatever the interleaving, the record lands in the session the scan started under
        assertEquals(1, ((Map<?, ?>) get(oldSession, "clickedWidgets")).size());
        assertEquals(0, ((Map<?, ?>) get(newSession, "clickedWidgets")).size());

        // the same button in the new ad: first attempt again, not blocked and not a gesture
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过", actionClicks), null, true);
        assertEquals(2, actionClicks.get());
        assertEquals(0, gestures());
    }

    @Test
    public void traversal_startedUnderAnOlderProcessStopsWhenANewOneBegins() throws Exception {
        startSkipAdProcess();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger laterClicks = new AtomicInteger();
        // first child blocks in ACTION_CLICK, second child would be clicked by a continuing scan
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        AccessibilityNodeInfo slow = node("android.widget.TextView", "跳过", "com.example.ad:id/a", new Rect(0, 0, 100, 50), null);
        shadowOf(slow).setOnPerformActionListener((action, args) -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return false;                   // rejected, so the scan would go on
        });
        shadowOf(slow).setRefreshReturnValue(false); // and no gesture either
        AccessibilityNodeInfo later = node("android.widget.TextView", "跳过", "com.example.ad:id/b", new Rect(0, 100, 100, 150), laterClicks);
        shadowOf(root).addChild(slow);
        shadowOf(root).addChild(later);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, root));
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        startSkipAdProcess();
        release.countDown();
        awaitExecutor();
        assertEquals("the stale scan must not click into the new process", 0, laterClicks.get());
    }

    @Test
    public void click_attemptsAreForgottenByANewProcess() throws Exception {
        startSkipAdProcess();
        AtomicInteger actionClicks = new AtomicInteger();
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过", actionClicks), null, true);
        assertEquals(1, actionClicks.get());

        impl.onAccessibilityEvent(stateChanged("com.example.other", "com.example.other.Main"));
        startSkipAdProcess();
        impl.iterateNodesToSkipAd(stubbornSkipButton("跳过", actionClicks), null, true);
        assertEquals(2, actionClicks.get());
    }

    // ------------------------------------------------------------------ wake-up / unlock

    private void broadcast(String action) {
        new UserPresentReceiver().onReceive(service, new Intent(action));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void wakeup_inTargetAppRestartsTheProcessAndScansTheWindowTwice() throws Exception {
        // the app was in the foreground, its process finished long ago
        startSkipAdProcess();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
        assertFalse(skipAdRunning());

        AtomicInteger clicks = new AtomicInteger();
        service.activeRoot = keywordTree(new AtomicInteger(), clicks);
        broadcast(Intent.ACTION_USER_PRESENT);
        assertTrue(skipAdRunning());
        awaitExecutor();
        assertEquals("scanned right away", 1, service.rootReads);
        assertEquals(1, clicks.get());

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100));
        awaitExecutor();
        assertEquals("and once more a second later", 2, service.rootReads);
    }

    @Test
    public void wakeup_alsoReactsToScreenOn() throws Exception {
        startSkipAdProcess();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
        assertFalse(skipAdRunning());
        broadcast(Intent.ACTION_SCREEN_ON);
        assertTrue(skipAdRunning());
    }

    @Test
    public void wakeup_inAnUnhandledAppDoesNothing() throws Exception {
        // last foreground app is whitelisted / the launcher
        impl.onAccessibilityEvent(stateChanged("com.example.launcher", "com.example.launcher.Home"));
        service.activeRoot = keywordTree(new AtomicInteger(), new AtomicInteger());
        broadcast(Intent.ACTION_USER_PRESENT);
        assertFalse(skipAdRunning());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        awaitExecutor();
        assertEquals(0, service.rootReads);
    }

    @Test
    public void wakeup_ignoresTheWindowOfAnotherPackage() throws Exception {
        startSkipAdProcess();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
        // the keyguard is still the active window when the broadcast arrives
        AtomicInteger clicks = new AtomicInteger();
        service.activeRoot = node("com.android.systemui", "android.widget.TextView", "跳过", "keyguard:id/x", new Rect(0, 0, 100, 100), clicks);
        broadcast(Intent.ACTION_USER_PRESENT);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        awaitExecutor();
        assertEquals(0, clicks.get());
    }

    // ------------------------------------------------------------------ warm start detected from events

    private void setKeyguardLocked(boolean locked) {
        KeyguardManager km = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
        shadowOf(km).setKeyguardLocked(locked);
    }

    private void finishProcess() throws Exception {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
        assertFalse(skipAdRunning());
    }

    @Test
    public void warmStart_afterTheLockScreenRestartsTheProcessWithoutAnyBroadcast() throws Exception {
        startSkipAdProcess();
        finishProcess();

        // screen off, lock screen shown (a system window that is not an activity), unlock
        setKeyguardLocked(true);
        impl.onAccessibilityEvent(stateChanged("com.android.systemui", "android.widget.FrameLayout"));
        assertFalse(skipAdRunning());
        setKeyguardLocked(false);
        AtomicInteger clicks = new AtomicInteger();
        service.activeRoot = keywordTree(new AtomicInteger(), clicks);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));

        assertTrue(skipAdRunning());
        awaitExecutor();
        assertEquals("the returning window is scanned", 1, service.rootReads);
        assertEquals(1, clicks.get());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100));
        awaitExecutor();
        assertEquals("and once more a second later", 2, service.rootReads);
    }

    @Test
    public void warmStart_waitsUntilTheDeviceIsActuallyUnlocked() throws Exception {
        startSkipAdProcess();
        finishProcess();
        setKeyguardLocked(true);
        impl.onAccessibilityEvent(stateChanged("com.android.systemui", "android.widget.FrameLayout"));
        // the app draws a window while the keyguard is still up (e.g. a notification action)
        impl.onAccessibilityEvent(stateChanged(AD_PKG, "android.widget.FrameLayout"));
        assertFalse("still locked, nothing to skip yet", skipAdRunning());
        assertTrue("the warm start is still pending", (Boolean) get(impl, "wakeupPending"));

        setKeyguardLocked(false);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertTrue(skipAdRunning());
    }

    @Test
    public void wakeup_broadcastWhileLockedDefersToTheReturningWindow() throws Exception {
        startSkipAdProcess();
        finishProcess();
        setKeyguardLocked(true);
        broadcast(Intent.ACTION_SCREEN_ON);
        assertFalse("SCREEN_ON with the keyguard up must not start a 4 s process nobody can see", skipAdRunning());
        assertTrue((Boolean) get(impl, "wakeupPending"));

        // no USER_PRESENT on this device; the app's window comes back after the unlock
        setKeyguardLocked(false);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertTrue(skipAdRunning());
    }

    @Test
    public void warmStart_isNotTriggeredByTheNotificationShade() throws Exception {
        startSkipAdProcess();
        finishProcess();
        // a system window while the device stays unlocked and interactive (shade, volume panel)
        setKeyguardLocked(false);
        impl.onAccessibilityEvent(stateChanged("com.android.systemui", "android.widget.FrameLayout"));
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertFalse(skipAdRunning());
        assertEquals(0, service.rootReads);
    }

    @Test
    public void warmStart_isNotTriggeredByTheAppsOwnDialogs() throws Exception {
        startSkipAdProcess();
        finishProcess();
        setKeyguardLocked(true); // even with a locked keyguard flag, same-package windows are not a cover
        impl.onAccessibilityEvent(stateChanged(AD_PKG, "android.widget.FrameLayout"));
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertFalse(skipAdRunning());
    }

    @Test
    public void warmStart_ofAnUnhandledAppDoesNothing() throws Exception {
        impl.onAccessibilityEvent(stateChanged("com.example.launcher", "com.example.launcher.Home"));
        setKeyguardLocked(true);
        impl.onAccessibilityEvent(stateChanged("com.android.systemui", "android.widget.FrameLayout"));
        setKeyguardLocked(false);
        impl.onAccessibilityEvent(stateChanged("com.example.launcher", "com.example.launcher.Home"));
        assertFalse(skipAdRunning());
        assertEquals(0, service.rootReads);
    }

    // ------------------------------------------------------------------ disclosure gate

    @Test
    public void service_staysIdleUntilTheDisclosureIsAccepted() throws Exception {
        Settings.getInstance().setDisclosureAccepted(false);
        AtomicInteger clicks = new AtomicInteger();
        service.activeRoot = keywordTree(new AtomicInteger(), clicks);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertFalse("no skip-ad process without consent", skipAdRunning());
        assertEquals("the screen is not read without consent", 0, service.rootReads);
        impl.onAccessibilityEvent(contentChanged(AD_PKG, keywordTree(new AtomicInteger(), clicks)));
        awaitExecutor();
        assertEquals(0, clicks.get());
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("the user is told once where to confirm", 1,
                org.robolectric.shadows.ShadowToast.shownToastCount());

        // consent recorded: the very next event is handled
        Settings.getInstance().setDisclosureAccepted(true);
        impl.onAccessibilityEvent(stateChanged(AD_PKG, AD_ACTIVITY));
        assertTrue(skipAdRunning());
        awaitExecutor();
        assertEquals(1, clicks.get());
    }

    @Test
    public void disclosureConsent_isPersisted() throws Exception {
        Settings settings = Settings.getInstance();
        // the singleton keeps the SharedPreferences it was created with; read through it
        android.content.SharedPreferences prefs = (android.content.SharedPreferences) get(settings, "mPreference");
        settings.setDisclosureAccepted(false);
        assertFalse(settings.isDisclosureAccepted());
        assertFalse(prefs.getBoolean("ACCESSIBILITY_DISCLOSURE_ACCEPTED", true));
        settings.setDisclosureAccepted(true);
        assertTrue(settings.isDisclosureAccepted());
        assertTrue(prefs.getBoolean("ACCESSIBILITY_DISCLOSURE_ACCEPTED", false));
    }

    @Test
    public void onUnbind_shutsDownWorkerAndStopsProcess() throws Exception {
        startSkipAdProcess();
        service.onUnbind(new Intent());
        assertTrue(executor.isShutdown());
        assertFalse(skipAdRunning());
    }

    @Test
    public void traversal_recyclesEveryNodeItObtains() throws Exception {
        startSkipAdProcess();
        AtomicInteger skip = new AtomicInteger();
        AccessibilityNodeInfo tree = keywordTree(new AtomicInteger(), skip);
        // only track the instances the traversal itself obtains (getSource()/getChild() return clones)
        ShadowAccessibilityNodeInfo.resetObtainedInstances();
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(tree), null, true);
        assertEquals(1, skip.get());
        assertFalse("traversal leaked AccessibilityNodeInfo instances",
                ShadowAccessibilityNodeInfo.areThereUnrecycledNodes(true));
    }

    @Test
    public void contentChanged_bubblesUpToClickableAncestor_whenChildTextNodeIsNotClickable() throws Exception {
        startSkipAdProcess();
        AtomicInteger containerClicks = new AtomicInteger();
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        // Container button with click listener
        AccessibilityNodeInfo container = node("android.widget.LinearLayout", null, "com.example.ad:id/skip_btn",
                new Rect(800, 100, 1000, 180), containerClicks);
        container.setClickable(true);

        // Child TextView inside container has "跳过", but is not clickable
        AccessibilityNodeInfo textNode = node("android.widget.TextView", "跳过", null,
                new Rect(810, 110, 990, 170), null);
        textNode.setClickable(false);
        shadowOf(textNode).setOnPerformActionListener((action, args) -> false);

        shadowOf(container).addChild(textNode);
        shadowOf(root).addChild(container);

        impl.onAccessibilityEvent(contentChanged(AD_PKG, root));
        awaitExecutor();
        assertEquals(1, containerClicks.get());
    }

    @Test
    public void contentChanged_matchesCompositeSplitKeywordInContainer() throws Exception {
        startSkipAdProcess();
        AtomicInteger containerClicks = new AtomicInteger();
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        // Container button containing split text: child 0 "跳", child 1 "过"
        AccessibilityNodeInfo container = node("android.widget.LinearLayout", null, "com.example.ad:id/skip_box",
                new Rect(800, 100, 1000, 180), containerClicks);
        container.setClickable(true);

        AccessibilityNodeInfo part1 = node("android.widget.TextView", "跳", null,
                new Rect(800, 100, 890, 180), null);
        AccessibilityNodeInfo part2 = node("android.widget.TextView", "过", null,
                new Rect(900, 100, 990, 180), null);

        shadowOf(container).addChild(part1);
        shadowOf(container).addChild(part2);
        shadowOf(root).addChild(container);

        impl.onAccessibilityEvent(contentChanged(AD_PKG, root));
        awaitExecutor();
        assertEquals(1, containerClicks.get());
    }

    @Test
    public void traversal_recyclesCompositeNodesProperly() throws Exception {
        startSkipAdProcess();
        AtomicInteger containerClicks = new AtomicInteger();
        AccessibilityNodeInfo root = node("android.widget.FrameLayout", null, null, new Rect(0, 0, 1080, 1920), null);
        AccessibilityNodeInfo container = node("android.widget.LinearLayout", null, null,
                new Rect(800, 100, 1000, 180), containerClicks);
        container.setClickable(true);
        shadowOf(container).addChild(node("android.widget.TextView", "跳", null, new Rect(800, 100, 890, 180), null));
        shadowOf(container).addChild(node("android.widget.TextView", "过", null, new Rect(900, 100, 990, 180), null));
        shadowOf(root).addChild(container);

        ShadowAccessibilityNodeInfo.resetObtainedInstances();
        impl.iterateNodesToSkipAd(AccessibilityNodeInfo.obtain(root), null, true);
        assertEquals(1, containerClicks.get());
        assertFalse("composite traversal leaked AccessibilityNodeInfo instances",
                ShadowAccessibilityNodeInfo.areThereUnrecycledNodes(true));
    }

    private AccessibilityNodeInfo guardedNode(String pkg,int window,Rect bounds,AtomicInteger clicks) {
        AccessibilityNodeInfo n=node(pkg,"android.widget.Button","Skip",pkg+":id/skip",bounds,clicks);
        n.setEnabled(true);
        android.view.accessibility.AccessibilityWindowInfo w=android.view.accessibility.AccessibilityWindowInfo.obtain();
        shadowOf(w).setId(window);
        shadowOf(n).setAccessibilityWindowInfo(w);
        shadowOf(n).setRefreshReturnValue(true);
        return n;
    }

    @Test public void m4LiveTargetRefusesOldWindowWrongPackageAndDisabledNode() {
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo valid=guardedNode(AD_PKG,17,new Rect(10,10,100,80),clicks);
        service.activeRoot=valid;
        java.util.concurrent.atomic.AtomicBoolean current=new java.util.concurrent.atomic.AtomicBoolean(true);
        long now=android.os.SystemClock.uptimeMillis();
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,17,1,now+10000,current::get);
        ActionExecutor executor=new ActionExecutor(service,p->true,s->{});
        ActionExecutor.ClickSession session=new ActionExecutor.ClickSession();
        assertTrue(guard.validate(valid,n->true));
        assertEquals(ActionExecutor.ClickResult.CLICKED,executor.clickGuarded(valid,false,"test",session,n->true,guard));
        assertEquals(1,clicks.get());
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        service.activeRoot=guardedNode(AD_PKG,18,new Rect(10,10,100,80),null);
        assertEquals(ActionExecutor.ClickResult.NONE,executor.clickGuarded(valid,true,"test",session,n->true,guard));
        service.activeRoot=guardedNode("other.app",17,new Rect(10,10,100,80),null);
        assertFalse(guard.validate(valid,n->true));
        service.activeRoot=valid;
        valid.setEnabled(false);
        assertFalse(guard.validate(valid,n->true));
        valid.setEnabled(true);
        assertFalse(guard.validate(valid,n->false));
        current.set(false);
        assertFalse(guard.validate(valid,n->true));
        assertEquals(0,gestures());
    }

    @Test public void m4LiveTargetRejectsInvalidBoundsAndExpiredSession() {
        AccessibilityNodeInfo node=guardedNode(AD_PKG,19,new Rect(-1,10,100,80),new AtomicInteger());
        service.activeRoot=node;
        long now=android.os.SystemClock.uptimeMillis();
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,19,1,now+100,()->true);
        assertFalse(guard.validate(node,n->true));
        node.setBoundsInScreen(new Rect(10,10,100,80));
        assertTrue(guard.validate(node,n->true));
        ShadowSystemClock.advanceBy(Duration.ofMillis(100));
        assertFalse(guard.validate(node,n->true));
        assertFalse(guard.position(15,15));
    }

    @Test public void m4RotationInvalidatesTargetBeforeDispatch() {
        AccessibilityNodeInfo n=guardedNode(AD_PKG,22,new Rect(10,10,100,80),null);
        service.activeRoot=n;
        long now=android.os.SystemClock.uptimeMillis();
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,22,1,now+1000,()->true);
        assertTrue(guard.validate(n,x->true));
        android.view.Display display=((android.view.WindowManager)service.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        int prior=display.getRotation();
        try {
            shadowOf(display).setRotation((prior+1)%4);
            assertFalse(guard.validate(n,x->true));
            assertFalse(guard.position(50,50));
        } finally {shadowOf(display).setRotation(prior);}
    }


    @Test public void m51NativeAuthorizationRequiresExactKeyAndRechecksAfterConfirm() {
        AtomicInteger clicks=new AtomicInteger(), authorizations=new AtomicInteger(), checks=new AtomicInteger();
        AccessibilityNodeInfo node=guardedNode(AD_PKG,31,new Rect(10,10,100,80),clicks);
        service.activeRoot=node;
        java.util.concurrent.atomic.AtomicBoolean current=new java.util.concurrent.atomic.AtomicBoolean(true);
        long now=android.os.SystemClock.uptimeMillis();
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,31,1,now+10000,current::get);
        ActionExecutor executor=new ActionExecutor(service,p->true,s->{});
        ActionExecutor.ClickSession session=new ActionExecutor.ClickSession();
        assertEquals(ActionExecutor.ClickResult.NONE,executor.clickGuarded(node,false,"test",session,
                n->true,guard,"rust","wrong-key",authorizations::incrementAndGet));
        assertEquals(0,authorizations.get());
        assertEquals(ActionExecutor.ClickResult.NONE,executor.clickGuarded(node,false,"test",session,n->true,
                guard,"rust",ActionExecutor.clickKey(node),()->{authorizations.incrementAndGet();current.set(false);}));
        assertEquals(1,authorizations.get());assertEquals(0,clicks.get());
        current.set(true);
        assertEquals(ActionExecutor.ClickResult.CLICKED,executor.clickGuarded(node,false,"test",session,
                n->{checks.incrementAndGet();return true;},guard,"rust",ActionExecutor.clickKey(node),authorizations::incrementAndGet));
        assertEquals(2,authorizations.get());assertEquals(2,checks.get());assertEquals(1,clicks.get());
        assertEquals(ActionExecutor.ClickResult.NONE,executor.clickGuarded(node,false,"test",session,n->true,
                guard,"rust",ActionExecutor.clickKey(node),authorizations::incrementAndGet));
        assertEquals(2,authorizations.get()); // Java ledger refuses before native confirm
    }

    @Test public void m51SchedulerDropsOldEpochIncludingStickyScans() throws Exception {
        java.util.concurrent.atomic.AtomicLong epoch=new java.util.concurrent.atomic.AtomicLong(1);
        java.util.concurrent.atomic.AtomicLong seen=new java.util.concurrent.atomic.AtomicLong();
        AtomicInteger delivered=new AtomicInteger();
        CountDownLatch blocked=new CountDownLatch(1),release=new CountDownLatch(1),done=new CountDownLatch(1);
        ScheduledExecutorService worker=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        try {
            worker.execute(()->{blocked.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            assertTrue(blocked.await(3,TimeUnit.SECONDS));
            ScanScheduler scheduler=new ScanScheduler(()->worker,()->null,()->true,
                    (n,w,k,g)->{seen.set(g);delivered.incrementAndGet();AccessibilityNodes.recycle(n);done.countDown();},()->{},epoch::get);
            scheduler.scheduleTraversal(guardedNode(AD_PKG,41,new Rect(1,1,10,10),null),null,true,true);
            assertEquals(1,scheduler.pendingScanCount());
            epoch.set(2);
            scheduler.scheduleTraversal(guardedNode(AD_PKG,42,new Rect(1,1,10,10),null),null,true,true);
            assertEquals(1,scheduler.pendingScanCount()); // previous sticky work is already obsolete
            release.countDown();
            assertTrue(done.await(3,TimeUnit.SECONDS));
            assertEquals(2L,seen.get());
            assertEquals(1,delivered.get());
        } finally {release.countDown();worker.shutdownNow();}
    }


    @Test public void m62ServiceBurstsKeepNewestLiveSource() throws Exception {
        org.junit.Assume.assumeTrue(BuildConfig.M62_CONTENT_COALESCING);
        startSkipAdProcess();
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo leading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        leading.setText("Loading");
        AccessibilityNodeInfo latest=AccessibilityNodeInfo.obtain(leading);
        latest.setText("\u8df3\u8fc7");
        shadowOf(latest).setRefreshReturnValue(true);
        service.activeRoot=AccessibilityNodeInfo.obtain(latest);
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->leading);
        awaitExecutor();
        assertEquals(0,clicks.get());
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->latest);
        awaitExecutor();
        assertEquals("second exact subtree is deferred",0,clicks.get());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SubtreeBurstGate.INTERVAL_MS+1));
        awaitExecutor();
        assertEquals("latest source in same active window is clicked",1,clicks.get());
    }

    @Test public void m62ExpiredScopeAndOtherTargetDoNotReadOrClick() throws Exception {
        org.junit.Assume.assumeTrue(BuildConfig.M62_CONTENT_COALESCING);
        startSkipAdProcess();
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo leading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        leading.setText("Loading");
        AccessibilityNodeInfo latest=AccessibilityNodeInfo.obtain(leading);
        latest.setText("\u8df3\u8fc7");
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->leading);
        awaitExecutor();
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->latest);
        set(impl,"setPackages",new HashSet<>(java.util.Arrays.asList(AD_PKG,"another.allowed")));
        AtomicInteger reads=new AtomicInteger();
        impl.handleContentChange("another.allowed",17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->{reads.incrementAndGet();return null;});
        assertEquals(0,reads.get());
        impl.onAccessibilityEvent(stateChanged("com.example.other","com.example.other.Main"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        awaitExecutor();
        assertEquals(0,clicks.get());
    }

    @Test public void m62TrailingCannotClickWhenActiveWindowChanged() throws Exception {
        org.junit.Assume.assumeTrue(BuildConfig.M62_CONTENT_COALESCING);
        startSkipAdProcess();
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo leading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        leading.setText("Loading");
        AccessibilityNodeInfo latest=AccessibilityNodeInfo.obtain(leading);
        latest.setText("\u8df3\u8fc7");
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->leading);
        awaitExecutor();
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->latest);
        service.activeRoot=guardedNode(AD_PKG,18,new Rect(800,100,1000,180),clicks);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        awaitExecutor();
        assertEquals(0,clicks.get());
    }


    private void useGuardMode(GuardMode mode) throws Exception {
        service.onUnbind(new Intent());
        impl=new TouchHelperServiceImpl(service,mode);
        Field field=TouchHelperService.class.getDeclaredField("serviceImpl");
        field.setAccessible(true);field.set(service,impl);
        impl.onServiceConnected();
        executor=(ScheduledExecutorService)get(impl,"taskExecutorService");
        set(impl,"setPackages",new HashSet<>(java.util.Arrays.asList(AD_PKG,"another.allowed",GuardMode.FIXTURE_PACKAGE)));
        set(impl,"setWhiteList",Collections.emptySet());
        set(impl,"setIMEApps",Collections.singleton(IME_PKG));
        set(impl,"keyWordList",Collections.singletonList("Skip"));
        setKeyguardLocked(false);
        android.os.PowerManager power=(android.os.PowerManager)service.getSystemService(Context.POWER_SERVICE);
        shadowOf(power).setIsInteractive(true);
        service.activeRoot=null;
        service.rootReads=0;
    }

    @Test public void m63FormalJavaClicksAllowedNonFixtureTarget() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AtomicInteger clicks=new AtomicInteger();
        service.activeRoot=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        awaitExecutor();
        assertEquals(1,clicks.get());
        // Immediate repeat of the same key in the current session remains capped.
        impl.onAccessibilityEvent(contentChanged(AD_PKG,AccessibilityNodeInfo.obtain(service.activeRoot)));
        awaitExecutor();
        assertEquals(1,clicks.get());
    }

    @Test public void m63FixturePolicyCannotClickOtherAllowedPackage() throws Exception {
        useGuardMode(GuardMode.PRODUCTION_FIXTURE);
        AtomicInteger clicks=new AtomicInteger();
        service.activeRoot=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        awaitExecutor();
        assertFalse(skipAdRunning());assertEquals(0,clicks.get());
        service.activeRoot=guardedNode(GuardMode.FIXTURE_PACKAGE,18,new Rect(800,100,1000,180),clicks);
        impl.onAccessibilityEvent(stateChanged(GuardMode.FIXTURE_PACKAGE,GuardMode.FIXTURE_PACKAGE+".FixtureActivity"));
        awaitExecutor();
        assertEquals(1,clicks.get());
    }

    @Test public void m63RejectsDifferentActiveWindowEvenBeforeNewEvent() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo loading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        loading.setText("Loading");service.activeRoot=loading;
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));awaitExecutor();
        CountDownLatch release=new CountDownLatch(1);
        executor.execute(()->{try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException ignored){}});
        try {
            AccessibilityNodeInfo old=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
            impl.onAccessibilityEvent(contentChanged(AD_PKG,old));
            service.activeRoot=guardedNode(AD_PKG,18,new Rect(800,100,1000,180),clicks);
        } finally {release.countDown();}
        awaitExecutor();assertEquals(0,clicks.get());
    }

    @Test public void m63WhitelistOverridesCustomRulesAndOtherPackageSourceIsNotRead() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AtomicInteger reads=new AtomicInteger(),clicks=new AtomicInteger();
        AccessibilityNodeInfo loading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        loading.setText("Loading");service.activeRoot=loading;
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));awaitExecutor();
        impl.handleContentChange("another.allowed",17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->{reads.incrementAndGet();return null;});
        assertEquals(0,reads.get());
        set(impl,"setWhiteList",Collections.singleton(AD_PKG));
        impl.handleContentChange(AD_PKG,17,AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,()->{reads.incrementAndGet();return null;});
        awaitExecutor();assertEquals(0,reads.get());
    }

    @Test public void m63LegacyWidgetIdStillMatchesButBroadGeometryDoesNot() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo target=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        target.setText("Loading");service.activeRoot=target;
        PackageWidgetDescription rule=new PackageWidgetDescription();
        rule.packageName="";rule.activityName="";rule.idName=target.getViewIdResourceName();
        rule.position=new Rect(10,10,40,40);
        Map<String,Set<PackageWidgetDescription>> rules=new HashMap<>();
        rules.put(AD_PKG,new HashSet<>(Collections.singleton(rule)));
        set(impl,"mapPackageWidgets",TouchHelperServiceImpl.snapshotWidgets(rules));
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));awaitExecutor();
        assertEquals(1,clicks.get());
        assertEquals(new Rect(10,10,40,40),rule.position);
    }

    @Test public void m63BlankActivityPositionNeverDispatchesGesture() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AccessibilityNodeInfo loading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),new AtomicInteger());
        loading.setText("Loading");service.activeRoot=loading;
        Map<String,PackagePositionDescription> positions=new HashMap<>();
        positions.put(AD_PKG,new PackagePositionDescription(AD_PKG,"",100,100));
        set(impl,"mapPackagePositions",TouchHelperServiceImpl.snapshotPositions(positions));
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        Thread.sleep(380);awaitExecutor();
        assertEquals(0,gestures());
    }


    @Test public void m63ExplicitDeclaredPositionDispatchesOnlyOnce() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        shadowOf(service.getPackageManager()).addActivityIfNotPresent(new android.content.ComponentName(AD_PKG,AD_ACTIVITY));
        AccessibilityNodeInfo loading=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),new AtomicInteger());
        loading.setText("Loading");service.activeRoot=loading;
        Map<String,PackagePositionDescription> positions=new HashMap<>();
        positions.put(AD_PKG,new PackagePositionDescription(AD_PKG,AD_ACTIVITY,100,100));
        set(impl,"mapPackagePositions",TouchHelperServiceImpl.snapshotPositions(positions));
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        Thread.sleep(380);awaitExecutor();
        assertEquals(1,gestures());
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        Thread.sleep(380);awaitExecutor();
        assertEquals(1,gestures());
    }

    @Test public void m63PositionRefusesWindowChangeBeforeDelay() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        shadowOf(service.getPackageManager()).addActivityIfNotPresent(new android.content.ComponentName(AD_PKG,AD_ACTIVITY));
        AccessibilityNodeInfo first=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),new AtomicInteger());
        first.setText("Loading");service.activeRoot=first;
        Map<String,PackagePositionDescription> positions=new HashMap<>();
        positions.put(AD_PKG,new PackagePositionDescription(AD_PKG,AD_ACTIVITY,100,100));
        set(impl,"mapPackagePositions",TouchHelperServiceImpl.snapshotPositions(positions));
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));
        AccessibilityNodeInfo next=guardedNode(AD_PKG,18,new Rect(800,100,1000,180),new AtomicInteger());
        next.setText("Other");service.activeRoot=next;
        Thread.sleep(380);awaitExecutor();
        assertEquals(0,gestures());
    }

    @Test public void m63QueuedEvictionRescanIsBoundToOriginalGeneration() throws Exception {
        java.util.concurrent.atomic.AtomicLong epoch=new java.util.concurrent.atomic.AtomicLong(1);
        java.util.concurrent.ScheduledExecutorService worker=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        CountDownLatch release=new CountDownLatch(1);
        AtomicInteger rescans=new AtomicInteger();
        worker.execute(()->{try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException ignored){}});
        ScanScheduler scheduler=new ScanScheduler(()->worker,()->impl.receiverHandler,()->true,
                (n,w,k,g)->AccessibilityNodes.recycle(n),rescans::incrementAndGet,epoch::get);
        try {
            for(int i=0;i<6;i++)scheduler.scheduleTraversal(
                    node("android.widget.TextView","loading","test:id/"+i,new Rect(1,10*i+1,100,10*i+5),null),null,true,false);
            epoch.set(2);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals("eviction of old window must not scan new window",0,rescans.get());
        } finally {
            scheduler.clearPendingScans();release.countDown();worker.shutdown();
            worker.awaitTermination(5,TimeUnit.SECONDS);
        }
    }


    @Test public void m63ReparentedLabelCannotClickStaleParent() {
        AtomicInteger oldClicks=new AtomicInteger(),newClicks=new AtomicInteger();
        AccessibilityNodeInfo oldParent=guardedNode(AD_PKG,17,new Rect(780,80,1040,210),oldClicks);
        AccessibilityNodeInfo newParent=guardedNode(AD_PKG,17,new Rect(780,80,1040,210),newClicks);
        AccessibilityNodeInfo child=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),null);
        child.setClickable(false);
        shadowOf(oldParent).addChild(child);service.activeRoot=oldParent;
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,17,1,android.os.SystemClock.uptimeMillis()+10000,()->true,true);
        ActionExecutor action=new ActionExecutor(service,p->true,s->{});
        AtomicInteger rechecks=new AtomicInteger();
        ActionExecutor.ClickResult result=action.clickGuarded(child,false,"test",new ActionExecutor.ClickSession(),n->{
            if(rechecks.incrementAndGet()==2)shadowOf(newParent).addChild(child);
            return true;
        },guard);
        assertEquals(ActionExecutor.ClickResult.NONE,result);
        assertEquals(0,oldClicks.get());assertEquals(0,newClicks.get());
    }

    @Test public void m63MovedStickyControlCannotResetProductionBudget() {
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo initial=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        AccessibilityNodeInfo shifted=guardedNode(AD_PKG,17,new Rect(797,100,1000,180),clicks);
        AccessibilityNodeInfo shiftedAgain=guardedNode(AD_PKG,17,new Rect(794,100,1000,180),clicks);
        service.activeRoot=initial;
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,17,1,android.os.SystemClock.uptimeMillis()+10000,()->true,true);
        ActionExecutor action=new ActionExecutor(service,p->true,s->{});
        ActionExecutor.ClickSession session=new ActionExecutor.ClickSession();
        assertEquals(ActionExecutor.ClickResult.CLICKED,action.clickGuarded(initial,false,"test",session,n->true,guard));
        service.activeRoot=shifted;
        ShadowSystemClock.advanceBy(Duration.ofMillis(264));
        assertEquals(ActionExecutor.ClickResult.NONE,action.clickGuarded(shifted,false,"test",session,n->true,guard));
        ShadowSystemClock.advanceBy(Duration.ofMillis(300));
        assertEquals(ActionExecutor.ClickResult.CLICKED,action.clickGuarded(shifted,false,"test",session,n->true,guard));
        ShadowSystemClock.advanceBy(Duration.ofMillis(1035));
        service.activeRoot=shiftedAgain;
        assertEquals(ActionExecutor.ClickResult.NONE,action.clickGuarded(shiftedAgain,false,"test",session,n->true,guard));
        assertEquals(ActionExecutor.ClickResult.NONE,action.clickGuarded(shifted,false,"test",session,n->true,guard));
        assertFalse(action.clickGuardedPosition(100,100,session,guard));
        assertEquals(2,clicks.get());assertEquals(0,gestures());
        // Only a genuinely new skip session gets a fresh budget.
        assertEquals(ActionExecutor.ClickResult.CLICKED,action.clickGuarded(shiftedAgain,false,"test",new ActionExecutor.ClickSession(),n->true,guard));
        assertEquals(3,clicks.get());
    }

    @Test public void m63PositionAndNodeShareProductionBudget() {
        AtomicInteger clicks=new AtomicInteger();
        AccessibilityNodeInfo node=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
        service.activeRoot=node;
        LiveTarget guard=new LiveTarget(service,AD_PKG,AD_ACTIVITY,17,1,android.os.SystemClock.uptimeMillis()+10000,()->true,true);
        ActionExecutor action=new ActionExecutor(service,p->true,s->{});
        ActionExecutor.ClickSession session=new ActionExecutor.ClickSession();
        assertTrue(action.clickGuardedPosition(100,100,session,guard));
        assertEquals(ActionExecutor.ClickResult.NONE,action.clickGuarded(node,false,"test",session,n->true,guard));
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        assertEquals(ActionExecutor.ClickResult.CLICKED,action.clickGuarded(node,false,"test",session,n->true,guard));
        ShadowSystemClock.advanceBy(Duration.ofMillis(600));
        assertEquals(ActionExecutor.ClickResult.NONE,action.clickGuarded(node,false,"test",session,n->true,guard));
        assertEquals(1,clicks.get());assertEquals(1,gestures());
    }

    @Test public void m64ProductionServiceLoadsImportedV1RuleWithoutRewritingIt() throws Exception {
        String imported="{\""+AD_PKG+"\":[{\"packageName\":\""+AD_PKG+"\",\"activityName\":\"\",\"idName\":\""+AD_PKG+":id/skip\",\"position\":{\"left\":1,\"top\":2,\"right\":30,\"bottom\":40},\"onlyClick\":false}]}";
        Settings settings=Settings.getInstance();
        String previous=settings.getPackageWidgetsInString();
        try {
            assertTrue(settings.setPackageWidgetsInString(imported));
            useGuardMode(GuardMode.PRODUCTION);
            AtomicInteger clicks=new AtomicInteger();
            AccessibilityNodeInfo target=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),clicks);
            target.setText("Loading");service.activeRoot=target;
            impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));awaitExecutor();
            assertEquals(1,clicks.get());assertEquals(imported,settings.getPackageWidgetsInString());
            assertEquals(new Rect(1,2,30,40),settings.getPackageWidgets().get(AD_PKG).iterator().next().position);
        } finally {
            // Settings is a process singleton under Robolectric; do not leak fixture
            // data into unrelated legacy or guarded event scenarios.
            assertTrue(settings.setPackageWidgetsInString(previous));
        }
    }

    @Test public void m63DisabledFirstKeywordDoesNotHideValidSibling() throws Exception {
        useGuardMode(GuardMode.PRODUCTION);
        AtomicInteger refused=new AtomicInteger(),valid=new AtomicInteger();
        AccessibilityNodeInfo root=guardedNode(AD_PKG,17,new Rect(0,0,1080,2400),null);
        root.setText(null);root.setClickable(false);
        AccessibilityNodeInfo disabled=guardedNode(AD_PKG,17,new Rect(800,100,1000,180),refused);
        disabled.setEnabled(false);
        AccessibilityNodeInfo enabled=guardedNode(AD_PKG,17,new Rect(800,200,1000,280),valid);
        shadowOf(root).addChild(disabled);shadowOf(root).addChild(enabled);service.activeRoot=root;
        impl.onAccessibilityEvent(stateChanged(AD_PKG,AD_ACTIVITY));awaitExecutor();
        assertEquals(0,refused.get()); assertEquals(1,valid.get());
    }

}
