package io.github.tvfeed;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final String PREFS = "service";
    private static final String ENABLED = "enabled";
    private static final String SOURCES = "sources";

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
        startForegroundService(intent);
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
        CheckBox preset = new CheckBox(this);
        preset.setText("Use original site selection and ordering");
        preset.setChecked(usePreset(saved));
        content.addView(preset);
        EditText include = field(content, "Secondary: include keywords (optional)", get(saved, 2), InputType.TYPE_CLASS_TEXT);
        EditText exclude = field(content, "Both: exclude keywords (optional)", get(saved, 3), InputType.TYPE_CLASS_TEXT);
        include.setEnabled(!preset.isChecked());
        exclude.setEnabled(!preset.isChecked());
        preset.setOnCheckedChangeListener((view, checked) -> {
            include.setEnabled(!checked);
            exclude.setEnabled(!checked);
        });
        Button save = button(content, "Save sources");
        save.setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude, preset.isChecked())) {
                Toast.makeText(this, "Sources saved", Toast.LENGTH_SHORT).show();
            }
        });
        button(content, "Start temporarily").setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude, preset.isChecked())) start(true);
        });
        button(content, "Keep running (start on boot)").setOnClickListener(view -> {
            if (saveSources(primary, secondary, include, exclude, preset.isChecked())) start(false);
        });
        button(content, "Stop service").setOnClickListener(view -> {
            setKeepRunning(false);
            stopService(new Intent(this, ConfigService.class));
        });
        button(content, "Copy subscription URL").setOnClickListener(view -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("FongMi", ConfigService.URL));
            Toast.makeText(this, "URL copied", Toast.LENGTH_SHORT).show();
        });
    }

    static String get(String[] values, int index) {
        return index < values.length ? values[index] : "";
    }

    static boolean usePreset(String[] values) {
        return !get(values, 4).equals("false");
    }

    private boolean saveSources(EditText primary, EditText secondary, EditText include, EditText exclude,
                                boolean usePreset) {
        String first = readUrl(primary);
        String second = readUrl(secondary);
        String keep = readKeywords(include);
        String drop = readKeywords(exclude);
        if (first == null || second == null || keep == null || drop == null) return false;
        String settings = String.join("\n", first, second, keep, drop, Boolean.toString(usePreset));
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
