# ytm-rs 0.5.2 for Android

This is an unofficial Android port of [grapedjuice/aeri v0.5.2](https://github.com/grapedjuice/aeri/tree/v0.5.2) (formerly `grapedjuice/ytm-rs`), keeping the **YTM / ytm-rs** app name and icon. It uses Android NativeActivity and the upstream Rust audio engine and service integrations. The APK targets ARM64 devices with Android 8 or later. Its package ID remains `org.ytmrs.android` so existing `ytm-rs` Android installs upgrade in place cleanly without losing data.

## Android build 0.5.2-android.1

- **Rebased on Upstream 0.5.2 (from 0.3.3):** Full parity with upstream 0.5.2 while keeping the **YTM** branding & icon — gapless playback, Audio FX (Bass boost, Reverb, Stereo/Crossfeed, Limiter), Listening History & Recap share cards, Theme Store & per-surface styling, redesigned Settings modal, Now Playing **Related** tab, **New Releases** bell & page, lyrics search, deep-link support (`ytm-rs://`, `aeri://`, `music.youtube.com`, `youtu.be`), and updated Better Lyrics / Unison / LRCLib / NetEase providers.
- **Android Bug Scan & Fixes:** Kept all Android port fixes intact (always-ready background playback & stall watchdog, pull-to-refresh without a top refresh button, fixed horizontal shelf touch scrolling without colliding with upstream desktop `shelf_drag`, hidden desktop-only Settings tabs & output-device controls, Discord Rich Presence, Android PiP & MediaSession custom actions) and fixed Android touch/IME gaps across the new 0.5.2 surfaces (horizontal swiping in Now Playing → Related, vertical touch scroll in Recap Share & filterable dropdowns, native Android IME prompts in dropdown filter & Discord presence input, native clipboard copy in Settings → About, and Android-safe download/export paths).

## Android build 0.3.3-android.23

- **Pull-to-Refresh & Cleaner Header:** Removed the top refresh button from the mobile Home header and subpage top bars and replaced it with native Android-style **pull-to-refresh** — drag downward from the top of Home, Explore, Moods, Search, Albums, Playlists, Artists, or Library to show a circular refresh indicator and reload on release.
- **Horizontal Shelf Touch Scrolling Fixed Everywhere:** Fixed a layout height collapse in `h_scroll` where horizontal shelves positioned below the first screenful (such as *Covers and remixes*, *Trending songs for you*, and lower shelves on Home, Moods, Artist, Explore, and Search pages) registered a zero-height hit region and ignored right-to-left swipes.

## Android build 0.3.3-android.22

- **Touch & Mobile Layout Polish:** Disabled desktop mouse `row_drag` grips on Android so touch drags and taps over song rows (Artist Top songs, Search, Albums, Playlists) never interfere with scrolling; widened multi-pass frame tolerance in `touch_scroll` so horizontal shelf swipes always register reliably; hid desktop `< >` shelf scroll arrows on Android phones; made the Artist `Show all` pill compact on narrow phone screens; and renamed Settings → General's "Window" section to "App" (with device-appropriate wording).

## Android build 0.3.3-android.21

- **Always-Ready Background Playback & Resume:** Eliminated dead Play/Pause taps after pausing or sitting in the background — `AudioCmd::Resume` and `toggle()` now automatically reload an expired, stopped, or stalled stream at your exact paused timestamp; added an output-device retry loop and 1.5 s AAudio stall watchdog that automatically reopens silently disconnected audio streams; upgraded `PlaybackService` with `START_STICKY`, 60-minute paused foreground retention, API 29+ `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`, non-aborting background resume, `onResume` MediaSession re-sync, and a one-tap **Keep ready in background** (Unrestricted battery) control in **Settings → Playback**.
- **YouTube Music & Windows Feature Parity:** Added a **Sleep Timer** (`15m`, `30m`, `45m`, `1h`, and `End of track` with live countdown in Now Playing and the `⋯` menu), YouTube Music-style Now Playing horizontal quick-action pills (**Dislike**, **Save**, **Download/Saved**, **Share**, **Radio**, **Sleep**, **Speed**, **PiP**) plus swipe-left/right on artwork to skip tracks, **Android Picture-in-Picture** for music videos (with auto-enter on home swipe and native Prev/Play-Pause/Next `RemoteAction` buttons), **MediaSession custom actions** (**Like/Unlike**, **Shuffle**, **Repeat**) on the lock screen & notification media card, **Voice Search** microphone button in the search bar, touch **Move up / Move down** reordering in owned playlists, a **Flat** EQ reset button, single-tap lyrics timing reset, an in-app **GitHub Updates** checker in **Settings → About**, and native Android IME prompts on the remaining custom accent hex and Spotify transfer text inputs.
- **Discord Rich Presence Restored:** Re-bundled the Discord Social SDK (`classes2.dex` + `libdiscord_partner_sdk.so` + `libytm_discord.so` for both `arm64-v8a` and `x86_64`) so **Settings → Connections → Discord** works out of the box.

## Android build 0.3.3-android.20

- **Notifications, Lock Screen & Audio Focus:** Added Android 13+ `POST_NOTIFICATIONS` permission, monochrome status bar notification icon, off-main-thread 512 px artwork decoding, volume ducking on notifications/navigation prompts instead of full pause, real playback speed and buffering states on `MediaSession`, background notification foreground-service promotion after paused detach, refreshed 4-hour WakeLock + Wi-Fi lock, foreground headset/Bluetooth media keys, and fixed audio focus deadlock on explicit Play.
- **Crashes & Lifecycle:** Fixed Android exit-while-suspended panic in `eframe`, expanded `configChanges` so split-screen/font-scale changes keep playback alive, prevented integer underflow and reduced RAM in on-device lyrics alignment, stopped holding the JNI activity mutex across blocking calls, wrapped JNI callbacks in `catch_unwind`, and added KeyStore invalidation recovery.
- **Sign-In, Native IME & Platform Bridges:** Fixed Google/Spotify WebView sign-in (`403 disallowed_useragent`, third-party cookies, Back navigation, `intent://` handling) and Turnstile lyrics verification timeout/hooks; added IME window insets and native Android text-input prompts across playlists, comments, Jam, Find, and Settings; improved Search dialog (pre-fill, no suggestion flicker, `↖` insert, long-press delete recent, cutout insets); implemented real Android clipboard copy, Last.fm browser sign-in, video keep-screen-on, `.webm`/`.m4a` export MIME detection, upload cache cleanup, and YouTube Music / Jam deep-link & Share target handling.
- **Mobile UI & Windows/YTM Parity:** Made Library tabs (including Downloads, History, Podcasts, Uploads) and action toolbars wrap cleanly on phones; stacked narrow Settings/Jam rows to eliminate text overlap; fixed Artist hero wrapping/BiDi; added kinetic fling momentum to synced lyrics; upgraded phone Now Playing (consistent control positioning across tabs, direct Like button, clickable artist link, swipe-down to dismiss, larger seek target, no duplicate video title, enabled on-device Whisper transcription); added buffering spinner, drag preview, and swipe-up on the mini-player; added touch Queue remove and move-up controls + tap-outside queue scrim; synced light/dark Android system bars; hid desktop-only Settings; added `/system/fonts` discovery and wider Unicode fallbacks; and raised Android build optimization to `opt-level = 2`.

## Android build 0.3.3-android.9

- A swipe over a shelf stays on its first axis until release. Touch scrolling stops at release and at content edges.
- Settings shows only the Settings search. In portrait, music search results stack the top result above the song list.

## Android build 0.3.3-android.5

- Portrait albums and playlists use a centered cover and full-width title, with compact action rows and the tracks below.
- Android's window insets keep the search bar, panels, and bottom navigation clear of system bars and display cutouts.
- If the existing lyrics providers return no results, the app checks LRCLIB for a duration-matched entry. On a phone, the Lyrics tab shows a retry action when no lyrics are found.

## Android build 0.3.3-android.4

- Android's Back gesture, navigation button, and physical Back key close app panels or go to the previous page. At the root, Back sends the app to the background.
- The sign-in dialog accepts the soft keyboard and resizes when it opens.
- The player remembers playback across a temporary audio-focus interruption and resumes when Android restores focus. Pausing explicitly cancels automatic resume.

## Android build 0.3.3-android.3

- An Android swipe can scroll a horizontal shelf and its vertical page at the same time. A swipe stays with the shelf where it started.
- Vertical lists accept touch drags immediately, and synced lyrics can be dragged up and down.

## Android build 0.3.3-android.2

- Portrait Now Playing has artwork, track details, a seek bar, centered controls, and touch tabs for the track, lyrics, queue, and comments.
- Noto Sans Arabic is bundled for Arabic titles, artists, and lyrics. The app's interface labels remain in English.
- Search uses Android keyboard input, suggestions from the existing backend, and recent queries stored on the device. Recent searches can be cleared in the dialog.
- Export to Files is available in a downloaded track's menu. The app's offline copy stays in app storage.
- Sign-in dialogs show loading and failure feedback and provide Retry. Embedded sign-in depends on the provider accepting Android WebView.
- The Android playback service handles audio focus and headphone disconnection. The native event loop services the playback queue and media callbacks even when the Android surface is suspended.

Desktop tray, global keyboard shortcuts, and update installation have no implementation in this port. Lock-screen playback, live sign-in, and Android UI behavior still need device testing.

The original license is in `LICENSE`.

## Build

Build on x86-64 Linux with the Rust toolchain pinned by the dependency requirements, Android SDK platform 35, Build Tools 35.0.1, NDK 28.2.13676358, Java JDK 17 or later, and Zip. Install the Android Rust targets you build for.

```bash
rustup target add aarch64-linux-android x86_64-linux-android
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_KEYSTORE=/path/to/signing-keystore
export ANDROID_KEY_ALIAS=your-key-alias
android/build-apk.sh
```

The APK is built for `arm64-v8a` only, which covers every current phone. Add the
emulator ABI with `ANDROID_ABIS="arm64-v8a x86_64" android/build-apk.sh` (or
`--abi arm64-v8a --abi x86_64` with `build-apk.py`).

The on-device lyric models (wav2vec2 timing, ~95 MB, and Whisper base, ~60 MB) are
not bundled. The app downloads each one the first time it is needed, only on an
unmetered network, checks its SHA-256 and keeps it in the app's data directory
(`src/android/models.rs`). `build-apk.py` bundles Discord Rich Presence from its prebuilt folder; pass `--no-discord` to leave it out.

APK signing prompts for the keystore password by default. The preview signing key is excluded from this source package.

### Discord listening activity

To include Rich Presence, set `DISCORD_ANDROID_AAR` to the absolute path of
`discord_partner_sdk.aar` from Discord Social SDK 1.10 or later. Set
`DISCORD_APPLICATION_ID` to the public Application ID from Discord Developer
Portal. The source package excludes the SDK. The build includes both Android
ABIs from the AAR and strips native debug symbols.

In the app, turn on **Settings → Connections → Discord** while signed in to
the Discord app on the same phone. ytm-rs sends playback details to Discord
while playing and clears the activity when playback pauses or the toggle is
turned off.
