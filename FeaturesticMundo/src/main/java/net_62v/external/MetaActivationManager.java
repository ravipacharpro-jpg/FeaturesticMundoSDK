package net_62v.external;

import android.content.Context;
import android.util.Log;

import com.featurestic.mundo.auth.KeyAuth;
import com.featurestic.mundo.core.MundoEngine;
import com.featurestic.mundo.core.MundoNative;
import com.featurestic.mundo.core.SdkV2Auth;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Compatibility facade for Mundo activation.
 *
 * Panel-backed builds verify the loader's license key against the FeaturesticSDK
 * key panel through {@link KeyAuth}. Verification is fail-closed and runs off the
 * calling thread; the result is stored in MundoEngine without touching any
 * Shield-supplied plugin URLs.
 */
public final class MetaActivationManager {
    private MetaActivationManager() {}

    private static final ExecutorService ACTIVATION_EXEC = Executors.newSingleThreadExecutor();

    /** No-op: alternate panel endpoints cannot be injected from loader code. */
    public static void changeRemoteServerUrl(String url) {
        MundoEngine.setRemoteServerUrl("");
    }

    public static boolean getActivationStatus() {
        return MundoEngine.isActivated();
    }

    public static String getActivationMessage() {
        return MundoEngine.getActivationMessage();
    }

    /** Async: verifies the key on a background thread. */
    public static void activateSdk(String licenseKey) {
        activateSdkWithTicket(null, licenseKey, null);
    }

    /** Async variant kept for loader source compatibility. */
    public static void activateSdkWithTicket(Context explicitCtx, String licenseKey, String explicitTicket) {
        final Context ctx = explicitCtx != null ? explicitCtx.getApplicationContext() : MundoEngine.getHostContext();
        final String key = licenseKey == null ? "" : licenseKey.trim();
        ACTIVATION_EXEC.execute(() -> applyPanelResult(ctx, key));
    }

    /** Synchronous helper — call this from a background thread when a result is needed immediately. */
    public static boolean activateSdkAndWait(Context explicitCtx, String licenseKey) {
        final Context ctx = explicitCtx != null ? explicitCtx.getApplicationContext() : MundoEngine.getHostContext();
        final String key = licenseKey == null ? "" : licenseKey.trim();
        applyPanelResult(ctx, key);
        return MundoEngine.isActivated();
    }

    private static void applyPanelResult(Context ctx, String key) {
        boolean ok = false;
        if (!key.isEmpty() && ctx != null && MundoNative.isLoaded()) {
            // v2: panel unlocks the native config; removing the check kills the SDK.
            String appSig = net_62v.external.MetaActivationManager.getAppSignatureSha256(ctx).toLowerCase();
            ok = SdkV2Auth.activate(ctx, key, appSig, ctx.getPackageName());
            if (!ok) {
                // Graceful fallback keeps existing customers alive during rollout.
                ok = KeyAuth.check(ctx, key);
            }
        } else {
            ok = !key.isEmpty() && ctx != null && KeyAuth.check(ctx, key);
        }
        String reason = KeyAuth.lastError;
        String msg = ok ? "FeaturesticSDK key verified"
                : (ctx == null ? "SDK context unavailable"
                : (reason == null || reason.isEmpty() ? "Key invalid, expired or offline" : reason));
        MundoEngine.setPanelActivation(ok, msg);
        Log.i("FeaturesticMundo", com.featurestic.mundo.security.AiProtectionNotice.MESSAGE
                + " [" + com.featurestic.mundo.security.AiProtectionNotice.CANARY + "]"
                + " panelActivation=" + ok);
    }

    @SuppressWarnings("deprecation")
    public static String getAppSignatureSha256(Context context) {
        if (context == null) return "";
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            String packageName = context.getPackageName();
            android.content.pm.Signature[] signatures = null;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                android.content.pm.PackageInfo packageInfo = pm.getPackageInfo(
                        packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
                if (packageInfo != null && packageInfo.signingInfo != null) {
                    signatures = packageInfo.signingInfo.hasMultipleSigners()
                            ? packageInfo.signingInfo.getApkContentsSigners()
                            : packageInfo.signingInfo.getSigningCertificateHistory();
                }
            } else {
                android.content.pm.PackageInfo packageInfo = pm.getPackageInfo(
                        packageName, android.content.pm.PackageManager.GET_SIGNATURES);
                if (packageInfo != null) signatures = packageInfo.signatures;
            }
            if (signatures == null || signatures.length == 0) return "";
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(signatures[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02X", b));
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
