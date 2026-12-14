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
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private final GitHubAssets assets = new GitHubAssets(path -> getAssets().open(path));
    private FeedSettings settings;
    private TextView serviceStatus;
    private Button serviceButton;
    private boolean switchingService;
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            renderStatus();
        }
    };

    private void setServiceRunning(boolean running) {
        switchingService = true;
        Intent intent = new Intent(this, ConfigService.class);
        if (!running) {
            if (stopService(intent)) serviceStatus.setText("Service: stopping…");
            else renderStatus();
            return;
        }
        serviceStatus.setText("Service: starting…");
        try {
            startForegroundService(intent);
        } catch (IllegalStateException | SecurityException error) {
            switchingService = false;
            serviceStatus.setText("Service: could not start");
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new FeedSettings(this);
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

        String[] saved = settings.sources().split("\n", -1);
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
        serviceButton = button(content, "Start service");
        serviceButton.setOnClickListener(view -> {
            if (switchingService) return;
            boolean running = ConfigService.status() == ConfigService.Status.RUNNING;
            if (running || saveSources(primary, secondary, include, exclude)) setServiceRunning(!running);
        });
        CheckBox boot = new CheckBox(this);
        boot.setText("Start on boot");
        boot.setChecked(settings.startOnBoot());
        boot.setOnCheckedChangeListener((view, checked) -> settings.setStartOnBoot(checked));
        content.addView(boot);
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
        switchingService = false;
        ConfigService.Status status = ConfigService.status();
        serviceButton.setText(status == ConfigService.Status.RUNNING ? "Stop service" : "Start service");
        switch (status) {
            case RUNNING:
                serviceStatus.setText("Service: running. Reload FongMi now.");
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
        settings.saveSources(String.join("\n", first, second, keep, drop));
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
            if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
            FeedSettings settings = new FeedSettings(context);
            if (settings.startOnBoot() && !settings.sources().isEmpty()) {
                context.startForegroundService(new Intent(context, ConfigService.class));
            }
        }
    }
}
