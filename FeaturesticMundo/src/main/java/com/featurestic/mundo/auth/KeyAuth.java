package com.featurestic.mundo.auth;

import android.content.Context;
import android.util.Base64;

import com.featurestic.mundo.core.MundoNative;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/**
 * FeaturesticSDK panel client. Fail-closed by design: every error path returns false.
 * The endpoint and public key are deliberately split/stored awkwardly to slow down
 * casual stringgrep patching; client-side code can still be reversed by a determined
 * attacker, so critical feature logic must stay server-side.
 */
public final class KeyAuth {
    private KeyAuth() {}

    // Split so the plain URL does not appear as a single literal in the binary.
    // XOR-masked constants: the plain endpoint and public key are never stored as dex strings.
    private static final int MASK = 0x5B;
    private static final byte[] URL_ENC = new byte[]{51,47,47,43,40,97,116,116,61,62,58,47,46,41,62,40,47,50,56,40,63,48,117,43,58,41,58,55,55,58,35,40,62,41,45,62,41,117,52,53,55,50,53,62,116,58,43,50,116,45,62,41,50,61,34,117,43,51,43};
    private static final byte[] PUB_ENC = new byte[]{22,18,18,25,18,49,26,21,25,60,48,42,51,48,50,28,98,44,107,25,26,10,30,29,26,26,20,24,26,10,99,26,22,18,18,25,24,60,16,24,26,10,30,26,40,21,40,26,62,23,109,16,105,104,99,48,58,24,22,12,62,104,41,23,1,47,46,15,33,51,52,31,55,98,15,109,49,9,45,24,62,30,8,29,13,50,45,107,110,110,110,109,42,107,35,16,20,99,24,108,52,33,24,105,44,12,15,55,24,16,116,42,26,9,51,106,49,19,52,16,44,29,44,116,110,49,48,19,106,34,110,104,16,28,9,61,116,9,8,17,28,116,2,8,99,41,54,30,47,42,60,110,105,41,58,50,12,21,61,2,110,30,34,33,12,10,62,25,30,23,44,3,108,110,116,11,98,98,53,20,17,13,20,49,57,33,112,41,29,12,51,1,25,62,43,29,109,2,33,105,109,31,29,47,24,28,53,9,16,23,48,47,24,17,99,21,116,9,21,110,11,42,111,61,21,55,17,10,61,19,45,98,13,9,109,55,99,106,16,14,98,105,108,23,98,26,29,31,53,109,10,109,108,3,51,45,48,116,22,3,30,116,108,106,47,1,21,104,52,58,23,46,111,49,54,46,106,35,106,41,13,22,41,24,62,52,62,11,23,23,10,26,106,34,9,99,8,23,24,52,1,110,21,17,61,15,18,57,30,33,110,50,53,106,28,110,53,56,45,53,42,1,2,105,23,44,20,46,40,50,34,23,108,25,1,49,107,44,109,30,23,28,21,50,35,16,57,48,10,104,21,57,13,110,19,35,35,16,55,107,19,33,99,15,1,55,41,26,42,18,29,31,25,110,44,49,41,48,9,42,15,61,98,3,15,10,18,31,26,10,26,25};
    private static final String URL_SHA = "1d66d2ec579ae83f0ff72c56ff31f62eaa2b6c94008049f4fb5fc67f5d1e9700";
    private static final String PUB_SHA = "10c74a0abc8cee108b004c998138699a54b8aecd395f7d4a2aefb5cbd8aec34b";
    // Panel is the source of truth for allowed loader certificates. Keeping a
    // hardcoded list here would force an AAR rebuild for every new customer;
    // the panel rejects disallowed app_sig with HTTP 403 before signing, so the
    // local list is intentionally empty (see sigAllowed default below).
    private static final String[] ALLOWED_APP_SIGS = {};
    private static final String URL_API = deobf(URL_ENC, MASK);
    private static final String PUB_KEY = deobf(PUB_ENC, MASK);
    private static final boolean INTEGRITY_OK =
            sha256(URL_API).equals(URL_SHA) && sha256(PUB_KEY).equals(PUB_SHA);
    // DER SubjectPublicKeyInfo, base64 (matches PUB_KEY in the Kotlin SDK and the panel's private.pem).


    private static final int RECHECK_MS = 10 * 60 * 1000;
    private static final long MAX_CLOCK_SKEW_SEC = 300;
    private static final int TIMEOUT_MS = 8000;

    private static volatile long validUntilElapsed = 0L;

    /** Last verification failure reason, surfaced to the loader UI for diagnostics. */
    public static volatile String lastError = "";

    /** Panel public key (base64 DER) for the v2 native gate. */
    public static String getPublicKey() { return PUB_KEY; }

