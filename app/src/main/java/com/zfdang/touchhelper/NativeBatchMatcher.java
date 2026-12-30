package com.zfdang.touchhelper;

import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/** Pure data boundary. Native results are advisory; M3 scanner uses shadow verification only. */
final class NativeBatchMatcher implements AutoCloseable {
    static final int ABI = 2;
    private static final int MAGIC = 0x33524854;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_STRING = 16 * 1024;
    static final int MAX_BATCH = 256;
    private static final int MAX_RULES = 4096;
    private static final int MAX_CHILDREN = 5;

    static final class Node {
        final int left, top, right, bottom;
        final String id, description, text;
        final List<String> children;
        Node(int left, int top, int right, int bottom, String id, String description, String text, List<String> children) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
            this.id = id; this.description = description; this.text = text;
            this.children = children == null ? Collections.emptyList() :
                    Collections.unmodifiableList(new ArrayList<>(children));
        }
    }

    /** Three original-rule indices (widget, keyword, composite) per node, -1 for no match. */
    static final class Result {
        final int[] indices;
        final boolean nativeUsed;
        Result(int[] indices, boolean nativeUsed) { this.indices = indices; this.nativeUsed = nativeUsed; }
    }

    private final List<String> keywords;
    private final List<PackageWidgetDescription> widgets;
    private final String excluded;
    private final RuleEvaluator.KeywordMatcher javaKeywords;
    private final RustNativeBridge.Binding binding;
    private long handle;
    private String initStatus="no_binding";
    String initStatus(){return initStatus;}

    NativeBatchMatcher(List<String> keywords, Collection<PackageWidgetDescription> widgets,
                       String excluded, RustNativeBridge.Binding binding) {
        this.keywords = keywords == null ? Collections.emptyList() : new ArrayList<>(keywords);
        this.widgets = new ArrayList<>();
        if (widgets != null) for (PackageWidgetDescription rule : widgets) {
            this.widgets.add(rule == null ? null : new PackageWidgetDescription(rule));
        }
        this.excluded = excluded;
        this.javaKeywords = SkipAdRules.compileKeywords(this.keywords);
        this.binding = binding;
        if (binding != null) {
            try {
                initStatus="abi";
                if (binding.abi() == ABI) {
                    initStatus="encode";
                    byte[] encoded=encodeRules();
                    initStatus="create";
                    handle=binding.create(encoded);
                    if(handle>0)initStatus="ok";
                }
                if (handle < 0) handle = 0;
            } catch (LinkageError | RuntimeException error) {
                if("encode".equals(initStatus)) {
                    String m=error.getMessage();
                    if("incompatible runtime case semantics".equals(m))initStatus="probe_mismatch";
                    else if("runtime simple fold not representable".equals(m))initStatus="fold_mismatch";
                    else if("unsupported separator profile".equals(m))initStatus="separator_profile";
                }
                handle = 0;
            }
        }
    }

    synchronized boolean nativeAvailable() { return handle > 0; }

    // Full Java fallback uses the same immutable rule order and copied snapshot.
    int[] reference(List<Node> nodes) {
        int[] result = new int[Math.multiplyExact(nodes.size(), 3)];
        int pos = 0;
        for (Node n : nodes) {
            PackageWidgetDescription w = SkipAdRules.findWidget(
                    n.left, n.top, n.right, n.bottom, n.id, n.description, n.text, widgets);
            result[pos++] = w == null ? -1 : widgets.indexOf(w);
            String k = javaKeywords.findKeyword(n.text, n.description, excluded);
            result[pos++] = k == null ? -1 : keywords.indexOf(k);
            String c = javaKeywords.findCompositeKeyword(n.children, excluded);
            result[pos++] = c == null ? -1 : keywords.indexOf(c);
        }
        return result;
    }

    synchronized Result evaluate(List<Node> nodes) {
        if (handle != 0) {
            try {
                byte[] data = binding.evaluate(handle, encodeBatch(nodes));
                return new Result(decode(data, nodes.size()), true);
            } catch (LinkageError | RuntimeException ignored) {
                // Fail the entire batch atomically; no partial native answer is returned.
                disableNative();
            }
        }
        return new Result(reference(nodes), false);
    }

    /** Shadow mode intentionally leaves Java in control even if native results differ. */
    synchronized boolean agreesWithReference(List<Node> nodes, Result result) {
        boolean same = Arrays.equals(result.indices, reference(nodes));
        if (!same) disableNative();
        return same;
    }

    private int[] decode(byte[] data, int count) {
        if (data == null || data.length != 16 + count * 12) throw new IllegalArgumentException("invalid native reply length");
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != MAGIC || b.getInt() != ABI || b.getInt() != 3 || b.getInt() != count)
            throw new IllegalArgumentException("invalid native reply version");
        int[] result = new int[count * 3];
        for (int i = 0; i < result.length; i++) {
            int v = b.getInt();
            boolean valid = v == -1;
            if (v >= 0) {
                if (i % 3 == 0) valid = v < widgets.size() && widgets.get(v) != null;
                else valid = v < keywords.size() && keywords.get(v) != null && !keywords.get(v).isEmpty();
            }
            if (!valid) throw new IllegalArgumentException("invalid native rule index");
            result[i] = v;
        }
        return result;
    }

    synchronized byte[] session(byte[] data) {
        if (handle == 0) throw new IllegalStateException("native unavailable");
        return binding.session(handle, data);
    }
    boolean validIndex(int kind,int index) {
        return index>=0 && (kind==0 ? index<widgets.size() && widgets.get(index)!=null
                : index<keywords.size() && keywords.get(index)!=null && !keywords.get(index).isEmpty());
    }
    PackageWidgetDescription widget(int index) { return widgets.get(index); }
    String keyword(int index) { return keywords.get(index); }

    byte[] encodeRules() {
        if (keywords.size() > MAX_RULES || widgets.size() > MAX_RULES) throw new IllegalArgumentException("too many rules");
        Writer w = new Writer(1);
        RuntimeProfile profile=RuntimeProfile.get();
        w.integer(1); // runtime profile
        w.integer(profile.separators.length);
        for(int cp:profile.separators)w.integer(cp);
        w.integer(profile.fold.length/2);
        for(int cp:profile.fold)w.integer(cp);
        w.string(excluded);
        w.integer(keywords.size());
        for (String keyword : keywords) w.string(keyword);
        w.integer(widgets.size());
        for (PackageWidgetDescription rule : widgets) {
            w.integer(rule == null ? 0 : 1);
            if (rule == null) continue;
            Rect r = rule.position;
            w.integer(r == null ? 0 : 1);
            if (r != null) w.bounds(r.left, r.top, r.right, r.bottom);
            w.string(rule.idName);
            w.string(rule.description);
            w.string(rule.text);
            w.integer(rule.onlyClick ? 1 : 0);
        }
        return w.bytes();
    }

    static byte[] encodeBatch(List<Node> nodes) {
        if (nodes.size() > MAX_BATCH) throw new IllegalArgumentException("too many nodes");
        Writer w = new Writer(2);
        w.integer(nodes.size());
        for (Node n : nodes) {
            w.bounds(n.left, n.top, n.right, n.bottom);
            w.string(n.id); w.string(n.description); w.string(n.text);
            if (n.children.size() > MAX_CHILDREN) throw new IllegalArgumentException("too many child labels");
            w.integer(n.children.size());
            for (String child : n.children) w.string(child);
        }
        return w.bytes();
    }

    /** Actual Java runtime semantics, derived once from pattern and Character APIs.
     * Android ICU \\s and ART supplementary regionMatches are not JDK 17 semantics.
     * The snapshot contains only codepoint mappings, never user data.
     */
    private static final class RuntimeProfile {
        final int[] separators, fold;
        private static RuntimeProfile cached;
        // Release R8 may fold equalsIgnoreCase on two constant strings with desktop
        // Unicode semantics, while ART has different supplementary behavior.
        // Volatile reads force the probe to use the actual runtime's comparisons.
        private static volatile int probeUpper=0x10400,probeLower=0x10428;
        RuntimeProfile(int[] separators, int[] fold) { this.separators=separators; this.fold=fold; }

        static synchronized RuntimeProfile get() {
            if (cached != null) return cached;
            StringBuilder allBmp = new StringBuilder(65536);
            for (int cp=0; cp<=0xffff; cp++) if (cp<0xd800 || cp>0xdfff) allBmp.append((char)cp);
            String retained = SkipAdRules.normalizeSeparators(allBmp.toString());
            boolean[] keep = new boolean[65536];
            for (int i=0;i<retained.length();i++) keep[retained.charAt(i)]=true;
            ArrayList<Integer> separators = new ArrayList<>();
            for (int cp=0;cp<=0xffff;cp++) if ((cp<0xd800||cp>0xdfff)&&!keep[cp]) separators.add(cp);
            if(separators.size()>256)throw new IllegalArgumentException("unsupported separator profile");

            // Android ART compares supplementary UTF-16 surrogates without case folding;
            // JDK 17 regionMatches uses codepoints. Probe the actual runtime, not SDK name.
            String upper=new String(Character.toChars(probeUpper)),lower=new String(Character.toChars(probeLower));
            boolean supplementary = SkipAdRules.containsIgnoreCase(upper,lower);
            if(supplementary!=upper.equalsIgnoreCase(lower))throw new IllegalArgumentException("incompatible runtime case semantics");
            ArrayList<Integer> fold=new ArrayList<>();
            int max=supplementary?Character.MAX_CODE_POINT:0xffff;
            for (int cp=128;cp<=max;cp++) {
                if(cp>=0xd800&&cp<=0xdfff)continue;
                int canonical=Character.toLowerCase(Character.toUpperCase(cp));
                if(canonical==cp)continue;
                String from=new String(Character.toChars(cp)),to=new String(Character.toChars(canonical));
                if(from.length()!=to.length() || !SkipAdRules.containsIgnoreCase(from,to) || !from.equalsIgnoreCase(to))
                    throw new IllegalArgumentException("runtime simple fold not representable");
                fold.add(cp);fold.add(canonical);
                if(fold.size()>16384)throw new IllegalArgumentException("runtime fold too large");
            }
            cached=new RuntimeProfile(toInts(separators),toInts(fold));
            return cached;
        }

        private static int[] toInts(List<Integer> values) {
            int[] result=new int[values.size()];
            for(int i=0;i<result.length;i++)result[i]=values.get(i);
            return result;
        }
    }

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        Writer(int kind) { integer(MAGIC); integer(ABI); integer(kind); }
        private void reserve(int size) {
            if (size < 0 || size > MAX_BYTES - out.size()) throw new IllegalArgumentException("payload too large");
        }
        void integer(int n) {
            reserve(4);
            out.write(n); out.write(n >>> 8); out.write(n >>> 16); out.write(n >>> 24);
        }
        void longValue(long n) { if(n<0) throw new IllegalArgumentException("negative long"); integer((int)n); integer((int)(n>>>32)); }
        void bounds(int l, int t, int r, int b) { integer(l); integer(t); integer(r); integer(b); }
        void string(String s) {
            if (s == null) { integer(-1); return; }
            if (s.length() > MAX_STRING) throw new IllegalArgumentException("string too large");
            // Standard UTF-8 never silently replaces malformed Java UTF-16.
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (++i >= s.length() || !Character.isLowSurrogate(s.charAt(i)))
                        throw new IllegalArgumentException("unpaired surrogate");
                } else if (Character.isLowSurrogate(c)) {
                    throw new IllegalArgumentException("unpaired surrogate");
                }
            }
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_STRING) throw new IllegalArgumentException("string too large");
            integer(bytes.length); reserve(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        byte[] bytes() { return out.toByteArray(); }
    }

    private void disableNative() {
        long old = handle;
        handle = 0;
        if (old != 0) {
            try { binding.close(old); } catch (LinkageError | RuntimeException ignored) { /* Java fallback */ }
        }
    }

    @Override public synchronized void close() { disableNative(); }
}
