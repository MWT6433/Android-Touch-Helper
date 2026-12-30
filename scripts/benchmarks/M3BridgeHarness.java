package com.zfdang.touchhelper;

import android.graphics.Rect;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.function.Supplier;

/** Actual JVM JNI boundary test and synthetic benchmark. No Android runtime or screen data. */
public final class M3BridgeHarness {
    private static final int MAGIC = 0x33524854;
    private static final String SELF = "开屏跳过";
    private static volatile int sink;
    private static int assertions;

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }

    private static byte[] ints(int... values) {
        ByteBuffer b=ByteBuffer.allocate(values.length*4).order(ByteOrder.LITTLE_ENDIAN);
        for(int n:values)b.putInt(n);
        return b.array();
    }

    private static NativeBatchMatcher.Node node(String id,String text,String description,List<String> children) {
        return new NativeBatchMatcher.Node(0,0,10,10,id,description,text,children);
    }

    private static PackageWidgetDescription widget(String id,String desc,String text,Rect rect) {
        var d=new PackageWidgetDescription("", "", "", id, desc, text, rect, false, false);
        d.idName=id;d.description=desc;d.text=text;
        return d;
    }

    private static List<String> words(int count) {
        var result=new ArrayList<String>();
        for(int i=0;i<count-1;i++)result.add("zz_decoy_"+i);
        result.add("跳过");
        return result;
    }

    private static List<PackageWidgetDescription> widgets(int count) {
        var result=new ArrayList<PackageWidgetDescription>();
        for(int i=0;i<count;i++)result.add(widget(i==count-1?"synthetic:id/skip":"synthetic:id/decoy_"+i,null,null,null));
        return result;
    }

    private static List<NativeBatchMatcher.Node> fixture() {
        var result=new ArrayList<NativeBatchMatcher.Node>();
        for(int i=0;i<256;i++){
            String id=i%16==0?"synthetic:id/skip":"synthetic:id/item_"+i;
            result.add(switch(i%16){
                case 0 -> node(id,"跳过 5s",null,null);
                case 1 -> node(id,null,"跳·过",null);
                case 2 -> node(id,"跳\u200b过",null,null);
                case 3 -> node(id,"very long informational label 跳过 no action",null,null);
                case 4 -> node(id,SELF,null,null);
                case 5 -> node(id,null,null,List.of("跳","过","5s"));
                default -> node(id,"synthetic item "+i,null,null);
            });
        }
        return result;
    }

    private static void unavailable() {
        check(RustNativeBridge.load()==null,"missing JNI should be unavailable");
        try(var m=new NativeBatchMatcher(List.of("跳过"),null,SELF,RustNativeBridge.load())){
            var hit=m.evaluate(List.of(node(null,"跳过",null,null)));
            check(!hit.nativeUsed&&Arrays.equals(hit.indices,new int[]{-1,0,-1}),"fallback on absent DLL");
        }
        System.out.println("{\"missing_library_fallback\":true,\"assertions\":"+assertions+"}");
    }

    private static void tests() {
        var binding=RustNativeBridge.load();
        check(binding!=null,"actual JNI not loaded");
        check(RustNativeBridge.nativeAbi()==NativeBatchMatcher.ABI,"ABI");
        byte[] rules=ints(MAGIC,NativeBatchMatcher.ABI,1,0,-1,0,0), empty=ints(MAGIC,NativeBatchMatcher.ABI,2,0);
        check(RustNativeBridge.nativeCreate(null)==0,"null rules rejected");
        check(RustNativeBridge.nativeCreate(ints(MAGIC,99,1))==0,"ABI mismatch rejected");
        check(RustNativeBridge.nativeCreate(Arrays.copyOf(rules,rules.length-1))==0,"truncated rules rejected");
        check(RustNativeBridge.nativeCreate(new byte[1024*1024+1])==0,"large payload rejected");
        check(RustNativeBridge.nativeEvaluate(-1,empty)==null,"invalid handle rejected");
        var handles=new long[32];long previous=0;
        for(int i=0;i<handles.length;i++){
            handles[i]=RustNativeBridge.nativeCreate(rules);
            check(handles[i]>previous,"monotonic handle");previous=handles[i];
        }
        check(RustNativeBridge.nativeCreate(rules)==0,"handle limit");
        check(RustNativeBridge.nativeEvaluate(handles[0],null)==null,"null batch rejected");
        check(RustNativeBridge.nativeEvaluate(handles[0],ints(MAGIC,NativeBatchMatcher.ABI,2,257))==null,"batch limit");
        check(RustNativeBridge.nativeEvaluate(handles[0],Arrays.copyOf(empty,empty.length+1))==null,"trailing data");
        check(Arrays.equals(RustNativeBridge.nativeEvaluate(handles[0],empty),ints(MAGIC,NativeBatchMatcher.ABI,3,0)),"empty batch");
        for(long h:handles)check(RustNativeBridge.nativeClose(h),"close handle");
        check(!RustNativeBridge.nativeClose(handles[0]),"double close");
        check(RustNativeBridge.nativeEvaluate(handles[0],empty)==null,"stale handle");
        long h=RustNativeBridge.nativeCreate(rules);
        check(h>previous,"no ID reuse");
        RustNativeBridge.nativeClose(h);

        Random rng=new Random(0x4d334a4e49L);
        String[] pool={null,"","跳过","Skip","SKIP","跳·过","跳\u200b过",SELF,"İ","ı","𐐀","𐐨","😀","广告","确认","\u0000","a\u0085b"};
        int parity=0;
        for(int group=0;group<100;group++){
            var ks=new ArrayList<String>();
            var ws=new ArrayList<PackageWidgetDescription>();
            for(int i=0;i<12;i++){
                ks.add(pool[rng.nextInt(pool.length)]);
                ws.add(rng.nextInt(5)==0?null:widget(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)],
                           pool[rng.nextInt(pool.length)],rng.nextBoolean()?null:new Rect(0,0,10,10)));
            }
            try(var m=new NativeBatchMatcher(ks,ws,SELF,binding)){
                check(m.nativeAvailable(),"compiled snapshot");
                var rows=new ArrayList<NativeBatchMatcher.Node>();
                for(int i=0;i<128;i++){
                    List<String> children=Arrays.asList(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)]);
                    rows.add(node(pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)],pool[rng.nextInt(pool.length)],children));
                }
                var nativeResult=m.evaluate(rows);
                check(nativeResult.nativeUsed,"native batch");
                check(m.agreesWithReference(rows,nativeResult),"actual JNI parity group "+group);
                parity+=rows.size();
            }
        }
        try(var m=new NativeBatchMatcher(List.of("跳过"),null,SELF,binding)){
            var malformed=List.of(node(null,"跳过"+(char)0xd800,null,null));
            var r=m.evaluate(malformed);
            check(!r.nativeUsed&&Arrays.equals(r.indices,m.reference(malformed)),"unpaired surrogate fallback");
            check(!m.nativeAvailable(),"failed batch disables handle");
        }
        try(var m=new NativeBatchMatcher(List.of("跳过"),null,SELF,binding)){
            var giant=Collections.nCopies(257,node(null,"跳过",null,null));
            var r=m.evaluate(giant);
            check(!r.nativeUsed&&r.indices.length==771&&!m.nativeAvailable(),"oversized batch fallback");
        }
        try(var m=new NativeBatchMatcher(List.of("跳过"),null,SELF,binding)){
            var giant=List.of(node(null,"汉".repeat(6000),null,null));
            check(!m.evaluate(giant).nativeUsed,"UTF-8 byte length fallback");
        }
        try(var m=new NativeBatchMatcher(List.of("跳过",(char)0xd800+""),null,SELF,binding)){
            check(!m.nativeAvailable(),"bad rule payload fallback");
        }
        for(int i=0;i<1000;i++){
            try(var m=new NativeBatchMatcher(List.of("跳过"),null,SELF,binding)){
                check(m.nativeAvailable()&&m.evaluate(List.of(node(null,"跳过",null,null))).nativeUsed,"handle lifecycle "+i);
            }
        }
        // Concurrent JNI reads and close: registry clone keeps in-flight data valid, stale IDs cannot use a new handle.
        long raced=RustNativeBridge.nativeCreate(rules);
        var errors=new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var start=new java.util.concurrent.CountDownLatch(1);
        Thread[] workers=new Thread[4];
        for(int i=0;i<workers.length;i++){
            workers[i]=new Thread(()->{try{start.await();for(int j=0;j<2000;j++){
                byte[] value=RustNativeBridge.nativeEvaluate(raced,empty);
                if(value!=null&&!Arrays.equals(value,ints(MAGIC,NativeBatchMatcher.ABI,3,0)))throw new AssertionError("corrupt concurrent reply");
            }}catch(Throwable error){errors.add(error);}});
            workers[i].start();
        }
        start.countDown();RustNativeBridge.nativeClose(raced);
        for(Thread t:workers){try{t.join();}catch(InterruptedException error){throw new AssertionError(error);}}
        check(errors.isEmpty(),"concurrent close/evaluate");
        check(RustNativeBridge.nativeEvaluate(raced,empty)==null,"closed handle after race");
        System.out.printf(Locale.ROOT,"{\"jni_parity_nodes\":%d,\"lifecycle_cycles\":1000,\"concurrent_calls\":8000,\"assertions\":%d}%n",parity,assertions);
    }

    private static long[] measure(Supplier<Integer> operation,int expected) {
        for(int i=0;i<100;i++){int count=operation.get();if(count!=expected)throw new AssertionError("warmup hits: "+count);sink=count;}
        long[] data=new long[100];
        for(int i=0;i<data.length;i++){
            long start=System.nanoTime();int count=operation.get();data[i]=System.nanoTime()-start;
            if(count!=expected)throw new AssertionError("sample hits: "+count);sink=count;
        }
        return data;
    }

    private static int hits(int[] indices) {
        int n=0;for(int i:indices) if(i>=0) n++;
        return n;
    }

    private static void benchmark() {
        var b=RustNativeBridge.load();
        if(b==null)throw new AssertionError("native library missing");
        var all=fixture();
        for(int[] config:new int[][]{{8,16},{128,128},{128,1024}}){
            try(var m=new NativeBatchMatcher(words(config[0]),widgets(config[1]),SELF,b)){
                long rawHandle=RustNativeBridge.nativeCreate(m.encodeRules());
                if(rawHandle<=0)throw new AssertionError("raw handle");
                try{
                    int expected=hits(m.reference(all));
                    for(int size:new int[]{1,16,32,64,256}){
                        var batches=new ArrayList<List<NativeBatchMatcher.Node>>();
                        var encoded=new ArrayList<byte[]>();
                        for(int i=0;i<all.size();i+=size){
                            var chunk=all.subList(i,Math.min(i+size,all.size()));
                            batches.add(chunk);encoded.add(NativeBatchMatcher.encodeBatch(chunk));
                            var actual=m.evaluate(chunk);
                            if(!actual.nativeUsed||!Arrays.equals(actual.indices,m.reference(chunk)))throw new AssertionError("benchmark parity");
                        }
                        Supplier<Integer> javaWork=()->{int n=0;for(var chunk:batches)n+=hits(m.reference(chunk));return n;};
                        Supplier<Integer> full=()->{int n=0;for(var chunk:batches){
                            var r=m.evaluate(chunk);if(!r.nativeUsed)throw new AssertionError("benchmark fallback");n+=hits(r.indices);
                        }return n;};
                        Supplier<Integer> raw=()->{int n=0;for(byte[] data:encoded){
                            byte[] reply=RustNativeBridge.nativeEvaluate(rawHandle,data);
                            if(reply==null)throw new AssertionError("raw fallback");
                            var view=ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
                            view.position(16);while(view.hasRemaining())if(view.getInt()>=0)n++;
                        }return n;};
                        long[] j=measure(javaWork,expected),r=measure(full,expected),pre=measure(raw,expected);
                        System.out.printf(Locale.ROOT,"{\"keywords\":%d,\"widgets\":%d,\"batch\":%d,\"nodes\":256,\"hits\":%d,\"java_ns\":%s,\"jni_full_ns\":%s,\"jni_prepacked_ns\":%s}%n",
                                config[0],config[1],size,expected,Arrays.toString(j),Arrays.toString(r),Arrays.toString(pre));
                    }
                }finally{RustNativeBridge.nativeClose(rawHandle);}
            }
        }
    }
    public static void main(String[] args) {
        if(args.length!=1)throw new IllegalArgumentException("test, missing or bench");
        switch(args[0]){
            case "test" -> tests();
            case "missing" -> unavailable();
            case "bench" -> benchmark();
            default -> throw new IllegalArgumentException("mode");
        }
    }
}
