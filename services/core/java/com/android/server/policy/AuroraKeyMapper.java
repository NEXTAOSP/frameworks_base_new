/*
 * Copyright (C) 2026 The AuroraAOSP Project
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

package com.android.server.policy;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.WindowConfiguration;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.android.server.LocalServices;
import com.android.server.statusbar.StatusBarManagerInternal;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Aurora system-level key mapper v2.
 *
 * <p>Intercepts physical keys directly in
 * {@link PhoneWindowManager#interceptKeyBeforeQueueing(KeyEvent, int)} with zero accessibility
 * service overhead and full screen-off support.
 */
final class AuroraKeyMapper {
    private static final String TAG = "AuroraKeyMapper";
    static final String SETTING_CONFIG = "aurora_keymap";
    static final String SETTING_RECORDING = "aurora_keymap_recording";

    static final String ACTION_FEEDBACK = "org.auroraaosp.action.KEY_FEEDBACK";
    static final String ACTION_KEY_ACTION = "org.auroraaosp.action.KEY_ACTION";
    static final String ACTION_KEY_RECORDED = "org.auroraaosp.action.KEY_RECORDED";
    static final String ACTION_TEST_RULE = "org.auroraaosp.action.KEY_TEST_RULE";

    private static final String PKG_SYSTEMUI = "com.android.systemui";
    private static final String PKG_SETTINGS = "com.android.settings";

    private static final long DEFAULT_LONG_PRESS_MS = 500L;
    private static final long DEFAULT_DOUBLE_TAP_MS = 300L;
    private static final long DEFAULT_REPEAT_INTERVAL_MS = 180L;
    private static final long DEFAULT_COMBO_WINDOW_MS = 140L;
    private static final long DEFAULT_SEQUENCE_WINDOW_MS = 500L;
    private static final long CACHE_MS = 1000L;

    private static final class ActionStep {
        String type;
        String arg;
        long delayMs;
    }

    private static final class Rule {
        String id = "";
        boolean enabled = true;
        int keyCode = KeyEvent.KEYCODE_UNKNOWN;
        int[] keys = new int[0];
        String gesture = "short"; // short | long | double | triple | chord | sequence
        long longPressMs = DEFAULT_LONG_PRESS_MS;
        long doubleTapMs = DEFAULT_DOUBLE_TAP_MS;
        boolean repeatOnHold = false;
        long repeatIntervalMs = DEFAULT_REPEAT_INTERVAL_MS;
        long comboWindowMs = DEFAULT_COMBO_WINDOW_MS;
        long sequenceWindowMs = DEFAULT_SEQUENCE_WINDOW_MS;
        boolean consume = true;

        // Constraints
        String screenMode = "any"; // any | on | off
        String mediaMode = "any"; // any | playing | not_playing
        String callMode = "any"; // any | allow | block
        String pkgMode = "any"; // any | include | exclude
        final Set<String> packages = new HashSet<>();

        // Actions (macro sequence)
        final List<ActionStep> actions = new ArrayList<>();

        // Optional per-rule haptic override JSON string
        String hapticOverrideJson = "";
    }

    private final Context mContext;
    private final Handler mHandler;
    private final ExecutorService mShellExecutor = Executors.newSingleThreadExecutor();

    private final List<Rule> mRules = new ArrayList<>();
    private boolean mMasterEnabled = true;
    private boolean mFeedbackEnabled = false;
    private String mFeedbackTriggerMode = "mapped_only"; // off | mapped_only | all
    private long mConfigAt = 0L;
    private volatile boolean mRecording = false;

    // Active single-key & multi-key state
    private final Map<Integer, Long> mPressedKeyTimes = new HashMap<>();
    private final Set<Integer> mChordConsumedKeys = new HashSet<>();
    private int mDownKey = KeyEvent.KEYCODE_UNKNOWN;
    private boolean mDownInteractive = true;
    private boolean mLongFired = false;
    private Rule mActiveLongRule = null;
    private final Runnable mLongAction = this::fireLong;
    private final Runnable mRepeatAction = this::fireRepeat;

    private int mTapKey = KeyEvent.KEYCODE_UNKNOWN;
    private int mTapCount = 0;
    private boolean mTapInteractive = true;
    private long mLastTapAt = 0L;
    private final Runnable mTapCommitAction = this::commitPendingTap;

