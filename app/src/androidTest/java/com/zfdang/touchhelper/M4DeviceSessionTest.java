package com.zfdang.touchhelper;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.runner.RunWith;
import org.junit.Test;
import static org.junit.Assert.*;
import java.util.*;
@RunWith(AndroidJUnit4.class)
public class M4DeviceSessionTest {
    private static NativeDecisionSession.Snapshot n(long token,String text){
        return new NativeDecisionSession.Snapshot(token,"Button",
                new NativeBatchMatcher.Node(0,0,20,20,null,null,text,null),0,true);
    }
    @Test public void actualSessionAndCancellation(){
        RustNativeBridge.Binding binding=RustNativeBridge.load();assertNotNull(binding);
        try(NativeBatchMatcher m=new NativeBatchMatcher(Collections.singletonList("Skip"),null,null,binding)){
            NativeDecisionSession s=new NativeDecisionSession(m,1,1,"synthetic.app",1,1,1000);
            NativeDecisionSession.Decision d=s.evaluate(2,Collections.singletonList(n(1,"Skip")),true,100,100);
            assertTrue(d.hasCandidate());assertEquals(1,d.token);assertEquals(1,d.kind);
            assertEquals(0,s.confirm(3,d));assertEquals(1,s.report(4,d,true));
            assertFalse(s.evaluate(503,Collections.singletonList(n(2,"Skip")),true,100,100).hasCandidate());
            d=s.evaluate(504,Collections.singletonList(n(3,"Skip")),true,100,100);
            assertTrue(d.hasCandidate());assertEquals(1,d.mode);
            s.cancel(505);final NativeDecisionSession.Decision cancelled=d;
            assertThrows(IllegalStateException.class,()->s.confirm(506,cancelled));
        }
    }
    @Test public void prepareOnlyDisposableFixtureApp(){
        android.content.Context ctx=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertEquals("com.zfdang.touchhelper.m0",ctx.getPackageName());
        assertTrue(BuildConfig.RUST_ACTIVE_ENABLED);
        assertEquals(Arrays.asList("a","b","c","d","e"),
                SkipAdRules.parseKeywords("\u0085a\u00a0b\u000bc\u2007d\u2028e\u3000"));
        Settings settings=Settings.getInstance();
        settings.setDisclosureAccepted(true);
        settings.setKeyWordList("\u8df3\u8fc7");
        assertTrue(settings.isDisclosureAccepted());
    }
}
