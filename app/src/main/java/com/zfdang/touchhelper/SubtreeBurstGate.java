package com.zfdang.touchhelper;

import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Main-thread-only leading/trailing gate for repetitive changes to the exact same source.
 * All supplied snapshots transfer ownership; a discarded snapshot is recycled exactly once.
 * Urgent and distinct sources never wait for a timer. No AccessibilityEvent is retained.
 */
final class SubtreeBurstGate<T> {
    static final long INTERVAL_MS = 64;
    interface Timer {
        boolean postAt(Runnable callback,long uptime);
        void remove(Runnable callback);
    }
    interface Delivery<T> { void accept(T item,boolean delayed); }

    private final Timer timer;
    private final LongSupplier clock;
    private final BiPredicate<T,T> sameSource;
    private final Function<T,T> retainIdentity;
    private final Consumer<T> recycle;
    private final Delivery<T> deliver;
    private T identity, latest;
    private Runnable scheduled;
    private long deadline, ticket;

    SubtreeBurstGate(Timer timer, LongSupplier clock, BiPredicate<T,T> sameSource,
                     Function<T,T> retainIdentity, Consumer<T> recycle, Delivery<T> deliver) {
        this.timer=timer;this.clock=clock;this.sameSource=sameSource;
        this.retainIdentity=retainIdentity;this.recycle=recycle;this.deliver=deliver;
    }

    /** Returns true only for a swallowed intermediate snapshot. */
    boolean offer(T item,boolean eligible) {
        if(item==null)return false;
        boolean same=identity!=null&&sameSource.test(identity,item);
        if(!eligible) {
            // An urgent update for this source supersedes its own deferred snapshot.
            // If a different source reported, deliver outstanding work without waiting.
            if(same)reset();else flushAndReset();
            deliver.accept(item,false);
            return false;
        }
        if(same) {
            if(latest!=null)recycle.accept(latest);
            latest=item;
            // If the main callback is late, continuing arrivals cannot starve delivery.
            if(clock.getAsLong()>=deadline) {
                Runnable callback=scheduled;
                if(callback!=null)timer.remove(callback);
                expire(ticket);
            }
            return true;
        }
        flushAndReset();
        // Hold only a separate identity copy, never a queued/delivered node.
        try {identity=retainIdentity.apply(item);}
        catch(RuntimeException ignored){identity=null;}
        if(identity!=null&&!arm())dropIdentity();
        deliver.accept(item,false);
        return false;
    }

    private boolean arm() {
        deadline=clock.getAsLong()+INTERVAL_MS;
        final long expected=++ticket;
        Runnable callback=()->expire(expected);
        scheduled=callback;
        try {
            if(timer.postAt(callback,deadline))return true;
        } catch(RuntimeException ignored) { }
        scheduled=null;
        return false;
    }

    private void expire(long expected) {
        if(expected!=ticket||scheduled==null)return;
        scheduled=null;
        T item=latest;latest=null;
        if(item==null) {dropIdentity();return;}
        // Continue the same bounded cadence during a sustained stream; an empty
        // interval releases the identity, so quiet screens retain no nodes.
        if(!arm())dropIdentity();
        deliver.accept(item,true);
    }

    private void dropIdentity() {
        if(identity!=null){recycle.accept(identity);identity=null;}
    }

    private T clear() {
        ++ticket;
        if(scheduled!=null){timer.remove(scheduled);scheduled=null;}
        dropIdentity();
        T item=latest;latest=null;
        return item;
    }

    private void flushAndReset() {
        T item=clear();
        if(item!=null)deliver.accept(item,true);
    }

    /** Foreground, rule, session or service change: never replay old pending nodes. */
    void reset() {
        T item=clear();
        if(item!=null)recycle.accept(item);
    }
}