    // Sequential combo tracking (last completed short-key press)
    private int mSeqFirstKey = KeyEvent.KEYCODE_UNKNOWN;
    private long mSeqFirstAt = 0L;

    AuroraKeyMapper(Context context, Handler handler) {
        mContext = context;
        mHandler = handler;
        registerObserversAndReceivers();
    }

    private void registerObserversAndReceivers() {
        try {
            ContentObserver observer = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    mConfigAt = 0L;
                    refreshRecordingFlag();
                }
            };
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(SETTING_CONFIG), false, observer,
                    UserHandle.USER_ALL);
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(SETTING_RECORDING), false, observer,
                    UserHandle.USER_ALL);
            refreshRecordingFlag();

            BroadcastReceiver testReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (!ACTION_TEST_RULE.equals(intent.getAction())) return;
                    final String ruleId = intent.getStringExtra("rule_id");
                    if (ruleId == null || ruleId.isEmpty()) return;
                    mConfigAt = 0L;
                    loadConfigIfNeeded();
                    for (Rule r : mRules) {
                        if (ruleId.equals(r.id)) {
                            triggerRule(r, r.keyCode);
                            return;
                        }
                    }
                }
            };
            mContext.registerReceiverAsUser(
                    testReceiver,
                    UserHandle.ALL,
                    new IntentFilter(ACTION_TEST_RULE),
                    android.Manifest.permission.WRITE_SECURE_SETTINGS,
                    mHandler,
                    Context.RECEIVER_EXPORTED);
        } catch (Exception e) {
            Log.w(TAG, "Failed to register settings observers/receivers", e);
        }
    }

    private void refreshRecordingFlag() {
        try {
            mRecording = Settings.Secure.getIntForUser(
                    mContext.getContentResolver(), SETTING_RECORDING, 0,
                    UserHandle.USER_CURRENT) == 1;
        } catch (Exception e) {
            mRecording = false;
        }
    }

    boolean handleKey(KeyEvent event, boolean interactive) {
        final int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return false;
        }

        // 1. Live Key Recording mode: capture any physical key and forward to Settings.
        if (mRecording) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                broadcastRecordedKey(event);
            }
            return true;
        }

        loadConfigIfNeeded();
        if (!mMasterEnabled) {
            return false;
        }

        final boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        final boolean repeat = event.getRepeatCount() > 0;

        // Global visual/haptic feedback on all physical keys if configured.
        if (mFeedbackEnabled && "all".equals(mFeedbackTriggerMode)) {
            if (down && !repeat) {
                sendFeedback(keyCode, "down", "", false, "");
            } else if (!down) {
                sendFeedback(keyCode, "up", "", false, "");
            }
        }

        if (mRules.isEmpty()) {
            return false;
        }

        if (down && !repeat) {
            mPressedKeyTimes.put(keyCode, SystemClock.uptimeMillis());

            // 2. Simultaneous chord check (enforcing comboWindowMs between key presses).
            Rule chordRule = findMatchingChord(interactive);
            if (chordRule != null) {
                cancelSingleKeyState();
                for (int k : chordRule.keys) {
                    mChordConsumedKeys.add(k);
                }
                sendFeedback(keyCode, "trigger", chordRule.id, chordRule.consume,
                        chordRule.hapticOverrideJson);
                executeRule(chordRule);
                return chordRule.consume;
            }

            // 3. Sequential combo check (firstKey followed by keyCode within sequenceWindowMs).
            if (mSeqFirstKey != KeyEvent.KEYCODE_UNKNOWN) {
                Rule seqRule = findMatchingSequence(mSeqFirstKey, keyCode, interactive);
                if (seqRule != null) {
                    mSeqFirstKey = KeyEvent.KEYCODE_UNKNOWN;
                    cancelSingleKeyState();
                    sendFeedback(keyCode, "trigger", seqRule.id, seqRule.consume,
                            seqRule.hapticOverrideJson);
                    executeRule(seqRule);
                    return seqRule.consume;
                }
            }

            // 4. Single-key rule lookup with constraint filtering.
            List<Rule> candidates = findEligibleSingleRules(keyCode, interactive);
            if (candidates.isEmpty()) {
                return false;
            }

            if (mDownKey != KeyEvent.KEYCODE_UNKNOWN && mDownKey != keyCode) {
                cancelLongOnly();
            }

            final boolean shouldConsume = anyConsumes(candidates);
            mDownKey = keyCode;
            mDownInteractive = interactive;
            mLongFired = false;
            mActiveLongRule = findRuleByGesture(candidates, "long");

            if (mActiveLongRule != null) {
                mHandler.removeCallbacks(mLongAction);
                mHandler.postDelayed(mLongAction, mActiveLongRule.longPressMs);
            }

            if (mFeedbackEnabled && !"all".equals(mFeedbackTriggerMode)) {
                sendFeedback(keyCode, "down", "", shouldConsume, "");
            }
            return shouldConsume;
        }

        if (down && repeat) {
            if (mChordConsumedKeys.contains(keyCode)) {
                return true;
            }
            return mDownKey == keyCode && anyConsumes(findEligibleSingleRules(keyCode, interactive));
        }

        // ACTION_UP
        mPressedKeyTimes.remove(keyCode);

        if (mChordConsumedKeys.remove(keyCode)) {
            if (mFeedbackEnabled && !"all".equals(mFeedbackTriggerMode)) {
                sendFeedback(keyCode, "up", "", true, "");
            }
            return true;
        }

        if (mDownKey != keyCode) {
            return false;
        }

        mHandler.removeCallbacks(mLongAction);
        mHandler.removeCallbacks(mRepeatAction);
        final boolean longFired = mLongFired;
        final boolean wasInteractive = mDownInteractive;
        mDownKey = KeyEvent.KEYCODE_UNKNOWN;
        mLongFired = false;
        mActiveLongRule = null;

        List<Rule> candidates = findEligibleSingleRules(keyCode, wasInteractive);
        final boolean shouldConsume = anyConsumes(candidates);

        if (mFeedbackEnabled && !"all".equals(mFeedbackTriggerMode)) {
            sendFeedback(keyCode, "up", "", shouldConsume, "");
        }

        if (longFired) {
            return shouldConsume;
        }

        // Record as potential first key of a sequential combo.
        if (hasSequenceStartingWith(keyCode, wasInteractive)) {
            mSeqFirstKey = keyCode;
            mSeqFirstAt = SystemClock.uptimeMillis();
        }

        Rule doubleRule = findRuleByGesture(candidates, "double");
        Rule tripleRule = findRuleByGesture(candidates, "triple");
        Rule shortRule = findRuleByGesture(candidates, "short");

        if (doubleRule != null || tripleRule != null) {
            final long now = SystemClock.uptimeMillis();
            final long window = tripleRule != null ? tripleRule.doubleTapMs : doubleRule.doubleTapMs;
            if (mTapKey == keyCode && (now - mLastTapAt) <= window) {
                mTapCount++;
            } else {
                mTapCount = 1;
            }
            mTapKey = keyCode;
            mTapInteractive = wasInteractive;
            mLastTapAt = now;
            mHandler.removeCallbacks(mTapCommitAction);

            if (tripleRule != null && mTapCount >= 3) {
                mTapCount = 0;
                mTapKey = KeyEvent.KEYCODE_UNKNOWN;
                triggerRule(tripleRule, keyCode);
                return shouldConsume;
            }
            if (tripleRule == null && doubleRule != null && mTapCount >= 2) {
                mTapCount = 0;
                mTapKey = KeyEvent.KEYCODE_UNKNOWN;
                triggerRule(doubleRule, keyCode);
                return shouldConsume;
            }
            mHandler.postDelayed(mTapCommitAction, window);
            return shouldConsume;
        }

        if (shortRule != null) {
            triggerRule(shortRule, keyCode);
        }
        return shouldConsume;
    }

    private void fireLong() {
        final Rule rule = mActiveLongRule;
        final int keyCode = mDownKey;
        if (rule == null || keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return;
        }
        mLongFired = true;
        mTapCount = 0;
        mTapKey = KeyEvent.KEYCODE_UNKNOWN;
        mHandler.removeCallbacks(mTapCommitAction);
        triggerRule(rule, keyCode);
        if (rule.repeatOnHold) {
            mHandler.postDelayed(mRepeatAction, Math.max(50L, rule.repeatIntervalMs));
        }
    }

    private void fireRepeat() {
        final Rule rule = mActiveLongRule;
        final int keyCode = mDownKey;
        if (rule == null || keyCode == KeyEvent.KEYCODE_UNKNOWN || !mLongFired) {
            return;
        }
        sendFeedback(keyCode, "repeat", rule.id, rule.consume, rule.hapticOverrideJson);
        executeRule(rule);
        if (rule.repeatOnHold) {
            mHandler.postDelayed(mRepeatAction, Math.max(50L, rule.repeatIntervalMs));
        }
    }

    private void commitPendingTap() {
        final int key = mTapKey;
        final int count = mTapCount;
        final boolean interactive = mTapInteractive;
        mTapKey = KeyEvent.KEYCODE_UNKNOWN;
        mTapCount = 0;
        if (key == KeyEvent.KEYCODE_UNKNOWN || count <= 0) {
            return;
        }
        List<Rule> candidates = findEligibleSingleRules(key, interactive);
        Rule chosen = null;
        if (count >= 3) {
            chosen = findRuleByGesture(candidates, "triple");
        }
        if (chosen == null && count >= 2) {
            chosen = findRuleByGesture(candidates, "double");
        }
        if (chosen == null) {
            chosen = findRuleByGesture(candidates, "short");
        }
        if (chosen != null) {
            triggerRule(chosen, key);
        }
    }

    private void cancelLongOnly() {
        mHandler.removeCallbacks(mLongAction);
        mHandler.removeCallbacks(mRepeatAction);
        if (mDownKey != KeyEvent.KEYCODE_UNKNOWN) {
            sendFeedback(mDownKey, "up", "", false, "");
        }
        mDownKey = KeyEvent.KEYCODE_UNKNOWN;
        mLongFired = false;
        mActiveLongRule = null;
    }

    private void cancelSingleKeyState() {
        cancelLongOnly();
        mHandler.removeCallbacks(mTapCommitAction);
        mTapKey = KeyEvent.KEYCODE_UNKNOWN;
        mTapCount = 0;
    }

    private void triggerRule(Rule rule, int keyCode) {
        sendFeedback(keyCode, "trigger", rule.id, rule.consume, rule.hapticOverrideJson);
        executeRule(rule);
    }

    private Rule findMatchingChord(boolean interactive) {
        if (mPressedKeyTimes.size() < 2) {
            return null;
        }
        for (Rule r : mRules) {
            if (!r.enabled || !"chord".equals(r.gesture) || r.keys.length < 2) {
                continue;
            }
            long minDown = Long.MAX_VALUE;
            long maxDown = Long.MIN_VALUE;
            boolean allDown = true;
            for (int k : r.keys) {
                Long t = mPressedKeyTimes.get(k);
                if (t == null) {
                    allDown = false;
                    break;
                }
                if (t < minDown) minDown = t;
                if (t > maxDown) maxDown = t;
            }
            if (allDown && (maxDown - minDown) <= r.comboWindowMs
                    && matchesConstraints(r, interactive)) {
                return r;
            }
        }
        return null;
    }

    private Rule findMatchingSequence(int firstKey, int secondKey, boolean interactive) {
        final long elapsed = SystemClock.uptimeMillis() - mSeqFirstAt;
        for (Rule r : mRules) {
            if (!r.enabled || !"sequence".equals(r.gesture) || r.keys.length < 2) {
                continue;
            }
            if (r.keys[0] == firstKey && r.keys[1] == secondKey
                    && elapsed <= r.sequenceWindowMs
                    && matchesConstraints(r, interactive)) {
                return r;
            }
        }
        return null;
    }

    private boolean hasSequenceStartingWith(int firstKey, boolean interactive) {
        for (Rule r : mRules) {
            if (r.enabled && "sequence".equals(r.gesture) && r.keys.length >= 2
                    && r.keys[0] == firstKey && matchesConstraints(r, interactive)) {
                return true;
            }
        }
        return false;
    }

    private List<Rule> findEligibleSingleRules(int keyCode, boolean interactive) {
        List<Rule> out = new ArrayList<>();
        for (Rule r : mRules) {
            if (!r.enabled) continue;
            if ("chord".equals(r.gesture) || "sequence".equals(r.gesture)) continue;
            if (r.keyCode == keyCode && matchesConstraints(r, interactive)) {
                out.add(r);
            }
        }
        return out;
    }

    private static Rule findRuleByGesture(List<Rule> rules, String gesture) {
        for (Rule r : rules) {
            if (gesture.equals(r.gesture)) {
                return r;
            }
        }
        return null;
    }

    private static boolean anyConsumes(List<Rule> rules) {
        for (Rule r : rules) {
            if (r.consume) return true;
        }
        return false;
    }

    private boolean matchesConstraints(Rule r, boolean interactive) {
        if ("on".equals(r.screenMode) && !interactive) {
            return false;
        }
        if ("off".equals(r.screenMode) && interactive) {
            return false;
        }
        if (!"any".equals(r.mediaMode)) {
            AudioManager am = mContext.getSystemService(AudioManager.class);
            boolean playing = am != null && am.isMusicActive();
            if ("playing".equals(r.mediaMode) && !playing) return false;
            if ("not_playing".equals(r.mediaMode) && playing) return false;
        }
        if (!"any".equals(r.callMode)) {
            TelecomManager tm = mContext.getSystemService(TelecomManager.class);
            boolean inCall = tm != null && tm.isInCall();
            if ("allow".equals(r.callMode) && !inCall) return false;
            if ("block".equals(r.callMode) && inCall) return false;
        }
        if (!"any".equals(r.pkgMode) && !r.packages.isEmpty()) {
            String topPkg = getTopForegroundPackage();
            boolean inList = topPkg != null && r.packages.contains(topPkg);
            if ("include".equals(r.pkgMode) && !inList) return false;
            if ("exclude".equals(r.pkgMode) && inList) return false;
        }
        return true;
    }

    private String getTopForegroundPackage() {
        try {
            List<ActivityManager.RunningTaskInfo> tasks =
                    ActivityTaskManager.getService().getTasks(
                            1, false, false, android.view.Display.INVALID_DISPLAY);
            if (tasks != null && !tasks.isEmpty()) {
                ComponentName top = tasks.get(0).topActivity;
                if (top != null) {
                    return top.getPackageName();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to query top activity", e);
        }
        return null;
    }

    private void executeRule(Rule rule) {
        long cumulativeDelay = 0L;
        for (ActionStep step : rule.actions) {
            cumulativeDelay += Math.max(0L, step.delayMs);
            final ActionStep captured = step;
            if (cumulativeDelay == 0L) {
                executeStep(captured);
            } else {
                mHandler.postDelayed(() -> executeStep(captured), cumulativeDelay);
            }
        }
    }

    private void executeStep(ActionStep step) {
        if (step == null || step.type == null) return;
        try {
            switch (step.type) {
                case "none":
                    break;
                case "media_next":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_NEXT);
                    break;
                case "media_prev":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    break;
                case "media_play":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                    break;
                case "media_mute":
                    toggleMediaMute();
                    break;
                case "volume_up":
                    adjustVolume(AudioManager.ADJUST_RAISE);
                    break;
                case "volume_down":
                    adjustVolume(AudioManager.ADJUST_LOWER);
                    break;
                case "brightness_up":
                    adjustBrightness(+0.08f);
                    break;
                case "brightness_down":
                    adjustBrightness(-0.08f);
                    break;
                case "ringer_cycle":
                    cycleRingerMode();
                    break;
                case "ringer_silent":
                    setRingerMode(AudioManager.RINGER_MODE_SILENT);
                    break;
                case "ringer_vibrate":
                    setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
                    break;
                case "ringer_normal":
                    setRingerMode(AudioManager.RINGER_MODE_NORMAL);
                    break;
                case "launch":
                    launchPackage(step.arg);
                    break;
                case "deep_link":
                    launchDeepLink(step.arg);
                    break;
                case "assistant":
                    launchAssistant(step.arg);
                    break;
                case "lock_screen":
                    lockScreen();
                    break;
                case "back":
                    injectKey(KeyEvent.KEYCODE_BACK);
                    break;
                case "home":
                    injectKey(KeyEvent.KEYCODE_HOME);
                    break;
                case "recents":
                    injectKey(KeyEvent.KEYCODE_APP_SWITCH);
                    break;
                case "last_app":
                    switchToLastApp();
                    break;
                case "split_screen":
                    toggleSplitScreen();
                    break;
                case "freeform":
                    launchTopAppInFreeform();
                    break;
                case "key":
                    injectKey(Integer.parseInt(step.arg.trim()));
                    break;
                case "broadcast":
                    sendCustomBroadcast(step.arg);
                    break;
                case "intent":
                    launchParsedIntent(step.arg);
                    break;
                case "shell":
                    runShellCommand(step.arg);
                    break;
                // Actions delegated to SystemUI
                case "qs_tile":
                case "shortcut":
                case "screenshot":
                case "screenshot_partial":
                case "power_menu":
                case "expand_notifications":
                case "expand_qs":
                    forwardToSystemUi(step.type, step.arg);
                    break;
                default:
                    Log.w(TAG, "unknown action " + step.type);
            }
        } catch (Exception e) {
            Log.w(TAG, "action failed: " + step.type, e);
        }
    }

    private void forwardToSystemUi(String actionType, String arg) {
        Intent intent = new Intent(ACTION_KEY_ACTION);
        intent.setPackage(PKG_SYSTEMUI);
        intent.putExtra("action_type", actionType);
        intent.putExtra("action_arg", arg != null ? arg : "");
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void switchToLastApp() {
        try {
            List<ActivityManager.RunningTaskInfo> tasks =
                    ActivityTaskManager.getService().getTasks(
                            2, false, false, android.view.Display.INVALID_DISPLAY);
            if (tasks != null && tasks.size() >= 2) {
                ActivityManager am = mContext.getSystemService(ActivityManager.class);
                if (am != null) {
                    am.moveTaskToFront(tasks.get(1).taskId, 0);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "switchToLastApp failed", e);
        }
    }

    private void toggleSplitScreen() {
        try {
            StatusBarManagerInternal sbmi =
                    LocalServices.getService(StatusBarManagerInternal.class);
            if (sbmi != null) {
                Method m = sbmi.getClass().getMethod("toggleSplitScreen");
                m.invoke(sbmi);
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "toggleSplitScreen via StatusBarManagerInternal failed, delegating", e);
        }
        forwardToSystemUi("split_screen", "");
    }

    private void launchTopAppInFreeform() {
        try {
            List<ActivityManager.RunningTaskInfo> tasks =
                    ActivityTaskManager.getService().getTasks(
                            1, false, false, android.view.Display.INVALID_DISPLAY);
            if (tasks == null || tasks.isEmpty()) return;
            Intent baseIntent = tasks.get(0).baseIntent;
            if (baseIntent == null) return;
            Intent launch = new Intent(baseIntent);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM);
            mContext.startActivityAsUser(launch, opts.toBundle(), UserHandle.CURRENT);
        } catch (Exception e) {
            Log.w(TAG, "launchTopAppInFreeform failed", e);
        }
    }

    private void dispatchMedia(int keyCode) {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) return;
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
    }

    private void toggleMediaMute() {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) return;
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE,
                AudioManager.FLAG_SHOW_UI);
    }

    private void adjustVolume(int direction) {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) return;
        am.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE,
                AudioManager.FLAG_SHOW_UI);
    }

    private void adjustBrightness(float delta) {
        try {
            int cur = Settings.System.getIntForUser(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, 128, UserHandle.USER_CURRENT);
            int next = Math.max(1, Math.min(255, cur + Math.round(delta * 255f)));
            Settings.System.putIntForUser(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, next, UserHandle.USER_CURRENT);
        } catch (Exception e) {
            Log.w(TAG, "adjustBrightness failed", e);
        }
    }

    private void cycleRingerMode() {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) return;
        int next;
        switch (am.getRingerModeInternal()) {
            case AudioManager.RINGER_MODE_NORMAL:
                next = AudioManager.RINGER_MODE_VIBRATE;
                break;
            case AudioManager.RINGER_MODE_VIBRATE:
                next = AudioManager.RINGER_MODE_SILENT;
                break;
            default:
                next = AudioManager.RINGER_MODE_NORMAL;
                break;
        }
        am.setRingerModeInternal(next);
        forwardToSystemUi("ringer_banner", String.valueOf(next));
    }

    private void setRingerMode(int mode) {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am != null) {
            am.setRingerModeInternal(mode);
        }
    }

    private void launchPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        Intent intent = mContext.getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) {
            Log.w(TAG, "no launch intent for " + pkg);
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mContext.startActivityAsUser(intent, UserHandle.CURRENT);
    }

    private void launchDeepLink(String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) return;
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mContext.startActivityAsUser(intent, UserHandle.CURRENT);
    }

    private void launchAssistant(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            launchPackage(pkg);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VOICE_COMMAND);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            mContext.startActivityAsUser(intent, UserHandle.CURRENT);
        } catch (Exception e) {
            Intent assist = new Intent(Intent.ACTION_ASSIST);
            assist.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivityAsUser(assist, UserHandle.CURRENT);
        }
    }

    private void lockScreen() {
        PowerManager pm = mContext.getSystemService(PowerManager.class);
        if (pm != null) {
            pm.goToSleep(SystemClock.uptimeMillis(), PowerManager.GO_TO_SLEEP_REASON_POWER_BUTTON, 0);
        }
    }

    private void injectKey(int keyCode) {
        try {
            InputManager im = mContext.getSystemService(InputManager.class);
            if (im == null) return;
            final long now = SystemClock.uptimeMillis();
            im.injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0),
                    InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
            im.injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0),
                    InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Exception e) {
            Log.w(TAG, "inject failed", e);
        }
    }

    private void sendCustomBroadcast(String arg) {
        if (arg == null || arg.isEmpty()) return;
        Intent intent = new Intent(arg.trim());
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void launchParsedIntent(String uriSpec) {
        if (uriSpec == null || uriSpec.isEmpty()) return;
        try {
            Intent intent = Intent.parseUri(uriSpec, Intent.URI_INTENT_SCHEME);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivityAsUser(intent, UserHandle.CURRENT);
        } catch (Exception e) {
            Log.w(TAG, "launchParsedIntent failed: " + uriSpec, e);
        }
    }

    private void runShellCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return;
        mShellExecutor.execute(() -> {
            Process proc = null;
            try {
                proc = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
                proc.waitFor(8, TimeUnit.SECONDS);
            } catch (Exception e) {
                Log.w(TAG, "shell action failed: " + cmd, e);
            } finally {
                if (proc != null) proc.destroy();
            }
        });
    }

    private void broadcastRecordedKey(KeyEvent event) {
        Intent intent = new Intent(ACTION_KEY_RECORDED);
        intent.setPackage(PKG_SETTINGS);
        intent.putExtra("keycode", event.getKeyCode());
        intent.putExtra("scancode", event.getScanCode());
        intent.putExtra("device_id", event.getDeviceId());
        InputDevice dev = event.getDevice();
        intent.putExtra("device_name", dev != null ? dev.getName() : "");
        intent.putExtra("key_label", KeyEvent.keyCodeToString(event.getKeyCode()));
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void sendFeedback(
            int keyCode, String phase, String ruleId, boolean consumed, String hapticOverrideJson) {
        if (!mFeedbackEnabled && (hapticOverrideJson == null || hapticOverrideJson.isEmpty())) {
            return;
        }
        Intent intent = new Intent(ACTION_FEEDBACK);
        intent.setPackage(PKG_SYSTEMUI);
        intent.putExtra("keycode", keyCode);
        intent.putExtra("phase", phase);
        intent.putExtra("rule_id", ruleId != null ? ruleId : "");
        intent.putExtra("consumed", consumed);
        if (hapticOverrideJson != null && !hapticOverrideJson.isEmpty()) {
            intent.putExtra("haptic_override", hapticOverrideJson);
        }
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void loadConfigIfNeeded() {
        final long now = SystemClock.uptimeMillis();
        if (mConfigAt != 0L && (now - mConfigAt) < CACHE_MS) {
            return;
        }
        mConfigAt = now;
        mRules.clear();
        mMasterEnabled = true;
        mFeedbackEnabled = false;
        mFeedbackTriggerMode = "mapped_only";
        try {
            String raw = Settings.Secure.getStringForUser(
                    mContext.getContentResolver(), SETTING_CONFIG, UserHandle.USER_CURRENT);
            if (raw == null || raw.isEmpty()) {
                return;
            }
            JSONObject root = new JSONObject(raw);
            mMasterEnabled = root.optBoolean("enabled", true);
            JSONObject visual = root.optJSONObject("visual");
            if (visual != null) {
                mFeedbackEnabled = visual.optBoolean("enabled", false);
                mFeedbackTriggerMode = visual.optString("triggerMode", "mapped_only");
            } else {
                mFeedbackEnabled = root.optBoolean("feedback", false);
                mFeedbackTriggerMode = mFeedbackEnabled ? "mapped_only" : "off";
            }
            JSONObject haptics = root.optJSONObject("haptics");
            if (haptics != null && haptics.optBoolean("enabled", false)) {
                mFeedbackEnabled = true;
            }

            JSONArray rules = root.optJSONArray("rules");
            if (rules == null) {
                return;
            }
            for (int i = 0; i < rules.length(); i++) {
                JSONObject o = rules.optJSONObject(i);
                if (o == null) continue;
                Rule r = parseRule(o, i);
                if (r != null) {
                    mRules.add(r);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "bad keymap config", e);
            mRules.clear();
        }
    }

    private static Rule parseRule(JSONObject o, int index) {
        Rule r = new Rule();
        r.id = o.optString("id", "rule_" + index);
        r.enabled = o.optBoolean("enabled", true);
        r.gesture = o.optString("gesture", "short");
        r.longPressMs = Math.max(150L, Math.min(3000L, o.optLong("longPressMs", DEFAULT_LONG_PRESS_MS)));
        r.doubleTapMs = Math.max(120L, Math.min(1000L, o.optLong("doubleTapMs", DEFAULT_DOUBLE_TAP_MS)));
        r.repeatOnHold = o.optBoolean("repeatOnHold", false);
        r.repeatIntervalMs = Math.max(50L, Math.min(2000L,
                o.optLong("repeatIntervalMs", DEFAULT_REPEAT_INTERVAL_MS)));
        r.comboWindowMs = Math.max(50L, Math.min(1000L,
                o.optLong("comboWindowMs", DEFAULT_COMBO_WINDOW_MS)));
        r.sequenceWindowMs = Math.max(150L, Math.min(2000L,
                o.optLong("sequenceWindowMs", DEFAULT_SEQUENCE_WINDOW_MS)));
        r.consume = o.optBoolean("consume", true);

        JSONArray keysArr = o.optJSONArray("keys");
        if (keysArr != null && keysArr.length() > 0) {
            r.keys = new int[keysArr.length()];
            for (int j = 0; j < keysArr.length(); j++) {
                r.keys[j] = keysArr.optInt(j, KeyEvent.KEYCODE_UNKNOWN);
            }
            r.keyCode = r.keys[0];
        } else {
            r.keyCode = o.optInt("key", KeyEvent.KEYCODE_UNKNOWN);
            if (r.keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                r.keys = new int[]{r.keyCode};
            }
        }
        if (r.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return null;
        }

        JSONObject cond = o.optJSONObject("conditions");
        if (cond != null) {
            r.screenMode = cond.optString("screen", "any");
            r.mediaMode = cond.optString("media", "any");
            r.callMode = cond.optString("inCall", "any");
            r.pkgMode = cond.optString("pkgMode", "any");
            JSONArray pkgs = cond.optJSONArray("packages");
            if (pkgs != null) {
                for (int j = 0; j < pkgs.length(); j++) {
                    String p = pkgs.optString(j, "").trim();
                    if (!p.isEmpty()) r.packages.add(p);
                }
            }
        }

        JSONArray actionsArr = o.optJSONArray("actions");
        if (actionsArr != null && actionsArr.length() > 0) {
            for (int j = 0; j < actionsArr.length(); j++) {
                JSONObject ao = actionsArr.optJSONObject(j);
                if (ao == null) continue;
                ActionStep step = new ActionStep();
                step.type = ao.optString("type", "none");
                step.arg = ao.optString("arg", "");
                step.delayMs = ao.optLong("delayMs", 0L);
                r.actions.add(step);
            }
        } else {
            ActionStep step = new ActionStep();
            step.type = o.optString("action", "none");
            step.arg = o.optString("arg", "");
            step.delayMs = 0L;
            r.actions.add(step);
        }

        JSONObject hapticOv = o.optJSONObject("hapticOverride");
        if (hapticOv != null) {
            r.hapticOverrideJson = hapticOv.toString();
        }
        return r;
    }
}
