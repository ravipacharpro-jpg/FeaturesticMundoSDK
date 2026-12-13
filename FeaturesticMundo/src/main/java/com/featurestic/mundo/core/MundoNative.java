package com.featurestic.mundo.core;

public final class MundoNative {
    private static volatile boolean sLoaded = false;

    static {
        // Load the C++ runtime up-front. Plugins that need libc++_shared.so
        // are dlopened later from memfd; if the runtime is loaded together
        // with them, the linker rejects its IE-model TLS symbols.
        try {
            System.loadLibrary("c++_shared");
        } catch (Throwable ignored) {
        }
        try {
            System.loadLibrary("MundoEngine");
            sLoaded = true;
        } catch (Throwable ignored) {
            sLoaded = false;
        }
    }

    private MundoNative() {}

    public static boolean isLoaded() {
        return sLoaded;
    }

    public static native void nativeInit(String hostPkg, String activePkg, String sandboxDataDir, String hostObbDir);
    public static native boolean nativeInstallVfsHooks();
    public static native boolean nativeLoadMemfdSo(byte[] soBytes, String soname);

    /** @deprecated Offsets are no longer consumed; crash traps are auto-discovered. */
    @Deprecated
    public static native int nativeApplyAnogsOffsets(String targetPkg, String offsetsCsv);

    /** Discovers and patches libanogs.so crash traps without any panel offsets. */
    public static native int nativeApplyAutoAnogsFix();

    /** Number of mapped game libraries — used to wait for game init before plugin load. */
    public static native int nativeMappedGameLibCount();
    public static native void nativeSetStreamproof(boolean enabled);
    public static native boolean nativeIsStreamproofEnabled();
    public static native String nativeGetEngineVersion();
    public static native boolean nativeExemptHiddenApi();

    /** Native panel hardening: nonce minted in native, response verified in native. */
    public static native String nativePanelNonce();
    public static native boolean nativeVerifyPanelResponse(
            String payload, String sigB64, String pubB64, String nonce,
            long ts, long exp);
    public static native boolean nativeIsPanelVerified();

    /** v2: unlock native engine with the panel-decrypted config blob. */
    public static native boolean nativeSetSdkConfig(byte[] config);
}
