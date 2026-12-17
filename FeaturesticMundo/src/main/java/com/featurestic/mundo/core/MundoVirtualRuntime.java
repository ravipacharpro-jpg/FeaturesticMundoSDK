package com.featurestic.mundo.core;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.util.Log;

import net_62v.external.IMundoProcessCallback;
import net_62v.external.MetaCore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

import dalvik.system.PathClassLoader;

/**
 * Pure scratch ActivityThread + LoadedApk + Instrumentation virtual process runtime.
 */
public final class MundoVirtualRuntime {
    private static volatile boolean sBootstrapped = false;
    private static volatile Application sVirtualApp;
    private static volatile ClassLoader sVirtualLoader;
    private static volatile Context sHostContext;

    private MundoVirtualRuntime() {}

    public static Application getVirtualApplication() {
        return sVirtualApp;
    }

    public static ClassLoader getVirtualClassLoader() {
        return sVirtualLoader;
    }

    public static Context getHostContext() {
        return sHostContext;
    }

    public static synchronized boolean bootstrapInStubProcess(
            Context stubContext,
            String targetPkg,
            String sourceDir,
            String nativeLibDir,
            int userId,
            Intent realIntent,
            String pluginUrl) {
        if (stubContext == null || targetPkg == null || targetPkg.isEmpty()) return false;
        sHostContext = stubContext.getApplicationContext() != null
                ? stubContext.getApplicationContext() : stubContext;

        MundoHiddenApi.exemptAll();
        MundoBinderProxy.install(stubContext, targetPkg);
        installHCallback();
        MundoBinderProxy.install(stubContext, targetPkg);

        File sandboxData = MundoEngine.obtainAppDataDir(targetPkg, userId);
        if (!sandboxData.exists()) sandboxData.mkdirs();
        for (String sub : new String[]{"databases", "files", "cache", "shared_prefs", "no_backup", "code_cache"}) {
            File subDir = new File(sandboxData, sub);
            if (!subDir.exists()) subDir.mkdirs();
        }
        File hostObb = new File(Environment.getExternalStorageDirectory(), "Android/obb/" + targetPkg);
        try {
            stubContext.getExternalFilesDir(null);
            stubContext.getExternalCacheDir();
            stubContext.getObbDir();
        } catch (Throwable ignored) {}

        if (MundoNative.isLoaded()) {
            MundoNative.nativeInit(stubContext.getPackageName(), targetPkg, sandboxData.getAbsolutePath(), hostObb.getAbsolutePath());
            MundoNative.nativeInstallVfsHooks();
        }
        MundoHiddenApi.exemptAll();
        MundoBinderProxy.install(stubContext, targetPkg);

        if (!sBootstrapped) {
            sBootstrapped = true;
            // Start plugin memfd + auto anogs crash-fixer ONLY inside :mundo_pN before app init
            startVirtualProcessPayloadWatcher(targetPkg, pluginUrl);

            try {
                PackageManager pm = stubContext.getPackageManager();
                PackageInfo pi = pm.getPackageInfo(targetPkg,
                        PackageManager.GET_META_DATA
                                | PackageManager.GET_SHARED_LIBRARY_FILES
                                | PackageManager.GET_ACTIVITIES);
                MundoBinderProxy.setVirtualPackageInfo(pi);
                ApplicationInfo ai = pi.applicationInfo;
                if (ai != null) {
                    String apkPath = (sourceDir != null && !sourceDir.isEmpty()) ? sourceDir : ai.publicSourceDir;
                    String libPath = (nativeLibDir != null && !nativeLibDir.isEmpty()) ? nativeLibDir : ai.nativeLibraryDir;
                    StringBuilder dexPath = new StringBuilder(apkPath != null ? apkPath : "");
                    if (ai.sharedLibraryFiles != null) {
                        for (String lib : ai.sharedLibraryFiles) {
                            if (lib != null && !lib.isEmpty()) {
                                dexPath.append(File.pathSeparator).append(lib);
                            }
                        }
                    }
                    File legacyHttp = new File("/system/framework/org.apache.http.legacy.jar");
                    if (legacyHttp.exists() && dexPath.indexOf("org.apache.http.legacy.jar") < 0) {
                        dexPath.append(File.pathSeparator).append(legacyHttp.getAbsolutePath());
                    }

                    sVirtualLoader = new PathClassLoader(dexPath.toString(), libPath, stubContext.getClassLoader().getParent());
                    bindLoadedApkAndApplication(stubContext, ai, sVirtualLoader, sandboxData, apkPath);
                }
            } catch (Throwable t) {
                Log.e("MundoRuntime", "bootstrapInStubProcess classloader/bind failed", t);
            }
        }

        // Notify IMundoProcessCallback inside the virtual process
        IMundoProcessCallback cb = MetaCore.getProcessLifecycleCallback();
        if (cb != null) {
            try {
                cb.onCreate(targetPkg, targetPkg);
            } catch (Throwable ignored) {}
        }
        for (Object o : MundoEngine.getCallbacks()) {
            if (o instanceof IMundoProcessCallback && o != cb) {
                try {
                    ((IMundoProcessCallback) o).onCreate(targetPkg, targetPkg);
                } catch (Throwable ignored) {}
            }
        }

        // First stub bootstraps the process, then hands off to a FINAL stub
        // that actually hosts the game window. The final stub carries every
        // extra and must stay alive, otherwise the game surface (and the
        // plugin's ImGui overlay) is destroyed right after being shown.
        boolean isFinal = stubContext instanceof android.app.Activity
                && ((android.app.Activity) stubContext).getIntent() != null
                && ((android.app.Activity) stubContext).getIntent().getBooleanExtra("mundo_final_stub", false);
        if (!isFinal) {
            launchFinalStub(stubContext, targetPkg, sourceDir, nativeLibDir, userId, realIntent, pluginUrl);
        }
        return isFinal;
    }

