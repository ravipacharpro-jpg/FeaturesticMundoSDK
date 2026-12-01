package net_62v.external;

import android.content.Context;
import android.provider.Settings;
import android.util.Log;

import com.featurestic.mundo.core.MundoEngine;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

public final class MetaActivationManager {
    private MetaActivationManager() {}

    public static void changeRemoteServerUrl(String url) {
        MundoEngine.setRemoteServerUrl(url);
    }

    public static boolean getActivationStatus() {
        return MundoEngine.isActivated();
    }

    public static String getActivationMessage() {
        return MundoEngine.getActivationMessage();
    }

    public static void activateSdk(String licenseKey) {
        activateSdkWithTicket(null, licenseKey, "");
    }

    public static void activateSdkWithTicket(Context explicitCtx, String licenseKey, String explicitTicket) {
        Log.i("FeaturesticMundo", com.featurestic.mundo.security.AiProtectionNotice.MESSAGE
                + " [" + com.featurestic.mundo.security.AiProtectionNotice.CANARY + "]");
        if (licenseKey == null || licenseKey.trim().isEmpty()) {
            MundoEngine.setActivationResult(false, "License key is empty", "", "", "com.pubg.imobile", "");
            return;
        }
        final String key = licenseKey.trim();
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                Context ctx = explicitCtx != null ? explicitCtx.getApplicationContext() : MundoEngine.getHostContext();
                String pkg = ctx != null ? ctx.getPackageName() : "com.onecore.loader";
                String serial = "MUNDO_HWID";
                if (ctx != null) {
                    String aid = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
                    if (aid != null && !aid.isEmpty()) serial = aid;
                }
                String appSig = getAppSignatureSha256(ctx);

                // Runtime integrity proof (declared BEFORE both panel calls)
                String nonce = fetchIntegrityNonce(ctx);
                net_62v.external.security.IntegrityAttestation.Proof proof =
                        net_62v.external.security.IntegrityAttestation.build(ctx, nonce, "MundoSDK");

                // Background-activity trace guard — suspicious process or missing permission = block
                com.featurestic.mundo.security.BackgroundActivityGuard.Verdict bg =
                        com.featurestic.mundo.security.BackgroundActivityGuard.check(ctx != null ? ctx : MundoEngine.getHostContext());
                String bgFlag = bg.ok ? "none" : bg.reason;
                if (!bg.ok) {
                    // Force-stop tool; loader continues — no ban, no block
                    for (String p : com.featurestic.mundo.security.BackgroundActivityGuard.remediate(ctx, bg)) {
                        com.featurestic.mundo.security.BackgroundActivityGuard.notifyUserToClose(ctx, p);
                    }
                    com.featurestic.mundo.telemetry.MundoTelemetry.event("MUNDO_BG_REMEDIATED", bg.reason);
                }

                // Telemetry init (activation event reported after ticket is ready)
                com.featurestic.mundo.telemetry.MundoTelemetry.init(ctx, key);

                // STEP 1: Resolve Key Panel stream_ticket (prefer user's login ticket from SharedPreferences)
                String ticket = explicitTicket != null ? explicitTicket.trim() : "";
                if (ticket.isEmpty() && ctx != null) {
                    try {
                        ticket = ctx.getSharedPreferences("onecore_prefs", Context.MODE_PRIVATE)
                                .getString("saved_stream_ticket", "").trim();
                    } catch (Throwable ignored) {}
                }
                if (ticket.isEmpty()) {
                    String kpBody = "game=com.pubg.imobile"
                            + "&user_key=" + URLEncoder.encode(key, "UTF-8")
                            + "&serial=" + URLEncoder.encode(serial, "UTF-8")
                            + "&slug=onecore"
                            + "&app_sig=" + URLEncoder.encode(appSig, "UTF-8")
                            + "&integrity_nonce=" + URLEncoder.encode(nonce, "UTF-8")
                            + "&dex_sha256=" + URLEncoder.encode(proof.dexSha256, "UTF-8")
                            + "&hook_flags=" + URLEncoder.encode(proof.hookFlags, "UTF-8")
                            + "&bg_detected=" + URLEncoder.encode(bgFlag, "UTF-8");
                    HttpURLConnection kpc = null;
                    try {
                        kpc = (HttpURLConnection) new URL("https://featurestic-key-panel.vercel.app/connect").openConnection();
                        kpc.setRequestMethod("POST");
                        kpc.setConnectTimeout(12000);
                        kpc.setReadTimeout(12000);
                        kpc.setDoOutput(true);
                        kpc.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                        kpc.setRequestProperty("X-App-Signature", appSig);
                        kpc.setRequestProperty("X-Integrity-Nonce", nonce);
                        kpc.setRequestProperty("X-Dex-Sha256", proof.dexSha256);
                        kpc.setRequestProperty("X-Hook-Flags", proof.hookFlags);
                        kpc.getOutputStream().write(kpBody.getBytes(StandardCharsets.UTF_8));
                        BufferedReader kbr = new BufferedReader(new InputStreamReader(kpc.getInputStream(), StandardCharsets.UTF_8));
                        StringBuilder ksb = new StringBuilder(); String kl;
                        while ((kl = kbr.readLine()) != null) ksb.append(kl);
                        kbr.close();
                        JSONObject kj = new JSONObject(ksb.toString());
                        if (!kj.optBoolean("status", false)) {
                            String msg = kj.optString("reason", "Key Panel authentication failed");
                            MundoEngine.setActivationResult(false, msg, "", "", "com.pubg.imobile", "");
                            return;
                        }
                        ticket = kj.optJSONObject("data") != null ? kj.optJSONObject("data").optString("stream_ticket", "") : "";
                    } catch (Throwable te) {
                        MundoEngine.setActivationResult(false, "Key Panel error: " + te.getMessage(), "", "", "com.pubg.imobile", "");
                        return;
                    } finally { if (kpc != null) kpc.disconnect(); }
                }
                com.featurestic.mundo.telemetry.MundoTelemetry.event("MUNDO_ACTIVATION", "ok ticket=" + (ticket.isEmpty() ? "none" : "signed"));

                // STEP 2: Box Panel (FeaturesticBox) — activate with signed ticket + APK signature + integrity proof
                String body = "game=com.pubg.imobile"
                        + "&user_key=" + URLEncoder.encode(key, "UTF-8")
                        + "&package=" + URLEncoder.encode(pkg, "UTF-8")
                        + "&serial=" + URLEncoder.encode(serial, "UTF-8")
                        + "&stream_ticket=" + URLEncoder.encode(ticket, "UTF-8")
                        + "&app_sig=" + URLEncoder.encode(appSig, "UTF-8")
                        + "&integrity_nonce=" + URLEncoder.encode(nonce, "UTF-8")
                        + "&dex_sha256=" + URLEncoder.encode(proof.dexSha256, "UTF-8")
                        + "&hook_flags=" + URLEncoder.encode(proof.hookFlags, "UTF-8")
                        + "&bg_detected=" + URLEncoder.encode(bgFlag, "UTF-8");

                URL url = new URL(MundoEngine.getRemoteServerUrl());
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(12000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("X-App-Signature", appSig);
                conn.setRequestProperty("X-Stream-Ticket", ticket);
                conn.setRequestProperty("X-Integrity-Nonce", nonce);
                conn.setRequestProperty("X-Dex-Sha256", proof.dexSha256);
                conn.setRequestProperty("X-Hook-Flags", proof.hookFlags);
                conn.setRequestProperty("X-Bg-Detected", bgFlag);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
                StringBuilder sb = new StringBuilder();
                if (is != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                }

                JSONObject json = new JSONObject(sb.toString());
                boolean ok = json.optBoolean("status", false);
                if (!ok) {
                    String msg = json.optString("message", json.optString("reason", "Activation failed"));
                    MundoEngine.setActivationResult(false, msg, "", "", "com.pubg.imobile", "");
                    return;
                }

                JSONObject data = json.optJSONObject("data");
                String pluginUrl = data != null ? data.optString("plugin_url", "") : "";
                String socUrl = data != null ? data.optString("socu64_url", data.optString("soc_url", "")) : "";
                String anogsTarget = data != null ? data.optString("anogs_target_package", "com.pubg.imobile") : "com.pubg.imobile";
                String anogsOffsets = data != null ? data.optString("anogs_ret_offsets", "") : "";
                String msg = json.optString("message", "SDK activated successfully");
                MundoEngine.setActivationResult(true, msg, pluginUrl, socUrl, anogsTarget, anogsOffsets);
            } catch (Throwable t) {
                MundoEngine.setActivationResult(false, t.getMessage() != null ? t.getMessage() : "Activation error", "", "", "com.pubg.imobile", "");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "Mundo-Activate").start();
    }

    private static String fetchIntegrityNonce(Context ctx) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://featurestic-key-panel.vercel.app/api/public/integrity-challenge").openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            if (c.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                return new JSONObject(sb.toString()).optString("nonce", "");
            }
        } catch (Throwable ignored) {}
        finally { if (c != null) c.disconnect(); }
        return "";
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
            for (byte b : digest) {
                sb.append(String.format("%02X", b));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
