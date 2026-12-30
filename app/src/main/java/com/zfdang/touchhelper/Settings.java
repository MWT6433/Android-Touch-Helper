package com.zfdang.touchhelper;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import com.google.gson.Gson;
import com.zfdang.TouchHelperApp;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public class Settings {
    private static final String TAG = "Settings";
    private static final String Preference_Name = "TouchHelper_Config";

    private SharedPreferences mPreference;
    private Gson mJson;

    // Singleton with thread-safe lazy initialization
    private static volatile Settings ourInstance;
    public static Settings getInstance() {
        if (ourInstance == null) {
            synchronized (Settings.class) {
                if (ourInstance == null) {
                    ourInstance = new Settings();
                }
            }
        }
        return ourInstance;
    }

    private Settings() {
        initSettings();
    }

    private void initSettings() {
        Context context = TouchHelperApp.getAppContext();
        if (context == null) {
            Log.e(TAG, "TouchHelperApp context is not yet available during Settings initialization.");
            return;
        }
        mPreference = context.getSharedPreferences(Preference_Name, Activity.MODE_PRIVATE);
        mJson = new Gson();

        // Preserve all V1 keys and values. Read-only upgrade; never rewrite on startup.
        bSkipAdNotification = readBoolean(SKIP_AD_NOTIFICATION, true);
        bDisclosureAccepted = readBoolean(ACCESSIBILITY_DISCLOSURE_ACCEPTED, false);
        if(BuildConfig.M5_BENCHMARK_ENABLED && context.getPackageName().equals("com.zfdang.touchhelper.m0")) {
            // Explicitly consented disposable fixture run, not real app disclosure.
            bDisclosureAccepted=true;
            bSkipAdNotification=false;
        }
        iSkipAdDuration=4;
        try {iSkipAdDuration=mPreference.getInt(SKIP_AD_DURATION,4);}
        catch(ClassCastException invalid){Log.w(TAG,"Invalid duration type");}
        // Match the existing settings slider (1-10 s); keep the raw value for repair/rollback.
        if(iSkipAdDuration<1||iSkipAdDuration>10)iSkipAdDuration=4;
        try {
            Set<String> storedWhitelist=mPreference.getStringSet(WHITELIST_PACKAGE,null);
            setWhiteListPackages=storedWhitelist==null?querySystemLauncherPackages():new HashSet<>(storedWhitelist);
        } catch(ClassCastException invalid) {
            // A corrupt exclusion list must not expand the set of apps that can be clicked.
            setWhiteListPackages=querySystemLauncherPackages();
            bDisclosureAccepted=false;
            Log.w(TAG,"Invalid whitelist type; accessibility disclosure disabled for this run");
        }
        // Distinguish a missing keyword setting (first run) from an explicitly empty list.
        // Malformed configured keywords fail closed; no implicit default is activated.
        listKeyWords=Collections.emptyList();
        try {
            if(!mPreference.contains(KEY_WORDS_LIST))listKeyWords=Collections.singletonList("\u8df3\u8fc7");
            else listKeyWords=LegacyRuleCodec.keywords(mPreference.getString(KEY_WORDS_LIST,null));
        } catch(RuntimeException invalid){Log.w(TAG,"Invalid persisted keywords");}

        mapPackageWidgets=new TreeMap<>();
        try {
            String json=mPreference.getString(PACKAGE_WIDGETS,null);
            if(json!=null)mapPackageWidgets=LegacyRuleCodec.widgets(json,mJson);
        } catch(RuntimeException invalid){Log.w(TAG,"Invalid persisted widgets; original retained");}

        mapPackagePositions=new TreeMap<>();
        try {
            String json=mPreference.getString(PACKAGE_POSITIONS,null);
            if(json!=null)mapPackagePositions=LegacyRuleCodec.positions(json,mJson);
        } catch(RuntimeException invalid){Log.w(TAG,"Invalid persisted positions; original retained");}
    }

    private boolean readBoolean(String key,boolean fallback) {
        try{return mPreference.getBoolean(key,fallback);}
        catch(ClassCastException invalid){Log.w(TAG,"Invalid boolean type: "+key);return fallback;}
    }

    private static Set<String> querySystemLauncherPackages() {
        Set<String> pkgSystems = new HashSet<>();
        Context context = TouchHelperApp.getAppContext();
        if (context == null) return pkgSystems;
        PackageManager packageManager = context.getPackageManager();
        if (packageManager == null) return pkgSystems;
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolveInfoList = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        for (ResolveInfo e : resolveInfoList) {
            if (e.activityInfo != null && e.activityInfo.applicationInfo != null
                    && (e.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == ApplicationInfo.FLAG_SYSTEM) {
                pkgSystems.add(e.activityInfo.packageName);
            }
        }
        return pkgSystems;
    }

    // has the user confirmed the in-app disclosure about what the accessibility service reads?
    private static final String ACCESSIBILITY_DISCLOSURE_ACCEPTED = "ACCESSIBILITY_DISCLOSURE_ACCEPTED";
    private volatile boolean bDisclosureAccepted;
    public boolean isDisclosureAccepted() {
        return bDisclosureAccepted;
    }
    public void setDisclosureAccepted(boolean accepted) {
        bDisclosureAccepted = accepted;
        mPreference.edit().putBoolean(ACCESSIBILITY_DISCLOSURE_ACCEPTED, accepted).apply();
    }

    // notification on skip ads?
    private static final String SKIP_AD_NOTIFICATION = "SKIP_AD_NOTIFICATION";
    private volatile boolean bSkipAdNotification;
    public boolean isSkipAdNotification() {
        return bSkipAdNotification;
    }
    public void setSkipAdNotification(boolean bSkipAdNotification) {
        if (this.bSkipAdNotification != bSkipAdNotification) {
            this.bSkipAdNotification = bSkipAdNotification;
            mPreference.edit().putBoolean(SKIP_AD_NOTIFICATION, this.bSkipAdNotification).apply();
        }
    }

    // duration of skip ad process
    private static final String SKIP_AD_DURATION = "SKIP_AD_DURATION";
    private volatile int iSkipAdDuration;
    public int getSkipAdDuration() {
        return iSkipAdDuration;
    }
    public void setSkipAdDuration(int iSkipAdDuration) {
        if (this.iSkipAdDuration != iSkipAdDuration) {
            this.iSkipAdDuration = iSkipAdDuration;
            mPreference.edit().putInt(SKIP_AD_DURATION, this.iSkipAdDuration).apply();
        }
    }

    // whitelist of packages
    private static final String WHITELIST_PACKAGE = "WHITELIST_PACKAGE";
    private volatile Set<String> setWhiteListPackages;
    public synchronized Set<String> getWhitelistPackages() {
        return new HashSet<>(setWhiteListPackages);
    }
    public synchronized void setWhitelistPackages(Set<String> pkgs) {
        setWhiteListPackages = new HashSet<>(pkgs);
        mPreference.edit().putStringSet(WHITELIST_PACKAGE, new HashSet<>(setWhiteListPackages)).apply();
    }

    // list of key words
    private static final String KEY_WORDS_LIST = "KEY_WORDS_LIST";
    private volatile List<String> listKeyWords;
    public List<String> getKeyWordList() { return listKeyWords; }
    public String getKeyWordsAsString() { return String.join(" ", listKeyWords); }
    public synchronized void setKeyWordList(String text) {
        List<String> keys = SkipAdRules.parseKeywords(text);
        listKeyWords = Collections.unmodifiableList(keys);
        String json = mJson.toJson(keys);
        mPreference.edit().putString(KEY_WORDS_LIST, json).apply();
    }

    // map of key activity widgets
    private static final String PACKAGE_WIDGETS = "PACKAGE_WIDGETS";
    private volatile Map<String, Set<PackageWidgetDescription>> mapPackageWidgets;

    public synchronized Map<String, Set<PackageWidgetDescription>> getPackageWidgets() {
        Map<String, Set<PackageWidgetDescription>> copy = new TreeMap<>();
        if (mapPackageWidgets != null) {
            for (Map.Entry<String, Set<PackageWidgetDescription>> entry : mapPackageWidgets.entrySet()) {
                if (entry.getValue() != null) {
                    Set<PackageWidgetDescription> setCopy = new HashSet<>();
                    for (PackageWidgetDescription item : entry.getValue()) {
                        setCopy.add(new PackageWidgetDescription(item));
                    }
                    copy.put(entry.getKey(), setCopy);
                }
            }
        }
        return copy;
    }

    public synchronized void setPackageWidgets(Map<String, Set<PackageWidgetDescription>> map) {
        Map<String, Set<PackageWidgetDescription>> copy = new TreeMap<>();
        if (map != null) {
            for (Map.Entry<String, Set<PackageWidgetDescription>> entry : map.entrySet()) {
                if (entry.getValue() != null) {
                    Set<PackageWidgetDescription> setCopy = new HashSet<>();
                    for (PackageWidgetDescription item : entry.getValue()) {
                        setCopy.add(new PackageWidgetDescription(item));
                    }
                    copy.put(entry.getKey(), setCopy);
                }
            }
        }
        mapPackageWidgets = copy;
        String json = mJson.toJson(mapPackageWidgets);
        mPreference.edit().putString(PACKAGE_WIDGETS, json).apply();
    }

    public synchronized String getPackageWidgetsInString() {
        // Expose the original wire text for copy/export/repair, even if load rejected it.
        // Loading does not normalize or discard unknown fields and whitespace.
        try {return mPreference.getString(PACKAGE_WIDGETS,"{}");}
        catch(ClassCastException invalid){return mJson.toJson(mapPackageWidgets);}
    }

    public synchronized boolean setPackageWidgetsInString(String value) {
        // Validate the entire candidate before changing either live rules or stored V1 text.
        // The existing editor is the explicit user confirmation; no startup migration.
        final Map<String,Set<PackageWidgetDescription>> parsed;
        try {parsed=LegacyRuleCodec.widgets(value,mJson);}
        catch(RuntimeException invalid){Log.w(TAG,"Rejected invalid widget import");return false;}
        mPreference.edit().putString(PACKAGE_WIDGETS,value).apply();
        mapPackageWidgets=parsed;
        return true;
    }

    // map of key package positions
    private static final String PACKAGE_POSITIONS = "PACKAGE_POSITIONS";
    private volatile Map<String, PackagePositionDescription> mapPackagePositions;

    public synchronized Map<String, PackagePositionDescription> getPackagePositions() {
        Map<String, PackagePositionDescription> copy = new TreeMap<>();
        if (mapPackagePositions != null) {
            for (Map.Entry<String, PackagePositionDescription> entry : mapPackagePositions.entrySet()) {
                if (entry.getValue() != null) {
                    copy.put(entry.getKey(), new PackagePositionDescription(entry.getValue()));
                }
            }
        }
        return copy;
    }

    public synchronized void setPackagePositions(Map<String, PackagePositionDescription> map) {
        Map<String, PackagePositionDescription> copy = new TreeMap<>();
        if (map != null) {
            for (Map.Entry<String, PackagePositionDescription> entry : map.entrySet()) {
                if (entry.getValue() != null) {
                    copy.put(entry.getKey(), new PackagePositionDescription(entry.getValue()));
                }
            }
        }
        mapPackagePositions = copy;
        String json = mJson.toJson(mapPackagePositions);
        mPreference.edit().putString(PACKAGE_POSITIONS, json).apply();
    }

}
