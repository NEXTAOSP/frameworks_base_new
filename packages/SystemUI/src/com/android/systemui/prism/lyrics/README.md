# NEXTAOSP Native Live Lyrics (Lockscreen & Status Bar)

Clean-room, **Apache-2.0**, **zero-hook** native SystemUI live lyrics architecture for NEXTAOSP Android 17.

## Module Overview (`packages/SystemUI/src/com/android/systemui/prism/lyrics/`)

| File | Responsibility |
| :--- | :--- |
| `NextLyricModel.kt` | Data structures (`NextLyricLine`, `NextLyricWord`, `NextTrackInfo`, `NextLyricDocument`, `NextLyricsState`) and `LiveLyricIdentityGuard` (Bluetooth/car lyric-in-title track identity protection) |
| `NextLyricParser.kt` | Dependency-free parser for LRC, bilingual LRC, Enhanced LRC (`<mm:ss.xx>`), YRC, QRC, and TTML (with duet left/right lanes and opening credit cleanup) |
| `PlaybackClockSynchronizer.kt` | Thread-safe playback clock with smooth ±10% slew correction for <600ms drift and immediate snap for seeks/track switches |
| `NextLyricsSettings.kt` | `Settings.Secure` keys (`next_lyrics_*`) and hot-reloading `StateFlow<NextLyricsConfig>` |
| `NextLyricsContract.kt` | Open broadcast contract (`org.nextaosp.lyrics.ACTION_UPDATE` / `ACTION_CLEAR`) supporting raw timed lyrics, structured JSON, single live lines, and confirmed no-lyric clearing |
| `ArtworkPaletteExtractor.kt` | Background album-art dominant/secondary color & lyric glow extractor with LRU cache |
| `NextLyricsRepository.kt` | Central `@SysUISingleton` aggregating open protocol broadcasts, standard notification ticker lyrics (`FLAG_ALWAYS_SHOW_TICKER`), and `MediaSessionManager` playback/metadata/controls |
| `NextLyricsStartable.kt` | `CoreStartable` entrypoint + `NextLyricsRuntime` bridge + `DumpManager` registration |
| `LyricSpringValue.kt` | Zero-dependency spring scalar integrator for 60/120Hz scrolling & transitions |
| `NextLockscreenLyricsCanvasView.kt` | High-FPS Canvas renderer with word-by-word sweep, glow, duet lanes, translations, tap-to-seek, and burn-in-safe AOD single-line mode |
| `NextLockscreenMusicOverlayView.kt` | Immersive lockscreen music/lyrics overlay with album-art ambient glow, Lyrics/Artwork toggle, scrubber & transport controls, and notification-safe compact pill fallback |
| `NextStatusBarLyricView.kt` | Lightweight status bar single-line marquee lyric view implementing `DarkIconDispatcher.DarkReceiver` |
| `NextLyricsHostController.kt` | `@SysUISingleton` controller binding `StatusBarStateController`, `KeyguardStateController`, and `DarkIconDispatcher` |

---

## Minimal Wiring Points (Existing Files)

Because this branch intentionally adds only clean new files to avoid clobbering concurrent VoltageOS / Prism edits, wire the following 4 tiny touchpoints on your local tree:

### 1. Register `CoreStartable` in `SystemUICoreStartableModule.kt`
```kotlin
import com.android.systemui.prism.lyrics.NextLyricsStartable

@Binds
@IntoMap
@ClassKey(NextLyricsStartable::class)
abstract fun bindNextLyricsStartable(impl: NextLyricsStartable): CoreStartable
```

### 2. Forward Notification Tickers in `NotificationListener.java` (zero-hook compatibility with NetEase/QQ/KuGou/Salt)
Inside `onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap)`:
```java
com.android.systemui.prism.lyrics.NextLyricsRuntime.onNotificationPosted(sbn);
```
Inside `onNotificationRemoved(StatusBarNotification sbn, RankingMap rankingMap, int reason)`:
```java
com.android.systemui.prism.lyrics.NextLyricsRuntime.onNotificationRemoved(sbn);
```

### 3. Attach Lockscreen Overlay & Status Bar Slot
- **Lockscreen root** (e.g., `KeyguardRootViewBinder` / `NotificationShadeWindowViewController`):
  ```kotlin
  nextLyricsHostController.attachToLockscreen(lockscreenRootView)
  // Optional: wire shade expansion & notification count for smooth fade / compact pill handoff
  nextLyricsHostController.onShadeExpansionChanged(shadeFraction)
  nextLyricsHostController.onLockscreenNotificationCountChanged(visibleNotifCount)
  ```
- **Status Bar** (e.g., `PhoneStatusBarViewController` / `CollapsedStatusBarFragment` left/center container):
  ```kotlin
  nextLyricsHostController.attachToStatusBar(statusBarLeftContainer)
  ```

### 4. Register `Settings.Secure` Validators (Optional, for Backup/Restore)
Add `NextLyricsSettingsKeys.ALL_KEYS` (`next_lyrics_*`) to `SecureSettingsValidators.java` and expose toggles in your Prism Settings / Lockscreen Studio UI.

---

## Quick Verification via ADB (No Player Required)

Test timed LRC lyrics immediately on a running NEXTAOSP SystemUI build:

```bash
adb shell am broadcast -a org.nextaosp.lyrics.ACTION_UPDATE \
  --es package_name "com.example.music" \
  --es title "Starlight" \
  --es artist "NEXTAOSP" \
  --el duration_ms 180000 \
  --el position_ms 1000 \
  --ez is_playing true \
  --es raw_lyrics "[00:00.00]First line glowing softly
[00:04.00]Second line with synced motion
[00:08.50]Third line fading smoothly"
```

Inspect runtime state (lyrics text is redacted for privacy):
```bash
adb shell dumpsys activity service com.android.systemui/.SystemUIService NextLyricsRepository
```
