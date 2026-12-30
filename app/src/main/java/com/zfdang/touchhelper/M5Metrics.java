package com.zfdang.touchhelper;

import android.os.SystemClock;
import android.util.Log;

/** Numeric diagnostics exclusively in explicitly isolated M5 release builds. */
final class M5Metrics {
    private M5Metrics(){}
    static long start(){return BuildConfig.M5_BENCHMARK_ENABLED?SystemClock.elapsedRealtimeNanos():0;}
    static long elapsed(long start){return start==0?0:SystemClock.elapsedRealtimeNanos()-start;}
    static void scan(String route,long start,int nodes,int batches,long jniNanos,String status) {
        scan(route,start,nodes,batches,jniNanos,status,-1);
    }
    static void scan(String route,long start,int nodes,int batches,long jniNanos,String status,int childReads) {
        if(BuildConfig.M5_BENCHMARK_ENABLED)
            Log.i("M5Perf","scan route="+route+" at="+SystemClock.elapsedRealtime()+" start="+(start/1000000)
                    +" us="+(elapsed(start)/1000)+" nodes="+nodes+" batches="+batches+" jni_us="+(jniNanos/1000)+" status="+status+" child_reads="+childReads);
    }
    static void prepare(long start,boolean success,String reason) {
        if(BuildConfig.M5_BENCHMARK_ENABLED)
            Log.i("M5Perf","prepare route=rust at="+SystemClock.elapsedRealtime()+" us="+(elapsed(start)/1000)+" ok="+(success?1:0)+" reason="+reason);
    }
    static void content(String kind) {
        if(BuildConfig.M5_BENCHMARK_ENABLED)
            Log.i("M5Perf","content kind="+kind+" at="+SystemClock.elapsedRealtime());
    }
    static void action(String route,long start,boolean gesture) {
        if(BuildConfig.M5_BENCHMARK_ENABLED)
            Log.i("M5Perf","action route="+route+" at="+SystemClock.elapsedRealtime()+" us="+(elapsed(start)/1000)+" gesture="+(gesture?1:0));
    }
}
