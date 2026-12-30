package com.zfdang.touchhelper;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Rect;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.zfdang.TouchHelperApp;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28)
public class M64CompatibilityTest {
    private SharedPreferences prefs;
    private static final String WIDGETS="PACKAGE_WIDGETS", POSITIONS="PACKAGE_POSITIONS", KEYWORDS="KEY_WORDS_LIST";
    private static final String W="{\n \"app.example\":["+
            "{\"packageName\":\"app.example\",\"activityName\":\"app.example.Ad\",\"className\":\"android.widget.Button\","+
            "\"idName\":\"app.example:id/skip\",\"description\":\"Skip ad\",\"text\":\"\u8df3\u8fc7\",\"position\":{\"left\":10,\"top\":20,\"right\":130,\"bottom\":70},\"clickable\":true,\"onlyClick\":true},"+
            "{\"activityName\":\"\",\"position\":{\"left\":400,\"top\":20,\"right\":450,\"bottom\":70}}, "+
            "{\"activityName\":null,\"idName\":\"app.example:id/close\",\"position\":{\"left\":1,\"top\":2,\"right\":30,\"bottom\":40},\"unknownV1Metadata\":\"retain me\"}],"+
            "\"other.example\":[]\n}";
    private static final String P="{\"app.example\":{\"packageName\":\"app.example\",\"activityName\":\"app.example.Ad\",\"x\":10,\"y\":50},\"other.example\":{\"packageName\":\"other.example\",\"activityName\":\"\",\"x\":100,\"y\":200}}";
    private static final String K="[\" Skip \",\"\u8df3\u8fc7\",\"Skip\",null,\"\"]";

    @Before public void setup() {
        prefs=TouchHelperApp.getAppContext().getSharedPreferences("TouchHelper_Config",Activity.MODE_PRIVATE);
        prefs.edit().clear().commit();
    }
    private Settings restart() throws Exception {
        Constructor<Settings> ctor=Settings.class.getDeclaredConstructor();ctor.setAccessible(true);
        return ctor.newInstance();
    }

