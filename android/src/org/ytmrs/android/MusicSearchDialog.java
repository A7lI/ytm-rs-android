package org.ytmrs.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.json.JSONArray;
import org.json.JSONException;

/** Full-window music search with a native input field and suggestions above the keyboard. */
final class MusicSearchDialog extends Dialog {
    interface SuggestionRequest {
        void send(long revision, String query);
    }

    private static final AtomicLong REVISIONS = new AtomicLong();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final List<String> recent = new ArrayList<>();
    private final SuggestionRequest request;
    private final ArrayAdapter<String> items;
    private final LinearLayout recentHeader;
    private final EditText field;
    private Runnable debounce;
    private long revision;
    private String query = "";
    private JSONArray lastRemote = new JSONArray();
    private String selected;

    MusicSearchDialog(Activity activity, boolean light, String initial, SuggestionRequest request, Runnable onVoice, Consumer<String> finish) {
        super(activity, light ? android.R.style.Theme_Material_Light_NoActionBar : android.R.style.Theme_Material_NoActionBar);
        Context context = getContext();
        this.request = request;
        preferences = activity.getPreferences(Context.MODE_PRIVATE);
        try {
            JSONArray saved = new JSONArray(preferences.getString("recentSearches", "[]"));
            for (int i = 0; i < saved.length() && i < 15; i++) recent.add(saved.getString(i));
        } catch (JSONException ignored) {}

        int background = light ? 0xfffafafa : 0xff101010;
        int contrast = light ? 0xff181818 : 0xfff5f5f5;
        int muted = light ? 0xff555555 : 0xffaaaaaa;
        int fill = light ? 0xffebebeb : 0xff282828;
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(background);

        LinearLayout toolbar = new LinearLayout(context);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPaddingRelative(dp(4), 0, dp(4), 0);
        column.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(64)));
        ImageButton back = icon(R.drawable.search_back, "Back", contrast);
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        back.setOnClickListener(view -> dismiss());

        GradientDrawable rounded = new GradientDrawable();
        rounded.setColor(fill);
        rounded.setCornerRadius(dp(22));
        LinearLayout input = new LinearLayout(context);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setBackground(rounded);
        toolbar.addView(input, new LinearLayout.LayoutParams(0, dp(44), 1));
        field = new EditText(context);
        field.setHint("Search music");
        field.setTextColor(contrast);
        field.setHintTextColor(muted);
        field.setTextSize(16);
        field.setSingleLine(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setBackground(null);
        field.setPaddingRelative(dp(14), 0, dp(8), 0);
        input.addView(field, new LinearLayout.LayoutParams(0, -1, 1));
        ImageButton clear = icon(R.drawable.search_clear, "Clear search", contrast);
        clear.setVisibility(View.GONE);
        input.addView(clear, new LinearLayout.LayoutParams(dp(44), -1));
        clear.setOnClickListener(view -> {
            field.setText("");
            field.requestFocus();
        });
        ImageButton voice = onVoice != null ? icon(R.drawable.ic_search_mic, "Voice search", contrast) : null;
        if (voice != null) {
            input.addView(voice, new LinearLayout.LayoutParams(dp(44), -1));
            voice.setOnClickListener(view -> onVoice.run());
        }
        ImageButton submit = icon(R.drawable.search_submit, "Search", contrast);
        toolbar.addView(submit, new LinearLayout.LayoutParams(dp(48), dp(48)));
        submit.setOnClickListener(view -> submit(field.getText().toString()));

        recentHeader = new LinearLayout(context);
        recentHeader.setGravity(Gravity.CENTER_VERTICAL);
        recentHeader.setPaddingRelative(dp(20), 0, dp(8), 0);
        TextView heading = new TextView(context);
        heading.setText("Recent searches");
        heading.setTextColor(muted);
        heading.setTextSize(14);
        recentHeader.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        Button clearRecent = new Button(context, null, android.R.attr.borderlessButtonStyle);
        clearRecent.setText("Clear");
        clearRecent.setAllCaps(false);
        clearRecent.setContentDescription("Clear recent searches");
        clearRecent.setTextColor(contrast);
        clearRecent.setOnClickListener(view -> {
            recent.clear();
            saveRecent();
            lastRemote = new JSONArray();
            updateRows(lastRemote);
        });
        recentHeader.addView(clearRecent, new LinearLayout.LayoutParams(-2, dp(48)));
        column.addView(recentHeader);

        ListView suggestions = new ListView(context);
        suggestions.setDivider(null);
        items = new ArrayAdapter<String>(context, 0) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                LinearLayout row;
                TextView label;
                TextView insert;
                if (recycled instanceof LinearLayout) {
                    row = (LinearLayout) recycled;
                    label = (TextView) row.getChildAt(0);
                    insert = (TextView) row.getChildAt(1);
                } else {
                    row = new LinearLayout(context);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(dp(48));
                    row.setPaddingRelative(dp(20), 0, dp(8), 0);
                    label = new TextView(context);
                    label.setTextColor(contrast);
                    label.setTextSize(16);
                    label.setSingleLine(true);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
                    insert = new TextView(context);
                    insert.setText("\u2196");
                    insert.setTextColor(muted);
                    insert.setTextSize(18);
                    insert.setGravity(Gravity.CENTER);
                    insert.setContentDescription("Insert suggestion");
                    TypedValue bg = new TypedValue();
                    context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, bg, true);
                    insert.setBackgroundResource(bg.resourceId);
                    row.addView(insert, new LinearLayout.LayoutParams(dp(44), dp(44)));
                }
                String value = getItem(position);
                label.setText(value);
                insert.setOnClickListener(v -> {
                    if (value == null) return;
                    field.setText(value);
                    field.setSelection(value.length());
                    field.requestFocus();
                });
                return row;
            }
        };
        suggestions.setAdapter(items);
        column.addView(suggestions, new LinearLayout.LayoutParams(-1, 0, 1));
        suggestions.setOnItemClickListener((parent, view, position, id) -> submit(items.getItem(position)));
        suggestions.setOnItemLongClickListener((parent, view, position, id) -> {
            String term = items.getItem(position);
            if (term != null && recent.removeIf(term::equalsIgnoreCase)) {
                saveRecent();
                updateRows(lastRemote);
                return true;
            }
            return false;
        });
        suggestions.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) {
                if (scrollState == SCROLL_STATE_TOUCH_SCROLL) {
                    InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(field.getWindowToken(), 0);
                }
            }
            @Override public void onScroll(AbsListView view, int first, int count, int total) {}
        });

        field.setOnEditorActionListener((view, action, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER;
            if (action != EditorInfo.IME_ACTION_SEARCH && !enter) return false;
            if (event == null || event.getAction() == KeyEvent.ACTION_UP) submit(field.getText().toString());
            return true;
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void afterTextChanged(Editable editable) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                boolean empty = text.length() == 0;
                clear.setVisibility(empty ? View.GONE : View.VISIBLE);
                if (voice != null) voice.setVisibility(empty ? View.VISIBLE : View.GONE);
                updateQuery(text.toString().trim());
            }
        });

        // Respect display cutouts & system bar insets (especially in landscape on notched devices).
        if (Build.VERSION.SDK_INT >= 30) {
            InsetsApi30.apply(column);
        } else {
            column.setOnApplyWindowInsetsListener((view, insets) -> {
                int left = 0, right = 0;
                if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                    left = insets.getDisplayCutout().getSafeInsetLeft();
                    right = insets.getDisplayCutout().getSafeInsetRight();
                }
                view.setPadding(left, 0, right, 0);
                return view.onApplyWindowInsets(insets);
            });
        }

        setContentView(column);
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(background));
        window.setStatusBarColor(background);
        window.setNavigationBarColor(background);
        if (Build.VERSION.SDK_INT >= 30) {
            SystemBarsApi30.apply(window, light);
        } else {
            int flags = 0;
            if (light) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 27) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            window.getDecorView().setSystemUiVisibility(flags);
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setOnDismissListener(dialog -> {
            if (debounce != null) main.removeCallbacks(debounce);
            finish.accept(selected);
        });
        if (initial != null && !initial.trim().isEmpty()) {
            field.setText(initial.trim());
            field.setSelection(field.getText().length());
        } else {
            updateRows(lastRemote);
        }
    }

    private static final class InsetsApi30 {
        static void apply(View root) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                view.setPadding(cut.left, 0, cut.right, 0);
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

    @Override public void show() {
        super.show();
        Window window = getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        field.requestFocus();
        field.postDelayed(() -> {
            if (!isShowing()) return;
            field.requestFocus();
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
        }, 60);
    }

    void showSuggestions(long revision, String results) {
        if (!isShowing() || this.revision != revision) return;
        try {
            lastRemote = new JSONArray(results);
            updateRows(lastRemote);
        } catch (JSONException ignored) {}
    }

    void setVoiceQuery(String text) {
        if (!isShowing() || text == null || text.trim().isEmpty()) return;
        field.setText(text.trim());
        field.setSelection(field.getText().length());
        submit(text.trim());
    }

    private ImageButton icon(int drawable, String label, int tint) {
        Context context = getContext();
        ImageButton button = new ImageButton(context);
        TypedValue background = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true);
        button.setBackgroundResource(background.resourceId);
        button.setImageResource(drawable);
        button.setColorFilter(tint);
        button.setContentDescription(label);
        return button;
    }

    private int dp(int points) {
        return Math.round(points * getContext().getResources().getDisplayMetrics().density);
    }

    private void submit(String text) {
        if (text == null || text.trim().isEmpty()) return;
        selected = text.trim();
        recent.removeIf(selected::equalsIgnoreCase);
        recent.add(0, selected);
        if (recent.size() > 15) recent.remove(15);
        saveRecent();
        dismiss();
    }

    private void saveRecent() {
        preferences.edit().putString("recentSearches", new JSONArray(recent).toString()).apply();
    }

    private void updateQuery(String query) {
        if (debounce != null) main.removeCallbacks(debounce);
        this.query = query;
        long current = revision = REVISIONS.incrementAndGet();
        if (query.isEmpty()) {
            lastRemote = new JSONArray();
            updateRows(lastRemote);
        } else {
            // Keep prior remote suggestions filtered/visible while typing to avoid jarring blank flicker.
            updateRows(lastRemote);
            debounce = () -> request.send(current, query);
            main.postDelayed(debounce, 200);
        }
    }

    private void updateRows(JSONArray remote) {
        List<String> visible = new ArrayList<>();
        String prefix = query.toLowerCase(Locale.ROOT);
        for (String term : recent) {
            if (term.toLowerCase(Locale.ROOT).startsWith(prefix)) visible.add(term);
        }
        for (int i = 0; i < remote.length() && visible.size() < 10; i++) {
            String term = remote.optString(i);
            if (!term.isEmpty() && visible.stream().noneMatch(term::equalsIgnoreCase)) visible.add(term);
        }
        items.setNotifyOnChange(false);
        items.clear();
        items.addAll(visible);
        items.notifyDataSetChanged();
        recentHeader.setVisibility(prefix.isEmpty() && !visible.isEmpty() ? View.VISIBLE : View.GONE);
    }
}
