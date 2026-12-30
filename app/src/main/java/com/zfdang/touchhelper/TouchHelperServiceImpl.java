package com.zfdang.touchhelper;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicLong;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.zfdang.touchhelper.ActionExecutor.ClickSession;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public class TouchHelperServiceImpl {

    private static final String TAG = "TouchHelperServiceImpl";
    private final AccessibilityService service;
    private final GuardMode guardMode;
    private final ActionExecutor actionExecutor;
    private final NodeScanner nodeScanner;

    private Settings mSetting;

    // broadcast receiver handler
    private PackageChangeReceiver packageChangeReceiver;
    private UserPresentReceiver userPresentReceiver;

    public Handler receiverHandler;

    private volatile ScheduledExecutorService taskExecutorService;

    private volatile boolean skipAdRunning, skipAdByActivityPosition, skipAdByActivityWidget, skipAdByKeyword;
    private PackageManager packageManager;
    private KeyguardManager keyguardManager;
    private PowerManager powerManager;
    // set when the lock screen (or a dark screen) covered the current target app; the next window
    // of that app is then a warm start that may show a splash ad. Broadcasts such as USER_PRESENT
    // are not delivered to third-party apps on every device (OPPO: "oplus skip sp"), so this is
    // detected from the accessibility events themselves.
    private volatile boolean wakeupPending;
    // written on the main thread, read on the executor thread
    private volatile String currentPackageName, currentActivityName;
    private String packageName;
    private volatile Set<String> setPackages = Collections.emptySet();
    private volatile Set<String> setIMEApps = Collections.emptySet();
    private volatile Set<String> setWhiteList = Collections.emptySet();
    // per-process click state. startSkipAdProcess() installs a fresh session; traversals capture
    // the session they started under and only ever write to that one, so a click that completes
    // after the user re-entered the app cannot leak into the new process. See actionExecutor.clickNode().
    private volatile ClickSession session = new ClickSession();
    private volatile Future<?> positionClickFuture;

    /** the widget rules still in force for the current process, or null */
    private Set<PackageWidgetDescription> activeWidgetRules() {
        return session.widgetRulesDone ? null : setTargetedWidgets;
    }

    private volatile List<String> keyWordList = Collections.emptyList();
    private final RuleEvaluator ruleEvaluator = new JavaRuleEvaluator();
    private static final class KeywordSnapshot {
        final List<String> source;
        final RuleEvaluator.KeywordMatcher matcher;
        KeywordSnapshot(List<String> source, RuleEvaluator.KeywordMatcher matcher) { this.source = source; this.matcher = matcher; }
    }
    private volatile KeywordSnapshot keywordSnapshot;
    private RuleEvaluator.KeywordMatcher currentKeywordMatcher() {
        List<String> source = keyWordList;
        KeywordSnapshot cached = keywordSnapshot;
        if (cached != null && cached.source == source) return cached.matcher;
        KeywordSnapshot fresh = new KeywordSnapshot(source, ruleEvaluator.compileKeywords(source));
        keywordSnapshot = fresh;
        return fresh.matcher;
    }

    // immutable snapshots of the user rules, replaced wholesale when settings change
    private volatile Map<String, PackagePositionDescription> mapPackagePositions = Collections.emptyMap();
    private volatile Map<String, Set<PackageWidgetDescription>> mapPackageWidgets = Collections.emptyMap();
    private volatile Set<PackageWidgetDescription> setTargetedWidgets;

    private final AtomicLong foregroundGeneration=new AtomicLong();
    private volatile long sessionDeadline;
    private void invalidateForeground() {
        contentBurst.reset();
        if(guardMode.guarded) foregroundGeneration.incrementAndGet();
    }
    private final ScanScheduler scanScheduler = new ScanScheduler(() -> taskExecutorService,
            () -> receiverHandler, () -> skipAdRunning, this::iterateNodesToSkipAd, this::rescanActiveWindow, foregroundGeneration::get);

    /** Only numeric/scope metadata and owned node snapshots, never a retained event. */
    private static final class ContentRequest {
        final AccessibilityNodeInfo root;
        final String pkg;
        final int window;
        final long generation;
        final ClickSession session;
        final Set<PackageWidgetDescription> widgets;
        final boolean byKeyword;
        ContentRequest(AccessibilityNodeInfo root,String pkg,int window,long generation,
                       ClickSession session,Set<PackageWidgetDescription> widgets,boolean byKeyword) {
            this.root=root;this.pkg=pkg;this.window=window;this.generation=generation;
            this.session=session;this.widgets=widgets;this.byKeyword=byKeyword;
        }
        ContentRequest identityCopy() {
            return new ContentRequest(AccessibilityNodeInfo.obtain(root),pkg,window,generation,session,widgets,byKeyword);
        }
        boolean sameSource(ContentRequest other) {
            return window==other.window && generation==other.generation && session==other.session
                    && pkg.equals(other.pkg) && root.equals(other.root);
        }
    }

    private final SubtreeBurstGate<ContentRequest> contentBurst=new SubtreeBurstGate<>(
            new SubtreeBurstGate.Timer() {
                public boolean postAt(Runnable callback,long at) {
                    Handler handler=receiverHandler;
                    return handler!=null&&handler.postAtTime(callback,at);
                }
                public void remove(Runnable callback) {
                    Handler handler=receiverHandler;
                    if(handler!=null)handler.removeCallbacks(callback);
                }
            },SystemClock::uptimeMillis,ContentRequest::sameSource,ContentRequest::identityCopy,
            item->AccessibilityNodes.recycle(item.root),this::deliverContentRequest);

    // try to click 5 times, first click after 300ms, and delayed for 500ms for future clicks
    private static final int PACKAGE_POSITION_CLICK_FIRST_DELAY = 300;
    private static final int PACKAGE_POSITION_CLICK_RETRY_INTERVAL = 500;
    private static final int PACKAGE_POSITION_CLICK_RETRY = 6;
    private final CustomizationOverlay overlayController;

    public TouchHelperServiceImpl(AccessibilityService service) {
        this(service,GuardMode.configured());
    }
    // Testable policy boundary; a normal APK's public constructor uses only its compiled mode.
    TouchHelperServiceImpl(AccessibilityService service,GuardMode guardMode) {
        this.service = service;
        this.guardMode=guardMode;
        this.actionExecutor = new ActionExecutor(service, pkg -> setPackages.contains(pkg), this::ShowToastInIntentService);
        this.nodeScanner = new NodeScanner(service, ruleEvaluator, actionExecutor, () -> skipAdRunning,
                () -> session, this::currentKeywordMatcher, () -> keyWordList);
        this.overlayController = new CustomizationOverlay(service, () -> currentPackageName, () -> currentActivityName,
                this::refreshCustomizedRules, this::ShowToastInIntentService);
    }

    public void onServiceConnected() {
        try {
            // the following codes are not necessary
//            // set accessibility configuration
//            AccessibilityServiceInfo asi = service.getServiceInfo();
//
//            // If you only want this service to work with specific applications, set their
//            // package names here. Otherwise, when the service is activated, it will listen
//            // to events from all applications.
//
//            // Set the type of feedback your service will provide.
//            asi.feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK;
//
//            // Default services are invoked only if no package-specific ones are present
//            // for the type of AccessibilityEvent generated. This service *is*
////            asi.packageNames = new String[] {"com.example.android.myFirstApp", "com.example.android.mySecondApp"};
//
//            // application-specific, so the flag isn't necessary. If this was a
//            // general-purpose service, it would be worth considering setting the
//            // DEFAULT flag.
//            asi.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
//                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
//                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
//                    | AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES
//                    | AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT;
//            asi.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
//            asi.notificationTimeout = 50;
//            service.setServiceInfo(asi);

            // initialize parameters
            currentPackageName = "Initial PackageName";
            currentActivityName = "Initial ClassName";

            packageName = service.getPackageName();

            // read settings from sharedPreferences
            mSetting = Settings.getInstance();

            // key words
            keyWordList = mSetting.getKeyWordList();
            if (BuildConfig.DEBUG) {
                Log.d(TAG, keyWordList.toString());
            }

            // whitelist of packages
            setWhiteList = mSetting.getWhitelistPackages();

            // load pre-defined widgets or positions
            refreshCustomizedRules();

            // collect all installed packages
            packageManager = service.getPackageManager();
            updatePackage();

            keyguardManager = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
            powerManager = (PowerManager) service.getSystemService(Context.POWER_SERVICE);

            session = new ClickSession();

            // install receiver and handler for broadcasting events
            InstallReceiverAndHandler();

            // create future task
            if (taskExecutorService == null || taskExecutorService.isShutdown()) {
                taskExecutorService = Executors.newSingleThreadScheduledExecutor();
            }
        } catch (Throwable e) {
            Log.e(TAG, Utilities.getTraceStackInString(e));
        }
    }

    public void onInterrupt(){
        dismissActivityCustomizationDialog();
        stopSkipAdProcess();
    }

    /**
     * Take immutable snapshots of the widget / position rules. The executor thread iterates
     * these while the UI may be editing the live maps held by {@link Settings}, so the service
     * never shares a mutable collection with the settings screens.
     */
    private void refreshCustomizedRules() {
        invalidateForeground();
        mapPackageWidgets = snapshotWidgets(mSetting.getPackageWidgets());
        if(guardMode.guarded) setTargetedWidgets=mapPackageWidgets.get(currentPackageName);
        Map<String, PackagePositionDescription> positions = mSetting.getPackagePositions();
        mapPackagePositions = snapshotPositions(positions);
    }

    static Map<String,PackagePositionDescription> snapshotPositions(Map<String,PackagePositionDescription> source) {
        if(source==null||source.isEmpty())return Collections.emptyMap();
        Map<String,PackagePositionDescription> copy=new HashMap<>();
        for(Map.Entry<String,PackagePositionDescription> entry:source.entrySet()) {
            if(entry.getKey()!=null&&entry.getValue()!=null)
                copy.put(entry.getKey(),new PackagePositionDescription(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    static Map<String, Set<PackageWidgetDescription>> snapshotWidgets(Map<String, Set<PackageWidgetDescription>> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        HashMap<String, Set<PackageWidgetDescription>> copy = new HashMap<>(source.size() * 2);
        for (Map.Entry<String, Set<PackageWidgetDescription>> entry : source.entrySet()) {
            Set<PackageWidgetDescription> widgets = entry.getValue();
            if (entry.getKey() == null || widgets == null || widgets.isEmpty()) continue;
            Set<PackageWidgetDescription> cloned = new HashSet<>();
            for(PackageWidgetDescription widget:widgets)if(widget!=null)cloned.add(new PackageWidgetDescription(widget));
            if(!cloned.isEmpty())copy.put(entry.getKey(),Collections.unmodifiableSet(cloned));
        }
        return Collections.unmodifiableMap(copy);
    }

    private void InstallReceiverAndHandler() {
        // install broadcast receiver for package add / remove; device unlock
        userPresentReceiver = new UserPresentReceiver();
        // USER_PRESENT is only sent when a keyguard is dismissed; SCREEN_ON covers devices
        // without a lock screen. Both are protected system broadcasts.
        IntentFilter wakeup = new IntentFilter(Intent.ACTION_USER_PRESENT);
        wakeup.addAction(Intent.ACTION_SCREEN_ON);
        ContextCompat.registerReceiver(service, userPresentReceiver, wakeup, ContextCompat.RECEIVER_EXPORTED);
        packageChangeReceiver = new PackageChangeReceiver();
        IntentFilter actions = new IntentFilter();
        actions.addAction(Intent.ACTION_PACKAGE_ADDED);
        actions.addAction(Intent.ACTION_PACKAGE_REMOVED);
        actions.addDataScheme("package");
        ContextCompat.registerReceiver(service, packageChangeReceiver, actions, ContextCompat.RECEIVER_EXPORTED);

        // install handler to handle broadcast messages
        receiverHandler = new Handler(Looper.getMainLooper(), msg -> {
            switch (msg.what) {
                case TouchHelperService.ACTION_REFRESH_KEYWORDS:
                    invalidateForeground();
                    keyWordList = mSetting.getKeyWordList();
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, keyWordList.toString());
                    }
                    break;
                case TouchHelperService.ACTION_REFRESH_PACKAGE:
                    invalidateForeground();
                    setWhiteList = mSetting.getWhitelistPackages();
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, setWhiteList.toString());
                    }
                    updatePackage();
                    break;
                case TouchHelperService.ACTION_REFRESH_CUSTOMIZED_ACTIVITY:
                    refreshCustomizedRules();
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, mapPackageWidgets.keySet().toString());
                        Log.d(TAG, mapPackagePositions.keySet().toString());
                    }
                    break;
                case TouchHelperService.ACTION_STOP_SERVICE:
                    service.disableSelf();
                    break;
                case TouchHelperService.ACTION_ACTIVITY_CUSTOMIZATION:
                    showActivityCustomizationDialog();
                    break;
                case TouchHelperService.ACTION_START_SKIPAD:
                    resumeSkipAdAfterWakeup();
                    break;
                case TouchHelperService.ACTION_STOP_SKIPAD:
                    stopSkipAdProcessInner();
                    break;
            }
            return true;
        });
    }

    // events sequence after clicking one the app icon on home
