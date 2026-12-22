package com.xunmeng.pinduoduo.secure;

/**
 * Minimal stub for PDD's com.xunmeng.pinduoduo.secure.EU.gs(String, boolean).
 *
 * libpdd_secure.so's sdr() (f=20) calls EU.gs("ab_meta_so_XXXX_Sign", true) through
 * JNI before signing. The real PDD class returns
 * AbTest.isTrue(str, AbTest.instance().isFlowControl(str, z)). The standalone module
 * has no AbTest runtime, so mirror the default supplied by native. Without this class
 * FindClass fails, the helper returns 0, and sdr short-circuits to {code=5}.
 */
public final class EU {
    private EU() {
    }

    public static boolean gs(String key, boolean defaultValue) {
        return defaultValue;
    }
}
