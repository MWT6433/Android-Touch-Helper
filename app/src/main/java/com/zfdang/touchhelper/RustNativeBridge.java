package com.zfdang.touchhelper;

/** Loaded lazily only by the explicit experimental path; no static native load on app startup. */
final class RustNativeBridge {
    private RustNativeBridge() {}

    interface Binding {
        int abi();
        long create(byte[] rules);
        byte[] evaluate(long handle, byte[] batch);
        boolean close(long handle);
    }

    private static boolean attempted;
    private static Binding instance;
    static synchronized Binding load() {
        if (!attempted) {
            attempted = true;
            try {
                System.loadLibrary("touchhelper_jni");
                Binding candidate = new Binding() {
                    public int abi() { return nativeAbi(); }
                    public long create(byte[] rules) { return nativeCreate(rules); }
                    public byte[] evaluate(long handle, byte[] batch) { return nativeEvaluate(handle, batch); }
                    public boolean close(long handle) { return nativeClose(handle); }
                };
                if (candidate.abi() == NativeBatchMatcher.ABI) instance = candidate;
            } catch (LinkageError | RuntimeException ignored) {
                // Missing, mismatched or unsupported native library: Java remains usable.
            }
        }
        return instance;
    }

    static native int nativeAbi();
    static native long nativeCreate(byte[] rules);
    static native byte[] nativeEvaluate(long handle, byte[] batch);
    static native boolean nativeClose(long handle);
}
