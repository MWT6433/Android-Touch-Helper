package com.zfdang.touchhelper;

import android.graphics.Rect;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class M63PolicyTest {
    @Test public void compiledPolicyIsConsistentWithBuildFlags() {
        GuardMode configured=GuardMode.configured();
        assertEquals(BuildConfig.GUARDED_SCAN_ENABLED,configured.guarded);
        assertEquals(BuildConfig.M63_PRODUCTION_GUARD,configured.productionPolicy);
        if(configured.guarded)assertEquals(BuildConfig.FIXTURE_ONLY_MODE,configured.fixtureOnly);
    }
    @Test public void productionAndFixtureBoundariesAreIndependent() {
        Set<String> targets=new HashSet<>(Arrays.asList("app.example",GuardMode.FIXTURE_PACKAGE,"com.android.settings","com.android.systemui","self","keyboard"));
        assertTrue(GuardMode.PRODUCTION.allows("app.example","self",targets,Collections.emptySet(),Collections.emptySet()));
        assertFalse(GuardMode.PRODUCTION_FIXTURE.allows("app.example","self",targets,Collections.emptySet(),Collections.emptySet()));
        assertTrue(GuardMode.PRODUCTION_FIXTURE.allows(GuardMode.FIXTURE_PACKAGE,"self",targets,Collections.emptySet(),Collections.emptySet()));
        assertFalse(GuardMode.PRODUCTION.allows("app.example","self",targets,Collections.singleton("app.example"),Collections.emptySet()));
        assertFalse(GuardMode.PRODUCTION.allows("keyboard","self",targets,Collections.emptySet(),Collections.singleton("keyboard")));
        for(String pkg:Arrays.asList("com.android.settings","com.android.systemui","self","unknown"))
            assertFalse(GuardMode.PRODUCTION.allows(pkg,"self",targets,Collections.emptySet(),Collections.emptySet()));
    }
    @Test public void m65CoInstalledForkAndUpstreamCannotTargetEachOther() {
        String upstream="com.zfdang.touchhelper",fork="com.mwt6433.touchhelper";
        Set<String> targets=new HashSet<>(Arrays.asList(upstream,fork,"other.app"));
        assertFalse(GuardMode.PRODUCTION.allows(upstream,fork,targets,Collections.emptySet(),Collections.emptySet()));
        assertFalse(GuardMode.PRODUCTION.allows(fork,upstream,targets,Collections.emptySet(),Collections.emptySet()));
        assertTrue(GuardMode.PRODUCTION.allows("other.app",fork,targets,Collections.emptySet(),Collections.emptySet()));
    }
    @Test public void coordinateOnlyBlankActivityFailsClosedWithoutMutatingV1() {
        PackageWidgetDescription strong=new PackageWidgetDescription();
        strong.idName="app.example:id/skip";strong.position=new Rect(10,10,30,30);
        PackageWidgetDescription broad=new PackageWidgetDescription();
        broad.position=new Rect(50,50,80,80);
        Set<PackageWidgetDescription> legacy=new HashSet<>(Arrays.asList(strong,broad));
        assertEquals(2,M4Rules.widgets(legacy,"app.example","Activity",false).size());
        Set<PackageWidgetDescription> guarded=M4Rules.widgets(legacy,"app.example","Activity",true);
        assertEquals(1,guarded.size());
        PackageWidgetDescription runtime=guarded.iterator().next();
        assertEquals(strong.idName,runtime.idName);assertNull(runtime.position);
        assertNotNull(strong.position);assertNotNull(broad.position);
        broad.activityName="Activity"; // not in a set during the actual scope test
        assertEquals(1,M4Rules.widgets(Collections.singleton(broad),"app.example","Activity",true).size());
        assertTrue(M4Rules.widgets(Collections.singleton(broad),"app.example","Other",true).isEmpty());
    }
    @Test public void settingsSnapshotsAreDeepCopies() {
        PackageWidgetDescription rule=new PackageWidgetDescription();rule.idName="original";rule.position=new Rect(1,2,3,4);
        Map<String,Set<PackageWidgetDescription>> widgets=new HashMap<>();widgets.put("app",Collections.singleton(rule));
        Map<String,Set<PackageWidgetDescription>> snapshot=TouchHelperServiceImpl.snapshotWidgets(widgets);
        rule.idName="changed";rule.position.left=80;
        PackageWidgetDescription kept=snapshot.get("app").iterator().next();
        assertEquals("original",kept.idName);assertEquals(1,kept.position.left);
        PackagePositionDescription point=new PackagePositionDescription("app","Act",10,20);
        Map<String,PackagePositionDescription> positions=new HashMap<>();positions.put("app",point);
        Map<String,PackagePositionDescription> saved=TouchHelperServiceImpl.snapshotPositions(positions);
        point.x=999;assertEquals(10,saved.get("app").x);
        assertTrue(GuardMode.explicitPositionScope(saved.get("app"),"app","Act"));
        assertFalse(GuardMode.explicitPositionScope(saved.get("app"),"app","Other"));
        assertFalse(GuardMode.explicitPositionScope(new PackagePositionDescription("app","",10,20),"app","Act"));
    }
}
