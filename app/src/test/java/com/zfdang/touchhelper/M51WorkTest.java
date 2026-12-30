package com.zfdang.touchhelper;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class M51WorkTest {
    @Test public void oneFetchPerEdgePreservesBfsAndNullSlots() {
        ArrayDeque<Integer> queue=new ArrayDeque<>();
        queue.add(99);
        ArrayList<Integer> seen=new ArrayList<>();
        AtomicInteger reads=new AtomicInteger();
        ScanChildren.enqueue(5,i->{reads.incrementAndGet();return i==2?null:i;},queue,8,seen::add);
        assertEquals(5,reads.get());
        assertEquals(Arrays.asList(0,1,3,4),seen);
        assertEquals(Arrays.asList(99,0,1,3,4),new ArrayList<>(queue));
    }
    @Test public void childOwnedBeforeInspectionFailureAndBound() {
        ArrayDeque<Integer> queue=new ArrayDeque<>();
        AtomicInteger reads=new AtomicInteger();
        assertThrows(IllegalArgumentException.class,()->ScanChildren.enqueue(3,i->{reads.incrementAndGet();return i;},queue,5,
                i->{if(i==1)throw new IllegalArgumentException("inspection failure");}));
        assertEquals(Arrays.asList(0,1),new ArrayList<>(queue));
        assertEquals(2,reads.get());
        assertThrows(IllegalStateException.class,()->ScanChildren.enqueue(2,i->{reads.incrementAndGet();return 9;},queue,3,null));
        assertEquals(3,reads.get());
        assertEquals(Arrays.asList(0,1,9),new ArrayList<>(queue));
    }
    @Test public void stagedBatchSizesReduceSpeculationAndDeepCalls() {
        assertEquals(4,RustActiveScan.batchLimit(0));
        assertEquals(12,RustActiveScan.batchLimit(4));
        assertEquals(32,RustActiveScan.batchLimit(16));
        assertEquals(32,RustActiveScan.batchLimit(200));
        int visited=0,calls=0;
        while(visited<80){visited+=Math.min(80-visited,RustActiveScan.batchLimit(visited));calls++;}
        assertEquals(4,calls); // old uniform 16 uses five JNI evaluate calls at 80 nodes
    }
    @Test public void immutableScopeCacheOnlyMatchesExactInputs() {
        List<String> k=Collections.unmodifiableList(Arrays.asList("Skip","\u200b"));
        Set<PackageWidgetDescription> w=Collections.emptySet();
        M4Rules.Snapshot s=new M4Rules.Snapshot(k,w,true,"test.app","Activity",new JavaRuleEvaluator());
        assertTrue(s.matches(k,w,true,"test.app","Activity"));
        assertFalse(s.matches(new ArrayList<>(k),w,true,"test.app","Activity"));
        assertFalse(s.matches(k,w,true,"test.app","OtherActivity"));
        assertFalse(s.matches(k,w,true,"other.app","Activity"));
        assertFalse(s.matches(k,w,false,"test.app","Activity"));
        assertEquals(Collections.singletonList("Skip"),s.keywords);
        assertThrows(UnsupportedOperationException.class,()->s.keywords.add("No"));
        assertEquals("Skip",s.matcher.findKeyword("Skip",null,"self"));
    }
}
