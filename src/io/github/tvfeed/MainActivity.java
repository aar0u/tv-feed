package io.github.tvfeed;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final String PREFS = "service";
    private static final String ENABLED = "enabled";
    private static final String SOURCES = "sources";
    private final GitHubAssets assets = new GitHubAssets(path -> getAssets().open(path));
    private TextView serviceStatus;
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            renderStatus();
        }
    };

    static String sources(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(SOURCES, "");
    }

    static boolean keepRunning(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(ENABLED, false);
    }

    private void setKeepRunning(boolean enabled) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply();
    }

    private void start(boolean temporary) {
        setKeepRunning(!temporary);
        Intent intent = new Intent(this, ConfigService.class);
        if (temporary) intent.setAction(ConfigService.TEMPORARY);
        serviceStatus.setText("Service: starting…");
        try {
            startForegroundService(intent);
        } catch (IllegalStateException | SecurityException error) {
            serviceStatus.setText("Service: could not start");
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(inset, inset, inset, inset);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);

        TextView heading = new TextView(this);
        heading.setText("TV Feed");
        heading.setTextSize(26);
        content.addView(heading);

        TextView info = new TextView(this);
        info.setText("Use this as the FongMi VOD subscription on this device:\n" + ConfigService.URL);
        info.setTextSize(18);
        content.addView(info);

        String[] saved = sources(this).split("\n", -1);
        int uri = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        EditText primary = field(content, "Primary subscription URL", saved[0], uri);
        EditText secondary = field(content, "Secondary subscription URL", get(saved, 1), uri);
        String[] filters = SiteRules.filterSettings(saved);
        EditText include = field(content, "Secondary: include keywords (optional)", filters[0], InputType.TYPE_CLASS_TEXT);
        EditText exclude = field(content, "Both: exclude keywords (optional)", filters[1], InputType.TYPE_CLASS_TEXT);
        Button save = button(content, "Save sources");
        linkFocus(primary, secondary);
        linkFocus(secondary, include);
        linkFocus(include, exclude);
        linkFocus(exclude, save);
        save.setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude)) {
                Toast.makeText(this, "Sources saved", Toast.LENGTH_SHORT).show();
            }
        });
        Button defaults = button(content, "Load default URLs");
        defaults.setOnClickListener(view -> loadDefaults(defaults, primary, secondary));
        if (saved[0].isEmpty() && get(saved, 1).isEmpty()) loadDefaults(defaults, primary, secondary);
        serviceStatus = new TextView(this);
        serviceStatus.setTextSize(18);
        serviceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(serviceStatus);
        button(content, "Start temporarily").setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude)) start(true);
        });
        button(content, "Keep running (start on boot)").setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude)) start(false);
        });
        button(content, "Stop service").setOnClickListener(view -> {
            setKeepRunning(false);
            if (stopService(new Intent(this, ConfigService.class))) serviceStatus.setText("Service: stopping…");
            else renderStatus();
        });
        button(content, "Copy subscription URL").setOnClickListener(view -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("FongMi", ConfigService.URL));
            Toast.makeText(this, "URL copied", Toast.LENGTH_SHORT).show();
        });
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(ConfigService.STATUS_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(statusReceiver, filter);
        renderStatus();
    }

    @Override protected void onStop() {
        unregisterReceiver(statusReceiver);
        super.onStop();
    }

    private void renderStatus() {
        switch (ConfigService.status()) {
            case TEMPORARY:
                serviceStatus.setText("Service: running temporarily. Reload FongMi now.");
                break;
            case ALWAYS_ON:
                serviceStatus.setText("Service: running (always on)");
                break;
            case BIND_FAILED:
                serviceStatus.setText("Service: could not listen on port " + ConfigService.PORT);
                break;
            default:
                serviceStatus.setText("Service: stopped");
        }
    }

    private void loadDefaults(Button button, EditText primary, EditText secondary) {
        String beforePrimary = primary.getText().toString();
        String beforeSecondary = secondary.getText().toString();
        button.setEnabled(false);
        button.setText("Loading default URLs…");
        new Thread(() -> {
            String[] loaded;
            try {
                loaded = assets.read(GitHubAssets.Asset.DEFAULTS, Configs::defaults);
            } catch (Exception error) {
                loaded = null;
            }
            String[] urls = loaded;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                button.setText("Load default URLs");
                button.setEnabled(true);
                if (urls == null) {
                    Toast.makeText(this, "Could not load default URLs. Enter them manually.", Toast.LENGTH_LONG).show();
                } else if (beforePrimary.contentEquals(primary.getText())
                        && beforeSecondary.contentEquals(secondary.getText())) {
                    primary.setText(urls[0]);
                    secondary.setText(urls[1]);
                }
            });
        }, "TvFeedDefaults").start();
    }

    private static void linkFocus(View above, View below) {
        above.setNextFocusDownId(below.getId());
        below.setNextFocusUpId(above.getId());
    }

    private static String get(String[] values, int index) {
        return index < values.length ? values[index] : "";
    }

    private boolean saveSources(EditText primary, EditText secondary, EditText include, EditText exclude) {
        String first = readUrl(primary);
        String second = readUrl(secondary);
        String keep = readKeywords(include);
        String drop = readKeywords(exclude);
        if (first == null || second == null || keep == null || drop == null) return false;
        String settings = String.join("\n", first, second, keep, drop);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(SOURCES, settings).apply();
        return true;
    }

    private static String readKeywords(EditText field) {
        String value = field.getText().toString().replace('\r', ' ').replace('\n', ' ').trim();
        if (value.length() <= 512) return value;
        field.setError("Use up to 512 characters, separated by commas");
        return null;
    }

    private static String readUrl(EditText field) {
        try {
            return Configs.normalizeUrl(field.getText().toString());
        } catch (IllegalArgumentException error) {
            field.setError("Enter a valid HTTP or HTTPS URL");
            return null;
        }
    }

    private EditText field(LinearLayout content, String label, String value, int inputType) {
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setHint(label);
        field.setContentDescription(label);
        field.setText(value);
        content.addView(field, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        return field;
    }

    private Button button(LinearLayout content, String text) {
        Button button = new Button(this);
        button.setId(View.generateViewId());
        button.setText(text);
        content.addView(button, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        return button;
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) && keepRunning(context)) {
                context.startForegroundService(new Intent(context, ConfigService.class));
            }
        }
    }
}