//    TYPE_VIEW_CLICKED - net.oneplus.launcher - android.widget.TextView
//    TYPE_WINDOWS_CHANGED - null - null
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.FrameLayout
//    TYPE_WINDOW_STATE_CHANGED - tv.danmaku.bili - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - net.oneplus.launcher - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - net.oneplus.launcher - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - net.oneplus.launcher - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - net.oneplus.launcher - android.widget.FrameLayout
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.FrameLayout
//    TYPE_WINDOW_STATE_CHANGED - tv.danmaku.bili - tv.danmaku.bili.ui.splash.SplashActivity
//    TYPE_WINDOWS_CHANGED - null - null
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.FrameLayout
//    TYPE_WINDOW_STATE_CHANGED - tv.danmaku.bili - tv.danmaku.bili.MainActivityV2
//    TYPE_WINDOWS_CHANGED - null - null
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.view.ViewGroup
//    TYPE_VIEW_SCROLLED - tv.danmaku.bili - android.widget.HorizontalScrollView
//    TYPE_WINDOWS_CHANGED - null - null
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.view.ViewGroup
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.ImageView
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - androidx.viewpager.widget.ViewPager
//    TYPE_WINDOWS_CHANGED - null - null
//    TYPE_NOTIFICATION_STATE_CHANGED - tv.danmaku.bili - android.widget.Toast$TN
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - androidx.viewpager.widget.ViewPager
//    TYPE_VIEW_SCROLLED - tv.danmaku.bili - androidx.recyclerview.widget.RecyclerView
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - android.widget.ImageView
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - androidx.viewpager.widget.ViewPager
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - androidx.recyclerview.widget.RecyclerView
//    TYPE_WINDOW_CONTENT_CHANGED - tv.danmaku.bili - androidx.recyclerview.widget.RecyclerView
//    TYPE_WINDOW_CONTENT_CHANGED - com.android.systemui - android.widget.FrameLayout

    // 思路描述：
    // Window state changed - represents the event of opening a PopupWindow, Menu, Dialog, etc.
    // Window content changed - represents the event of change in the content of a window. This change can be adding/removing view, changing a view size, etc.
    // 1. TYPE_WINDOW_STATE_CHANGED, 判断packageName和activityName,决定是否开始跳过检测; 然后使用三种方法去尝试跳过
    // 2. TYPE_WINDOW_CONTENT_CHANGED, 使用两种方法去尝试跳过
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!mSetting.isDisclosureAccepted()) {
            // no screen content is read or clicked until the user has confirmed the in-app
            // disclosure; tell them once per process where to do that
            remindDisclosureOnce();
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, AccessibilityEvent.eventTypeToString(event.getEventType()) + " - " + event.getPackageName() + " - " + event.getClassName() + "; ");
            Log.d(TAG, "    currentPackageName = " + currentPackageName + "  currentActivityName = " + currentActivityName);
        }
        final int eventType = event.getEventType();
        // Fast path: content changes are by far the most frequent event and only matter while a
        // skip-ad process is active. Bail out before touching any CharSequence or collection.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !skipAdRunning) {
            return;
        }
        CharSequence tempPkgName = event.getPackageName();
        CharSequence tempClassName = event.getClassName();
        if (tempPkgName == null || tempClassName == null) return;
        try {
            switch (eventType) {
                case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
                    invalidateForeground();
                    String pkgName = tempPkgName.toString();
                    if(setIMEApps.contains(pkgName)) {
                        // IME might be temporarily started in the package, skip this event
                        break;
                    }
                    final String actName = tempClassName.toString();
                    boolean isActivity = !actName.startsWith("android.") && !actName.startsWith("androidx.");
                    if(!currentPackageName.equals(pkgName)) {
                        // new package, is it a activity?
                        if(isActivity) {
                            // yes, it's an activity
                            // since it's an activity in another package, it must be a new activity, save them
                            currentPackageName = pkgName;
                            currentActivityName = actName;
                            wakeupPending = false;
                            // stop current skip ad process if it exists
                            stopSkipAdProcess();
                            if(isTargetPackage(pkgName)) {
                                // if the package is in our list, start skip ads process
                                // this is the only place to start skip ad process
                                startSkipAdProcess();
                            }
                        } else if (!wakeupPending && isScreenLockedOrOff()) {
                            // a system window (keyguard) covers the current app while the device
                            // is locked or dark: whatever comes back afterwards is a warm start
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "lock screen shown over " + currentPackageName + ", expecting a warm start");
                            }
                            wakeupPending = true;
                        }
                    } else {
                        if (wakeupPending && !isScreenLockedOrOff()) {
                            // the covered app is back and the device is unlocked: warm start
                            wakeupPending = false;
                            if (isTargetPackage(pkgName)) {
                                if (BuildConfig.DEBUG) {
                                    Log.d(TAG, "warm start of " + pkgName + " after the lock screen, start to skip ads");
                                }
                                stopSkipAdProcess();
                                startSkipAdProcess();
                                // the unlock animation may still own the active window right
                                // now, so look again once the app has settled
                                scheduleWakeupRescan(pkgName);
                            }
                        }
                        // current package, we just save the activity
                        if(isActivity && !currentActivityName.equals(actName)) {
                            // new activity in the package. Some apps show the ad activity only
                            // after their main activity (e.g. a splash-ad activity started from
                            // the home screen), so the skip-ad process keeps running and the new
                            // window gets a full scan below, just like the first activity did.
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "activity changed within package, scanning new window");
                            }
                            currentActivityName = actName;
                        }
                    }

                    if (!skipAdRunning) {
                        // nothing to do for this package (whitelisted / launcher / IME ...)
                        break;
                    }

                    // now to take different methods to skip ads

                    // first method is to skip ads by position in activity
                    if (skipAdByActivityPosition) {
                        // run this method for once only
                        skipAdByActivityPosition = false;

                        final PackagePositionDescription packagePositionDescription = mapPackagePositions.get(currentPackageName);
                        if (packagePositionDescription != null && guardMode.guarded) {
                            scheduleGuardedPosition(packagePositionDescription);
                        } else if (packagePositionDescription != null) {
                            ShowToastInIntentService("正在根据位置跳过广告...");

                            if (positionClickFuture != null) {
                                positionClickFuture.cancel(true);
                            }
                            positionClickFuture = taskExecutorService.scheduleWithFixedDelay(new Runnable() {
                                int num = 0;
                                @Override
                                public void run() {
                                    if (num < PACKAGE_POSITION_CLICK_RETRY && skipAdRunning) {
                                        if (packagePositionDescription.activityName == null
                                                || packagePositionDescription.activityName.isEmpty()
                                                || packagePositionDescription.activityName.equals(currentActivityName)) {
                                            if (BuildConfig.DEBUG) {
                                                Log.d(TAG, "Find skip-ad by position, simulate click now! ");
                                            }
                                            actionExecutor.click(packagePositionDescription.x, packagePositionDescription.y, 0, 40);
                                        }
                                        num ++;
                                    } else {
                                        if (positionClickFuture != null) {
                                            positionClickFuture.cancel(true);
                                        }
                                    }
                                }
                            }, PACKAGE_POSITION_CLICK_FIRST_DELAY, PACKAGE_POSITION_CLICK_RETRY_INTERVAL, TimeUnit.MILLISECONDS);
                        }
                    }

                    // second: skip ads by widget
                    if (skipAdByActivityWidget) {
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "method by widget in STATE_CHANGED");
                        }
                        // run this once, and find targeted widgets for this package
                        skipAdByActivityWidget = false;
                        setTargetedWidgets = mapPackageWidgets.get(currentPackageName);
                    }

                    // third: skip ads by keywords. Both widget and keyword matching share one
                    // traversal of the window; a window state change always gets a full scan.
                    if (activeWidgetRules() != null || skipAdByKeyword) {
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "method by keywords in STATE_CHANGED");
                        }
                        scheduleTraversal(rootOfActiveTargetWindow(), activeWidgetRules(), skipAdByKeyword, true);
                    }
                    break;
                case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                    handleContentChange(tempPkgName.toString(),event.getWindowId(),
                            event.getContentChangeTypes(),event::getSource);
                    break;
            }
        } catch (Throwable e) {
            Log.e(TAG, Utilities.getTraceStackInString(e));
        }
    }

    // Package and active rules are filtered before acquiring a node. Exposed to
    // deterministic service tests without needing to fabricate hidden Android window ids.
    void handleContentChange(String pkg,int window,int changeTypes,Supplier<AccessibilityNodeInfo> source) {
        if(!skipAdRunning||!mSetting.isDisclosureAccepted()||!setPackages.contains(pkg))return;
        final boolean coalescing=BuildConfig.M62_CONTENT_COALESCING && !BuildConfig.RUST_ACTIVE_ENABLED;
        if((coalescing||guardMode.guarded)&&!pkg.equals(currentPackageName))return;
        if(guardMode.guarded&&!guardedTargetAllowed(pkg))return;
        final Set<PackageWidgetDescription> widgets=activeWidgetRules();
        final boolean byKeyword=skipAdByKeyword;
        if(widgets==null&&!byKeyword)return;
        M5Metrics.content("source");
        AccessibilityNodeInfo root=source.get();
        if(root==null)return;
        if(!coalescing) {
            M5Metrics.content("direct");
            scheduleTraversal(root,widgets,byKeyword,false);
            return;
        }
        // Text, description, unknown/mixed changes and unknown windows are urgent.
        // Only pure subtree change on a known source is eligible for leading/trailing.
        boolean eligible=changeTypes==AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
                && window>=0 && contentWindowMatches(root,pkg,window);
        ContentRequest request=new ContentRequest(root,pkg,window,foregroundGeneration.get(),
                session,widgets,byKeyword);
        if(contentBurst.offer(request,eligible))M5Metrics.content("merged");
    }

    private boolean contentWindowMatches(AccessibilityNodeInfo root,String pkg,int window) {
        if(root==null||window<0)return false;
        try {
            CharSequence actual=root.getPackageName();
            return actual!=null && pkg.contentEquals(actual) && root.getWindowId()==window;
        } catch(RuntimeException stale) { return false; }
    }

    private void deliverContentRequest(ContentRequest item,boolean delayed) {
        if(!delayed) {
            M5Metrics.content("direct");
            scheduleTraversal(item.root,item.widgets,item.byKeyword,false);
            return;
        }
        AccessibilityNodeInfo root=item.root, active=null;
        try {
            // Reset is synchronous on state/settings/session changes; validate again
            // before consuming a retained snapshot, even in the ordinary Java build.
            if(!skipAdRunning||session!=item.session||foregroundGeneration.get()!=item.generation
                    ||!item.pkg.equals(currentPackageName)||!mSetting.isDisclosureAccepted()
                    ||!setPackages.contains(item.pkg)||setWhiteList.contains(item.pkg)
                    ||setIMEApps.contains(item.pkg)||isScreenLockedOrOff())return;
            Set<PackageWidgetDescription> widgets=activeWidgetRules();
            boolean byKeyword=skipAdByKeyword;
            if(widgets==null&&!byKeyword)return;
            active=rootOfActiveTargetWindow();
            if(!contentWindowMatches(active,item.pkg,item.window))return;
            boolean fresh;
            try {fresh=root.refresh()&&contentWindowMatches(root,item.pkg,item.window);}
            catch(RuntimeException stale){fresh=false;}
            // If the subtree disappeared, use only a fresh root of that same live window.
            if(!fresh) {
                M5Metrics.content("refresh_miss");
                AccessibilityNodes.recycle(root);root=active;active=null;
            }
            M5Metrics.content("trailing");
            AccessibilityNodeInfo delivered=root;root=null;
            scheduleTraversal(delivered,widgets,byKeyword,false);
        } finally {
            AccessibilityNodes.recycle(root);
            AccessibilityNodes.recycle(active);
        }
    }

    private boolean disclosureReminderShown;

    private void remindDisclosureOnce() {
        if (disclosureReminderShown || receiverHandler == null) return;
        disclosureReminderShown = true;
        receiverHandler.post(() -> Toast.makeText(service, R.string.accessibility_disclosure_reminder, Toast.LENGTH_LONG).show());
    }

    public void onUnbind(Intent intent) {
        try {
            dismissActivityCustomizationDialog();
            stopSkipAdProcessInner();
            if (receiverHandler != null) {
                receiverHandler.removeCallbacksAndMessages(null);
            }
            if (taskExecutorService != null) {
                taskExecutorService.shutdownNow();
                taskExecutorService = null;
            }
            service.unregisterReceiver(userPresentReceiver);
            service.unregisterReceiver(packageChangeReceiver);
        } catch (Throwable e) {
            Log.e(TAG, Utilities.getTraceStackInString(e));
        }
    }

    private void scheduleTraversal(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets,
                                   boolean byKeyword, boolean mustRun) {
        scanScheduler.scheduleTraversal(root, widgets, byKeyword, mustRun);
    }
    private void clearPendingScans() { scanScheduler.clearPendingScans(); }
    private void rescanActiveWindow() {
        if (!skipAdRunning) return;
        Set<PackageWidgetDescription> widgets = activeWidgetRules();
        if (widgets == null && !skipAdByKeyword) return;
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "rescan active window after evicted sub-trees");
        }
        scheduleTraversal(rootOfActiveTargetWindow(), widgets, skipAdByKeyword, true);
    }

    /**
     * Root of the active window, or null when that window does not belong to one of the
     * packages we handle. Full-window scans are requested asynchronously, so by the time we
     * look the active window may be an IME, the launcher or a whitelisted app; those windows
     * are excluded from event handling and must never be scanned or clicked either.
     */
    private AccessibilityNodeInfo rootOfActiveTargetWindow() {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return null;
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !setPackages.contains(pkg.toString())
                || (guardMode.guarded && (!pkg.toString().equals(currentPackageName)||!guardedTargetAllowed(pkg.toString())))) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "active window belongs to " + pkg + ", not scanning it");
            }
            AccessibilityNodes.recycle(root);
            return null;
        }
        return root;
    }

    /** Number of sub-trees waiting to be scanned; exposed for tests. */
    int pendingScanCount() { return scanScheduler.pendingScanCount(); }

    void iterateNodesToSkipAd(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets, boolean byKeyword) {
        iterateNodesToSkipAd(root,widgets,byKeyword,foregroundGeneration.get());
    }
    private void iterateNodesToSkipAd(AccessibilityNodeInfo root, Set<PackageWidgetDescription> widgets, boolean byKeyword,long epoch) {
        if(!guardMode.guarded){nodeScanner.scan(root,widgets,byKeyword,null);return;}
        if(root==null)return;
        LiveTarget guard;
        boolean accepted=false;
        try {
            guard=liveTarget(root.getWindowId(),epoch);
            accepted=guard.sameWindow(root)&&guard.foreground();
        } finally {if(!accepted)AccessibilityNodes.recycle(root);}
        if(accepted)nodeScanner.scan(root,widgets,byKeyword,guard);
    }
    private LiveTarget liveTarget(int window,long epoch) {
        final ClickSession captured=session;
        final String pkg=currentPackageName, activity=currentActivityName;
        return new LiveTarget(service,pkg,activity,window,epoch,sessionDeadline,
                ()->skipAdRunning && session==captured && foregroundGeneration.get()==epoch
                && pkg!=null && pkg.equals(currentPackageName)
                && java.util.Objects.equals(activity,currentActivityName)
                && mSetting.isDisclosureAccepted() && keyguardManager!=null && powerManager!=null
                && !keyguardManager.isKeyguardLocked() && powerManager.isInteractive()
                && guardedTargetAllowed(pkg),guardMode.productionPolicy);
    }
    // V1 coordinate-only rules are hazardous: in M4 only explicit activity-bound rules
    // dispatch once and only if the captured foreground generation is still live.
    private void scheduleGuardedPosition(PackagePositionDescription position) {
        if(!GuardMode.explicitPositionScope(position,currentPackageName,currentActivityName)
                ||!guardedTargetAllowed(currentPackageName))return;
        if(guardMode.productionPolicy&&!declaredActivity(position.packageName,position.activityName))return;
        final int x=position.x,y=position.y;
        AccessibilityNodeInfo root=rootOfActiveTargetWindow();
        if(root==null)return;
        LiveTarget guard;
        try {guard=liveTarget(root.getWindowId(),foregroundGeneration.get());}
        finally {AccessibilityNodes.recycle(root);}
        final ClickSession captured=session;
        if(positionClickFuture!=null)positionClickFuture.cancel(false);
        positionClickFuture=taskExecutorService.schedule(()->{
            actionExecutor.clickGuardedPosition(x,y,captured,guard);
        },PACKAGE_POSITION_CLICK_FIRST_DELAY,TimeUnit.MILLISECONDS);
    }

    /** A raw coordinate is permitted only on an actual manifest-declared activity. */
    private boolean declaredActivity(String pkg,String activity) {
        if(packageManager==null||pkg==null||activity==null)return false;
        try {
            return packageManager.getActivityInfo(new ComponentName(pkg,activity),0)!=null;
        } catch(PackageManager.NameNotFoundException|RuntimeException ignored) {return false;}
    }

    AccessibilityNodeInfo findClickableAncestor(AccessibilityNodeInfo node, int maxLevels) {
        return actionExecutor.findClickableAncestor(node, maxLevels);
    }

    // apps that show a warm-start ad after the screen was unlocked do so within about a second
    private static final long WAKEUP_RESCAN_DELAY_MS = 1000;

    private boolean guardedTargetAllowed(String pkg) {
        return guardMode.allows(pkg,packageName,setPackages,setWhiteList,setIMEApps);
    }

    private boolean isTargetPackage(String pkg) {
        if(guardMode.guarded)return guardedTargetAllowed(pkg);
        return pkg != null && (setPackages.contains(pkg)
                || mapPackageWidgets.containsKey(pkg)
                || mapPackagePositions.containsKey(pkg));
    }

    /**
     * The screen was turned on or unlocked while an app was in the foreground. Many apps show a
     * splash ad on such a warm start, so restart the skip-ad process for that app and scan its
     * window right away and again a moment later (the ad renders after the app resumes).
     * Nothing happens when the foreground app is not one we handle (launcher, whitelisted app,
     * keyguard, IME).
     */
    private void resumeSkipAdAfterWakeup() {
        if (!mSetting.isDisclosureAccepted()) {
            remindDisclosureOnce();
            return;
        }
        final String pkg = currentPackageName;
        if (pkg == null || !isTargetPackage(pkg)) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "wakeup while in " + pkg + ", not a target package");
            }
            return;
        }
        if (isScreenLockedOrOff()) {
            // SCREEN_ON with the keyguard still up: wait for the app's window to come back
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "wakeup while in " + pkg + " but still locked, expecting a warm start");
            }
            wakeupPending = true;
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "wakeup while in " + pkg + ", start to skip ads now ...");
        }
        wakeupPending = false;
        startSkipAdProcess();
        // widget rules are resolved here instead of waiting for a window-state event
        skipAdByActivityWidget = false;
        setTargetedWidgets = mapPackageWidgets.get(pkg);
        scheduleTraversal(rootOfActiveTargetWindow(), activeWidgetRules(), skipAdByKeyword, true);
        scheduleWakeupRescan(pkg);
    }

    /** one more full scan of the app's window a moment after a warm start */
    private void scheduleWakeupRescan(final String pkg) {
        final ClickSession captured=session;
        final long epoch=foregroundGeneration.get();
        receiverHandler.postDelayed(() -> {
            if (skipAdRunning && pkg.equals(currentPackageName)
                    && (!guardMode.guarded||(captured==session&&epoch==foregroundGeneration.get()&&guardedTargetAllowed(pkg)))) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "warm start rescan of " + pkg);
                }
                scheduleTraversal(rootOfActiveTargetWindow(), activeWidgetRules(), skipAdByKeyword, true);
            }
        }, WAKEUP_RESCAN_DELAY_MS);
    }

    private boolean isScreenLockedOrOff() {
        try {
            return (keyguardManager != null && keyguardManager.isKeyguardLocked())
                    || (powerManager != null && !powerManager.isInteractive());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * start the skip-ad process
     */
    private void startSkipAdProcess() {
        if (!mSetting.isDisclosureAccepted()) {
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Start Skip-ad process");
        }
        invalidateForeground();
        if(guardMode.guarded)nodeScanner.closeNative();
        session = new ClickSession();
        if(guardMode.guarded)sessionDeadline=SystemClock.uptimeMillis()+mSetting.getSkipAdDuration()*1000L;
        skipAdRunning = true;
        skipAdByActivityPosition = true;
        skipAdByActivityWidget = true;
        skipAdByKeyword = true;
        setTargetedWidgets = null;
        clearPendingScans();

        // cancel all methods N seconds later
        receiverHandler.removeMessages(TouchHelperService.ACTION_STOP_SKIPAD);
        receiverHandler.sendEmptyMessageDelayed(TouchHelperService.ACTION_STOP_SKIPAD, mSetting.getSkipAdDuration() * 1000L);
    }

    /**
     * stop the skip-ad process
     */
    private void stopSkipAdProcess() {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Stop Skip-ad process");
        }
        stopSkipAdProcessInner();
        receiverHandler.removeMessages(TouchHelperService.ACTION_STOP_SKIPAD);
    }

    /**
     * stop the skip-ad process, without cancel scheduled task
     */
    private void stopSkipAdProcessInner() {
        invalidateForeground();
        skipAdRunning = false;
        if(guardMode.guarded)nodeScanner.closeNative();
        skipAdByActivityPosition = false;
        skipAdByActivityWidget = false;
        skipAdByKeyword = false;
        setTargetedWidgets = null;
        clearPendingScans();
        if (positionClickFuture != null) {
            positionClickFuture.cancel(true);
            positionClickFuture = null;
        }
    }

    /**
     * find all packages while launched. also triggered when receive package add / remove events
     */
    private void updatePackage() {
        invalidateForeground();
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "updatePackage");
        }
        Set<String> setPackages = new HashSet<>();
        Set<String> setIMEApps = new HashSet<>();
        Set<String> setTemps = new HashSet<>();

        // find all launchers
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ResolveInfoList = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        for (ResolveInfo e : ResolveInfoList) {
            setPackages.add(e.activityInfo.packageName);
        }
        // find all homes
        intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfoList = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        for (ResolveInfo e : ResolveInfoList) {
            setTemps.add(e.activityInfo.packageName);
        }
        // find all input methods
        List<InputMethodInfo> inputMethodInfoList = ((InputMethodManager) service.getSystemService(AccessibilityService.INPUT_METHOD_SERVICE)).getInputMethodList();
        for (InputMethodInfo e : inputMethodInfoList) {
            setIMEApps.add(e.getPackageName());
        }

        // ignore some packages in hardcoded way
        // https://support.google.com/a/answer/7292363?hl=en
        setTemps.add(this.packageName);
        setTemps.add("com.android.settings");

        // remove whitelist, systems, homes & ad-hoc packages from pkgLaunchers
        setPackages.removeAll(setWhiteList);
        setPackages.removeAll(setIMEApps);
        setPackages.removeAll(setTemps);
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Working List = " + setPackages.toString());
        }
        // publish the new sets atomically for the event thread
        this.setIMEApps = setIMEApps;
        if(guardMode.fixtureOnly)setPackages.retainAll(Collections.singleton(GuardMode.FIXTURE_PACKAGE));
        this.setPackages = setPackages;
    }

    private void showActivityCustomizationDialog() { overlayController.show(); }
    public void dismissActivityCustomizationDialog() { overlayController.dismiss(); }

    public void ShowToastInIntentService(final String sText) {
        // show one toast in 5 seconds only
        if(mSetting.isSkipAdNotification()) {
            receiverHandler.post(() -> {
                Toast toast = Toast.makeText(service, sText, Toast.LENGTH_SHORT);
                toast.show();
            });
        };
    };
}
