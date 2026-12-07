package org.ytmrs.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PlaybackService extends Service {
    static final String UPDATE = "org.ytmrs.android.UPDATE";
    static final String ACTION_LIKE = "org.ytmrs.android.ACTION_LIKE";
    static final String ACTION_SHUFFLE = "org.ytmrs.android.ACTION_SHUFFLE";
    static final String ACTION_REPEAT = "org.ytmrs.android.ACTION_REPEAT";
    static final int STATE_STOPPED = 0;
    static final int STATE_PAUSED = 1;
    static final int STATE_PLAYING = 2;
    static final int STATE_BUFFERING = 3;

    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION = 11;
    private static final int MAX_ART_EDGE = 512;
    private static final long PAUSED_FOREGROUND_TIMEOUT_MS = 60 * 60 * 1000L;
    private static final long WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L;

    private static PlaybackService active;
    private static Intent pendingUpdate;
    private static boolean customLiked;
    private static int customRepeat;

    private MediaSession session;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private boolean focusRequested;
    private boolean focusWaiting;
    private Intent lastUpdate;
    private Notification lastNotification;
    private String artworkUri;
    private Bitmap artwork;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ytm-art-decode");
        t.setDaemon(true);
        return t;
    });
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()) || lastUpdate == null) return;
            int st = lastUpdate.getIntExtra("state", STATE_PAUSED);
            if (st == STATE_PLAYING || st == STATE_BUFFERING) {
                dispatchAction(2, 0);
            }
        }
    };
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean foreground;
    private final Runnable leavePausedForeground = () -> {
        if (!foreground || lastUpdate == null || focusWaiting) return;
        int st = lastUpdate.getIntExtra("state", STATE_PAUSED);
        if (st == STATE_PLAYING || st == STATE_BUFFERING) return;
        stopForeground(STOP_FOREGROUND_DETACH);
        foreground = false;
    };

    private static native void mediaAction(int action, long position);
    private static native void audioFocus(int change);

    @Override public void onCreate() {
        super.onCreate();
        active = this;
        audio = getSystemService(AudioManager.class);
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(this::focusChanged, main).build();
        IntentFilter unplug = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, unplug, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisy, unplug);
        session = new MediaSession(this, "ytm-rs");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { dispatchAction(1, 0); }
            @Override public void onPause() { dispatchAction(2, 0); }
            @Override public void onSkipToNext() { dispatchAction(3, 0); }
            @Override public void onSkipToPrevious() { dispatchAction(4, 0); }
            @Override public void onSeekTo(long position) { mediaAction(5, position); }
            @Override public void onStop() { dispatchAction(6, 0); }
            @Override public void onFastForward() { mediaAction(7, 0); }
            @Override public void onRewind() { mediaAction(8, 0); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if (ACTION_LIKE.equals(action)) mediaAction(10, 0);
                else if (ACTION_SHUFFLE.equals(action)) mediaAction(11, 0);
                else if (ACTION_REPEAT.equals(action)) mediaAction(12, 0);
            }
        });
        session.setSessionActivity(PendingIntent.getActivity(this, 0,
            new Intent(this, PlayerActivity.class), PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Music playback", NotificationManager.IMPORTANCE_LOW));
        PowerManager power = getSystemService(PowerManager.class);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytm-rs:playback");
        wakeLock.setReferenceCounted(false);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            int mode = Build.VERSION.SDK_INT >= 29
                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wifi.createWifiLock(mode, "ytm-rs:stream");
            wifiLock.setReferenceCounted(false);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null) return START_STICKY;
        if (!UPDATE.equals(intent.getAction())) {
            int action = intent.getIntExtra("action", 0);
            if (!foreground && lastNotification != null && (action == 1 || action == 3 || action == 4)) {
                enterForeground(lastNotification);
            }
            dispatchAction(action, 0);
            return START_STICKY;
        }
        // Always apply the freshest update in case a pause/metadata change arrived
        // between startForegroundService() and onStartCommand().
        Intent latest = pendingUpdate != null ? pendingUpdate : intent;
        pendingUpdate = null;
        update(latest);
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Keep the playback service and MediaSession ready in the background so tapping
        // Play from notifications, lock screen, or headphones always works immediately.
        if (lastUpdate == null) {
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    // Called on Android's main thread. Updating the existing service directly also
    // works after the Activity goes into the background.
    static boolean deliver(Intent update) {
        if (active == null) {
            pendingUpdate = update;
            return false;
        }
        pendingUpdate = null;
        active.update(update);
        return true;
    }

    static void clearPending() {
        pendingUpdate = null;
    }

    static void sendAction(int action) {
        if (active != null) {
            active.dispatchAction(action, 0);
        } else {
            mediaAction(action, 0);
        }
    }

    static void updateCustomState(boolean liked, int repeatMode) {
        if (customLiked == liked && customRepeat == repeatMode) return;
        customLiked = liked;
        customRepeat = repeatMode;
        if (active != null && active.lastUpdate != null) {
            active.publishPlaybackState(active.lastUpdate);
        }
    }

    private void dispatchAction(int action, long position) {
        if ((action == 1 || action == 3 || action == 4) && !foreground && lastNotification != null) {
            // Promote during the user's media command, before the native engine reports playing.
            // Never abort playback if Android temporarily defers foreground promotion.
            if (enterForeground(lastNotification)) {
                main.postDelayed(leavePausedForeground, PAUSED_FOREGROUND_TIMEOUT_MS);
            }
        }
        if (action == 1 && focusWaiting) {
            // Explicit Play tap overrides a stale transient focus wait.
            focusWaiting = false;
            focusRequested = false;
        }
        mediaAction(action, position);
        if (action == 2 || action == 6) cancelAutomaticResume();
    }

    static void cancelAutomaticResume() {
        if (active == null || !active.focusWaiting) return;
        PlaybackService service = active;
        service.releaseAudioFocus();
        audioFocus(AudioManager.AUDIOFOCUS_LOSS);
        if (service.lastUpdate != null) {
            service.update(new Intent(service.lastUpdate).putExtra("state", STATE_PAUSED));
        }
    }

    private void focusChanged(int change) {
        if (!focusRequested) return;
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (!focusWaiting) {
                    focusWaiting = true;
                    audioFocus(change);
                    if (lastUpdate != null) update(lastUpdate);
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // Duck volume in Rust without pausing or detaching playback state.
                audioFocus(change);
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                boolean wasWaiting = focusWaiting;
                focusWaiting = false;
                audioFocus(change);
                if (wasWaiting) {
                    // If the engine was manually paused meanwhile, it will stay paused.
                    main.postDelayed(() -> {
                        if (active == this && !focusWaiting && lastUpdate != null) {
                            int st = lastUpdate.getIntExtra("state", STATE_PAUSED);
                            if (st != STATE_PLAYING && st != STATE_BUFFERING) update(lastUpdate);
                        }
                    }, 1500);
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                releaseAudioFocus();
                audioFocus(change);
                if (lastUpdate != null) update(new Intent(lastUpdate).putExtra("state", STATE_PAUSED));
                break;
            default: break;
        }
    }

    private void releaseAudioFocus() {
        focusWaiting = false;
        if (focusRequested) {
            focusRequested = false;
            audio.abandonAudioFocusRequest(focusRequest);
        }
    }

    private boolean enterForeground(Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION, notification);
            }
            foreground = true;
            return true;
        } catch (IllegalStateException | SecurityException error) {
            android.util.Log.w("ytm-rs", "Android deferred foreground promotion", error);
            return false;
        }
    }

    private void requestArtwork(String cover) {
        if (java.util.Objects.equals(cover, artworkUri) && (cover == null || cover.isEmpty() || artwork != null)) {
            return;
        }
        artworkUri = cover;
        if (cover == null || !cover.startsWith("file:")) {
            artwork = null;
            return;
        }
        final String target = cover;
        artExecutor.execute(() -> {
            Bitmap scaled = null;
            try {
                String path = Uri.parse(target).getPath();
                if (path != null) {
                    Bitmap decoded = BitmapFactory.decodeFile(path);
                    if (decoded != null) {
                        int edge = Math.max(decoded.getWidth(), decoded.getHeight());
                        if (edge <= MAX_ART_EDGE) {
                            scaled = decoded;
                        } else {
                            scaled = Bitmap.createScaledBitmap(decoded,
                                Math.max(1, decoded.getWidth() * MAX_ART_EDGE / edge),
                                Math.max(1, decoded.getHeight() * MAX_ART_EDGE / edge), true);
                            if (scaled != decoded) decoded.recycle();
                        }
                    }
                }
            } catch (Exception error) {
                android.util.Log.w("ytm-rs", "Artwork decode failed", error);
            }
            final Bitmap result = scaled;
            main.post(() -> {
                if (active != this || !java.util.Objects.equals(target, artworkUri)) {
                    if (result != null) result.recycle();
                    return;
                }
                if (result == null) {
                    // Don't cache a failed decode permanently in case the file was still being written.
                    artworkUri = null;
                    return;
                }
                artwork = result;
                if (lastUpdate != null) update(lastUpdate);
            });
        });
    }

    private void update(Intent intent) {
        int prevState = lastUpdate != null ? lastUpdate.getIntExtra("state", STATE_PAUSED) : STATE_PAUSED;
        boolean wasActive = prevState == STATE_PLAYING || prevState == STATE_BUFFERING;
        lastUpdate = intent;

        int state = intent.getIntExtra("state", STATE_PAUSED);
        boolean requested = state == STATE_PLAYING || state == STATE_BUFFERING;
        boolean playing = state == STATE_PLAYING && !focusWaiting;
        boolean buffering = state == STATE_BUFFERING && !focusWaiting;
        boolean pauseButton = playing || buffering || focusWaiting;
        float speed = intent.getFloatExtra("speed", 1.0f);
        if (!Float.isFinite(speed) || speed <= 0f) speed = 1.0f;

        String title = intent.getStringExtra("title");
        String artist = intent.getStringExtra("artist");
        String album = intent.getStringExtra("album");
        String cover = intent.getStringExtra("cover");
        requestArtwork(cover);

        android.media.MediaMetadata.Builder metadata = new android.media.MediaMetadata.Builder()
            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(android.media.MediaMetadata.METADATA_KEY_ALBUM, album);
        long duration = intent.getLongExtra("duration", -1);
        if (duration >= 0) metadata.putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, duration);
        Bitmap bitmap = artwork;
        if (bitmap != null && !bitmap.isRecycled()) {
            metadata.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, bitmap)
                .putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, bitmap)
                .putBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON, bitmap);
        }
        session.setMetadata(metadata.build());
        publishPlaybackState(intent);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_music).setContentTitle(title).setContentText(artist)
            .setContentIntent(session.getController().getSessionActivity())
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOnlyAlertOnce(true).setOngoing(playing || buffering)
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", 4, true))
            .addAction(action(pauseButton ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                pauseButton ? "Pause" : "Play", pauseButton ? 2 : 1, !pauseButton))
            .addAction(action(android.R.drawable.ic_media_next, "Next", 3, true))
            .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        if (bitmap != null && !bitmap.isRecycled()) builder.setLargeIcon(bitmap);
        Notification notification = builder.build();
        lastNotification = notification;

        if (requested || focusWaiting) {
            main.removeCallbacks(leavePausedForeground);
            if (!enterForeground(notification)) {
                // Keep the notification visible and allow playback to proceed even if
                // Android temporarily denied foreground promotion while resuming in background.
                getSystemService(NotificationManager.class).notify(NOTIFICATION, notification);
            }
            if (!focusRequested && requested) {
                int result = audio.requestAudioFocus(focusRequest);
                focusRequested = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    || result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
                if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                    focusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
                    return;
                }
                if (!focusRequested) {
                    audioFocus(AudioManager.AUDIOFOCUS_LOSS);
                    update(new Intent(intent).putExtra("state", STATE_PAUSED));
                    return;
                }
            }
        } else {
            releaseAudioFocus();
            // Keep the session available for a follow-up Play command from the launcher.
            // The paused player releases both audio focus and the wake lock.
            if (foreground && wasActive) {
                main.removeCallbacks(leavePausedForeground);
                main.postDelayed(leavePausedForeground, PAUSED_FOREGROUND_TIMEOUT_MS);
            }
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification);
        }

        if ((playing || buffering) && focusRequested) {
            // Refresh the timeout on every update so continuous playback past 4 hours stays awake.
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } else {
            if (wakeLock.isHeld()) wakeLock.release();
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        }
    }

    private void publishPlaybackState(Intent intent) {
        int state = intent.getIntExtra("state", STATE_PAUSED);
        boolean playing = state == STATE_PLAYING && !focusWaiting;
        boolean buffering = state == STATE_BUFFERING && !focusWaiting;
        float speed = intent.getFloatExtra("speed", 1.0f);
        if (!Float.isFinite(speed) || speed <= 0f) speed = 1.0f;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE |
            PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO |
            PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_STOP;
        int pbState;
        float pbRate;
        if (buffering) {
            pbState = PlaybackState.STATE_BUFFERING;
            pbRate = 0.0f;
        } else if (playing) {
            pbState = PlaybackState.STATE_PLAYING;
            pbRate = speed;
        } else if (state == STATE_STOPPED) {
            pbState = PlaybackState.STATE_STOPPED;
            pbRate = 0.0f;
        } else {
            pbState = PlaybackState.STATE_PAUSED;
            pbRate = 0.0f;
        }
        String repeatLabel = customRepeat == 2 ? "Repeat one" : (customRepeat == 1 ? "Repeat all" : "Repeat off");
        int repeatIcon = customRepeat == 2 ? R.drawable.ic_stat_repeat_one : R.drawable.ic_stat_repeat;
        PlaybackState.Builder pb = new PlaybackState.Builder()
            .setActions(actions)
            .setState(pbState, intent.getLongExtra("position", 0), pbRate)
            .addCustomAction(new PlaybackState.CustomAction.Builder(
                ACTION_LIKE, customLiked ? "Unlike" : "Like",
                customLiked ? R.drawable.ic_stat_like_filled : R.drawable.ic_stat_like).build())
            .addCustomAction(new PlaybackState.CustomAction.Builder(
                ACTION_SHUFFLE, "Shuffle", R.drawable.ic_stat_shuffle).build())
            .addCustomAction(new PlaybackState.CustomAction.Builder(
                ACTION_REPEAT, repeatLabel, repeatIcon).build());
        session.setPlaybackState(pb.build());
    }

    private Notification.Action action(int icon, String title, int id, boolean startForeground) {
        Intent command = new Intent(this, PlaybackService.class).putExtra("action", id);
        PendingIntent pi = startForeground
            ? PendingIntent.getForegroundService(this, id, command, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
            : PendingIntent.getService(this, id, command, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(icon, title, pi).build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        active = null;
        pendingUpdate = null;
        main.removeCallbacksAndMessages(null);
        artExecutor.shutdownNow();
        try { unregisterReceiver(noisy); } catch (IllegalArgumentException ignored) {}
        releaseAudioFocus();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        session.release();
        getSystemService(NotificationManager.class).cancel(NOTIFICATION);
        super.onDestroy();
    }
}
