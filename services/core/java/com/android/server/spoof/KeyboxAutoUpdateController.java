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

package com.android.server.spoof;

import android.content.ContentResolver;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Periodic keybox revocation checker and community keybox auto-updater.
 *
 * Runs inside system_server under {@link AxSpoofManagerService} so scheduled checks survive
 * reboots and execute even when Settings/Powerhub is not running.
 */
final class KeyboxAutoUpdateController {

    private static final String TAG = "KeyboxAutoUpdate";

    private static final String STATUS_URL =
            "https://android.googleapis.com/attestation/status?encrypted=0";

    private static final String SOURCE_AUTO = "auto";
    private static final String SOURCE_YURIKEY = "yurikey";
    private static final String SOURCE_EVOKER = "evoker";
    private static final String SOURCE_KOW = "kow";
    private static final String SOURCE_CUSTOM = "custom";

    private static final String URL_YURIKEY =
            "https://raw.githubusercontent.com/Yurii0307/yurikey/main/key";
    private static final String URL_EVOKER =
            "https://evoker.qzz.io/key";
    private static final String URL_KOW =
            "https://raw.githubusercontent.com/KOWX712/Tricky-Addon-Update-Target-List/keybox/.extra";

    private static final int DEFAULT_INTERVAL_HOURS = 24;
    private static final int MIN_INTERVAL_HOURS = 1;
    private static final int MAX_INTERVAL_HOURS = 168;

    private static final long INITIAL_BOOT_DELAY_MS = 90_000L;
    private static final long OFFLINE_RETRY_DELAY_MS = 15L * 60L * 1000L;
    private static final long HOUR_MS = 60L * 60L * 1000L;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_PAYLOAD_BYTES = 512 * 1024;
    private static final int MAX_STATUS_BYTES = 2 * 1024 * 1024;

    private final Context mContext;
    private final ContentResolver mResolver;
    private final Handler mHandler;
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean mRunning = new AtomicBoolean(false);
    private volatile int mUserId = UserHandle.USER_SYSTEM;
    private volatile boolean mBootCompleted = false;

    private final Runnable mScheduledCheck = () -> mExecutor.execute(this::runCheckAndUpdate);

    KeyboxAutoUpdateController(Context context) {
        mContext = context;
        mResolver = context.getContentResolver();
        mHandler = BackgroundThread.getHandler();
    }

    void onBootCompleted(int userId) {
        mUserId = userId;
        mBootCompleted = true;
        scheduleNext(INITIAL_BOOT_DELAY_MS);
    }

    void onUserSwitched(int userId) {
        mUserId = userId;
        if (mBootCompleted) {
            scheduleNext(15_000L);
        }
    }

    void onConfigChanged() {
        if (!mBootCompleted) {
            return;
        }
        if (!isEnabled()) {
            mHandler.removeCallbacks(mScheduledCheck);
            Slog.i(TAG, "Auto keybox check disabled; cancelled pending schedule");
            return;
        }
        scheduleNext(5_000L);
    }

    private void scheduleNext(long minDelayMs) {
        mHandler.removeCallbacks(mScheduledCheck);
        if (!isEnabled()) {
            return;
        }
        long intervalMs = getIntervalHours() * HOUR_MS;
        long lastSync = getLastSyncTime();
        long now = System.currentTimeMillis();
        long delayMs;
        if (lastSync <= 0L || now < lastSync) {
            delayMs = minDelayMs;
        } else {
            long elapsed = now - lastSync;
            delayMs = elapsed >= intervalMs ? minDelayMs : Math.max(minDelayMs, intervalMs - elapsed);
        }
        mHandler.postAtTime(mScheduledCheck, SystemClock.uptimeMillis() + delayMs);
        Slog.i(TAG, "Scheduled next keybox revocation check in " + (delayMs / 1000L) + "s");
    }

