package com.zfdang.touchhelper;

import android.graphics.Rect;
import android.os.Bundle;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.IntSupplier;

import static org.junit.Assert.*;

/** Synthetic JNI-only instrumented test. No accessibility service or screen interaction. */
@RunWith(AndroidJUnit4.class)
public class M3DeviceBridgeTest {
    private static final int MAGIC=0x33524854;
    private static final String SELF="开屏跳过";
    private static volatile int sink;

    private static NativeBatchMatcher.Node node(String id,String text,String desc,List<String> child) {
        return new NativeBatchMatcher.Node(0,0,10,10,id,desc,text,child);
    }
    private static PackageWidgetDescription rule(String id,String desc,String text,Rect rect) {
        PackageWidgetDescription d=new PackageWidgetDescription("synthetic","","",id,desc,text,rect,false,false);
        d.idName=id;d.description=desc;d.text=text;
        return d;
    }
    private static byte[] ints(int... v) {
        ByteBuffer b=ByteBuffer.allocate(v.length*4).order(ByteOrder.LITTLE_ENDIAN);
        for(int n:v)b.putInt(n); return b.array();
    }
    private static void status(String key,String value) {
        Bundle b=new Bundle();b.putString(key,value);
        InstrumentationRegistry.getInstrumentation().sendStatus(0,b);
    }

    private static String codepoints(String text) {
        if(text==null)return "null";
        StringBuilder out=new StringBuilder();
        text.codePoints().forEach(cp->out.append(Integer.toHexString(cp)).append(','));
        return out.toString();
    }

