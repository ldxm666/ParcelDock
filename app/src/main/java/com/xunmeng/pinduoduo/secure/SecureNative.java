package com.xunmeng.pinduoduo.secure;

/**
 * Probe copy of PDD 8.28.0 SecureNative. Same package/class name so libpdd_secure.so
 * JNI symbols bind. Only methods needed by the probe are declared; the class is a
 * stand-in for the real PDD class and never used as the Xposed module entry point.
 */
public final class SecureNative {
    public static boolean a;
    public static boolean b;
    public static long c;
    public static long d;
    public static long e;
    public static boolean f;

    static {
        long t0 = android.os.SystemClock.elapsedRealtime();
        c = t0;
        boolean ok = false;
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("pdd_secure");
            ok = true;
        } finally {
            a = ok;
            f = ok;
            d = android.os.SystemClock.elapsedRealtime();
            e = d - c;
        }
    }

    private SecureNative() {
    }

    public static native byte[] ad(byte[] a, byte[] b, byte[] c);

    public static native byte[] adw(byte[] a, byte[] b);

    public static native byte[] ae(byte[] a, byte[] b, byte[] c);

    public static native byte[] aew(byte[] a, byte[] b);

    public static native String atn(android.content.Context ctx, String s);

    public static native byte[] b(byte[] a);

    public static native int cps();

    public static native int cr();

    public static native byte[] dv(byte[] a);

    public static native byte[] ea(byte[] a);

    public static native String eb4(byte[] a);

    public static native String eca(byte[] a);

    public static native String ecb(byte[] a);

    public static native String ecn(byte[] a);

    public static native String egv(String s);

    public static native String glk(String s, int i);

    public static native int gvv();

    public static native void itst();

    public static native void itst2();

    /** Real PDD 8.28.0: SecureNative.h(byte[]) is a Java wrapper around native ng(). */
    public static String h(byte[] a) {
        return ng(a);
    }

    public static native String ng(byte[] a);

    public static native byte[] re(byte[] a, byte[] b);

    public static native long rs();

    public static native String s(int i);

    public static native java.util.Map sdr(android.content.Context ctx, java.util.Map map);

    /**
     * PDD's short anti-token wrapper: mb2.h.p -> SecureNative.o -> DeviceNative.info4.
     */
    public static String o(android.content.Context ctx, Long ts, String deviceId) {
        return DeviceNative.info4(ctx, ts == null ? 0L : ts, deviceId);
    }

    /**
     * PDD's long anti-token wrapper: mb2.h.E -> SecureNative.b -> DeviceNative.info2.
     * Real PDD has no SecureNative.E; this alias exists only for the probe.
     */
    public static String b(android.content.Context ctx, Long ts) {
        return DeviceNative.info2(ctx, ts == null ? 0L : ts);
    }

    public static String E(android.content.Context ctx, Long ts) {
        return b(ctx, ts);
    }

    /**
     * PDD wrapper: lazy-inits the Eagle SE subsystem with the PDD package name.
     */
    public static void w() {
        if (!b) {
            b = true;
            try {
                SE.it("com.xunmeng.pinduoduo");
            } catch (Throwable ignored) {
            }
        }
    }
}
