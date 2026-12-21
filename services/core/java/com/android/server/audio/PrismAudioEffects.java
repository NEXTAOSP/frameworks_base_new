/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.audio;

import android.media.AudioManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the UI sound-effect override table staged by the Prism bridge.
 *
 * <p>The bridge unpacks {@code system/audio.json} from the active {@code .prism} pack and writes
 * {@code /data/system/prism/active/audio/effects.json}, mapping semantic Prism keys to absolute
 * paths inside the staged snapshot. This helper translates those keys into {@link AudioManager}
 * FX identifiers so {@link SoundEffectsHelper} can load the OGG files instead of the stock assets.
 *
 * <p>Nothing here is fatal: a missing snapshot, a malformed document or the {@code safe_mode.flag}
 * safety marker all yield an empty map and the stock {@code /product/media/audio/ui} assets keep
 * playing. Files are re-validated at load time so a staging glitch cannot produce silence.
 */
final class PrismAudioEffects {
    private static final String TAG = "PrismAudioEffects";

    private static final String ROOT = "/data/system/prism";
    private static final String ACTIVE_AUDIO = ROOT + "/active/audio";
    private static final String EFFECTS_JSON = ACTIVE_AUDIO + "/effects.json";
    private static final String SAFE_MODE_FLAG = ROOT + "/safe_mode.flag";

    /** Broadcast the Prism bridge fires after it commits a new staged snapshot. */
    static final String ACTION_THEME_CHANGED = "org.prismengine.action.THEME_CHANGED";

    /** Prism effect key -> AudioManager FX id. Keys not listed here are ignored. */
    private static final Map<String, Integer> KEY_TO_FX;

    static {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("click", AudioManager.FX_KEY_CLICK);
        map.put("keypress_standard", AudioManager.FX_KEYPRESS_STANDARD);
        map.put("keypress_space", AudioManager.FX_KEYPRESS_SPACEBAR);
        map.put("keypress_return", AudioManager.FX_KEYPRESS_RETURN);
        map.put("keypress_delete", AudioManager.FX_KEYPRESS_DELETE);
        map.put("keypress_invalid", AudioManager.FX_KEYPRESS_INVALID);
        map.put("focus_navigation_up", AudioManager.FX_FOCUS_NAVIGATION_UP);
        map.put("focus_navigation_down", AudioManager.FX_FOCUS_NAVIGATION_DOWN);
        map.put("focus_navigation_left", AudioManager.FX_FOCUS_NAVIGATION_LEFT);
        map.put("focus_navigation_right", AudioManager.FX_FOCUS_NAVIGATION_RIGHT);
        KEY_TO_FX = Collections.unmodifiableMap(map);
    }

    private PrismAudioEffects() {}

    /**
     * Returns FX id -> absolute file path for every Prism effect that maps to a known FX id and
     * whose staged file exists. Empty when Prism is inactive.
     */
    static Map<Integer, String> load() {
        Map<Integer, String> result = new HashMap<>();
        if (new File(SAFE_MODE_FLAG).exists()) {
            return result;
        }
        File json = new File(EFFECTS_JSON);
        if (!json.isFile()) {
            return result;
        }
        try {
            String text = new String(Files.readAllBytes(json.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Integer fx = KEY_TO_FX.get(key);
                if (fx == null) {
                    continue;
                }
                String path = root.optString(key, null);
                if (path == null || path.isEmpty()) {
                    continue;
                }
                File file = new File(path);
                if (!file.isFile()) {
                    Log.w(TAG, "Staged effect missing for " + key + ": " + path);
                    continue;
                }
                result.put(fx, path);
            }
        } catch (IOException | org.json.JSONException e) {
            Log.w(TAG, "Unable to read Prism effect map", e);
        }
        return result;
    }
}
