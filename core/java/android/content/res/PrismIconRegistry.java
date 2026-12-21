/*
 * SPDX-License-Identifier: Apache-2.0
 */
package android.content.res;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Process-wide read-only cache for the icon overrides staged by the Prism bridge.
 *
 * <p>The bridge unpacks {@code system/icons.json} into
 * {@code /data/system/prism/active/icons/} together with a {@code system_map.json} of
 * {@code <package>/<drawableName> -> <file name>} entries. {@link ResourcesImpl#loadDrawable}
 * consults this registry before its normal pipeline, so a themed pack can replace drawables in
 * {@code android}, {@code com.android.systemui}, {@code com.android.settings} and any other
 * process that can read the snapshot, without installing an RRO.
 *
 * <p>Design constraints:
 * <ul>
 *   <li>Inactive by default: a single volatile boolean test when no pack is staged.</li>
 *   <li>Fail-open: any missing, malformed or unreadable input yields {@code null} and the stock
 *       drawable is used. {@code safe_mode.flag} disarms the whole channel immediately.</li>
 *   <li>Bitmaps only: no XML, DEX or vector inflation from the snapshot, so a pack cannot execute
 *       code or resolve framework attrs.</li>
 * </ul>
 *
 * <p>This class is called on every drawable load, so the lookup itself must stay allocation light:
 * the map and the bitmap LRU are only rebuilt when {@code generation.txt} changes, and the
 * generation is polled at most once every {@link #REFRESH_INTERVAL_MS}.
 */
final class PrismIconRegistry {
    private static final String TAG = "PrismIconRegistry";
    private static final String ROOT = "/data/system/prism";
    private static final String ACTIVE = ROOT + "/active";
    private static final String MAP_FILE = ACTIVE + "/icons/system_map.json";
    private static final String SAFE_MODE_FLAG = ROOT + "/safe_mode.flag";
    private static final String GENERATION_FILE = ROOT + "/generation.txt";
    private static final long REFRESH_INTERVAL_MS = 2000L;
    private static final int CACHE_ENTRIES = 64;

    private static volatile boolean sActive;
    private static volatile Map<String, String> sMap = Collections.emptyMap();
    private static volatile long sGeneration = Long.MIN_VALUE;
    private static volatile long sLastCheck;
    private static final LruCache<String, Bitmap> sBitmaps = new LruCache<>(CACHE_ENTRIES);

    private PrismIconRegistry() {}

    /** Cheap gate for callers that want to skip lookups entirely. */
    static boolean isActive() {
        return sActive;
    }

    /**
     * Returns the override for {@code id} in {@code res}, or {@code null} to keep the stock
     * drawable. Never throws.
     */
    @Nullable
    static Drawable load(@NonNull Resources res, int id) {
        if (!maybeRefresh()) {
            return null;
        }
        String key;
        try {
            key = res.getResourcePackageName(id) + "/" + res.getResourceEntryName(id);
        } catch (RuntimeException e) {
            return null;
        }
        String path = sMap.get(key);
        if (path == null) {
            return null;
        }
        Bitmap bitmap = sBitmaps.get(path);
        if (bitmap == null) {
            bitmap = decode(path);
            if (bitmap == null) {
                return null;
            }
            sBitmaps.put(path, bitmap);
        }
        final BitmapDrawable drawable = new BitmapDrawable(res, bitmap);
        drawable.setTargetDensity(res.getDisplayMetrics());
        return drawable;
    }

    /** Re-reads the staged snapshot when the generation file changed. */
    private static boolean maybeRefresh() {
        final long now = SystemClock.uptimeMillis();
        if (sLastCheck != 0L && now - sLastCheck < REFRESH_INTERVAL_MS) {
            return sActive;
        }
        sLastCheck = now;
        if (new File(SAFE_MODE_FLAG).exists()) {
            disarm();
            return false;
        }
        final long generation = readGeneration();
        if (generation == sGeneration && sActive) {
            return true;
        }
        sGeneration = generation;
        final Map<String, String> parsed = parseMap();
        if (parsed.isEmpty()) {
            disarm();
            return false;
        }
        sMap = parsed;
        sBitmaps.evictAll();
        sActive = true;
        Log.i(TAG, "Prism icon overrides active (" + parsed.size() + " entries, gen "
                + generation + ")");
        return true;
    }

    private static void disarm() {
        if (sActive) {
            Log.i(TAG, "Prism icon overrides disabled");
        }
        sActive = false;
        sMap = Collections.emptyMap();
        sBitmaps.evictAll();
    }

    private static long readGeneration() {
        try {
            String text = new String(Files.readAllBytes(new File(GENERATION_FILE).toPath()),
                    StandardCharsets.UTF_8).trim();
            return Long.parseLong(text);
        } catch (IOException | NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    private static Map<String, String> parseMap() {
        final File file = new File(MAP_FILE);
        if (!file.isFile()) {
            return Collections.emptyMap();
        }
        final File dir = file.getParentFile();
        final Map<String, String> result = new HashMap<>();
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String name = root.optString(key, null);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                File staged = new File(dir, name);
                if (!staged.isFile()) {
                    Log.w(TAG, "Missing staged icon for " + key + ": " + name);
                    continue;
                }
                result.put(key, staged.getAbsolutePath());
            }
        } catch (IOException | org.json.JSONException e) {
            Log.w(TAG, "Unable to read Prism icon map", e);
            return Collections.emptyMap();
        }
        return result;
    }

    private static Bitmap decode(String path) {
        try {
            final BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(path, options);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to decode Prism icon " + path, e);
            return null;
        }
    }
}
