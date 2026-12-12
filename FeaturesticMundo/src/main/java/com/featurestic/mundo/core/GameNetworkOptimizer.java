package com.featurestic.mundo.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.telephony.TelephonyManager;

import java.net.InetAddress;
import java.security.Security;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.annotation.Keep;

/**
 * Gaming network + FPS optimizer for FeaturesticMundoSDK.
 * Ported from FeaturesticBox's NetworkLowLatencyOptimizer / ThermalAndFrameGuard.
 *
 * - DNS: 600s positive TTL, 0s negative TTL (weak networks never cache failures)
 * - HTTP keep-alive pooling (32 connections)
 * - Parallel DNS pre-warm for auth/game hosts (lower first-login ping)
 * - Wi-Fi FULL_LOW_LATENCY lock (no DTIM power-save ping spikes)
 * - FPS target defaults to 120 (exposed for the loader to sync with the game)
 */
@Keep
public final class GameNetworkOptimizer {
    private static volatile boolean sEnabled = true;
    private static volatile int sTargetFps = 120;
    private static final AtomicBoolean sInit = new AtomicBoolean(false);
    private static WifiManager.WifiLock sWifiLock;
    private static Context sApp;

    private static final int WIFI_MODE_FULL_LOW_LATENCY = 4;
    private static final String[] PREWARM_HOSTS = {
            "accounts.google.com", "oauth2.googleapis.com", "www.googleapis.com",
            "m.facebook.com", "graph.facebook.com", "api.twitter.com", "x.com",
            "discord.com", "discordapp.com", "accounts.krafton.com", "auth.garena.com"
    };
    private static final ExecutorService DNS_POOL = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "Mundo-DnsTurbo");
        t.setDaemon(true);
        return t;
    });

    private GameNetworkOptimizer() {}

    public static void setEnabled(boolean enabled) {
        sEnabled = enabled;
        if (!enabled) releaseWifiLock();
    }

    public static void setTargetFps(int fps) {
        sTargetFps = (fps >= 110) ? 120 : (fps >= 80 ? 90 : 60);
    }

    public static int getTargetFps() { return sTargetFps; }

    /** NET_WIFI / NET_MOBILE / NET_ETHERNET / NET_UNKNOWN */
    public static String getNetworkType(Context context) {
        if (context == null) return "NET_UNKNOWN";
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "NET_UNKNOWN";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (nc == null) return "NET_UNKNOWN";
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "NET_WIFI";
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "NET_MOBILE";
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "NET_ETHERNET";
                return "NET_UNKNOWN";
            }
            android.net.NetworkInfo info = cm.getActiveNetworkInfo();
            if (info == null || !info.isConnected()) return "NET_UNKNOWN";
            return info.getType() == ConnectivityManager.TYPE_WIFI ? "NET_WIFI" : "NET_MOBILE";
        } catch (Throwable ignored) {
            return "NET_UNKNOWN";
        }
    }

    /** True when the active link is mobile data (4G/5G). */
    public static boolean isOnMobileData(Context context) {
        return "NET_MOBILE".equals(getNetworkType(context));
    }

    /**
     * Mobile-data tuning: shorten DNS TTL so the weak/moving cell link retries
     * fast, and keep sockets warm (NAT rebinding on 4G/5G is the main cause of
     * 200ms+ ping spikes). Wi-Fi tuning is handled by the low-latency lock.
     */
    public static void tuneForActiveNetwork(Context context) {
        if (context == null) return;
        String type = getNetworkType(context);
        try {
            if ("NET_MOBILE".equals(type)) {
                Security.setProperty("networkaddress.cache.ttl", "60");
                Security.setProperty("networkaddress.cache.negative.ttl", "0");
                System.setProperty("http.keepAliveDuration", "180000");
            } else if ("NET_WIFI".equals(type)) {
                Security.setProperty("networkaddress.cache.ttl", "600");
                Security.setProperty("networkaddress.cache.negative.ttl", "0");
                System.setProperty("http.keepAliveDuration", "300000");
                acquireWifiLock();
            }
        } catch (Throwable ignored) {}
    }

    /** Call from attachBaseContext - harmless if called twice. */
    public static void init(Context context) {
        if (context == null) return;
        sApp = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!sEnabled || !sInit.compareAndSet(false, true)) return;
        try {
            Security.setProperty("networkaddress.cache.ttl", "600");
            Security.setProperty("networkaddress.cache.negative.ttl", "0");
        } catch (Throwable ignored) {}
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "32");
            System.setProperty("http.keepAliveDuration", "300000");
        } catch (Throwable ignored) {}
        for (final String host : PREWARM_HOSTS) {
            DNS_POOL.execute(() -> { try { InetAddress.getAllByName(host); } catch (Throwable ignored) {} });
        }
        // Apply the right tuning for the current link (WiFi vs mobile data).
        tuneForActiveNetwork(sApp);
    }

    /** Hold a low-latency Wi-Fi lock while gaming (releases on call again). */
    public static synchronized void acquireWifiLock() {
        if (!sEnabled || sApp == null || sWifiLock != null) return;
        try {
            WifiManager wm = (WifiManager) sApp.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WIFI_MODE_FULL_LOW_LATENCY : 3; // FULL_HIGH_PERF pre-Q
            sWifiLock = wm.createWifiLock(mode, "MundoLowLatency");
            sWifiLock.acquire();
        } catch (Throwable ignored) {}
    }

    public static synchronized void releaseWifiLock() {
        if (sWifiLock != null) {
            try { if (sWifiLock.isHeld()) sWifiLock.release(); } catch (Throwable ignored) {}
            sWifiLock = null;
        }
    }
}
