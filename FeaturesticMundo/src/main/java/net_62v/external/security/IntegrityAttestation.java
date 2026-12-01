package net_62v.external.security;

import android.content.Context;

import java.io.File;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Runtime integrity attestation for RDX LOADER (/connect).
 *
 * Flow:
 *  1. GET /api/public/integrity-challenge  -> nonce (valid 120s, single use)
 *  2. Compute SHA-256 of this APK's classes*.dex and libnet_core.so
 *  3. POST /connect with headers:
 *       X-Integrity-Nonce, X-Dex-Sha256, X-Native-Sha256,
 *       X-Hook-Flags, X-App-Version
 *
 * A patched APK/repacked DEX or modified native lib reports different hashes,
 * so the panel rejects it even if the static X-App-Signature header is copied.
 *
 * NOTE: hashes must be registered in the panel's Security tab
 * ("Runtime Integrity Attestation") for strict mode to enforce them.
 */
public final class IntegrityAttestation {

    private IntegrityAttestation() {}

    public static final class Proof {
        public final String nonce, dexSha256, nativeSha256, hookFlags, version;
        Proof(String nonce, String dex, String nat, String hooks, String version) {
            this.nonce = nonce; this.dexSha256 = dex; this.nativeSha256 = nat;
            this.hookFlags = hooks; this.version = version;
        }
    }

    /** Call after fetching the nonce from the challenge endpoint. */
    public static Proof build(Context ctx, String nonce, String version) {
        return new Proof(
                nonce == null ? "" : nonce,
                hashEntry(ctx.getApplicationInfo().sourceDir, "classes"),
                hashNativeLib(ctx, "libnet_core.so"),
                detectHooks(ctx),
                version == null ? "" : version
        );
    }

    /** SHA-256 of the first classes*.dex entry inside the running APK. */
    private static String hashEntry(String apkPath, String prefix) {
        try {
            java.util.zip.ZipFile zf = new java.util.zip.ZipFile(apkPath);
            java.util.Enumeration<? extends java.util.zip.ZipEntry> e = zf.entries();
            while (e.hasMoreElements()) {
                java.util.zip.ZipEntry ze = e.nextElement();
                if (!ze.getName().startsWith(prefix) || !ze.getName().endsWith(".dex")) continue;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                java.io.InputStream is = zf.getInputStream(ze);
                byte[] buf = new byte[8192]; int n;
                while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
                is.close(); zf.close();
                return hex(md.digest());
            }
            zf.close();
        } catch (Throwable ignored) {}
        return "";
    }

    /** SHA-256 of the loaded native library file on disk. */
    private static String hashNativeLib(Context ctx, String libName) {
        try {
            File f = new File(ctx.getApplicationInfo().nativeLibraryDir, libName);
            if (!f.exists()) return "";
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            byte[] buf = new byte[8192]; int n;
            while ((n = fis.read(buf)) > 0) md.update(buf, 0, n);
            fis.close();
            return hex(md.digest());
        } catch (Throwable ignored) {}
        return "";
    }

    /** Reports 'none' or pipe-separated hook flags for the server to reject. */
    private static String detectHooks(Context ctx) {
        StringBuilder flags = new StringBuilder();
        try {
            if (android.os.Debug.isDebuggerConnected()) flags.append("debugger|");
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/self/status"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("TracerPid:") && !line.split(":")[1].trim().equals("0")) flags.append("traced|");
            }
            br.close();
            br = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"));
            while ((line = br.readLine()) != null) {
                String l = line.toLowerCase(Locale.US);
                if (l.contains("frida")) flags.append("frida|");
                if (l.contains("xposed") || l.contains("lsposed")) flags.append("xposed|");
            }
            br.close();
        } catch (Throwable ignored) {}
        return flags.length() == 0 ? "none" : flags.toString().replaceAll("\\|$", "");
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }
}
