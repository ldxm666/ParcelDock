package com.xunmeng.pinduoduo.secure;

/**
 * Probe stub for PDD 8.28.0 com.xunmeng.pinduoduo.secure.SE. libpdd_secure.so's
 * JNI_OnLoad does FindClass("com.xunmeng.pinduoduo.secure.SE") and registers its
 * native methods; without this class the load aborts with a pending exception.
 */
public final class SE {
    private SE() {
    }

    public static native void as(String a, String b, String c, String d, byte[] e, byte[] f, boolean g, java.util.Map h);

    public static native String ed(String a, int b, byte[] c);

    public static native java.util.Map gem(String a, String b, String c, byte[] d, byte[] e, boolean f);

    public static native int ir(String a);

    public static native void it(String a);

    public static native boolean sv(String a, byte[] b, byte[] c);

    public static native void ts(String a, String b, String c, java.util.Map d, String e, int f);

    public static native String ue(long a);

    public static native String ues(long a);

    public static native String us();

    public static native String wtp();
}