    private static void launchFinalStub(Context ctx, String targetPkg, String sourceDir,
                                        String nativeLibDir, int userId, Intent realIntent, String pluginUrl) {
        try {
            Intent launch = realIntent;
            if (launch == null) launch = ctx.getPackageManager().getLaunchIntentForPackage(targetPkg);
            if (launch == null) return;
            Intent wrapped = new Intent();
            wrapped.setClassName(ctx.getPackageName(),
                    "com.featurestic.mundo.manifest.MundoStubActivity$P" + (Math.abs(targetPkg.hashCode()) % 8));
            wrapped.putExtra(MundoBinderProxy.EXTRA_TARGET_PKG, targetPkg);
            wrapped.putExtra("mundo_source_dir", sourceDir);
            wrapped.putExtra("mundo_native_lib_dir", nativeLibDir);
            wrapped.putExtra("mundo_user_id", userId);
            wrapped.putExtra("mundo_plugin_url", pluginUrl);
            wrapped.putExtra(MundoBinderProxy.EXTRA_REAL_INTENT, launch);
            wrapped.putExtra("mundo_final_stub", true);
            wrapped.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
            ctx.startActivity(wrapped);
        } catch (Throwable t) {
            Log.e("MundoRuntime", "launchFinalStub failed", t);
        }
    }

    private static volatile boolean sHCallbackInstalled = false;

