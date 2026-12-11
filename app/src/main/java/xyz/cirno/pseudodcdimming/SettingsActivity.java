package xyz.cirno.pseudodcdimming;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.preference.CheckBoxPreference;
import android.preference.EditTextPreference;
import android.preference.Preference;
import android.preference.PreferenceFragment;
import android.preference.SwitchPreference;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.Consumer;

@SuppressWarnings("deprecation")
public class SettingsActivity extends Activity {
    private static final String TAG = "SettingsActivity";
    private final HandlerTimer updateTimer = new HandlerTimer(
            new Handler(Looper.getMainLooper()), 100, this::updateStatus);
    private final Runnable onRemoteServiceChanged = this::refreshSettings;
    private final IBacklightOverrideStateListener listener = new IBacklightOverrideStateListener.Stub() {
        @Override
        public void onBacklightUpdated(BacklightRequest request, BacklightRequest override, float gain) {
            latestStatus = new Status(request, override, gain);
            updateTimer.request();
        }
    };

    private SettingsFragment fragment;
    private IBacklightOverrideService service;
    private IBacklightOverrideService observedService;
    private SharedPreferences remoteConfig;
    private volatile Status latestStatus;
    private Status renderedStatus;

    private record Status(BacklightRequest requested, BacklightRequest actual, float gain) {}

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.settings_activity);
        fragment = (SettingsFragment) getFragmentManager().findFragmentById(R.id.settings);
        if (fragment == null) {
            fragment = new SettingsFragment();
            getFragmentManager().beginTransaction().replace(R.id.settings, fragment).commit();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ((ModuleApplication) getApplication()).addServiceListener(onRemoteServiceChanged);
        refreshSettings();
    }

    @Override
    protected void onPause() {
        ((ModuleApplication) getApplication()).removeServiceListener(onRemoteServiceChanged);
        stopStatusUpdates();
        super.onPause();
    }

    private void refreshSettings() {
        var discovery = ServiceDiscovery.discover();
        service = discovery.service();
        BacklightOverridePreference preference = null;
        try {
            if (service != null) preference = service.getPreference();
        } catch (RemoteException | RuntimeException e) {
            service = null;
            Log.w(TAG, "Could not read the live module settings", e);
        }

        remoteConfig = null;
        try {
            var config = ((ModuleApplication) getApplication()).getRemoteConfig();
            // The old system_server service still has the exact settings before the soft restart.
            if (config != null && preference != null && !discovery.remoteConfig()
                    && config.getAll().isEmpty() && !writeConfig(config, preference)) {
                Log.w(TAG, "Could not import the live legacy settings");
            } else {
                remoteConfig = config;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not open or import the remote settings", e);
        }

        if (discovery.versionMismatch()) {
            setError(R.string.version_mismatch_title, R.string.version_mismatch_message);
        } else if (service == null) {
            setError(R.string.not_loaded_title, R.string.not_loaded_message);
        } else if (remoteConfig == null) {
            setError(R.string.no_prefs_title, R.string.no_prefs_message);
        } else {
            findViewById(R.id.errorBanner).setVisibility(View.GONE);
        }
        fragment.showSettings(preference, remoteConfig != null, service != null);
        startStatusUpdates();
    }

    private void setError(int titleId, int messageId) {
        ((TextView) findViewById(R.id.errorTitle)).setText(titleId);
        ((TextView) findViewById(R.id.errorMessage)).setText(messageId);
        findViewById(R.id.errorBanner).setVisibility(View.VISIBLE);
    }

    private static boolean writeConfig(SharedPreferences config, BacklightOverridePreference pref) {
        return config.edit()
                .putBoolean("enabled", pref.enabled)
                .putFloat("minimum_brightness", pref.minimumOverrideBacklightLevel)
                .putBoolean("gain_applied_twice", pref.duplicateApplicationWorkaround)
                .commit();
    }

    private boolean updatePreference(Consumer<BacklightOverridePreference> edit) {
        if (service == null || remoteConfig == null) return false;

        BacklightOverridePreference preference;
        try {
            preference = service.getPreference();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not read the live module settings", e);
            setError(R.string.not_loaded_title, R.string.not_loaded_message);
            return false;
        }
        edit.accept(preference);
        try {
            if (!writeConfig(remoteConfig, preference)) {
                setError(R.string.no_prefs_title, R.string.no_prefs_message);
                return false;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not save the remote settings", e);
            setError(R.string.no_prefs_title, R.string.no_prefs_message);
            return false;
        }

        try {
            // A live update does not depend on the framework's remote preference notifications.
            service.putPreference(preference);
            findViewById(R.id.errorBanner).setVisibility(View.GONE);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Settings were saved but could not be applied to the live module", e);
            setError(R.string.not_loaded_title, R.string.not_loaded_message);
        }
        return true;
    }

    private void startStatusUpdates() {
        if (observedService != null && service != null
                && observedService.asBinder().equals(service.asBinder())) return;
        stopStatusUpdates();
        if (service == null) return;
        try {
            updateTimer.start();
            service.registerBacklightOverrideStateListener(listener);
            observedService = service;
        } catch (RemoteException | RuntimeException e) {
            updateTimer.stop();
            Log.w(TAG, "Could not register the status listener", e);
        }
    }

    private void stopStatusUpdates() {
        updateTimer.stop();
        if (observedService == null) return;
        try {
            observedService.removeBacklightOverrideStateListener(listener);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not unregister the status listener", e);
        }
        observedService = null;
    }

    private void updateStatus() {
        var status = latestStatus;
        if (status == null || status == renderedStatus) return;
        fragment.updateStatus(status.requested, status.actual, status.gain);
        renderedStatus = status;
    }

    public static class SettingsFragment extends PreferenceFragment {
        private SwitchPreference enablePref;
        private EditTextPreference minimumBrightnessPref;
        private CheckBoxPreference gainAppliedTwicePref;

        private Preference requestBacklightPref;
        private Preference overrideBacklightPref;
        private Preference gainPref;

        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            addPreferencesFromResource(R.xml.root_preferences);

            final var activity = (SettingsActivity) getActivity();

            enablePref = (SwitchPreference) findPreference("enable");
            enablePref.setPersistent(false);
            enablePref.setOnPreferenceChangeListener((p, value) ->
                    activity.updatePreference(pref -> pref.enabled = (Boolean) value));

            minimumBrightnessPref = (EditTextPreference) findPreference("minimum_brightness");
            minimumBrightnessPref.setPersistent(false);
            minimumBrightnessPref.setOnPreferenceChangeListener((p, value) -> {
                final float minimum;
                try {
                    minimum = Float.parseFloat((String) value) / 100.0f;
                } catch (NumberFormatException e) {
                    return false;
                }
                if (!Float.isFinite(minimum) || minimum < 0.0f || minimum > 1.0f) return false;
                if (!activity.updatePreference(pref -> pref.minimumOverrideBacklightLevel = minimum)) {
                    return false;
                }
                updateMinimumBrightnessPreference(minimum);
                return true;
            });

            gainAppliedTwicePref = (CheckBoxPreference) findPreference("gain_applied_twice");
            gainAppliedTwicePref.setPersistent(false);
            gainAppliedTwicePref.setOnPreferenceChangeListener((p, value) ->
                    activity.updatePreference(pref -> pref.duplicateApplicationWorkaround = (Boolean) value));

            requestBacklightPref = findPreference("request_brightness");
            overrideBacklightPref = findPreference("actual_brightness");
            gainPref = findPreference("gain");

            findPreference("project_home").setOnPreferenceClickListener(p -> {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse(getResources().getString(R.string.project_url))));
                return true;
            });
        }

        void showSettings(BacklightOverridePreference preference, boolean canSave, boolean canReadStatus) {
            if (getPreferenceScreen() == null) return;
            findPreference("settings").setEnabled(preference != null && canSave);
            findPreference("status").setEnabled(canReadStatus);
            if (preference == null) return;
            enablePref.setChecked(preference.enabled);
            updateMinimumBrightnessPreference(preference.minimumOverrideBacklightLevel);
            gainAppliedTwicePref.setChecked(preference.duplicateApplicationWorkaround);
        }

        void updateStatus(BacklightRequest request, BacklightRequest effective, float gain) {
            if (requestBacklightPref == null) return;
            requestBacklightPref.setSummary(String.format(Locale.ROOT, "%.2f%% (%.2f cd/m²)",
                    request.backlightLevel * 100, request.backlightNits));
            overrideBacklightPref.setSummary(String.format(Locale.ROOT, "%.2f%% (%.2f cd/m²)",
                    effective.backlightLevel * 100, effective.backlightNits));
            gainPref.setSummary(String.format(Locale.ROOT, "%.5f", gain));
        }

        private void updateMinimumBrightnessPreference(float newValue) {
            var text = String.format(Locale.ROOT, "%.2f", newValue * 100);
            minimumBrightnessPref.setText(text);
            minimumBrightnessPref.setSummary(text + "%");
        }
    }
}
