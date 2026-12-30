package com.zfdang.touchhelper;
import java.util.Deque;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/** Transfer child ownership to the traversal queue before label inspection. */
final class ScanChildren {
    private ScanChildren(){}
    static <T> void enqueue(int count, IntFunction<T> read, Deque<T> queue,
                            int limit, Consumer<T> inspect) {
        for(int i=0;i<count;i++){
            if(queue.size()>=limit)throw new IllegalStateException("queue budget");
            T child=read.apply(i);
            if(child==null)continue;
            queue.addLast(child);
            if(inspect!=null)inspect.accept(child);
        }
    }
}
