package com.zfdang.touchhelper;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class SubtreeBurstGateTest {
    static final class Item {
        final int source,version;
        boolean recycled;
        Item(int source,int version){this.source=source;this.version=version;}
    }
    static final class Fake implements SubtreeBurstGate.Timer {
        long now;
        boolean reject;
        final Map<Runnable,Long> queue=new LinkedHashMap<>();
        final List<Item> delivered=new ArrayList<>();
        final List<Boolean> delayed=new ArrayList<>();
        final List<Item> acquired=new ArrayList<>();
        final SubtreeBurstGate<Item> gate=new SubtreeBurstGate<>(this,()->now,
                (a,b)->a.source==b.source,
                i->create(i.source,i.version),
                this::recycle,
                (i,d)->{delivered.add(i);delayed.add(d);recycle(i);});
        Item create(int source,int version){Item i=new Item(source,version);acquired.add(i);return i;}
        void recycle(Item item){assertFalse("double recycle",item.recycled);item.recycled=true;}
        public boolean postAt(Runnable r,long at){if(reject)return false;queue.put(r,at);return true;}
        public void remove(Runnable r){queue.remove(r);}
        void advance(long at){
            while(true){
                Map.Entry<Runnable,Long> due=queue.entrySet().stream().filter(e->e.getValue()<=at)
                    .min(Comparator.comparingLong(Map.Entry::getValue)).orElse(null);
                if(due==null)break;
                Runnable r=due.getKey();now=due.getValue();queue.remove(r);r.run();
            }
            now=at;
        }
        void assertAllReleased(){assertTrue(acquired.stream().allMatch(i->i.recycled));assertTrue(queue.isEmpty());}
    }

    @Test public void sameSourceLeadingAndNewestTrailing(){
        Fake f=new Fake();
        assertFalse(f.gate.offer(f.create(1,0),true));
        f.advance(10);assertTrue(f.gate.offer(f.create(1,1),true));
        f.advance(20);assertTrue(f.gate.offer(f.create(1,2),true));
        assertEquals(1,f.delivered.size());
        f.advance(64);
        assertEquals(2,f.delivered.size());assertEquals(2,f.delivered.get(1).version);
        assertEquals(Arrays.asList(false,true),f.delayed);
        f.advance(128);f.assertAllReleased();
    }

    @Test public void urgentSameSourceSupersedesPendingWithoutDelay(){
        Fake f=new Fake();f.gate.offer(f.create(1,0),true);
        f.advance(10);f.gate.offer(f.create(1,1),true);
        f.advance(11);f.gate.offer(f.create(1,2),false);
        assertEquals(2,f.delivered.size());assertEquals(2,f.delivered.get(1).version);
        assertFalse(f.delayed.get(1));f.advance(500);f.assertAllReleased();
    }

    @Test public void distinctSourcesAreNeverDroppedOrDelayed(){
        Fake f=new Fake();f.gate.offer(f.create(1,0),true);
        f.advance(5);f.gate.offer(f.create(1,1),true);
        f.advance(6);f.gate.offer(f.create(2,2),true);
        assertEquals(3,f.delivered.size());
        assertEquals(1,f.delivered.get(1).version);assertEquals(2,f.delivered.get(2).source);
        assertFalse(f.delayed.get(2));
        f.advance(100);f.assertAllReleased();
    }

    @Test public void invalidatedScopeDropsOldSnapshotAndStaleTimer(){
        Fake f=new Fake();f.gate.offer(f.create(1,0),true);
        Runnable stale=f.queue.keySet().iterator().next();
        f.advance(10);f.gate.offer(f.create(1,1),true);
        f.gate.reset();f.gate.offer(f.create(1,2),true);
        stale.run();
        assertEquals(2,f.delivered.size());assertEquals(2,f.delivered.get(1).version);
        f.advance(200);f.assertAllReleased();
    }

    @Test public void timerFailureFallsThroughToImmediateDelivery(){
        Fake f=new Fake();f.reject=true;
        f.gate.offer(f.create(1,0),true);f.gate.offer(f.create(1,1),true);
        assertEquals(2,f.delivered.size());f.assertAllReleased();
    }

    @Test public void lateMainCallbackDoesNotStarveLatest(){
        Fake f=new Fake();f.gate.offer(f.create(1,0),true);
        f.now=70;f.gate.offer(f.create(1,1),true);
        assertEquals(2,f.delivered.size());assertEquals(1,f.delivered.get(1).version);
        f.advance(200);f.assertAllReleased();
    }

    @Test public void syntheticHundredEventBurstHasBoundedWork(){
        Fake f=new Fake();int count=0;
        for(int i=0;i<100;i++) {
            f.advance(i*5L);
            if(f.gate.offer(f.create(17,i),true))count++;
        }
        f.advance(1000);
        assertEquals(99,count);
        assertEquals(9,f.delivered.size());
        assertEquals(99,f.delivered.get(f.delivered.size()-1).version);
        f.assertAllReleased();
    }
}
