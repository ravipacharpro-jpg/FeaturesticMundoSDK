package net_62v.external;

import android.content.Context;
import android.util.Log;

import com.featurestic.mundo.core.MundoEngine;

/**
 * Compatibility facade for Mundo activation.
 *
 * The SDK no longer contacts any Key Panel / Box Panel endpoint. The loader
 * supplies runtime values from Featurestic Shield directly through
 * {@link MundoEngine#setActivationResult}. These methods are kept so existing
 * loader code still compiles, but they never formulate a panel request.
 */
public final class MetaActivationManager {
    private MetaActivationManager() {}

    public static void changeRemoteServerUrl(String url) {
        // Kept for source compatibility. Shield-only builds ignore this value.
        if (url != null && !url.trim().isEmpty()) MundoEngine.setRemoteServerUrl(url);
    }

    public static boolean getActivationStatus() {
        return MundoEngine.isActivated();
    }

    public static String getActivationMessage() {
        return MundoEngine.getActivationMessage();
    }

    /** No-op in Shield-only builds. Use the loader's Shield guard. */
    public static void activateSdk(String licenseKey) {
        Log.i("FeaturesticMundo", com.featurestic.mundo.security.AiProtectionNotice.MESSAGE
                + " [" + com.featurestic.mundo.security.AiProtectionNotice.CANARY + "]");
    }

    /** No-op in Shield-only builds. Use the loader's Shield guard. */
    public static void activateSdkWithTicket(Context explicitCtx, String licenseKey, String explicitTicket) {
        activateSdk(licenseKey);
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
