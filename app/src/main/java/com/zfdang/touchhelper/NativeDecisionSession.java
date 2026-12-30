
package com.zfdang.touchhelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** M4 state-machine transport. The native handle owns only immutable rules and state. */
final class NativeDecisionSession {
    private final NativeBatchMatcher matcher;
    final long id, generation, deadline;
    final String pkg;
    final int window;
    private long batch;
    NativeDecisionSession(NativeBatchMatcher matcher, long id, long generation,
                          String pkg, int window, long now, long deadline) {
        this.matcher=matcher; this.id=id; this.generation=generation; this.pkg=pkg;
        this.window=window; this.deadline=deadline;
        NativeBatchMatcher.Writer w=command(1,now);
        w.longValue(deadline); finish(send(w,1));
    }

    static final class Snapshot {
        final long token;
        final String className;
        final NativeBatchMatcher.Node node;
        final int childCount;
        final boolean eligible;
        Snapshot(long token,String className,NativeBatchMatcher.Node node,int childCount,boolean eligible) {
            this.token=token; this.className=className; this.node=node; this.childCount=childCount; this.eligible=eligible;
        }
    }
    static final class Decision {
        final int consumed, kind, index, mode;
        final long ticket, batch, token;
        Decision(int consumed,int kind,int index,int mode,long ticket,long batch,long token) {
            this.consumed=consumed; this.kind=kind; this.index=index; this.mode=mode;
            this.ticket=ticket; this.batch=batch; this.token=token;
        }
        boolean hasCandidate(){return ticket!=0;}
    }
    private NativeBatchMatcher.Writer command(int op,long now) {
        NativeBatchMatcher.Writer w=new NativeBatchMatcher.Writer(4);
        w.integer(op);w.longValue(id);w.string(pkg);w.integer(window);
        w.longValue(generation);w.longValue(1);w.longValue(now);
        return w;
    }
    private ByteBuffer send(NativeBatchMatcher.Writer w,int op) {
        byte[] data=matcher.session(w.bytes());
        if(data==null || data.length<16 || data.length>60) throw new IllegalStateException("invalid state reply");
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt()!=0x33524854 || b.getInt()!=NativeBatchMatcher.ABI || b.getInt()!=5 || b.getInt()!=op)
            throw new IllegalStateException("invalid state reply header");
        return b;
    }
    private static void finish(ByteBuffer b){if(b.hasRemaining())throw new IllegalStateException("trailing state reply");}
    private static int flag(ByteBuffer b){int f=b.getInt();if(f!=0&&f!=1)throw new IllegalStateException("invalid flag");return f;}
    long nextBatch(){return batch+1;}
    Decision evaluate(long now,List<Snapshot> input,boolean last,int width,int height) {
        if(input.size()>NativeBatchMatcher.MAX_BATCH) throw new IllegalArgumentException("batch too large");
        NativeBatchMatcher.Writer w=command(2,now);
        w.longValue(++batch);w.integer(last?1:0);w.integer(width);w.integer(height);w.integer(input.size());
        for(Snapshot x:input) {
            NativeBatchMatcher.Node n=x.node;
            w.longValue(x.token);w.string(x.className);w.string(n.id);
            w.bounds(n.left,n.top,n.right,n.bottom);w.string(n.text);w.string(n.description);
            w.integer(x.childCount);w.integer(n.children.size());
            for(String c:n.children)w.string(c);
            w.integer(x.eligible?1:0);
        }
        ByteBuffer b=send(w,2);
        int consumed=b.getInt();int found=flag(b);
        if(consumed<0||consumed>input.size()||(found==0&&consumed!=input.size()))
            throw new IllegalStateException("invalid consumed count");
        if(found==0){finish(b);return new Decision(consumed,-1,-1,-1,0,0,0);}
        long ticket=b.getLong(), fromBatch=b.getLong(), token=b.getLong();
        int kind=b.getInt(),index=b.getInt(),mode=flag(b);
        finish(b);
        if(ticket<=0||fromBatch<=0||fromBatch>batch||token<=0||kind<0||kind>2
                ||!matcher.validIndex(kind,index) || (kind==0 && (fromBatch!=batch || consumed==0 || input.get(consumed-1).token!=token)))throw new IllegalStateException("invalid candidate");
        return new Decision(consumed,kind,index,mode,ticket,fromBatch,token);
    }
    int confirm(long now,Decision d) {
        NativeBatchMatcher.Writer w=command(3,now);w.longValue(d.ticket);
        ByteBuffer b=send(w,3);int mode=flag(b);finish(b);
        if(mode!=d.mode)throw new IllegalStateException("changed mode");
        return mode;
    }
    int report(long now,Decision d,boolean issued) {
        NativeBatchMatcher.Writer w=command(4,now);w.longValue(d.ticket);w.integer(issued?1:0);
        ByteBuffer b=send(w,4);int result=b.getInt();finish(b);
        if(result<0||result>2||(issued!=(result!=0)))throw new IllegalStateException("invalid action result");
        return result;
    }
    void reject(long now,Decision d){NativeBatchMatcher.Writer w=command(5,now);w.longValue(d.ticket);finish(send(w,5));}
    void abandon(long now){finish(send(command(6,now),6));}
    void cancel(long now){finish(send(command(7,now),7));}
}