    private static void installHCallback() {
        if (sHCallbackInstalled) return;
        sHCallbackInstalled = true;
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAt = atClass.getDeclaredMethod("currentActivityThread");
            currentAt.setAccessible(true);
            Object activityThread = currentAt.invoke(null);
            if (activityThread == null) return;

            Field mhField = atClass.getDeclaredField("mH");
            mhField.setAccessible(true);
            android.os.Handler mh = (android.os.Handler) mhField.get(activityThread);
            if (mh == null) return;

            Field cbField = android.os.Handler.class.getDeclaredField("mCallback");
            cbField.setAccessible(true);
            final android.os.Handler.Callback origCb = (android.os.Handler.Callback) cbField.get(mh);

            cbField.set(mh, (android.os.Handler.Callback) msg -> {
                if (msg != null) {
                    if (msg.what == 159 && msg.obj != null) {
                        com.featurestic.mundo.auth.GoogleSignInTokenHelper.inspectClientTransaction(msg.obj);
                    } else if (msg.what == 108 && msg.obj != null) {
                        inspectLegacySendResult(msg.obj);
                    }
                }
                return origCb != null && origCb.handleMessage(msg);
            });
            Log.i("MundoRuntime", "Installed ActivityThread.mH GoogleSignIn result callback");
        } catch (Throwable t) {
            Log.w("MundoRuntime", "installHCallback failed", t);
        }
    }

    private static void inspectLegacySendResult(Object resultData) {
        try {
            Field resultsField = resultData.getClass().getDeclaredField("results");
            resultsField.setAccessible(true);
            Object listObj = resultsField.get(resultData);
            if (listObj instanceof java.util.List) {
                for (Object ri : (java.util.List<?>) listObj) {
                    if (ri == null) continue;
                    Field dataField = ri.getClass().getDeclaredField("mData");
                    dataField.setAccessible(true);
                    Intent data = (Intent) dataField.get(ri);
                    if (data != null && data.hasExtra(
                            com.featurestic.mundo.auth.GoogleSignInTokenHelper.EXTRA_WEB_ID_TOKEN)) {
                        com.featurestic.mundo.auth.GoogleSignInTokenHelper.enrichSignInResultIntent(data, true);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static volatile boolean sGameActivityResumed = false;

    public static void onVirtualActivityResumed(String activityClassName) {
        if (activityClassName == null || activityClassName.isEmpty()) return;
        String lower = activityClassName.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("splash") || lower.contains("proxy") || lower.contains("launcher")
                || lower.contains("signin") || lower.contains("oauth")) {
            return;
        }
        if (lower.contains("gameactivity") || lower.contains("ue4") || lower.contains("unityplayer")) {
            if (!sGameActivityResumed) {
                sGameActivityResumed = true;
                Log.i("MundoRuntime", "GameActivity resumed: " + activityClassName);
            }
        }
    }

    private static void startVirtualProcessPayloadWatcher(final String targetPkg, final String pluginUrl) {
        new Thread(() -> {
            // Retry the self-contained crash-fixer for ANY target package.
            // The native side only patches modules it actually finds (e.g.
            // libanogs.so), so no game/package is hardcoded here.
            if (MundoNative.isLoaded()) {
                int patched = MundoNative.nativeApplyAutoAnogsFix();
                Log.i("MundoRuntime", "Auto-discovered " + patched + " native crash traps for " + targetPkg);
            }
            // Match BoxSDK's proven timing: wait up to ~45s until BOTH GameActivity has
            // resumed (ignoring SplashActivity/SignIn/OAuth) AND core engine + anti-cheat
            // libs are mapped in /proc/self/maps, then settle 2s so EGL/SurfaceView are up.
            boolean engineReady = false;
            for (int i = 0; i < 160; i++) {
                boolean libsMapped = isLibraryMappedInProcMaps("libUE4.so", "libanogs.so")
                        || isLibraryMappedInProcMaps("libil2cpp.so")
                        || isLibraryMappedInProcMaps("libunity.so");
                if (libsMapped && sGameActivityResumed) {
                    engineReady = true;
                    break;
                }
                try { Thread.sleep(i < 20 ? 150L : 300L); } catch (InterruptedException ignored) {}
            }
            if (engineReady) {
                try { Thread.sleep(3500L); } catch (InterruptedException ignored) {}
            }
            int mapped = MundoNative.isLoaded() ? MundoNative.nativeMappedGameLibCount() : 0;
            if (MundoNative.isLoaded()) {
                int patchedAfterMap = MundoNative.nativeApplyAutoAnogsFix();
                Log.i("MundoRuntime", "Post-map anogs crash traps patched=" + patchedAfterMap
                        + " engineReady=" + engineReady);
            }
            // Never skip the plugin if a non-UE4/Unity game doesn't use those libs —
            // load it after the grace period regardless.
            Log.i("MundoRuntime", "Game libs mapped=" + mapped + " engineReady=" + engineReady + ", loading plugin");

            if (pluginUrl != null && !pluginUrl.isEmpty()) {
                boolean ok = loadRemoteSoInMemory(pluginUrl, "libMundoPlugin.so");
                com.featurestic.mundo.telemetry.MundoTelemetry.event(
                        ok ? "MUNDO_SO_MEMFD_OK" : "MUNDO_SO_MEMFD_FAIL",
                        "url=" + pluginUrl);
                Log.i("MundoRuntime", "loadRemoteSoInMemory result=" + ok + " url=" + pluginUrl);
            }
        }, "Mundo-VirtualPayload").start();
    }

    private static boolean isLibraryMappedInProcMaps(String... substrings) {
        if (substrings == null || substrings.length == 0) return false;
        boolean[] found = new boolean[substrings.length];
        int remaining = substrings.length;
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                for (int i = 0; i < substrings.length; i++) {
                    if (!found[i] && line.contains(substrings[i])) {
                        found[i] = true;
                        remaining--;
                        if (remaining == 0) return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String extractQueryParam(String urlStr, String key) {
        try {
            android.net.Uri uri = android.net.Uri.parse(urlStr);
            String v = uri.getQueryParameter(key);
            return v != null ? v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean loadRemoteSoInMemory(String urlStr, String soname) {
        HttpURLConnection conn = null;
        byte[] data = null;
        try {
            String ticket = extractQueryParam(urlStr, "ticket");
            String serial = extractQueryParam(urlStr, "serial");
            String appSig = net_62v.external.MetaActivationManager.getAppSignatureSha256(sHostContext);
            if (appSig == null || appSig.isEmpty()) {
                // Compatibility: keep the fallback so existing loaders aren't broken.
                // SECURITY NOTE: this hardcoded hash is a fail-open path. New loaders should
                // ensure the signature is always resolvable before shipping.
                Log.w("MundoRuntime", "App signature unavailable - using fallback hash. " +
                        "Verify getAppSignatureSha256() works on target devices.");
                appSig = "F3A79DECCFA75D9FB303C9FC34A7FDE628B99057644DD9415702436DCD042F41";
            }

            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "FeaturesticBox/1.0");
            conn.setRequestProperty("X-App-Signature", appSig);
            if (!ticket.isEmpty()) {
                conn.setRequestProperty("X-Stream-Ticket", ticket);
            }
            if (conn.getResponseCode() != 200) return false;

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            try (InputStream is = conn.getInputStream()) {
                int r;
                while ((r = is.read(buf)) != -1) {
                    baos.write(buf, 0, r);
                }
            }
            data = baos.toByteArray();
            if (data == null || data.length < 64) return false;

            // Decrypt RDXV2ENC wire-encrypted payload in RAM (zero disk leak)
            if (data.length > 8
                    && data[0] == 'R' && data[1] == 'D' && data[2] == 'X' && data[3] == 'V'
                    && data[4] == '2' && data[5] == 'E' && data[6] == 'N' && data[7] == 'C') {
                java.security.MessageDigest mdKey = java.security.MessageDigest.getInstance("SHA-256");
                byte[] encKey = mdKey.digest(("RDX_STREAM_ENC_V2:" + ticket + ":" + serial)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                byte[] decrypted = new byte[data.length - 8];
                for (int i = 0; i < decrypted.length; i++) {
                    decrypted[i] = (byte) (data[8 + i] ^ encKey[i & 31]);
                }
                java.util.Arrays.fill(data, (byte) 0);
                java.util.Arrays.fill(encKey, (byte) 0);
                data = decrypted;
            }

            // Honour the real .so name supplied by the loader (URL ?name=...).
            String realName = extractQueryParam(urlStr, "name");
            if (realName == null || realName.isEmpty()) realName = soname;
            return MundoNative.isLoaded() && MundoNative.nativeLoadMemfdSo(data, realName);
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (data != null) java.util.Arrays.fill(data, (byte) 0);
            if (conn != null) conn.disconnect();
        }
    }

    @SuppressWarnings("unchecked")
    private static void bindLoadedApkAndApplication(
            Context hostCtx, ApplicationInfo ai, ClassLoader virtualLoader, File sandboxData, String apkPath) {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAt = atClass.getDeclaredMethod("currentActivityThread");
            currentAt.setAccessible(true);
            Object activityThread = currentAt.invoke(null);
            if (activityThread == null) return;

            ai.dataDir = sandboxData.getAbsolutePath();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ai.deviceProtectedDataDir = sandboxData.getAbsolutePath();
                try {
                    Field credField = ApplicationInfo.class.getDeclaredField("credentialProtectedDataDir");
                    credField.setAccessible(true);
                    credField.set(ai, sandboxData.getAbsolutePath());
                } catch (Throwable ignored) {}
            }

            Class<?> compatClass = Class.forName("android.content.res.CompatibilityInfo");
            Field defaultCompatField = compatClass.getDeclaredField("DEFAULT_COMPATIBILITY_INFO");
            defaultCompatField.setAccessible(true);
            Object defaultCompat = defaultCompatField.get(null);

            Method getPkgNoCheck = atClass.getDeclaredMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatClass);
            getPkgNoCheck.setAccessible(true);
            Object loadedApk = getPkgNoCheck.invoke(activityThread, ai, defaultCompat);
            if (loadedApk != null) {
                for (String df : new String[]{"mDataDirFile", "mDeviceProtectedDataDirFile", "mCredentialProtectedDataDirFile"}) {
                    try {
                        Field f = loadedApk.getClass().getDeclaredField(df);
                        f.setAccessible(true);
                        f.set(loadedApk, sandboxData);
                    } catch (Throwable ignored) {}
                }
                try {
                    Field mDataDirField = loadedApk.getClass().getDeclaredField("mDataDir");
                    mDataDirField.setAccessible(true);
                    mDataDirField.set(loadedApk, sandboxData.getAbsolutePath());
                } catch (Throwable ignored) {}
                Field clField = loadedApk.getClass().getDeclaredField("mClassLoader");
                clField.setAccessible(true);
                clField.set(loadedApk, virtualLoader);

                Field mPackagesField = atClass.getDeclaredField("mPackages");
                mPackagesField.setAccessible(true);
                Map<String, Object> mPackages = (Map<String, Object>) mPackagesField.get(activityThread);
                if (mPackages != null) {
                    mPackages.put(ai.packageName, new java.lang.ref.WeakReference<>(loadedApk));
                }

                String appClassName = (ai.className != null && !ai.className.isEmpty())
                        ? ai.className : "android.app.Application";
                Context appContext = hostCtx;
                try {
                    Class<?> contextImplClass = Class.forName("android.app.ContextImpl");
                    Method createAppContext = contextImplClass.getDeclaredMethod("createAppContext", atClass, loadedApk.getClass());
                    createAppContext.setAccessible(true);
                    Object created = createAppContext.invoke(null, activityThread, loadedApk);
                    if (created instanceof Context) {
                        appContext = (Context) created;
                        MundoBinderProxy.fixContextAttribution(appContext);
                        Log.i("MundoRuntime", "Created ContextImpl for " + ai.packageName + " pkg=" + appContext.getPackageName());
                    }
                } catch (Throwable t) {
                    Log.e("MundoRuntime", "createAppContext failed, using hostCtx", t);
                }

                try {
                    Field instField = atClass.getDeclaredField("mInstrumentation");
                    instField.setAccessible(true);
                    Instrumentation inst = (Instrumentation) instField.get(activityThread);
                    if (inst != null) {
                        Log.i("MundoRuntime", "Instantiating virtual Application: " + appClassName);
                        sVirtualApp = inst.newApplication(virtualLoader, appClassName, appContext);
                        try {
                            Field mAppField = loadedApk.getClass().getDeclaredField("mApplication");
                            mAppField.setAccessible(true);
                            mAppField.set(loadedApk, sVirtualApp);
                        } catch (Throwable ignored) {}
                        MundoInstrumentation.install(activityThread, virtualLoader, sVirtualApp, hostCtx.getPackageName(), ai.packageName, apkPath);
                        if (sVirtualApp != null) {
                            Log.i("MundoRuntime", "Calling sVirtualApp.onCreate()");
                            sVirtualApp.onCreate();
                            Log.i("MundoRuntime", "sVirtualApp.onCreate() completed");
                            try {
                                Intent testFb = new Intent();
                                testFb.setClassName(ai.packageName, "com.facebook.FacebookActivity");
                                Object ri = sVirtualApp.getPackageManager().resolveActivity(testFb, 0);
                                Log.i("MundoBinder", "SELF-TEST resolveActivity(FacebookActivity)=" + ri);
                            } catch (Throwable t) {
                                Log.e("MundoBinder", "SELF-TEST resolveActivity failed", t);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e("MundoRuntime", "newApplication/onCreate failed", t);
                }
            } else {
                MundoInstrumentation.install(activityThread, virtualLoader, sVirtualApp, hostCtx.getPackageName(), ai.packageName, apkPath);
            }
        } catch (Throwable t) {
            Log.e("MundoRuntime", "bindLoadedApkAndApplication failed", t);
        }
    }

}