    @Test public void actualArtParity() {
        status("m3_unicode_probe","supplementary="+
                (SkipAdRules.findKeyword("𐐀",null,Collections.singletonList("𐐨"),null)!=null)+
                " nel="+codepoints(SkipAdRules.normalizeSeparators("a\u0085b"))+
                " dotless="+(SkipAdRules.findKeyword("ı",null,Collections.singletonList("i"),null)!=null));
        RustNativeBridge.Binding binding=RustNativeBridge.load();
        assertNotNull("Rust JNI should load on isolated ARM64 app",binding);
        assertEquals(NativeBatchMatcher.ABI,binding.abi());
        Random rng=new Random(0x4d33415254L);
        String[] pool={null,"","跳过","Skip","SKIP","跳·过","跳\u200b过",SELF,"İ","ı","Σ","ς","K","𐐀","𐐨","😀","广告","确认","\u0000","a\u0085b"};
        int total=0;
        for(int group=0;group<40;group++) {
            List<String> words=new ArrayList<>();List<PackageWidgetDescription> widgets=new ArrayList<>();
            for(int i=0;i<12;i++) {
                words.add(pool[rng.nextInt(pool.length)]);
                widgets.add(rng.nextInt(5)==0?null:rule(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)],
                        pool[rng.nextInt(pool.length)],rng.nextBoolean()?null:new Rect(0,0,10,10)));
            }
            try(NativeBatchMatcher m=new NativeBatchMatcher(words,widgets,SELF,binding)) {
                assertTrue(m.nativeAvailable());
                List<NativeBatchMatcher.Node> nodes=new ArrayList<>();
                for(int i=0;i<128;i++)nodes.add(node(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)],
                        pool[rng.nextInt(pool.length)],Arrays.asList(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)])));
                NativeBatchMatcher.Result result=m.evaluate(nodes);
                assertTrue("must actually call native",result.nativeUsed);
                int[] expected=m.reference(nodes);
                if (!Arrays.equals(expected,result.indices)) {
                    for(int index=0;index<expected.length;index++) if(expected[index]!=result.indices[index]){
                        NativeBatchMatcher.Node n=nodes.get(index/3);
                        String message="ART parity group="+group+" row="+index/3+" field="+index%3+
                                " expected="+expected[index]+" actual="+result.indices[index]+
                                " rules="+words+" nodeText="+codepoints(n.text)+" desc="+codepoints(n.description)+
                                " id="+codepoints(n.id)+" child="+n.children;
                        status("m3_mismatch",message);
                        assertEquals(message,expected[index],result.indices[index]);
                    }
                }
                assertTrue("ART vs Rust parity group "+group,m.agreesWithReference(nodes,result));
                total+=nodes.size();
            }
        }
        assertEquals(5120,total);
        status("m3_parity","{\"nodes\":"+total+",\"sdk\":"+android.os.Build.VERSION.SDK_INT+
                ",\"abi\":\""+android.os.Build.SUPPORTED_ABIS[0]+"\"}");
    }

    @Test public void boundedFailuresAndLifecycle() {
        assertNotNull(RustNativeBridge.load());
        byte[] rules=ints(MAGIC,NativeBatchMatcher.ABI,1,0,-1,0,0),batch=ints(MAGIC,NativeBatchMatcher.ABI,2,0);
        assertEquals(0,RustNativeBridge.nativeCreate(null));
        assertEquals(0,RustNativeBridge.nativeCreate(ints(MAGIC,9,1)));
        assertEquals(0,RustNativeBridge.nativeCreate(new byte[1024*1024+1]));
        assertNull(RustNativeBridge.nativeEvaluate(-1,batch));
        long previous=0;
        for(int i=0;i<300;i++) {
            long h=RustNativeBridge.nativeCreate(rules);
            assertTrue(h>previous);previous=h;
            assertArrayEquals(ints(MAGIC,NativeBatchMatcher.ABI,3,0),RustNativeBridge.nativeEvaluate(h,batch));
            assertNull(RustNativeBridge.nativeEvaluate(h,ints(MAGIC,NativeBatchMatcher.ABI,2,257)));
            assertTrue(RustNativeBridge.nativeClose(h));
            assertFalse(RustNativeBridge.nativeClose(h));
            assertNull(RustNativeBridge.nativeEvaluate(h,batch));
        }
        try(NativeBatchMatcher m=new NativeBatchMatcher(Collections.singletonList("跳过"),null,SELF,RustNativeBridge.load())) {
            List<NativeBatchMatcher.Node> malformed=Collections.singletonList(node(null,"跳过"+(char)0xd800,null,null));
            NativeBatchMatcher.Result fallback=m.evaluate(malformed);
            assertFalse(fallback.nativeUsed);assertArrayEquals(m.reference(malformed),fallback.indices);
            assertFalse(m.nativeAvailable());
        }
        status("m3_lifecycle","{\"cycles\":300,\"malformed_fallback\":true}");
    }

    private static int hits(int[] a) {int n=0;for(int v:a)if(v>=0)n++;return n;}
    private static double p50(IntSupplier work,int expected) {
        for(int i=0;i<50;i++){sink=work.getAsInt();assertEquals(expected,sink);}
        long[] times=new long[50];
        for(int i=0;i<times.length;i++){
            long start=System.nanoTime();int n=work.getAsInt();times[i]=System.nanoTime()-start;
            sink=n;assertEquals(expected,n);
        }
        Arrays.sort(times);return times[24]/1_000_000.0;
    }

    @Test public void syntheticBridgeTiming() {
        RustNativeBridge.Binding binding=RustNativeBridge.load();
        assertNotNull(binding);
        List<NativeBatchMatcher.Node> nodes=new ArrayList<>();
        for(int i=0;i<256;i++){
            String id=i%16==0?"synthetic:id/skip":"synthetic:id/item_"+i;
            String text=i%16==0?"跳过 5s":i%16==1?"跳·过":i%16==2?"跳\u200b过":i%16==4?SELF:"synthetic item "+i;
            nodes.add(node(id,text,null,i%16==5?Arrays.asList("跳","过"):null));
        }
        for(int[] config:new int[][]{{8,16},{128,1024}}){
            List<String> words=new ArrayList<>();List<PackageWidgetDescription> widgets=new ArrayList<>();
            for(int i=0;i<config[0]-1;i++)words.add("zz_decoy_"+i);
            words.add("跳过");
            for(int i=0;i<config[1];i++)widgets.add(rule(i==config[1]-1?"synthetic:id/skip":"synthetic:id/decoy_"+i,null,null,null));
            try(NativeBatchMatcher m=new NativeBatchMatcher(words,widgets,SELF,binding)) {
                assertTrue(m.nativeAvailable());
                int expected=hits(m.reference(nodes));
                for(int size:new int[]{1,32,64}) {
                    List<List<NativeBatchMatcher.Node>> slices=new ArrayList<>();
                    for(int i=0;i<nodes.size();i+=size){
                        List<NativeBatchMatcher.Node> slice=nodes.subList(i,Math.min(i+size,nodes.size()));
                        NativeBatchMatcher.Result r=m.evaluate(slice);assertTrue(r.nativeUsed);assertArrayEquals(m.reference(slice),r.indices);
                        slices.add(slice);
                    }
                    double java=p50(()->{int n=0;for(List<NativeBatchMatcher.Node> s:slices)n+=hits(m.reference(s));return n;},expected);
                    double rust=p50(()->{int n=0;for(List<NativeBatchMatcher.Node> s:slices){
                        NativeBatchMatcher.Result r=m.evaluate(s);assertTrue(r.nativeUsed);n+=hits(r.indices);
                    }return n;},expected);
                    status("m3_timing",String.format(Locale.ROOT,"{\"keywords\":%d,\"widgets\":%d,\"batch\":%d,\"nodes\":256,\"hits\":%d,\"java_p50_ms\":%.6f,\"jni_p50_ms\":%.6f}",config[0],config[1],size,expected,java,rust));
                }
            }
        }
    }
}
