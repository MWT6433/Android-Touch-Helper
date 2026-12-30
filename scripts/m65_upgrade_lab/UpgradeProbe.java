package com.zfdang.touchhelper;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Rect;
import android.os.Bundle;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Included ONLY in the isolated build's stripped manifest; no accessibility service. */
public final class UpgradeProbe extends Instrumentation {
    private static final String LAB="com.zfdang.touchhelper.m65lab", MARKER="M65_SYNTHETIC_MARKER";
    private static final String KEYWORDS="KEY_WORDS_LIST",WIDGETS="PACKAGE_WIDGETS",POSITIONS="PACKAGE_POSITIONS";
    private static final String APP="example.synthetic";
    private static final String W="{ \"example.synthetic\" : [{\"packageName\":\"example.synthetic\",\"activityName\":\"example.synthetic.Ad\",\"idName\":\"example.synthetic:id/skip\",\"position\":{\"left\":1,\"top\":2,\"right\":30,\"bottom\":40},\"onlyClick\":true,\"future\":\"keep\"}] }";
    private static final String NEW_W="{ \"example.synthetic\" : [{\"packageName\":\"example.synthetic\",\"activityName\":\"\",\"idName\":\"example.synthetic:id/new\",\"position\":{\"left\":2,\"top\":3,\"right\":31,\"bottom\":41},\"onlyClick\":true,\"future\":\"keep-new\"}] }";
    private static final String P="{\"example.synthetic\":{\"packageName\":\"example.synthetic\",\"activityName\":\"example.synthetic.Ad\",\"x\":50,\"y\":60}}";
    private static final String K="[\"Skip\",\"\u8df3\u8fc7\"]";
    private String phase;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        phase=args==null?null:args.getString("phase");
        start();
    }
    private static void require(boolean value,String check) {
        if(!value)throw new IllegalStateException(check);
    }
    private static Set<String> wl(){return new HashSet<>(Arrays.asList("other.synthetic","com.android.settings"));}

    private void read(SharedPreferences p,String marker,boolean edited,boolean newCode) {
        require(marker.equals(p.getString(MARKER,null)),"marker");
        require((edited?NEW_W:W).equals(p.getString(WIDGETS,null)),"raw_widgets");
        require(P.equals(p.getString(POSITIONS,null)),"raw_positions");
        require((edited?"[]":K).equals(p.getString(KEYWORDS,null)),"raw_keywords");
        require(wl().equals(p.getStringSet("WHITELIST_PACKAGE",null)),"raw_whitelist");
        require(!p.getBoolean("ACCESSIBILITY_DISCLOSURE_ACCEPTED",true),"raw_disclosure");
        require(!p.getBoolean("SKIP_AD_NOTIFICATION",true),"raw_notification");
        require(p.getInt("SKIP_AD_DURATION",-1)==6,"raw_duration");
        require("unknown-retained".equals(p.getString("unrelated_v1_key",null)),"unknown");
        Map<String,?> before=p.getAll();
        Settings s=Settings.getInstance();
        require(!s.isDisclosureAccepted()&&!s.isSkipAdNotification(),"runtime_flags");
        require(s.getSkipAdDuration()==6&&wl().equals(s.getWhitelistPackages()),"runtime_settings");
        if(edited) {
            // The old version's known empty-keyword bug remains old behavior. Data itself
            // must be preserved, and a repaired candidate must honor the empty list.
            require(newCode?s.getKeyWordList().isEmpty():s.getKeyWordList().equals(Collections.singletonList("\u8df3\u8fc7")),"runtime_empty_keywords");
        } else require(s.getKeyWordList().equals(Arrays.asList("Skip","\u8df3\u8fc7")),"runtime_keywords");
        Set<PackageWidgetDescription> rules=s.getPackageWidgets().get(APP);
        require(rules!=null&&rules.size()==1,"runtime_rule_count");
        PackageWidgetDescription w=rules.iterator().next();
        require((APP+(edited?":id/new":":id/skip")).equals(w.idName)&&w.onlyClick,"runtime_rule");
        require((edited?new Rect(2,3,31,41):new Rect(1,2,30,40)).equals(w.position),"runtime_bounds");
        PackagePositionDescription point=s.getPackagePositions().get(APP);
        require(point!=null&&point.x==50&&point.y==60&&"example.synthetic.Ad".equals(point.activityName),"runtime_position");
        if(newCode)require((edited?NEW_W:W).equals(s.getPackageWidgetsInString()),"raw_export");
        require(before.equals(p.getAll()),"read_only");
    }

    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            waitForIdleSync(); // Application.onCreate must finish before Settings is used.
            Context c=getTargetContext();
            // Hard isolation precondition. This code is not in the actual release candidate.
            require(LAB.equals(c.getPackageName())&&LAB.equals(getContext().getPackageName()),"isolated_package");
            PackageInfo info=c.getPackageManager().getPackageInfo(LAB,0);
            int version=info.versionCode;
            SharedPreferences p=c.getSharedPreferences("TouchHelper_Config",Context.MODE_PRIVATE);
            if("seed".equals(phase)) {
                require(version==278&&p.getAll().isEmpty(),"fresh_baseline");
                require(p.edit().putString(MARKER,"baseline").putString(WIDGETS,W).putString(POSITIONS,P).putString(KEYWORDS,K)
                        .putStringSet("WHITELIST_PACKAGE",wl()).putBoolean("ACCESSIBILITY_DISCLOSURE_ACCEPTED",false)
                        .putBoolean("SKIP_AD_NOTIFICATION",false).putInt("SKIP_AD_DURATION",6)
                        .putString("unrelated_v1_key","unknown-retained").commit(),"seed_write");
                read(p,"baseline",false,false);
            } else if("upgrade".equals(phase)) {
                require(version==279,"candidate_version");read(p,"baseline",false,true);
                Settings s=Settings.getInstance();Map<String,?> before=p.getAll();
                require(!s.setPackageWidgetsInString("{\"example.synthetic\":[{\"idName\":123}]}"),"reject_corrupt_import");
                require(before.equals(p.getAll())&&W.equals(s.getPackageWidgetsInString()),"reject_no_mutation");
                require(s.setPackageWidgetsInString(NEW_W),"valid_import");
                s.setKeyWordList("");
                require(s.getKeyWordList().isEmpty(),"empty_runtime");
                // Synchronous marker write also flushes the preceding preference writes.
                require(p.edit().putString(MARKER,"candidate").commit(),"candidate_flush");
                read(p,"candidate",true,true);
            } else if("restart".equals(phase)) {
                require(version==279,"candidate_restart_version");read(p,"candidate",true,true);
            } else if("rollback".equals(phase)) {
                require(version==280,"rollback_version");read(p,"candidate",true,false);
            } else throw new IllegalStateException("unknown_phase");
            result.putString("m65","PASS");result.putString("phase",phase);
            result.putInt("version",version);
            finish(Activity.RESULT_OK,result);
        } catch(Throwable error) {
            result.putString("m65","FAIL");result.putString("stage",error instanceof IllegalStateException?error.getMessage():error.getClass().getSimpleName());
            finish(Activity.RESULT_CANCELED,result);
        }
    }
}
