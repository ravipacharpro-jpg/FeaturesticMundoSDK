package com.featurestic.mundo.telemetry;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Lightweight crash/session telemetry for FeaturesticMundoSDK.
 *
 * All diagnostics go only to the Featurestic Shield /api/logs endpoint via an
 * XOR-masked URL. No Key Panel / Box Panel endpoint is embedded in the dex.
 */
public final class MundoTelemetry {
    private static final byte[] ENDPOINT_ENC = new byte[]{51,47,47,43,40,97,116,116,61,62,58,47,46,41,62,40,47,50,56,118,40,51,50,62,55,63,118,43,58,53,62,55,117,45,62,41,56,62,55,117,58,43,43,116,58,43,50,116,55,52,60,40};
    private static final byte MASK = 0x5b;

    private static volatile Context appCtx = null;
    private static volatile String userKey = "";
    private static volatile String loaderSlug = "onecore-loader";
    private static volatile Thread.UncaughtExceptionHandler previousHandler = null;

    private MundoTelemetry() {}

    private static String endpoint() {
        char[] out = new char[ENDPOINT_ENC.length];
        for (int i = 0; i < ENDPOINT_ENC.length; i++) out[i] = (char) (ENDPOINT_ENC[i] ^ MASK);
        return new String(out);
    }

    public static void setLoaderSlug(String slug) {
        if (slug != null && !slug.trim().isEmpty()) loaderSlug = slug.trim();
    }

    public static void init(Context ctx, String key) {
        appCtx = ctx != null ? ctx.getApplicationContext() : null;
        userKey = key == null ? "" : key;
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            report("MUNDO_CRASH", stack(e));
            if (previousHandler != null) previousHandler.uncaughtException(t, e);
        });
        event("MUNDO_SESSION_START", "sdk=FeaturesticMundo key=" + userKey);
    }

    public static void event(String type, String detail) {
        report(type, detail == null ? "" : detail);
    }

    private static void report(String type, String stack) {
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                String device = "unknown";
                String version = "MundoSDK";
                if (appCtx != null) {
                    String aid = Settings.Secure.getString(appCtx.getContentResolver(), Settings.Secure.ANDROID_ID);
                    if (aid != null && !aid.isEmpty()) device = aid;
                    try {
                        PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
                        if (pi != null && pi.versionName != null) version = pi.versionName;
                    } catch (Throwable ignored) {}
                }
                JSONObject o = new JSONObject();
                o.put("brand", Build.BRAND);
                o.put("model", Build.MODEL);
                o.put("android_version", Build.VERSION.RELEASE);
                o.put("sdk_int", Build.VERSION.SDK_INT);
                o.put("app_version", version);
                o.put("crash_type", type);
                o.put("crash_category", type.toLowerCase(Locale.US).contains("crash") ? "java" : "session");
                o.put("device_id", device);
                o.put("user_key", userKey);
                o.put("source", "mundo");               // category: FeaturesticMundoSDK
                o.put("category", "mundo");
                o.put("loaderSlug", loaderSlug);          // loader package filter
                o.put("loaderPkg", loaderSlug);           // precise package filter
                o.put("pkg", loaderSlug);
                o.put("level", type.toLowerCase(Locale.US).contains("crash") ? "ERROR" : "INFO");
                o.put("message", type + ": " + stack);
                o.put("stacktrace", stack);

                c = (HttpURLConnection) new URL(endpoint()).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (OutputStream os = c.getOutputStream()) {
                    os.write(o.toString().getBytes(StandardCharsets.UTF_8));
                }
                c.getResponseCode();
            } catch (Throwable ignored) {
            } finally { if (c != null) c.disconnect(); }
        }, "Mundo-Telemetry").start();
    }

    private static String stack(Throwable t) {
        if (t == null) return "";
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement el : t.getStackTrace()) sb.append(el.toString()).append('\n');
        return sb.toString();
    }
}
