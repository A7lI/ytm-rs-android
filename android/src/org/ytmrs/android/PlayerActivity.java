package org.ytmrs.android;

import android.Manifest;
import android.app.AlertDialog;
import android.app.NativeActivity;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.speech.RecognizerIntent;
import android.util.Base64;
import android.util.Rational;
import android.view.Display;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PlayerActivity extends NativeActivity {
    static { System.loadLibrary("ytm_rs"); }
    private static final String KEY_ALIAS = "org.ytmrs.android.vault";
    private static final int PICK_AUDIO = 1;
    private static final int EXPORT_AUDIO = 2;
    private static final int REQ_NOTIFICATIONS = 3;
    private static final int VOICE_SEARCH = 4;
    private static final String PIP_ACTION = "org.ytmrs.android.PIP_ACTION";

    private final Handler main = new Handler(Looper.getMainLooper());
    private File exportFile;
    private long uploadRequest;
    private String mediaTitle = "";
    private String mediaArtist = "";
    private String mediaAlbum = "";
    private String mediaCover = "";
    private long mediaDuration;
    private boolean mediaStarted;
    private boolean pendingExportResult;
    private AlertDialog signInDialog;
    private MusicSearchDialog searchDialog;
    private AlertDialog lyricsDialog;
    private AlertDialog promptDialog;
    private Runnable unregisterBack;
    private DiscordPresence discordPresence;
    private boolean discordInitFailed;
    private boolean lightSystemBars;
    private volatile boolean pipVideo;
    private boolean mediaPlaying;
    private BroadcastReceiver pipReceiver;

    private native void requestFinished(long request, String value);
    private native void jamLink(String link);
    private native void findSuggestions(long revision, String query);
    private native boolean sendBackToPlayer();
    private native void safeAreaChanged(int left, int top, int right, int bottom);
    private native void pipModeChanged(boolean inPip);
    private native void activityResumed();

    @Override protected void onCreate(Bundle state) {
        if (state != null && state.getString("exportPath") != null) {
            exportFile = new File(state.getString("exportPath"));
            pendingExportResult = true;
        }
        // NativeActivity looks up its library in the intent component's metadata.
        // Resolve it on the player itself, including after a previous alias is disabled.
        setIntent(new Intent(getIntent()).setClass(this, PlayerActivity.class));
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        preferSmoothDisplay();
        configureSafeArea();
        cleanupUploadCache();
        if (Build.VERSION.SDK_INT >= 33) {
            unregisterBack = BackApi33.register(this);
            NotifyPermApi33.requestIfNeeded(this);
        }
        pipReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null || !PIP_ACTION.equals(intent.getAction())) return;
                int action = intent.getIntExtra("action", 0);
                if (action != 0) PlaybackService.sendAction(action);
            }
        };
        IntentFilter pipFilter = new IntentFilter(PIP_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pipReceiver, pipFilter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(pipReceiver, pipFilter);
    }

    @Override protected void onResume() {
        super.onResume();
        if (exportFile != null && !pendingExportResult) {
            exportFile = null;
        }
        pendingExportResult = false;
        activityResumed();
    }

    private void preferSmoothDisplay() {
        Window window = getWindow();
        Display display = Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
        if (display == null) return;
        Display.Mode current = display.getMode();
        if (current == null) return;
        Display.Mode best = current;
        for (Display.Mode mode : display.getSupportedModes()) {
            // Keep the user's resolution and pick the highest refresh rate mode.
            if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                    && mode.getPhysicalHeight() == current.getPhysicalHeight()
                    && mode.getRefreshRate() > best.getRefreshRate()) {
                best = mode;
            }
        }
        WindowManager.LayoutParams attributes = window.getAttributes();
        attributes.preferredRefreshRate = best.getRefreshRate();
        attributes.preferredDisplayModeId = best.getModeId();
        window.setAttributes(attributes);
    }

    private void configureSafeArea() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            InsetsApi30.configure(window, decor, this);
        } else {
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            decor.setOnApplyWindowInsetsListener((view, insets) -> {
                int left = insets.getStableInsetLeft();
                int top = insets.getStableInsetTop();
                int right = insets.getStableInsetRight();
                int bottom = Math.max(insets.getStableInsetBottom(), insets.getSystemWindowInsetBottom());
                if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                    android.view.DisplayCutout cutout = insets.getDisplayCutout();
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                }
                safeAreaChanged(left, top, right, bottom);
                return view.onApplyWindowInsets(insets);
            });
        }
        decor.requestApplyInsets();
    }

    public void setSystemBarsLight(boolean light) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || lightSystemBars == light) return;
            lightSystemBars = light;
            Window window = getWindow();
            View decor = window.getDecorView();
            if (Build.VERSION.SDK_INT >= 30) {
                SystemBarsApi30.apply(window, light);
            } else {
                int flags = decor.getSystemUiVisibility();
                if (light) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= 27) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= 27) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }
        });
    }

    public void setKeepScreenOn(boolean keep) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (keep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    private static final class InsetsApi30 {
        static void configure(Window window, View decor, PlayerActivity activity) {
            // The native surface fills the window. Reserve system bars, display cutouts,
            // and the soft keyboard (IME) so inputs are never covered.
            window.setDecorFitsSystemWindows(false);
            decor.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                activity.safeAreaChanged(safe.left, safe.top, safe.right, safe.bottom);
                return view.onApplyWindowInsets(insets);
            });
        }
    }

    private static final class SystemBarsApi30 {
        static void apply(Window window, boolean light) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller == null) return;
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light ? mask : 0, mask);
        }
    }

    private static final class NotifyPermApi33 {
        static void requestIfNeeded(PlayerActivity activity) {
            if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) return;
            if (activity.getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)) return;
            activity.getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotifications", true).apply();
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    @Override public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (!sendBackToPlayer()) moveTaskToBack(true);
    }

    public void backgroundFromBack() {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) moveTaskToBack(true);
        });
    }

    @Override protected void onDestroy() {
        if (unregisterBack != null) unregisterBack.run();
        if (pipReceiver != null) {
            try { unregisterReceiver(pipReceiver); } catch (IllegalArgumentException ignored) {}
            pipReceiver = null;
        }
        if (searchDialog != null) searchDialog.dismiss();
        if (lyricsDialog != null) lyricsDialog.dismiss();
        if (signInDialog != null) signInDialog.dismiss();
        if (promptDialog != null) promptDialog.dismiss();
        if (uploadRequest != 0) {
            long req = uploadRequest;
            uploadRequest = 0;
            requestFinished(req, null);
        }
        if (discordPresence != null) {
            discordPresence.close();
            discordPresence = null;
        }
        super.onDestroy();
    }

    private static final class BackApi33 {
        static Runnable register(PlayerActivity activity) {
            android.window.OnBackInvokedDispatcher dispatcher = activity.getOnBackInvokedDispatcher();
            android.window.OnBackInvokedCallback callback = activity::handleBack;
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return () -> dispatcher.unregisterOnBackInvokedCallback(callback);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (exportFile != null) state.putString("exportPath", exportFile.getPath());
        super.onSaveInstanceState(state);
    }

    private static String extractLink(Intent intent) {
        if (intent == null) return null;
        String data = intent.getDataString();
        if (data != null && !data.trim().isEmpty()) return data;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null && !text.trim().isEmpty()) return text.trim();
        }
        return null;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String link = extractLink(intent);
        if (link != null) {
            intent.setData(null);
            intent.removeExtra(Intent.EXTRA_TEXT);
            jamLink(link);
        }
    }

    public String initialLink() {
        Intent intent = getIntent();
        String link = extractLink(intent);
        if (link != null && intent != null) {
            intent.setData(null);
            intent.removeExtra(Intent.EXTRA_TEXT);
        }
        return link;
    }

    public String timeZone() { return TimeZone.getDefault().getID(); }

    public String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            return null;
        }
    }

    /** Whether the active network may cost the user money (mobile data, hotspot). */
    public boolean isNetworkMetered() {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm == null || cm.isActiveNetworkMetered();
    }

    public boolean isIgnoringBatteryOptimizations() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    public void requestIgnoreBatteryOptimizations() {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
                startActivity(direct);
            } catch (RuntimeException error) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (RuntimeException fallback) {
                    Toast.makeText(getApplicationContext(), "Open app battery settings and choose Unrestricted", Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    public void setPipVideo(boolean active) {
        pipVideo = active;
        if (Build.VERSION.SDK_INT >= 31) {
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                try {
                    setPictureInPictureParams(buildPipParams());
                } catch (RuntimeException ignored) {}
            });
        }
    }

    public void enterPip() {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
            try {
                enterPictureInPictureMode(buildPipParams());
            } catch (RuntimeException error) {
                android.util.Log.w("ytm-rs", "Could not enter Picture-in-Picture", error);
            }
        });
    }

    private PictureInPictureParams buildPipParams() {
        List<RemoteAction> actions = new ArrayList<>(3);
        actions.add(pipRemoteAction(android.R.drawable.ic_media_previous, "Previous", 4));
        actions.add(pipRemoteAction(
            mediaPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
            mediaPlaying ? "Pause" : "Play",
            mediaPlaying ? 2 : 1));
        actions.add(pipRemoteAction(android.R.drawable.ic_media_next, "Next", 3));
        PictureInPictureParams.Builder builder = new PictureInPictureParams.Builder()
            .setAspectRatio(new Rational(16, 9))
            .setActions(actions);
        if (Build.VERSION.SDK_INT >= 31) {
            PipApi31.configure(builder, pipVideo);
        }
        return builder.build();
    }

    private RemoteAction pipRemoteAction(int iconRes, String title, int action) {
        Intent intent = new Intent(PIP_ACTION).setPackage(getPackageName()).putExtra("action", action);
        PendingIntent pi = PendingIntent.getBroadcast(this, 100 + action, intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new RemoteAction(Icon.createWithResource(this, iconRes), title, title, pi);
    }

    private static final class PipApi31 {
        static void configure(PictureInPictureParams.Builder builder, boolean autoEnter) {
            builder.setAutoEnterEnabled(autoEnter);
            builder.setSeamlessResizeEnabled(true);
        }
    }

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (pipVideo && !isInPictureInPictureMode() && Build.VERSION.SDK_INT < 31) {
            try {
                enterPictureInPictureMode(buildPipParams());
            } catch (RuntimeException ignored) {}
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        pipModeChanged(isInPictureInPictureMode);
    }

    public boolean hasDiscordPresence() { return DiscordPresence.bundled(this); }

    public void setDiscordPresence(String title, String artist, String album, String art, String url, long start, long end) {
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) return;
            if (discordPresence == null && !discordInitFailed && title != null && hasDiscordPresence()) {
                try {
                    discordPresence = new DiscordPresence(this);
                } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
                    discordInitFailed = true;
                    android.util.Log.w("ytm-rs", "Couldn't initialize Discord Rich Presence", error);
                    Toast.makeText(getApplicationContext(), "Couldn't initialize Discord Rich Presence", Toast.LENGTH_SHORT).show();
                }
            }
            if (discordPresence != null) discordPresence.set(title, artist, album, art, url, start, end);
        });
    }

    public boolean setLauncherIcon(String id) {
        String packageName = getPackageName();
        String prefix = packageName + ".Icon_";
        ComponentName selected = new ComponentName(packageName, prefix + id);
        PackageManager packages = getPackageManager();
        try {
            ActivityInfo[] activities = packages.getPackageInfo(packageName,
                PackageManager.GET_ACTIVITIES | PackageManager.MATCH_DISABLED_COMPONENTS).activities;
            if (activities == null) return false;

            List<ComponentName> enabledOthers = new ArrayList<>();
            ActivityInfo chosen = null;
            for (ActivityInfo info : activities) {
                if (!info.name.startsWith(prefix) || !PlayerActivity.class.getName().equals(info.targetActivity)) continue;
                ComponentName component = new ComponentName(packageName, info.name);
                if (component.equals(selected)) {
                    chosen = info;
                } else if (isAliasEnabled(packages, component, info)) {
                    enabledOthers.add(component);
                }
            }
            if (chosen == null) return false;

            boolean enableSelected = !isAliasEnabled(packages, selected, chosen);
            if (!enableSelected && enabledOthers.isEmpty()) return true;
            if (Build.VERSION.SDK_INT >= 33) {
                LauncherIconApi33.apply(packages, selected, enableSelected, enabledOthers);
            } else {
                if (enableSelected) packages.setComponentEnabledSetting(selected,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
                for (ComponentName component : enabledOthers) {
                    packages.setComponentEnabledSetting(component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
                }
            }
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            android.util.Log.w("ytm-rs", "Could not change the launcher icon", error);
            return false;
        }
    }

    private static boolean isAliasEnabled(PackageManager packages, ComponentName component, ActivityInfo info) {
        int state = packages.getComponentEnabledSetting(component);
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            || (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && info.enabled);
    }

    private static final class LauncherIconApi33 {
        static void apply(PackageManager packages, ComponentName selected, boolean enableSelected,
                          List<ComponentName> enabledOthers) {
            List<PackageManager.ComponentEnabledSetting> changes = new ArrayList<>();
            if (enableSelected) changes.add(new PackageManager.ComponentEnabledSetting(selected,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP));
            for (ComponentName component : enabledOthers) {
                changes.add(new PackageManager.ComponentEnabledSetting(component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP));
            }
            packages.setComponentEnabledSettings(changes);
        }
    }

    public void startupError(String error) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            new AlertDialog.Builder(this)
                .setTitle("ytm-rs could not start").setMessage(error)
                .setPositiveButton(android.R.string.ok, (dialog, button) -> finish()).show();
        });
    }

    public void search(long request, boolean light) {
        searchWithInitial(request, light, "");
    }

    public void searchWithInitial(long request, boolean light, String initial) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || searchDialog != null) {
                requestFinished(request, null);
                return;
            }
            Runnable onVoice = hasVoiceSearch() ? this::startVoiceSearch : null;
            searchDialog = new MusicSearchDialog(this, light, initial == null ? "" : initial,
                this::findSuggestions, onVoice, query -> {
                    searchDialog = null;
                    requestFinished(request, query);
                });
            searchDialog.show();
        });
    }

    private boolean hasVoiceSearch() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        return intent.resolveActivity(getPackageManager()) != null;
    }

    private void startVoiceSearch() {
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to search music");
            startActivityForResult(intent, VOICE_SEARCH);
        } catch (RuntimeException error) {
            Toast.makeText(getApplicationContext(), "Voice search is not available", Toast.LENGTH_SHORT).show();
        }
    }

    public void promptText(long request, String title, String hint, String initial, String submitLabel, boolean light) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || promptDialog != null) {
                requestFinished(request, null);
                return;
            }
            int theme = light ? android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Dialog_Alert;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(22), dp(12), dp(22), dp(4));
            EditText input = new EditText(this);
            input.setSingleLine(true);
            input.setHint(hint == null ? "" : hint);
            if (initial != null && !initial.isEmpty()) {
                input.setText(initial);
                input.setSelection(initial.length());
            }
            input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            box.addView(input, new LinearLayout.LayoutParams(-1, -2));

            String[] answer = {null};
            String okText = (submitLabel == null || submitLabel.isEmpty()) ? "OK" : submitLabel;
            AlertDialog dialog = new AlertDialog.Builder(this, theme)
                .setTitle(title == null ? "" : title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(okText, (d, which) -> answer[0] = input.getText().toString())
                .create();
            promptDialog = dialog;
            input.setOnEditorActionListener((v, actionId, event) -> {
                boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER;
                if (actionId != EditorInfo.IME_ACTION_DONE && !enter) return false;
                if (event == null || event.getAction() == KeyEvent.ACTION_UP) {
                    answer[0] = input.getText().toString();
                    dialog.dismiss();
                }
                return true;
            });
            dialog.setOnDismissListener(ignored -> {
                promptDialog = null;
                requestFinished(request, answer[0]);
            });
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            input.requestFocus();
            input.postDelayed(() -> {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }, 80);
        });
    }

    private int dp(int points) {
        return Math.round(points * getResources().getDisplayMetrics().density);
    }

    public void showSuggestions(long revision, String results) {
        runOnUiThread(() -> {
            if (searchDialog != null) searchDialog.showSuggestions(revision, results);
        });
    }

    private static String browserUserAgent(WebSettings settings) {
        String ua = settings.getUserAgentString();
        if (ua == null) return null;
        // Strip the WebView marker so Google Accounts doesn't reject with 403 disallowed_useragent.
        return ua.replace("; wv)", ")").replace("Version/4.0 ", "");
    }

    public void signIn(long request, boolean spotify) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || signInDialog != null) {
                requestFinished(request, null);
                return;
            }
            String home = spotify ? "https://open.spotify.com/" : "https://music.youtube.com/";
            String start = spotify
                ? "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
                : "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F";
            String requiredCookie = spotify ? "sp_dc" : "SAPISID";
            WebView webView = new WebView(this) {
                @Override protected void onMeasure(int widthSpec, int heightSpec) {
                    int maxH = Math.max(dp(260), (getResources().getDisplayMetrics().heightPixels * 7) / 10);
                    int height = Math.min(dp(560), maxH);
                    if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                        height = Math.min(height, MeasureSpec.getSize(heightSpec));
                    }
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
                }
            };
            webView.setFocusableInTouchMode(true);
            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            settings.setSupportMultipleWindows(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            String cleanUa = browserUserAgent(settings);
            if (cleanUa != null) settings.setUserAgentString(cleanUa);
            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            cookieManager.setAcceptThirdPartyCookies(webView, true);

            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            TextView status = new TextView(this);
            status.setPadding(dp(20), dp(8), dp(20), dp(8));
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            content.addView(status);
            content.addView(webView, new LinearLayout.LayoutParams(-1, -2));
            AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(spotify ? "Sign in to Spotify" : "Sign in to YouTube Music")
                .setView(content).setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("Retry", null).create();
            signInDialog = dialog;
            String[] result = {null};
            boolean[] navigationFailed = {false};
            Runnable slow = () -> status.setText("Sign-in is taking longer than expected. Check your connection or tap Retry.");
            Runnable[] cookieCheck = {null};
            dialog.setOnKeyListener((d, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP && webView.canGoBack()) {
                    webView.goBack();
                    return true;
                }
                return false;
            });
            dialog.setOnDismissListener(ignored -> {
                signInDialog = null;
                main.removeCallbacks(slow);
                if (cookieCheck[0] != null) main.removeCallbacks(cookieCheck[0]);
                webView.stopLoading();
                content.removeView(webView);
                webView.destroy();
                cookieManager.flush();
                requestFinished(request, result[0]);
            });
            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                    Uri uri = req.getUrl();
                    String scheme = uri != null ? uri.getScheme() : null;
                    if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                        return false;
                    }
                    // Ignore intent:// / custom app links so WebView stays on the web login flow.
                    return true;
                }

                @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                    navigationFailed[0] = false;
                    status.setText("Loading sign-in…");
                    main.removeCallbacks(slow);
                    main.postDelayed(slow, 30000);
                }

                private boolean tryExtractSession() {
                    cookieManager.flush();
                    String cookies = cookieManager.getCookie(home);
                    if (cookies != null) {
                        for (String cookie : cookies.split(";")) {
                            String part = cookie.trim();
                            if (!part.startsWith(requiredCookie + "=")) continue;
                            result[0] = spotify ? part.substring(requiredCookie.length() + 1) : cookies;
                            dialog.dismiss();
                            return true;
                        }
                    }
                    return false;
                }

                @Override public void onPageFinished(WebView view, String url) {
                    main.removeCallbacks(slow);
                    Uri page = Uri.parse(url);
                    Uri service = Uri.parse(home);
                    if (url.contains("disallowed_useragent")) {
                        status.setText("This provider blocked sign-in in the app. You can keep browsing signed out.");
                        return;
                    }
                    if (navigationFailed[0]) return;
                    status.setText("");
                    if (!"https".equals(page.getScheme()) || !service.getHost().equals(page.getHost())) return;
                    if (tryExtractSession()) return;
                    // Some redirects write SAPISID/sp_dc slightly after initial landing; retry briefly.
                    if (cookieCheck[0] != null) main.removeCallbacks(cookieCheck[0]);
                    final int[] attempts = {0};
                    cookieCheck[0] = new Runnable() {
                        @Override public void run() {
                            if (signInDialog != dialog) return;
                            if (tryExtractSession()) return;
                            if (++attempts[0] < 6) {
                                main.postDelayed(this, 500);
                            } else {
                                status.setText("Finish signing in, or tap Retry to start again.");
                            }
                        }
                    };
                    main.postDelayed(cookieCheck[0], 500);
                }

                @Override public void onReceivedError(WebView view, WebResourceRequest webRequest, WebResourceError error) {
                    if (!webRequest.isForMainFrame()) return;
                    navigationFailed[0] = true;
                    main.removeCallbacks(slow);
                    status.setText("Could not load the sign-in page. Check your connection and tap Retry.");
                }

                @Override public void onReceivedHttpError(WebView view, WebResourceRequest webRequest, WebResourceResponse error) {
                    if (!webRequest.isForMainFrame()) return;
                    if (error.getStatusCode() < 400) return;
                    navigationFailed[0] = true;
                    main.removeCallbacks(slow);
                    status.setText("The sign-in server returned an error (" + error.getStatusCode() + "). Tap Retry to try again.");
                }
            });
            dialog.show();
            // AlertDialog may mark a WebView as non-editable before an HTML field gets focus.
            Window window = dialog.getWindow();
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(ignored -> {
                webView.stopLoading();
                webView.loadUrl(start);
            });
            webView.loadUrl(start);
        });
    }

    public void verifyLyrics(long request) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || lyricsDialog != null) {
                requestFinished(request, null);
                return;
            }
            final String challenge = "https://lyrics.api.dacubeking.com/challenge";
            final String installHookJs = "(function(){ if (!window.__ytmrsListening) {"
                + "window.__ytmrsListening=true; window.addEventListener('message',function(e){"
                + "if (e.source===window && e.origin===location.origin && e.data && typeof e.data.type==='string'"
                + "&& e.data.type.indexOf('turnstile-')===0) window.__ytmrsEvent=e.data; }); } })()";
            WebView webView = new WebView(this);
            webView.setFocusableInTouchMode(true);
            webView.getSettings().setJavaScriptEnabled(true);
            webView.getSettings().setDomStorageEnabled(true);
            webView.getSettings().setUseWideViewPort(true);
            webView.getSettings().setLoadWithOverviewMode(true);
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
            webView.getSettings().setAllowFileAccess(false);
            webView.getSettings().setAllowContentAccess(false);
            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            int padding = dp(16);
            TextView status = new TextView(this);
            status.setText("Loading secure verification… You can cancel and keep using available lyrics.");
            status.setPadding(padding, padding / 2, padding, padding / 2);
            content.addView(status);
            content.addView(webView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320)));
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Verify lyrics access")
                .setView(content).setNegativeButton(android.R.string.cancel, null).create();
            lyricsDialog = dialog;
            String[] answer = {null};
            boolean[] widgetLoaded = {false};
            Runnable poll = new Runnable() {
                @Override public void run() {
                    if (lyricsDialog != dialog) return;
                    String url = webView.getUrl();
                    Uri page = url == null ? Uri.EMPTY : Uri.parse(url);
                    if ("https".equals(page.getScheme())
                        && "lyrics.api.dacubeking.com".equals(page.getHost())
                        && (page.getPort() == -1 || page.getPort() == 443)
                        && "/challenge".equals(page.getPath())) {
                        webView.evaluateJavascript("(function(){ if (!window.__ytmrsListening) {"
                            + "window.__ytmrsListening=true; window.addEventListener('message',function(e){"
                            + "if (e.source===window && e.origin===location.origin && e.data && typeof e.data.type==='string'"
                            + "&& e.data.type.indexOf('turnstile-')===0) window.__ytmrsEvent=e.data; }); }"
                            + "var result=window.__ytmrsEvent||null; window.__ytmrsEvent=null;"
                            + "var input=document.querySelector('[name=cf-turnstile-response]');"
                            + "if (!result && input && input.value) result={type:'turnstile-token',token:input.value};"
                            + "return result || {type:window.turnstile ? 'widget-loaded' : 'widget-loading'}; })()", result -> {
                            if (lyricsDialog != dialog || result == null || "null".equals(result)) return;
                            try {
                                JSONObject response = new JSONObject(result);
                                switch (response.optString("type")) {
                                    case "turnstile-token":
                                        answer[0] = response.getString("token");
                                        dialog.dismiss();
                                        break;
                                    case "turnstile-error":
                                        String code = response.optString("error");
                                        if (code.matches("[0-9]{3,8}")) {
                                            answer[0] = "error:Karaoke verification was rejected (code " + code + ").";
                                        } else {
                                            answer[0] = "error:Karaoke verification was rejected.";
                                        }
                                        dialog.dismiss();
                                        break;
                                    case "turnstile-timeout":
                                        answer[0] = "error:Karaoke verification timed out.";
                                        dialog.dismiss();
                                        break;
                                    case "widget-loaded":
                                        if (!widgetLoaded[0]) {
                                            widgetLoaded[0] = true;
                                            status.setText("Complete the security check if it appears.");
                                        }
                                        break;
                                    case "turnstile-expired":
                                        webView.evaluateJavascript("turnstile.reset()", null);
                                        break;
                                    default: break;
                                }
                            } catch (Exception ignored) {}
                        });
                    }
                    main.postDelayed(this, 300);
                }
            };
            Runnable timeout = () -> {
                if (lyricsDialog != dialog) return;
                answer[0] = widgetLoaded[0] ? "error:Karaoke verification timed out."
                    : "error:The karaoke verification widget couldn't load.";
                dialog.dismiss();
            };
            dialog.setOnDismissListener(ignored -> {
                lyricsDialog = null;
                main.removeCallbacks(poll);
                main.removeCallbacks(timeout);
                webView.stopLoading();
                content.removeView(webView);
                webView.destroy();
                if (answer[0] != null && answer[0].startsWith("error:")) {
                    android.util.Log.w("ytm-rs", answer[0].substring(6));
                }
                requestFinished(request, answer[0]);
            });
            webView.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                    view.evaluateJavascript(installHookJs, null);
                }
                @Override public void onPageFinished(WebView view, String url) {
                    view.evaluateJavascript(installHookJs, null);
                    if (lyricsDialog == dialog && !widgetLoaded[0]) {
                        status.setText("Connecting to the karaoke verification service…");
                    }
                }
                @Override public void onReceivedError(WebView view, WebResourceRequest resource, WebResourceError error) {
                    if (resource.isForMainFrame() && lyricsDialog == dialog) {
                        answer[0] = "error:The karaoke verification page couldn't load.";
                        dialog.dismiss();
                    }
                }
                @Override public void onReceivedHttpError(WebView view, WebResourceRequest resource, WebResourceResponse response) {
                    if (resource.isForMainFrame() && response.getStatusCode() >= 400 && lyricsDialog == dialog) {
                        answer[0] = "error:Karaoke verification service returned HTTP " + response.getStatusCode() + ".";
                        dialog.dismiss();
                    }
                }
            });
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
            }
            webView.loadUrl(challenge);
            main.post(poll);
            main.postDelayed(timeout, 120000);
        });
    }

    public void clearSignIn() {
        runOnUiThread(() -> {
            if (signInDialog == null) {
                CookieManager cm = CookieManager.getInstance();
                cm.removeAllCookies(null);
                cm.flush();
            }
        });
    }

    private void cleanupUploadCache() {
        File cache = getCacheDir();
        if (cache == null) return;
        File[] children = cache.listFiles();
        if (children == null) return;
        for (File dir : children) {
            if (dir.isDirectory() && dir.getName().startsWith("upload-")) {
                deleteRecursive(dir);
            }
        }
    }

    private static void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        file.delete();
    }

    public void pickAudio(long request) {
        runOnUiThread(() -> {
            if (uploadRequest != 0 || isFinishing() || isDestroyed()) {
                requestFinished(request, null);
                return;
            }
            cleanupUploadCache();
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                uploadRequest = request;
                startActivityForResult(intent, PICK_AUDIO);
            } catch (RuntimeException error) {
                uploadRequest = 0;
                requestFinished(request, null);
            }
        });
    }

    private static String audioMimeType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".webm")) return "audio/webm";
        if (lower.endsWith(".opus") || lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".wav")) return "audio/wav";
        return "audio/mp4";
    }

    public void exportAudio(String path) {
        runOnUiThread(() -> {
            if (exportFile != null || isFinishing() || isDestroyed()) return;
            File source = new File(path);
            if (!source.isFile()) {
                Toast.makeText(getApplicationContext(), "Download is no longer available", Toast.LENGTH_LONG).show();
                return;
            }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(audioMimeType(source.getName())).putExtra(Intent.EXTRA_TITLE, source.getName());
            try {
                exportFile = source;
                pendingExportResult = true;
                startActivityForResult(intent, EXPORT_AUDIO);
            } catch (RuntimeException error) {
                exportFile = null;
                pendingExportResult = false;
                Toast.makeText(getApplicationContext(), "Could not open the file picker", Toast.LENGTH_LONG).show();
            }
        });
    }

    private void copyExport(File source, Uri destination) {
        String message;
        try (OutputStream output = getContentResolver().openOutputStream(destination, "wt")) {
            if (output == null) throw new IOException("No export stream");
            Files.copy(source.toPath(), output);
            output.flush();
            message = "Song exported to Files";
        } catch (Exception error) {
            try { DocumentsContract.deleteDocument(getContentResolver(), destination); } catch (Exception ignored) {}
            message = "Could not export the song";
        }
        String outcome = message;
        main.post(() -> Toast.makeText(getApplicationContext(), outcome, Toast.LENGTH_LONG).show());
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == VOICE_SEARCH) {
            if (result == RESULT_OK && data != null && searchDialog != null) {
                ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty()) {
                    searchDialog.setVoiceQuery(matches.get(0));
                }
            }
            return;
        }
        if (code == EXPORT_AUDIO) {
            File source = exportFile;
            exportFile = null;
            pendingExportResult = false;
            if (result == RESULT_OK && source != null && data != null && data.getData() != null) {
                new Thread(() -> copyExport(source, data.getData()), "audio-export").start();
            }
            return;
        }
        if (code != PICK_AUDIO) return;
        long request = uploadRequest;
        uploadRequest = 0;
        if (result != RESULT_OK || data == null) {
            requestFinished(request, null);
            return;
        }
        List<Uri> items = new ArrayList<>();
        ClipData selection = data.getClipData();
        if (selection != null) {
            for (int index = 0; index < selection.getItemCount(); index++) {
                items.add(selection.getItemAt(index).getUri());
            }
        } else if (data.getData() != null) {
            items.add(data.getData());
        }
        new Thread(() -> copyAudio(request, items), "audio-picker").start();
    }

    private void copyAudio(long request, List<Uri> items) {
        JSONArray files = new JSONArray();
        boolean hadError = false;
        for (Uri item : items) {
            try {
                String name = null;
                try (Cursor cursor = getContentResolver().query(item,
                        new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
                }
                if (name == null || name.trim().isEmpty()) continue;
                String base = new File(name).getName();
                if (base.isEmpty() || ".".equals(base) || "..".equals(base)) continue;
                File parent = Files.createTempDirectory(getCacheDir().toPath(), "upload-").toFile();
                File dest = new File(parent, base);
                try (InputStream stream = getContentResolver().openInputStream(item)) {
                    if (stream == null) { hadError = true; continue; }
                    Files.copy(stream, dest.toPath());
                    files.put(dest.getAbsolutePath());
                }
            } catch (Exception error) {
                hadError = true;
            }
        }
        if (hadError) {
            main.post(() -> Toast.makeText(getApplicationContext(), "Some selected files could not be read", Toast.LENGTH_LONG).show());
        }
        requestFinished(request, files.toString());
    }

    public void shareText(String text) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(share, null));
            } catch (ActivityNotFoundException ignored) {}
        });
    }

    public void copyText(String text) {
        runOnUiThread(() -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("ytm-rs", text == null ? "" : text));
            }
        });
    }

    public boolean openUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } catch (RuntimeException error) {
            android.util.Log.w("ytm-rs", "Could not open URL: " + url, error);
            return false;
        }
    }

    public void mediaMetadata(String title, String artist, String album, String cover, long duration) {
        runOnUiThread(() -> {
            mediaTitle = title;
            mediaArtist = artist;
            mediaAlbum = album;
            mediaCover = cover;
            mediaDuration = duration;
        });
    }

    public void mediaPlayback(int state, long position, float speed) {
        runOnUiThread(() -> {
            boolean active = state == PlaybackService.STATE_PLAYING || state == PlaybackService.STATE_BUFFERING;
            if (mediaPlaying != active) {
                mediaPlaying = active;
                if (isInPictureInPictureMode()) {
                    try { setPictureInPictureParams(buildPipParams()); } catch (RuntimeException ignored) {}
                }
            }
            if (mediaTitle.isEmpty() || (!mediaStarted && !active)) return;
            Intent update = new Intent(this, PlaybackService.class).setAction(PlaybackService.UPDATE)
                .putExtra("title", mediaTitle).putExtra("artist", mediaArtist)
                .putExtra("album", mediaAlbum).putExtra("cover", mediaCover)
                .putExtra("duration", mediaDuration).putExtra("state", state)
                .putExtra("position", position).putExtra("speed", speed);
            try {
                if (!PlaybackService.deliver(update) && active) {
                    startForegroundService(update);
                }
                if (active) mediaStarted = true;
            } catch (IllegalStateException ignored) {
                // The system can deny a new foreground service while the activity is hidden.
            }
        });
    }

    public void mediaCustomState(boolean liked, int repeatMode) {
        runOnUiThread(() -> PlaybackService.updateCustomState(liked, repeatMode));
    }

    public void cancelAutomaticResume() {
        runOnUiThread(PlaybackService::cancelAutomaticResume);
    }

    public void closeMedia() {
        runOnUiThread(() -> {
            mediaStarted = false;
            PlaybackService.clearPending();
            stopService(new Intent(this, PlaybackService.class));
        });
    }

    private SecretKey vaultKey(boolean regenerateOnInvalid) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        try {
            SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
            if (key != null) return key;
        } catch (UnrecoverableKeyException error) {
            if (!regenerateOnInvalid) throw error;
            keyStore.deleteEntry(KEY_ALIAS);
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    public synchronized byte[] vaultGet(String key) throws Exception {
        String saved = getSharedPreferences("vault", MODE_PRIVATE).getString(key, null);
        if (saved == null) return null;
        String[] parts = saved.split(":", 2);
        if (parts.length != 2) return null;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, vaultKey(false),
            new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
        cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP));
    }

    public synchronized boolean vaultSet(String key, byte[] value) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        try {
            cipher.init(Cipher.ENCRYPT_MODE, vaultKey(true));
        } catch (KeyPermanentlyInvalidatedException error) {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(KEY_ALIAS);
            cipher.init(Cipher.ENCRYPT_MODE, vaultKey(true));
        }
        cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
        String saved = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(value), Base64.NO_WRAP);
        return getSharedPreferences("vault", MODE_PRIVATE).edit().putString(key, saved).commit();
    }

    public synchronized boolean vaultDelete(String key) {
        return getSharedPreferences("vault", MODE_PRIVATE).edit().remove(key).commit();
    }
}
