package com.xunmeng.pinduoduo.secure;

/**
 * Probe copy of PDD 8.28.0 DeviceNative. libpdd_secure.so's JNI_OnLoad registers these
 * native methods dynamically; they are the actual producers behind SecureNative.o / b.
 */
public final class DeviceNative {
    private DeviceNative() {
    }

    public static native String info2(android.content.Context ctx, long ts);

    public static native String info3(android.content.Context ctx, long ts, String deviceId);

    public static native String info4(android.content.Context ctx, long ts, String deviceId);
}
