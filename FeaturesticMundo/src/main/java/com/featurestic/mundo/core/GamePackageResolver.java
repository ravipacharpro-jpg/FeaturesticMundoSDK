package com.featurestic.mundo.core;

import android.content.Context;
import android.content.pm.PackageManager;

import androidx.annotation.Keep;

/**
 * Auto-detects the target game package — no manual entry needed.
 *
 * Priority order (top to bottom):
 *   1. com.pubg.imobile       - BGMI (India)          [highest]
 *   2. com.krafton.bgmilite   - BGMI Lite / Krafton
 *   3. com.tencent.ig         - PUBG Mobile Global
 *   4. com.pubg.krmobile      - PUBG Mobile Korea
 *   5. com.vng.pubgmobile     - PUBG Mobile Vietnam
 *   6. com.rekoo.pubgm        - PUBG Mobile Taiwan
 *
 * Falls back to com.pubg.imobile when none is installed / package visibility
 * is restricted. Explicit values supplied by the loader always win.
 */
@Keep
public final class GamePackageResolver {
    /** Highest-priority first. Keep in sync with Box SDK + panels. */
    public static final String[] PREFERRED_GAMES = new String[]{
            "com.pubg.imobile",
            "com.krafton.bgmilite",
            "com.tencent.ig",
            "com.pubg.krmobile",
            "com.vng.pubgmobile",
            "com.rekoo.pubgm"
    };

    public static final String DEFAULT_GAME = "com.pubg.imobile";

    private GamePackageResolver() {}

    /** Returns the first installed game from PREFERRED_GAMES, or DEFAULT_GAME. */
    public static String resolve(Context context) {
        if (context == null) return DEFAULT_GAME;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return DEFAULT_GAME;
            for (String pkg : PREFERRED_GAMES) {
                try {
                    pm.getPackageInfo(pkg, 0);
                    return pkg;
                } catch (Throwable ignored) {
                    // not installed or not visible - try next
                }
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_GAME;
    }

    public static boolean isSupported(String pkg) {
        if (pkg == null) return false;
        String p = pkg.trim().toLowerCase();
        for (String candidate : PREFERRED_GAMES) {
            if (candidate.equalsIgnoreCase(p)) return true;
        }
        return false;
    }

    public static boolean matchesAlias(String pkgOrAlias) {
        if (pkgOrAlias == null) return false;
        String p = pkgOrAlias.trim().toLowerCase();
        if ("bgmi".equals(p) || "pubg".equals(p) || "pubgm".equals(p) || "*".equals(p) || "any".equals(p)) {
            return true;
        }
        return isSupported(p);
    }
}