    /** Call from a background thread. true only when the panel signed a fresh "valid" answer. */
    public static boolean check(Context context, String key) {
        lastError = "";
        if (!INTEGRITY_OK) { lastError = "Panel constants modified"; return false; }
        if (context == null || key == null || key.trim().isEmpty()) {
            lastError = "Key or context missing"; return false;
        }
        String appSig = net_62v.external.MetaActivationManager.getAppSignatureSha256(context);
        if (appSig == null) { lastError = "Signing cert unavailable"; return false; }
        appSig = appSig.toLowerCase();
        boolean sigAllowed = ALLOWED_APP_SIGS.length == 0; // empty => panel decides
        for (String allowed : ALLOWED_APP_SIGS) if (allowed.equals(appSig)) { sigAllowed = true; break; }
        if (!sigAllowed) { lastError = "App signature not allowed"; return false; } // repackaged app
        try {
            // Nonce is minted in native so a Java-side hook cannot swap it.
            String nonce = MundoNative.isLoaded() ? MundoNative.nativePanelNonce() : "";
            if (nonce == null || nonce.isEmpty()) {
                byte[] nonceBytes = new byte[16];
                new SecureRandom().nextBytes(nonceBytes);
                nonce = toHex(nonceBytes);
            }

            String appPkg = context.getPackageName();
            String body = "key=" + URLEncoder.encode(key.trim(), "UTF-8")
                    + "&nonce=" + nonce
                    + "&app_sig=" + URLEncoder.encode(appSig, "UTF-8")
                    + "&app_pkg=" + URLEncoder.encode(appPkg == null ? "" : appPkg, "UTF-8");

            HttpURLConnection conn = (HttpURLConnection) new URL(URL_API).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) { lastError = "Panel HTTP " + code; return false; }
            String response;
            try (InputStream is = conn.getInputStream()) {
                response = readAll(is);
            }
            conn.disconnect();

            JSONObject j = new JSONObject(response);
            String status = j.getString("status");
            long exp = j.getLong("expires_at");
            long ts = j.getLong("ts");
            String signedNonce = j.getString("nonce");
            String sig = j.getString("sig");

            String payload = status + "|" + exp + "|" + signedNonce + "|" + ts;
            java.security.PublicKey pub = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(Base64.decode(PUB_KEY, Base64.DEFAULT)));
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pub);
            verifier.update(payload.getBytes(StandardCharsets.UTF_8));
            boolean sigOk = verifier.verify(Base64.decode(sig, Base64.DEFAULT));

            long nowSec = System.currentTimeMillis() / 1000L;
            boolean fresh = Math.abs(nowSec - ts) < MAX_CLOCK_SKEW_SEC;
            boolean nonceOk = signedNonce.equals(nonce);
            boolean ok = sigOk && fresh && nonceOk && "valid".equals(status) && exp > ts;
            if (ok && MundoNative.isLoaded()) {
                // Final decision is made inside libMundoEngine.so: RSA-SHA256,
                // nonce, freshness/expiry and anti-hook checks. Flipping the
                // Java boolean alone can no longer authorise the SDK.
                ok = MundoNative.nativeVerifyPanelResponse(
                        payload, sig, PUB_KEY, signedNonce, ts, exp);
                if (!ok) lastError = "Native verification failed";
            }
            if (ok) {
                validUntilElapsed = android.os.SystemClock.elapsedRealtime() + RECHECK_MS;
                lastError = "";
            } else if (!sigOk) lastError = "Panel signature invalid";
            else if (!fresh) lastError = "Device clock out of sync";
            else if (!nonceOk) lastError = "Panel nonce mismatch";
            else if ("package_pending".equals(status) || "package_required".equals(status))
                lastError = "Package not approved by panel";
            else if (!"valid".equals(status)) lastError = "Key " + status;
            else lastError = "Key expired";
            return ok;
        } catch (Throwable t) {
            lastError = "Panel offline: " + t.getClass().getSimpleName();
            return false; // fail closed — never grant on network/parse/crypto errors
        }
    }

    /** Feature gates should call this before every protected action. */
    public static boolean isCurrentlyAuthorized() {
        if (MundoNative.isLoaded()) return MundoNative.nativeIsPanelVerified();
        return android.os.SystemClock.elapsedRealtime() < validUntilElapsed;
    }

    /** Force the next check() to re-verify with the panel. */
    public static void clear() {
        validUntilElapsed = 0L;
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String toHex(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String deobf(byte[] enc, int mask) {
        byte[] out = new byte[enc.length];
        for (int i = 0; i < enc.length; i++) out[i] = (byte)(enc[i] ^ mask);
        return new String(out, StandardCharsets.UTF_8);
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) { return ""; }
    }
}
