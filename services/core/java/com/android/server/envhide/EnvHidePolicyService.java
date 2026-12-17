/*
 * Copyright (C) 2026 NEXTAOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.envhide;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.SystemService;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages per-app bionic custom_rom_hide bitmasks stored in
 * {@link Settings.Secure#NEXT_ENV_HIDE_APP_MASKS} (format: {@code pkg1=31,pkg2=63}).
 * Default mask is 0 (zero-hook pass-through).
 */
public final class EnvHidePolicyService extends SystemService {
    private static final String TAG = "EnvHidePolicyService";

    private final ContentResolver mResolver;
    private final ConcurrentHashMap<Integer, Map<String, Integer>> mUserMasks =
            new ConcurrentHashMap<>();
    private final EnvHideInternal mLocalService = new LocalService();

    public EnvHidePolicyService(Context context) {
        super(context);
        mResolver = context.getContentResolver();
    }

    @Override
    public void onStart() {
        publishLocalService(EnvHideInternal.class, mLocalService);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_SYSTEM_SERVICES_READY) {
            reloadUser(UserHandle.USER_SYSTEM, false /* forceStopChanged */);
            final Uri uri = Settings.Secure.getUriFor(Settings.Secure.NEXT_ENV_HIDE_APP_MASKS);
            mResolver.registerContentObserver(uri, false,
                    new ContentObserver(BackgroundThread.getHandler()) {
                        @Override
                        public void onChange(boolean selfChange, Uri changedUri, int userId) {
                            final int targetUser =
                                    userId == UserHandle.USER_ALL ? UserHandle.USER_SYSTEM : userId;
                            reloadUser(targetUser, true /* forceStopChanged */);
                        }
                    }, UserHandle.USER_ALL);
        }
    }

    @Override
    public void onUserUnlocking(TargetUser user) {
        reloadUser(user.getUserIdentifier(), false /* forceStopChanged */);
    }

    private void reloadUser(int userId, boolean forceStopChanged) {
        final String raw = Settings.Secure.getStringForUser(
                mResolver, Settings.Secure.NEXT_ENV_HIDE_APP_MASKS, userId);
        final Map<String, Integer> parsed = parseMasks(raw);
        final Map<String, Integer> prev = mUserMasks.put(userId, parsed);

        if (!forceStopChanged) {
            return;
        }
        final Set<String> changed = new HashSet<>();
        if (prev != null) {
            for (Map.Entry<String, Integer> e : prev.entrySet()) {
                final Integer now = parsed.get(e.getKey());
                if (now == null || !now.equals(e.getValue())) {
                    changed.add(e.getKey());
                }
            }
        }
        for (Map.Entry<String, Integer> e : parsed.entrySet()) {
            final Integer old = prev != null ? prev.get(e.getKey()) : null;
            if (old == null || !old.equals(e.getValue())) {
                changed.add(e.getKey());
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        final ActivityManager am = getContext().getSystemService(ActivityManager.class);
        if (am == null) {
            return;
        }
        for (String pkg : changed) {
            try {
                am.forceStopPackageAsUser(pkg, userId);
            } catch (Exception e) {
                Slog.w(TAG, "Failed to force-stop " + pkg + " for user " + userId, e);
            }
        }
    }

    private static Map<String, Integer> parseMasks(String raw) {
        final Map<String, Integer> map = new HashMap<>();
        if (TextUtils.isEmpty(raw)) {
            return map;
        }
        for (String token : raw.split(",")) {
            final int eq = token.indexOf('=');
            if (eq <= 0 || eq >= token.length() - 1) {
                continue;
            }
            final String pkg = token.substring(0, eq).trim();
            final String val = token.substring(eq + 1).trim();
            if (pkg.isEmpty()) {
                continue;
            }
            try {
                final int mask = Integer.parseInt(val) & EnvHideInternal.MASK_ALL;
                if (mask != 0) {
                    map.put(pkg, mask);
                }
            } catch (NumberFormatException ignored) {
                // Skip malformed entry.
            }
        }
        return map;
    }

    private final class LocalService implements EnvHideInternal {
        @Override
        public int resolveHideMaskForStart(int uid, int userId, String packageName,
                boolean isolated, boolean sdkSandbox) {
            if (isolated || sdkSandbox || TextUtils.isEmpty(packageName)) {
                return 0;
            }
            final int appId = UserHandle.getAppId(uid);
            if (appId < Process.FIRST_APPLICATION_UID) {
                return 0;
            }
            final Map<String, Integer> map = mUserMasks.get(userId);
            if (map == null || map.isEmpty()) {
                return 0;
            }
            final Integer mask = map.get(packageName);
            return mask != null ? mask : 0;
        }
    }
}