    // This is the pre-refactor V1 Gson read path (baseline d896dc1), not a mock of new validation.
    private static Map<String,Set<PackageWidgetDescription>> oldWidgets(String raw) {
        return new Gson().fromJson(raw,new TypeToken<TreeMap<String,Set<PackageWidgetDescription>>>(){}.getType());
    }
    private static Map<String,PackagePositionDescription> oldPositions(String raw) {
        return new Gson().fromJson(raw,new TypeToken<TreeMap<String,PackagePositionDescription>>(){}.getType());
    }
    private void seed() {
        prefs.edit().putString(WIDGETS,W).putString(POSITIONS,P).putString(KEYWORDS,K)
                .putBoolean("ACCESSIBILITY_DISCLOSURE_ACCEPTED",true).putBoolean("SKIP_AD_NOTIFICATION",false)
                .putInt("SKIP_AD_DURATION",6).putStringSet("WHITELIST_PACKAGE",new HashSet<>(Arrays.asList("other.example","com.android.settings")))
                .putString("unrelated_v1_key","unchanged").commit();
    }
    @Test public void existingV1ConfigLoadsWithoutAnyPreferenceWrite() throws Exception {
        seed();Map<String,?> original=prefs.getAll();
        Settings s=restart();
        assertEquals(6,s.getSkipAdDuration());assertFalse(s.isSkipAdNotification());assertTrue(s.isDisclosureAccepted());
        assertEquals(Arrays.asList("Skip","\u8df3\u8fc7"),s.getKeyWordList());
        assertEquals(new HashSet<>(Arrays.asList("other.example","com.android.settings")),s.getWhitelistPackages());
        assertEquals(3,s.getPackageWidgets().get("app.example").size());
        assertEquals(oldPositions(P),s.getPackagePositions());
        assertEquals(W,s.getPackageWidgetsInString());assertEquals(original,prefs.getAll());
        assertEquals(oldWidgets(W),oldWidgets(prefs.getString(WIDGETS,null)));
        assertEquals(original,prefs.getAll());
    }
    @Test public void productionProjectionIsNonDestructiveAndRetainsOnlyClickAndExactScope() throws Exception {
        seed();Settings s=restart();Map<String,?> before=prefs.getAll();
        Set<PackageWidgetDescription> legacy=s.getPackageWidgets().get("app.example");
        Set<PackageWidgetDescription> projected=M4Rules.widgets(legacy,"app.example","app.example.Ad",true);
        assertEquals(2,projected.size());
        PackageWidgetDescription scoped=projected.stream().filter(w->w.onlyClick).findFirst().get();
        assertEquals(new Rect(10,20,130,70),scoped.position);assertEquals("app.example.Ad",scoped.activityName);
        PackageWidgetDescription unscoped=projected.stream().filter(w->!w.onlyClick).findFirst().get();
        assertEquals("app.example:id/close",unscoped.idName);assertNull(unscoped.position);
        assertEquals(3,legacy.size());assertEquals(1,M4Rules.widgets(legacy,"app.example","Other",true).size());
        assertFalse(GuardMode.explicitPositionScope(s.getPackagePositions().get("other.example"),"other.example","Other"));
        assertEquals(before,prefs.getAll());assertEquals(W,s.getPackageWidgetsInString());
        assertEquals(3,oldWidgets(prefs.getString(WIDGETS,null)).get("app.example").size());
    }
    @Test public void firstRunDefaultButExplicitlyEmptyKeywordsStayEmptyAfterRestart() throws Exception {
        Settings s=restart();assertEquals(Collections.singletonList("\u8df3\u8fc7"),s.getKeyWordList());
        s.setKeyWordList("  \u200b  ");assertTrue(s.getKeyWordList().isEmpty());
        assertEquals("[]",prefs.getString(KEYWORDS,null));assertTrue(restart().getKeyWordList().isEmpty());
    }
    @Test public void legacyWidgetEditorRoundTripRetainsRawWireAndOtherPreferences() throws Exception {
        seed();Settings s=restart();Map<String,?> before=prefs.getAll();
        String incoming=" { \"app.example\" : [{\"idName\":\"app.example:id/new\",\"onlyClick\":true,\"custom\":\"keep\"}] } ";
        assertTrue(s.setPackageWidgetsInString(incoming));assertEquals(incoming,s.getPackageWidgetsInString());
        assertEquals(incoming,prefs.getString(WIDGETS,null));
        Settings next=restart();assertEquals(incoming,next.getPackageWidgetsInString());
        PackageWidgetDescription rule=next.getPackageWidgets().get("app.example").iterator().next();
        assertEquals("app.example:id/new",rule.idName);assertTrue(rule.onlyClick);
        assertEquals(oldWidgets(incoming),oldWidgets(next.getPackageWidgetsInString()));
        Map<String,Object> expected=new HashMap<>(before);expected.put(WIDGETS,incoming);
        assertEquals(expected,prefs.getAll());
        assertTrue(next.setPackageWidgetsInString(W));assertEquals(before,prefs.getAll());
    }
    @Test public void malformedImportsNeverReplaceExistingLiveOrStoredRules() throws Exception {
        seed();Settings s=restart();Map<String,?> before=prefs.getAll();Map<String,Set<PackageWidgetDescription>> live=s.getPackageWidgets();
        for(String invalid:Arrays.asList(null,"null","[]","{","{\"schema\":2,\"rules\":[]}",
                "{\"app.example\":null}","{\"app.example\":[null]}",
                "{\"app.example\":[{\"idName\":123}]}","{\"app.example\":[{\"onlyClick\":\"true\"}]}",
                "{\"app.example\":[{\"position\":{\"left\":0,\"top\":0,\"right\":2}}]}",
                "{\"app.example\":[{\"position\":{\"left\":0,\"top\":0,\"right\":2.5,\"bottom\":3}}]}",
                "{\"app.example\":[{\"idName\":\"a\",\"idName\":\"b\"}]}",
                "{\"app.example\":[],\"app.example\":[]}",
                "{\"app.example\":[]} trailing","{app:[]}","{\"app.example\":[{\"idName\":\"abc\",\"text\":NaN}]}")) {
            assertFalse("must reject malformed input",s.setPackageWidgetsInString(invalid));
            assertEquals(before,prefs.getAll());assertEquals(live,s.getPackageWidgets());
        }
        assertEquals(W,restart().getPackageWidgetsInString());
    }
    @Test public void oversizedDeepAndExcessRulesRejectedWithoutMutation() throws Exception {
        seed();Settings s=restart();Map<String,?> before=prefs.getAll();
        String huge="{\"app.example\":[{\"text\":\""+String.join("",Collections.nCopies(LegacyRuleCodec.MAX_BYTES,"x"))+"\"}]}";
        String deep="{\"app.example\":[{\"unknown\":"+String.join("",Collections.nCopies(30,"["))+
                "0"+String.join("",Collections.nCopies(30,"]"))+"}]}";
        String excess="{\"app.example\":["+String.join(",",Collections.nCopies(LegacyRuleCodec.MAX_RULES+1,"{}"))+"]}";
        for(String invalid:Arrays.asList(huge,deep,excess))assertFalse(s.setPackageWidgetsInString(invalid));
        assertEquals(before,prefs.getAll());
    }
    @Test public void brokenStoredRulesFailClosedButOriginalTextRemainsRecoverable() throws Exception {
        seed();String broken="{\"app.example\":[{\"text\":77}]}";
        prefs.edit().putString(WIDGETS,broken).putString(POSITIONS,"{\"app.example\":{\"x\":10}}")
                .putString(KEYWORDS,"[true]").commit();
        Map<String,?> before=prefs.getAll();Settings s=restart();
        assertTrue(s.getPackageWidgets().isEmpty());assertTrue(s.getPackagePositions().isEmpty());
        assertTrue(s.getKeyWordList().isEmpty());assertEquals(broken,s.getPackageWidgetsInString());
        assertEquals(before,prefs.getAll());assertTrue(s.setPackageWidgetsInString(W));
        assertEquals(3,restart().getPackageWidgets().get("app.example").size());
    }
    @Test public void corruptedPreferenceTypesDoNotAuthorizeAccessibility() throws Exception {
        prefs.edit().putString("ACCESSIBILITY_DISCLOSURE_ACCEPTED","true").putString("WHITELIST_PACKAGE","bad")
                .putString("SKIP_AD_DURATION","not-a-number").putBoolean(KEYWORDS,true).putInt(WIDGETS,4)
                .putBoolean(POSITIONS,true).commit();
        Map<String,?> before=prefs.getAll();Settings s=restart();
        assertFalse(s.isDisclosureAccepted());assertEquals(4,s.getSkipAdDuration());
        assertTrue(s.getKeyWordList().isEmpty());assertTrue(s.getPackageWidgets().isEmpty());
        assertTrue(s.getPackagePositions().isEmpty());assertEquals(before,prefs.getAll());
    }
    @Test public void invalidStoredDurationIsBoundedWithoutRewriting() throws Exception {
        for(int invalid:new int[]{Integer.MIN_VALUE,0,11,Integer.MAX_VALUE}) {
            prefs.edit().putInt("SKIP_AD_DURATION",invalid).commit();
            assertEquals(4,restart().getSkipAdDuration());
            assertEquals(invalid,prefs.getInt("SKIP_AD_DURATION",0));
        }
    }
    @Test public void emptyWidgetMapIsAnExplicitValidImportAndDowngradeReadsIt() throws Exception {
        seed();Settings s=restart();assertTrue(s.setPackageWidgetsInString("{}"));
        assertTrue(restart().getPackageWidgets().isEmpty());
        assertTrue(oldWidgets(prefs.getString(WIDGETS,null)).isEmpty());
        assertEquals(P,prefs.getString(POSITIONS,null));
        assertEquals(K,prefs.getString(KEYWORDS,null));
    }
    @Test public void directV1SettersAndReloadRemainReadableByOldGson() throws Exception {
        seed();Settings s=restart();
        PackageWidgetDescription w=new PackageWidgetDescription("app.example","app.example.Ad","Button","id","desc","text",new Rect(1,2,3,4),true,true);
        s.setPackageWidgets(Collections.singletonMap("app.example",Collections.singleton(w)));
        PackagePositionDescription point=new PackagePositionDescription("app.example","app.example.Ad",5,6);
        s.setPackagePositions(Collections.singletonMap("app.example",point));
        assertEquals(Collections.singleton(w),oldWidgets(prefs.getString(WIDGETS,null)).get("app.example"));
        assertEquals(point,oldPositions(prefs.getString(POSITIONS,null)).get("app.example"));
        Settings next=restart();
        assertEquals(Collections.singleton(w),next.getPackageWidgets().get("app.example"));
        assertEquals(point,next.getPackagePositions().get("app.example"));
        assertEquals(K,prefs.getString(KEYWORDS,null));
    }
}
