package com.featurestic.mundo.core;

import android.content.Context;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import com.featurestic.mundo.auth.KeyAuth;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.KeyStore;
import java.security.spec.X509EncodedKeySpec;
import java.security.cert.Certificate;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/**
 * v2 panel activation. The panel returns an AES key wrapped to a device-bound
 * Keystore keypair (private key non-exportable). Only after unwrapping and
 * decrypting the critical config blob can the native engine be unlocked.
 * Removing the panel check therefore leaves the SDK unusable.
 */
public final class SdkV2Auth {
    private SdkV2Auth() {}

    private static final String TAG = "MundoV2";
    private static final String ENDPOINT = "https://featuresticsdk.parallaxserver.online/api/activate.php";
    private static final String KS = "AndroidKeyStore";
    private static final String ALIAS = "mundo_device_key";
    private static final String CONFIG_B64 =
        "iF2KAnSsVGLCOFw+QdHsuqL5FPahd+/Y9lLCA44Bwz8bENkrC+HMaKSAX8FAXBLb3Rl/rwMxGC533WMo5cifpaQ7miOSMjO4KXj38kW4ga3ZzTzLdn5nfjNeMQzeAZtDNO/dYJDg0eJ2RPGO6Qw+VklLDuMOW+9y";

    public static boolean activate(Context ctx, String key, String appSig, String appPkg) {
        try {
            if (ctx == null || key == null || key.trim().isEmpty()) return false;
            KeyPair kp = ensureDeviceKey();
            String deviceId = deviceId(ctx);
            String nonce = MundoNative.nativePanelNonce();
            if (nonce == null || nonce.isEmpty()) return false;

            String body = "key=" + URLEncoder.encode(key.trim(), "UTF-8")
                    + "&nonce=" + nonce
                    + "&app_sig=" + URLEncoder.encode(appSig == null ? "" : appSig, "UTF-8")
                    + "&app_pkg=" + URLEncoder.encode(appPkg == null ? "" : appPkg, "UTF-8")
                    + "&device_id=" + URLEncoder.encode(deviceId, "UTF-8")
                    + "&device_pub=" + URLEncoder.encode(
                        Base64.encodeToString(kp.getPublic().getEncoded(), Base64.NO_WRAP), "UTF-8")
                    + "&sdk_version=2.0.0";

            HttpURLConnection conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) { conn.disconnect(); return false; }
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
            String wrapped = j.optString("wrapped_key", "");
            if (!"valid".equals(status) || wrapped.isEmpty()) return false;

            String payload = status + "|" + exp + "|" + signedNonce + "|" + ts;
            boolean sigOk = MundoNative.nativeVerifyPanelResponse(
                    payload, sig, KeyAuth.getPublicKey(), signedNonce, ts, exp);
            if (!sigOk) {
                Log.w(TAG, "panel signature invalid (native)");
                return false;
            }

            byte[] aes = unwrap(kp.getPrivate(), Base64.decode(wrapped, Base64.DEFAULT));
            byte[] plain = decryptConfig(aes, Base64.decode(CONFIG_B64, Base64.DEFAULT));
            boolean ok = MundoNative.nativeSetSdkConfig(plain);
            Log.i(TAG, "v2 activation result=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "v2 activation failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static KeyPair ensureDeviceKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KS);
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            Certificate cert = ks.getCertificate(ALIAS);
            if (cert != null && cert.getPublicKey() != null) {
                return new KeyPair(cert.getPublicKey(), (PrivateKey) ks.getKey(ALIAS, null));
            }
        }
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setDigests(KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256)
                .setKeySize(2048)
                .build();
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KS);
        kpg.initialize(spec);
        return kpg.generateKeyPair();
    }

    private static byte[] unwrap(PrivateKey priv, byte[] wrapped) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
        c.init(Cipher.DECRYPT_MODE, priv);
        return c.doFinal(wrapped);
    }

    private static byte[] decryptConfig(byte[] aes, byte[] blob) throws Exception {
        if (blob.length < 29) throw new IllegalArgumentException("short blob");
        byte[] iv = new byte[12];
        byte[] ctAndTag = new byte[blob.length - 12];
        System.arraycopy(blob, 0, iv, 0, 12);
        System.arraycopy(blob, 12, ctAndTag, 0, ctAndTag.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        javax.crypto.spec.SecretKeySpec key = new javax.crypto.spec.SecretKeySpec(aes, "AES");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return c.doFinal(ctAndTag);
    }

    private static String deviceId(Context ctx) throws Exception {
        String id = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
        if (id == null) id = "unknown";
        byte[] d = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
