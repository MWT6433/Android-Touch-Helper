package com.zfdang.touchhelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

public class NativeBatchMatcherTest {
    private static final int MAGIC=0x33524854;
    private static final List<String> WORDS=Arrays.asList(null, "", "跳过", "Skip");
    private static final List<NativeBatchMatcher.Node> NODES=Collections.singletonList(
            new NativeBatchMatcher.Node(0,0,10,10,null,null,"跳过",Arrays.asList("跳","过")));
    private static final int[] EXPECTED={-1,2,2};

    private static byte[] reply(int... values) {
        ByteBuffer b=ByteBuffer.allocate(4*values.length).order(ByteOrder.LITTLE_ENDIAN);
        for(int n:values)b.putInt(n);
        return b.array();
    }

    private static class Fake implements RustNativeBridge.Binding {
        int abi=NativeBatchMatcher.ABI, creates, evaluations, closes;
        boolean fail, createFails;
        byte[] response=reply(MAGIC,NativeBatchMatcher.ABI,3,1,-1,2,2);
        public int abi(){return abi;}
        public long create(byte[] rules) {creates++;return createFails?0:1;}
        public byte[] evaluate(long handle,byte[] batch) {evaluations++;if(fail)throw new UnsatisfiedLinkError("synthetic");return response;}
        public boolean close(long handle){closes++;return true;}
    }

    private static NativeBatchMatcher matcher(RustNativeBridge.Binding binding) {
        return new NativeBatchMatcher(WORDS,null,"开屏跳过",binding);
    }

    @Test public void missingNativeUsesJava() {
        try(NativeBatchMatcher m=matcher(null)) {
            assertFalse(m.nativeAvailable());
            NativeBatchMatcher.Result r=m.evaluate(NODES);
            assertFalse(r.nativeUsed);assertArrayEquals(EXPECTED,r.indices);
        }
    }

    @Test public void invalidVersionAndCreateFailureSkipNative() {
        Fake f=new Fake();f.abi=99;
        try(NativeBatchMatcher m=matcher(f)) {assertFalse(m.evaluate(NODES).nativeUsed);}
        assertEquals(0,f.creates);
        f.abi=NativeBatchMatcher.ABI;f.createFails=true;
        try(NativeBatchMatcher m=matcher(f)) {assertArrayEquals(EXPECTED,m.evaluate(NODES).indices);}
        assertEquals(0,f.evaluations);
    }

    @Test public void validReplyAndIdempotentClose() {
        Fake f=new Fake();
        NativeBatchMatcher m=matcher(f);
        NativeBatchMatcher.Result r=m.evaluate(NODES);
        assertTrue(r.nativeUsed);assertArrayEquals(EXPECTED,r.indices);
        assertTrue(m.agreesWithReference(NODES,r));
        m.close();m.close();
        assertEquals(1,f.closes);
        assertFalse(m.evaluate(NODES).nativeUsed);
    }

    @Test public void invalidReplyFallsBackWholeBatchAndQuarantinesHandle() {
        for(byte[] invalid:new byte[][]{null, new byte[0], reply(MAGIC,99,3,1,-1,2,2),
                reply(MAGIC,NativeBatchMatcher.ABI,3,1,-1,99,2),reply(MAGIC,NativeBatchMatcher.ABI,3,1,-1,0,2),
                reply(MAGIC,NativeBatchMatcher.ABI,3,1,-1,1,2),reply(MAGIC,NativeBatchMatcher.ABI,3,1,0,2,2)}) {
            Fake f=new Fake();f.response=invalid;
            try(NativeBatchMatcher m=matcher(f)) {
                NativeBatchMatcher.Result r=m.evaluate(NODES);
                assertFalse(r.nativeUsed);assertArrayEquals(EXPECTED,r.indices);
                assertFalse(m.nativeAvailable());assertFalse(m.evaluate(NODES).nativeUsed);
            }
            assertEquals(1,f.evaluations);assertEquals(1,f.closes);
        }
    }

    @Test public void syntacticallyValidMismatchIsDetectedByShadow() {
        Fake f=new Fake();f.response=reply(MAGIC,NativeBatchMatcher.ABI,3,1,-1,3,2);
        try(NativeBatchMatcher m=matcher(f)) {
            NativeBatchMatcher.Result r=m.evaluate(NODES);
            assertTrue(r.nativeUsed);assertFalse(m.agreesWithReference(NODES,r));
            assertFalse(m.nativeAvailable());assertArrayEquals(EXPECTED,m.evaluate(NODES).indices);
        }
        assertEquals(1,f.closes);
    }

    @Test public void linkageErrorFallsBack() {
        Fake f=new Fake();f.fail=true;
        try(NativeBatchMatcher m=matcher(f)) {
            assertArrayEquals(EXPECTED,m.evaluate(NODES).indices);assertFalse(m.nativeAvailable());
        }
        assertEquals(1,f.closes);
    }

    @Test public void malformedUtf16AndOversizeNeverCrossJni() {
        Fake f=new Fake();
        NativeBatchMatcher.Node bad=new NativeBatchMatcher.Node(0,0,0,0,null,null,"跳过"+(char)0xd800,null);
        try(NativeBatchMatcher m=matcher(f)) {
            List<NativeBatchMatcher.Node> rows=Collections.singletonList(bad);
            NativeBatchMatcher.Result r=m.evaluate(rows);
            assertFalse(r.nativeUsed);assertArrayEquals(m.reference(rows),r.indices);
        }
        assertEquals(0,f.evaluations);assertEquals(1,f.closes);
        Fake f2=new Fake();
        try(NativeBatchMatcher m=matcher(f2)){
            List<NativeBatchMatcher.Node> tooMany=Collections.nCopies(257,bad);
            assertFalse(m.evaluate(tooMany).nativeUsed);
        }
        assertEquals(0,f2.evaluations);
    }

    @Test public void rulesAreCopiedOnceAndRetainOriginalIndex() {
        List<String> mutable=new java.util.ArrayList<>(WORDS);
        try(NativeBatchMatcher m=new NativeBatchMatcher(mutable,null,null,null)) {
            mutable.clear();
            assertArrayEquals(EXPECTED,m.evaluate(NODES).indices);
        }
    }
}