    private boolean isEnabled() {
        boolean autoEnabled = Settings.Secure.getIntForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_AUTO_UPDATE_ENABLED, 0, mUserId) == 1;
        boolean duckRkpEnabled = Settings.Secure.getIntForUser(
                mResolver, Settings.Secure.SPOOF_DUCK_RKP_ENABLED, 0, mUserId) != 0;
        return autoEnabled && !duckRkpEnabled;
    }

    private int getIntervalHours() {
        int hours = Settings.Secure.getIntForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_CHECK_INTERVAL_HOURS,
                DEFAULT_INTERVAL_HOURS, mUserId);
        if (hours < MIN_INTERVAL_HOURS) {
            return MIN_INTERVAL_HOURS;
        }
        if (hours > MAX_INTERVAL_HOURS) {
            return MAX_INTERVAL_HOURS;
        }
        return hours;
    }

    private String getConfiguredSource() {
        String src = Settings.Secure.getStringForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_SOURCE, mUserId);
        return TextUtils.isEmpty(src) ? SOURCE_AUTO : src.trim().toLowerCase(Locale.ROOT);
    }

    private String getCustomUrl() {
        String url = Settings.Secure.getStringForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_CUSTOM_URL, mUserId);
        return url == null ? "" : url.trim();
    }

    private long getLastSyncTime() {
        String raw = Settings.Secure.getStringForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_LAST_SYNC_TIME, mUserId);
        if (TextUtils.isEmpty(raw)) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private void recordSyncState(String status) {
        long now = System.currentTimeMillis();
        Settings.Secure.putStringForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_LAST_SYNC_STATUS, status, mUserId);
        Settings.Secure.putStringForUser(
                mResolver, Settings.Secure.SPOOF_KEYBOX_LAST_SYNC_TIME, Long.toString(now), mUserId);
    }

    private boolean hasInternet() {
        ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network active = cm.getActiveNetwork();
        if (active == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void runCheckAndUpdate() {
        if (!isEnabled()) {
            return;
        }
        if (!mRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!hasInternet()) {
                Slog.i(TAG, "No internet connectivity; deferring keybox check");
                Settings.Secure.putStringForUser(
                        mResolver, Settings.Secure.SPOOF_KEYBOX_LAST_SYNC_STATUS, "offline", mUserId);
                mHandler.postAtTime(
                        mScheduledCheck, SystemClock.uptimeMillis() + OFFLINE_RETRY_DELAY_MS);
                return;
            }

            Map<String, String> revokedEntries = fetchRevocationMap();
            String currentB64 = Settings.Secure.getStringForUser(
                    mResolver, Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX, mUserId);
            byte[] currentXml = decodeToXmlBytes(currentB64);

            KeyboxEval currentEval = evaluateKeybox(currentXml, revokedEntries);
            if (currentEval.valid && !currentEval.expired && !currentEval.revoked) {
                Slog.i(TAG, "Active keybox is valid and unrevoked; no replacement needed");
                recordSyncState("valid");
                scheduleNext(getIntervalHours() * HOUR_MS);
                return;
            }

            Slog.w(TAG, "Active keybox needs replacement (reason=" + currentEval.reason
                    + "); fetching from community sources");

            List<SourceEntry> candidates = buildSourcePlan(getConfiguredSource(), getCustomUrl());
            if (candidates.isEmpty()) {
                recordSyncState("error:no_source");
                scheduleNext(getIntervalHours() * HOUR_MS);
                return;
            }

            byte[] currentHash = currentXml != null ? sha256(currentXml) : null;
            for (SourceEntry source : candidates) {
                try {
                    byte[] raw = httpGet(source.url, MAX_PAYLOAD_BYTES);
                    byte[] xml = decodePayload(raw, source.hexWrapped);
                    KeyboxEval eval = evaluateKeybox(xml, revokedEntries);
                    if (!eval.valid || eval.expired || eval.revoked) {
                        Slog.w(TAG, "Skipping candidate from " + source.id + ": " + eval.reason);
                        continue;
                    }
                    byte[] candidateHash = sha256(xml);
                    if (currentHash != null && Arrays.equals(currentHash, candidateHash)) {
                        Slog.i(TAG, "Candidate from " + source.id + " matches existing keybox");
                        recordSyncState("valid");
                        scheduleNext(getIntervalHours() * HOUR_MS);
                        return;
                    }
                    String encoded = Base64.encodeToString(xml, Base64.NO_WRAP);
                    Settings.Secure.putStringForUser(
                            mResolver, Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX, encoded, mUserId);
                    Slog.i(TAG, "Updated keybox automatically from source: " + source.id);
                    recordSyncState("updated:" + source.id);
                    scheduleNext(getIntervalHours() * HOUR_MS);
                    return;
                } catch (Exception e) {
                    Slog.w(TAG, "Failed fetching keybox from " + source.id + ": " + e.getMessage());
                }
            }

            recordSyncState(currentEval.revoked ? "revoked_no_replacement" : "error:fetch_failed");
            scheduleNext(getIntervalHours() * HOUR_MS);
        } catch (Exception e) {
            Slog.w(TAG, "Keybox auto-check failed", e);
            recordSyncState("error:network");
            scheduleNext(getIntervalHours() * HOUR_MS);
        } finally {
            mRunning.set(false);
        }
    }

    private static final class SourceEntry {
        final String id;
        final String url;
        final boolean hexWrapped;

        SourceEntry(String id, String url, boolean hexWrapped) {
            this.id = id;
            this.url = url;
            this.hexWrapped = hexWrapped;
        }
    }

    private static List<SourceEntry> buildSourcePlan(String mode, String customUrl) {
        List<SourceEntry> list = new ArrayList<>();
        if (SOURCE_YURIKEY.equals(mode)) {
            list.add(new SourceEntry(SOURCE_YURIKEY, URL_YURIKEY, false));
        } else if (SOURCE_EVOKER.equals(mode)) {
            list.add(new SourceEntry(SOURCE_EVOKER, URL_EVOKER, false));
        } else if (SOURCE_KOW.equals(mode)) {
            list.add(new SourceEntry(SOURCE_KOW, URL_KOW, true));
        } else if (SOURCE_CUSTOM.equals(mode)) {
            if (isValidHttpsUrl(customUrl)) {
                list.add(new SourceEntry(SOURCE_CUSTOM, customUrl, false));
            }
        } else {
            list.add(new SourceEntry(SOURCE_YURIKEY, URL_YURIKEY, false));
            list.add(new SourceEntry(SOURCE_EVOKER, URL_EVOKER, false));
            list.add(new SourceEntry(SOURCE_KOW, URL_KOW, true));
            if (isValidHttpsUrl(customUrl)) {
                list.add(new SourceEntry(SOURCE_CUSTOM, customUrl, false));
            }
        }
        return list;
    }

    private static boolean isValidHttpsUrl(String url) {
        return !TextUtils.isEmpty(url) && url.startsWith("https://") && url.length() > 10;
    }

    private static byte[] httpGet(String urlStr, int maxBytes) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "NEXTAOSP-KeyboxUpdater/1.0");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) {
                        throw new IllegalStateException("Payload exceeds limit");
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static Map<String, String> fetchRevocationMap() throws Exception {
        byte[] raw = httpGet(STATUS_URL, MAX_STATUS_BYTES);
        JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        JSONObject entries = root.optJSONObject("entries");
        if (entries == null) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new HashMap<>(entries.length());
        Iterator<String> keys = entries.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject obj = entries.optJSONObject(key);
            if (obj == null) {
                continue;
            }
            String status = obj.optString("status", "");
            if (!status.isEmpty()) {
                map.put(key.trim().toLowerCase(Locale.ROOT), status.toUpperCase(Locale.ROOT));
            }
        }
        return map;
    }

    private static byte[] decodePayload(byte[] raw, boolean preferHex) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (looksLikeKeyboxXml(text)) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        if (preferHex || isPureHex(text)) {
            byte[] hexDecoded = decodeHex(text);
            if (hexDecoded != null) {
                String hexText = new String(hexDecoded, StandardCharsets.UTF_8).trim();
                if (looksLikeKeyboxXml(hexText)) {
                    return hexText.getBytes(StandardCharsets.UTF_8);
                }
                byte[] b64 = tryBase64ToXml(hexText);
                if (b64 != null) {
                    return b64;
                }
            }
        }
        return tryBase64ToXml(text);
    }

    private static byte[] decodeToXmlBytes(String stored) {
        if (TextUtils.isEmpty(stored)) {
            return null;
        }
        String trimmed = stored.trim();
        if (looksLikeKeyboxXml(trimmed)) {
            return trimmed.getBytes(StandardCharsets.UTF_8);
        }
        return tryBase64ToXml(trimmed);
    }

    private static byte[] tryBase64ToXml(String text) {
        try {
            byte[] decoded = Base64.decode(text, Base64.DEFAULT);
            String xml = new String(decoded, StandardCharsets.UTF_8).trim();
            if (looksLikeKeyboxXml(xml)) {
                return xml.getBytes(StandardCharsets.UTF_8);
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    private static boolean looksLikeKeyboxXml(String text) {
        return text.contains("<AndroidAttestation") && text.contains("<Certificate");
    }

    private static boolean isPureHex(String text) {
        String compact = text.replaceAll("\\s+", "");
        if (compact.length() < 32 || (compact.length() & 1) != 0) {
            return false;
        }
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static byte[] decodeHex(String text) {
        String compact = text.replaceAll("\\s+", "");
        if ((compact.length() & 1) != 0) {
            return null;
        }
        int len = compact.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = Character.digit(compact.charAt(i * 2), 16);
            int lo = Character.digit(compact.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static final class KeyboxEval {
        final boolean valid;
        final boolean expired;
        final boolean revoked;
        final String reason;

        KeyboxEval(boolean valid, boolean expired, boolean revoked, String reason) {
            this.valid = valid;
            this.expired = expired;
            this.revoked = revoked;
            this.reason = reason;
        }
    }

    private static KeyboxEval evaluateKeybox(byte[] xmlBytes, Map<String, String> revokedMap) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            return new KeyboxEval(false, false, false, "missing");
        }
        try {
            String xml = new String(xmlBytes, StandardCharsets.UTF_8);
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser parser = factory.newPullParser();
            parser.setInput(new StringReader(xml));

            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<X509Certificate> leaves = new ArrayList<>();
            boolean inKey = false;
            boolean leafCapturedForKey = false;
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("Key".equals(tag)) {
                        inKey = true;
                        leafCapturedForKey = false;
                    } else if (inKey && "Certificate".equals(tag) && !leafCapturedForKey) {
                        String pem = parser.nextText();
                        if (pem != null && !pem.trim().isEmpty()) {
                            X509Certificate cert = (X509Certificate) cf.generateCertificate(
                                    new ByteArrayInputStream(
                                            pem.trim().getBytes(StandardCharsets.UTF_8)));
                            leaves.add(cert);
                            leafCapturedForKey = true;
                        }
                    }
                } else if (event == XmlPullParser.END_TAG && "Key".equals(parser.getName())) {
                    inKey = false;
                }
                event = parser.next();
            }

            if (leaves.isEmpty()) {
                return new KeyboxEval(false, false, false, "no_certificates");
            }

            Date now = new Date();
            for (X509Certificate leaf : leaves) {
                if (leaf.getNotAfter() != null && !now.before(leaf.getNotAfter())) {
                    return new KeyboxEval(true, true, false, "expired");
                }
                for (String key : serialLookupKeys(leaf.getSerialNumber())) {
                    String status = revokedMap.get(key);
                    if ("REVOKED".equals(status) || "SUSPENDED".equals(status)) {
                        return new KeyboxEval(true, false, true, status.toLowerCase(Locale.ROOT));
                    }
                }
            }
            return new KeyboxEval(true, false, false, "valid");
        } catch (Exception e) {
            return new KeyboxEval(false, false, false, "parse_error");
        }
    }

    private static Set<String> serialLookupKeys(BigInteger serial) {
        Set<String> keys = new HashSet<>();
        if (serial == null) {
            return keys;
        }
        String hex = serial.toString(16).toLowerCase(Locale.ROOT);
        keys.add(hex);
        String stripped = hex.replaceFirst("^0+", "");
        keys.add(stripped.isEmpty() ? "0" : stripped);
        keys.add(serial.toString(10));
        return keys;
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }
}
