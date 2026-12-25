package io.github.tvfeed;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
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
    private static final String RESET_URLS = "Reset URLs to defaults";
    private static final int[][] BUTTON_STATES = {
            {-android.R.attr.state_enabled}, {android.R.attr.state_pressed},
            {android.R.attr.state_focused}, {android.R.attr.state_hovered}, {}
    };
    private static final ColorStateList BUTTON_FILL = new ColorStateList(BUTTON_STATES,
            new int[]{0xff30323a, 0xff8dbbf5, 0xffb9dbff, 0xffb9dbff, 0xff3d414c});
    private static final ColorStateList BUTTON_TEXT = new ColorStateList(BUTTON_STATES,
            new int[]{0xffa9acb4, 0xff10223d, 0xff10223d, 0xff10223d, 0xffffffff});
    private GitHubAssets assets;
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
            if (stopService(intent)) serviceStatus.setText("Stopping…");
            else renderStatus();
            return;
        }
        serviceStatus.setText("Starting…");
        try {
            startForegroundService(intent);
        } catch (IllegalStateException | SecurityException error) {
            switchingService = false;
            serviceStatus.setText("Could not start");
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        assets = new GitHubAssets(path -> getAssets().open(path), getFilesDir().toPath());
        settings = new FeedSettings(this);
        int inset = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(inset, inset, inset, inset);
        setContentView(root);

        LinearLayout title = new LinearLayout(this);
        title.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(title, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        TextView heading = new TextView(this);
        heading.setText("TV Feed");
        heading.setTextSize(26);
        title.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        serviceStatus = new TextView(this);
        serviceStatus.setTextSize(18);
        serviceStatus.setGravity(Gravity.END);
        serviceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        title.addView(serviceStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2));

        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, inset / 2, 0, 0);
        scroll.addView(content);

        LinearLayout actions = buttonRow(content);
        serviceButton = button(actions, "Start service");
        Button copy = button(actions, "Copy URL");
        copy.setOnClickListener(view -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Subscription URL", ConfigService.url()));
            Toast.makeText(this, "URL copied", Toast.LENGTH_SHORT).show();
        });
        CheckBox boot = new CheckBox(this);
        boot.setId(View.generateViewId());
        boot.setText("Start on boot");
        boot.setChecked(settings.startOnBoot());
        boot.setOnCheckedChangeListener((view, checked) -> settings.setStartOnBoot(checked));
        content.addView(boot);

        String[] saved = settings.sources().split("\n", -1);
        int uri = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        EditText primary = field(content, "Primary subscription URL", "https://…", saved[0], uri);
        EditText secondary = field(content, "Secondary subscription URL", "https://…", get(saved, 1), uri);
        String[] filters = SiteRules.filterSettings(saved);
        String keywords = "Optional, comma-separated";
        EditText exclude = field(content, "Exclude keywords (both subscriptions)", keywords, filters[1], InputType.TYPE_CLASS_TEXT);
        EditText include = field(content, "Include keywords (secondary only)", keywords, filters[0], InputType.TYPE_CLASS_TEXT);
        LinearLayout changes = buttonRow(content);
        Button save = button(changes, "Apply URLs and filters");
        Button defaults = button(changes, RESET_URLS);
        linkHorizontal(serviceButton, copy);
        linkFocus(serviceButton, boot);
        copy.setNextFocusDownId(boot.getId());
        linkFocus(boot, primary);
        linkFocus(primary, secondary);
        linkFocus(secondary, exclude);
        linkFocus(exclude, include);
        linkFocus(include, save);
        linkHorizontal(save, defaults);
        defaults.setNextFocusUpId(include.getId());
        save.setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude)) {
                Toast.makeText(this, "URLs and filters saved", Toast.LENGTH_SHORT).show();
            }
        });
        defaults.setOnClickListener(view -> loadDefaults(defaults, primary, secondary));
        if (saved[0].isEmpty() && get(saved, 1).isEmpty()) loadDefaults(defaults, primary, secondary);
        serviceButton.setOnClickListener(view -> {
            if (switchingService) return;
            boolean running = ConfigService.status() == ConfigService.Status.RUNNING;
            if (running || saveSources(primary, secondary, include, exclude)) setServiceRunning(!running);
        });
        serviceButton.requestFocus();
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
                serviceStatus.setText("Running on " + ConfigService.host() + ":" + ConfigService.PORT);
                break;
            case BIND_FAILED:
                serviceStatus.setText("Port " + ConfigService.PORT + " unavailable");
                break;
            default:
                serviceStatus.setText("Stopped");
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
                button.setText(RESET_URLS);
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

    private static void linkHorizontal(View left, View right) {
        left.setNextFocusRightId(right.getId());
        right.setNextFocusLeftId(left.getId());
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
        try {
            return Configs.normalizeKeywords(field.getText().toString());
        } catch (IllegalArgumentException error) {
            field.setError(error.getMessage());
            return null;
        }
    }

    private static String readUrl(EditText field) {
        try {
            return Configs.normalizeUrl(field.getText().toString());
        } catch (IllegalArgumentException error) {
            field.setError("Enter a valid HTTP or HTTPS URL");
            return null;
        }
    }

    private EditText field(LinearLayout content, String label, String hint, String value, int inputType) {
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setHint(hint);
        field.setText(value);

        TextView caption = new TextView(this);
        caption.setText(label);
        caption.setTextSize(16);
        caption.setLabelFor(field.getId());
        content.addView(caption);
        content.addView(field, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        return field;
    }

    private LinearLayout buttonRow(LinearLayout content) {
        LinearLayout row = new LinearLayout(this);
        content.addView(row, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        return row;
    }

    private Button button(LinearLayout content, String text) {
        Button button = new Button(this);
        button.setId(View.generateViewId());
        button.setAllCaps(false);
        button.setBackgroundTintList(BUTTON_FILL);
        button.setTextColor(BUTTON_TEXT);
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
