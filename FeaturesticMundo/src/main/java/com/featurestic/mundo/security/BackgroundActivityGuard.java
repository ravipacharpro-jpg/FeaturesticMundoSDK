package com.featurestic.mundo.security;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/** Background-activity trace guard for FeaturesticMundoSDK. */
public final class BackgroundActivityGuard {
    private static final String[] SUSPICIOUS = {
            "frida", "fridaserver", "gumfrida", "xposed", "lsposed", "substrate",
            "magisk", "termux", "com.termux", "gdb", "ltrace", "strace",
            "charles", "burp", "mitmproxy", "fiddler", "proxy", "httpcanary",
            "reqable", "packet", "sniffer", "hook", "inject", "crack"
    };

    private BackgroundActivityGuard() {}

    public static final class Verdict {
        public final boolean ok;
        public final String reason;
        public Verdict(boolean ok, String reason) { this.ok = ok; this.reason = reason; }
    }

    public static Verdict check(Context ctx) {
        try {
            File proc = new File("/proc");
            File[] pids = proc.listFiles(f -> f.getName().matches("\\d+"));
            if (pids != null) {
                for (File pid : pids) {
                    try (BufferedReader br = new BufferedReader(new FileReader(new File(pid, "cmdline")))) {
                        String cmd = br.readLine();
                        if (cmd == null) continue;
                        String low = cmd.toLowerCase();
                        for (String s : SUSPICIOUS) {
                            if (low.contains(s)) return new Verdict(false, "SUSPICIOUS_PROCESS:" + low.substring(0, Math.min(60, low.length())));
                        }
                    } catch (Throwable ignored) {}
                }
            }
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.getRunningAppProcesses() != null) {
                for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
                    String low = String.valueOf(info.processName).toLowerCase();
                    for (String s : SUSPICIOUS) {
                        if (low.contains(s)) return new Verdict(false, "SUSPICIOUS_APP:" + low);
                    }
                }
            }
            // Only detect suspicious background tools. No battery-permission requirement:
            // if no suspicious tool is running, the loader runs normally.
            return new Verdict(true, "OK");
        } catch (Throwable t) {
            return new Verdict(false, "CHECK_ERROR:" + t.getMessage());
        }
    }

    /** Try to force-stop the tool via hidden API; fall back to killBackgroundProcesses. */
    public static java.util.List<String> remediate(Context ctx, Verdict v) {
        java.util.List<String> failed = new java.util.ArrayList<>();
        if (v.ok) return failed;
        String pkg = v.reason.replaceFirst(".*SUSPICIOUS_APP:", "").replaceFirst(".*SUSPICIOUS_PROCESS:", "");
        if (!pkg.contains(".") || pkg.length() > 120) pkg = "com.termux";
        try {
            Class<?> amc = Class.forName("android.app.ActivityManager");
            Object am = ctx.getSystemService(Context.ACTIVITY_SERVICE);
            java.lang.reflect.Method m = amc.getDeclaredMethod("forceStopPackage", String.class);
            m.setAccessible(true);
            m.invoke(am, pkg);
        } catch (Throwable t) {
            try {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                am.killBackgroundProcesses(pkg);
            } catch (Throwable t2) { failed.add(pkg); }
        }
        return failed;
    }

    /** Heads-up notification: close the tool and relaunch the loader. */
    public static void notifyUserToClose(Context ctx, String pkg) {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(new android.app.NotificationChannel(
                        "bg_guard", "Loader Security", android.app.NotificationManager.IMPORTANCE_HIGH));
            }
            android.app.Notification.Builder b = new android.app.Notification.Builder(ctx, "bg_guard")
                    .setContentTitle("Background tool detected")
                    .setContentText("Close " + pkg + " and reopen the loader to continue.")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setAutoCancel(true);
            nm.notify(9101, b.build());
        } catch (Throwable ignored) {}
    }

    @SuppressLint("BatteryLife")
    public static boolean requestBackgroundPermission(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(activity.getPackageName())) return false;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(i);
            return true;
        } catch (Throwable t) { return false; }
    }
}
