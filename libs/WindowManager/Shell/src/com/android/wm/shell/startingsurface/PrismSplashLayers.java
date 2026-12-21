/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.wm.shell.startingsurface;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Resolves Prism {@code system.motion.v1} {@code splashLayers} overrides for
 * {@link SplashscreenContentDrawer}. Fail-open: returns {@code null} whenever
 * no Prism snapshot is active, {@code safe_mode.flag} is present, or the
 * launched app does not expose a compatible adaptive icon.
 */
public final class PrismSplashLayers {
    private static final String TAG = "PrismSplashLayers";
    private static final String ROOT = "/data/system/prism";
    private static final String SAFE_MODE_FLAG = ROOT + "/safe_mode.flag";
    private static final String MOTION_ACTIVE = ROOT + "/active/motion.json";
    private static final String MOTION_SYSTEM = ROOT + "/active/system/motion.json";
    private static final long POLL_INTERVAL_MS = 1000L;

    private static volatile long sLastPollMs;
    private static volatile Config sCachedConfig;

    private PrismSplashLayers() {}

    public static final class ResolvedLayer {
        public final int backgroundColor;
        @Nullable public final Drawable foregroundDrawable;
        public final float foregroundScale;

        public ResolvedLayer(
                int backgroundColor,
                @Nullable Drawable foregroundDrawable,
                float foregroundScale) {
            this.backgroundColor = backgroundColor;
            this.foregroundDrawable = foregroundDrawable;
            this.foregroundScale = foregroundScale;
        }
    }

    private static final class Config {
        final boolean enabled;
        final String backgroundMode;
        @Nullable final String customBackgroundColor;
        final float foregroundScale;

        Config(boolean enabled, String backgroundMode,
                @Nullable String customBackgroundColor, float foregroundScale) {
            this.enabled = enabled;
            this.backgroundMode = backgroundMode;
            this.customBackgroundColor = customBackgroundColor;
            this.foregroundScale = foregroundScale;
        }
    }

    @Nullable
    public static ResolvedLayer take(@NonNull Context context, @NonNull ActivityInfo ai) {
        final Config cfg = loadConfig();
        if (cfg == null || !cfg.enabled) {
            return null;
        }
        try {
            final PackageManager pm = context.getPackageManager();
            final Drawable icon = ai.loadIcon(pm);
            if (!(icon instanceof AdaptiveIconDrawable)) {
                return null;
            }
            final AdaptiveIconDrawable adaptive = (AdaptiveIconDrawable) icon;
            final Drawable fg = adaptive.getForeground();
            if (fg == null) {
                return null;
            }
            int bgColor = Color.WHITE;
            if ("custom".equals(cfg.backgroundMode) && cfg.customBackgroundColor != null) {
                try {
                    bgColor = Color.parseColor(cfg.customBackgroundColor);
                } catch (IllegalArgumentException ignored) {
                    bgColor = extractBackgroundColor(adaptive.getBackground());
                }
            } else {
                bgColor = extractBackgroundColor(adaptive.getBackground());
            }
            return new ResolvedLayer(bgColor, fg, cfg.foregroundScale);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to resolve Prism splash layer for " + ai.packageName, t);
            return null;
        }
    }

    private static int extractBackgroundColor(@Nullable Drawable bg) {
        if (bg instanceof ColorDrawable) {
            return ((ColorDrawable) bg).getColor();
        }
        return Color.TRANSPARENT;
    }

    @Nullable
    private static Config loadConfig() {
        final long now = SystemClock.uptimeMillis();
        if (sLastPollMs != 0L && now - sLastPollMs < POLL_INTERVAL_MS) {
            return sCachedConfig;
        }
        sLastPollMs = now;
        if (new File(SAFE_MODE_FLAG).exists()) {
            sCachedConfig = null;
            return null;
        }
        File file = new File(MOTION_ACTIVE);
        if (!file.isFile()) {
            file = new File(MOTION_SYSTEM);
        }
        if (!file.isFile()) {
            sCachedConfig = null;
            return null;
        }
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(raw).optJSONObject("splashLayers");
            if (obj == null) {
                sCachedConfig = null;
                return null;
            }
            boolean enabled = obj.optBoolean("enabled", false);
            String mode = obj.optString("backgroundMode", "dominant");
            String custom = obj.isNull("customBackgroundColor")
                    ? null : obj.optString("customBackgroundColor", null);
            float scale = (float) Math.max(0.5, Math.min(1.5,
                    obj.optDouble("foregroundScale", 1.0)));
            sCachedConfig = new Config(enabled, mode, custom, scale);
            return sCachedConfig;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to parse Prism motion.json splashLayers", t);
            sCachedConfig = null;
            return null;
        }
    }
}
