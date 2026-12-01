package com.featurestic.mundo.telemetry;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Lightweight crash / session telemetry for FeaturesticMundoSDK.
 * Mirrors the FeaturesticBox telemetry feed into the Box Panel
 * (/api/telemetry/crash) so all loader SDKs report to one place.
 */
public final class MundoTelemetry {
    private static final String ENDPOINT = "https://featurestic-box-panel.vercel.app/api/telemetry/crash";
    private static volatile Context appCtx = null;
    private static volatile String userKey = "";

    private static volatile Thread.UncaughtExceptionHandler previousHandler = null;

    private MundoTelemetry() {}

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
                if (appCtx != null) {
                    String aid = Settings.Secure.getString(appCtx.getContentResolver(), Settings.Secure.ANDROID_ID);
                    if (aid != null && !aid.isEmpty()) device = aid;
                }
                JSONObject o = new JSONObject();
                o.put("brand", Build.BRAND);
                o.put("model", Build.MODEL);
                o.put("android_version", Build.VERSION.RELEASE);
                o.put("sdk_int", Build.VERSION.SDK_INT);
                o.put("app_version", "MundoSDK");
                o.put("crash_type", type);
                o.put("crash_category", type.toLowerCase(Locale.US).contains("crash") ? "java" : "session");
                o.put("device_id", device);
                o.put("user_key", userKey);
                o.put("stacktrace", stack);

                c = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(o.toString().getBytes(StandardCharsets.UTF_8));
                c.getResponseCode();
            } catch (Throwable ignored) {
            } finally { if (c != null) c.disconnect(); }
        }, "Mundo-Telemetry").start();
    }

    private static String stack(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement el : t.getStackTrace()) sb.append(el.toString()).append('\n');
        return sb.toString();
    }
}
