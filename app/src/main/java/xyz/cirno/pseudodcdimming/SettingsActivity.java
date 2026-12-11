package xyz.cirno.pseudodcdimming;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import java.util.function.Consumer;

public final class SettingsActivity extends ComponentActivity {
    private static final String TAG = "SettingsActivity";
    private static final String APPEARANCE = "appearance";
    private final HandlerTimer updateTimer = new HandlerTimer(
            new Handler(Looper.getMainLooper()), 100, this::renderStatus);
    private final Runnable onRemoteServiceChanged = this::refreshSettings;
    private final IBacklightOverrideStateListener listener = new IBacklightOverrideStateListener.Stub() {
        @Override
        public void onBacklightUpdated(BacklightRequest request, BacklightRequest override, float gain) {
            latestStatus = new Status(request, override, gain);
            updateTimer.request();
        }
    };

    private final ActivityResultLauncher<Intent> calibrationLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                var data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    var reading = new CalibrationReading();
                    reading.halBrightness = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_HAL, Float.NaN);
                    reading.nits = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_NITS, Float.NaN);
                    reading.driverLevel = data.getIntExtra(CalibrationActivity.EXTRA_MEASURED_DBV, -1);
                    reading.available = Float.isFinite(reading.halBrightness);
                    lastTest = reading;
                    render();
                }
            });

    private SettingsUi ui;
    private volatile IBacklightOverrideService service;
    private IBacklightOverrideService observedService;
    private SharedPreferences remoteConfig;
    private BacklightOverridePreference preference;
    private volatile Status latestStatus;
    private CalibrationReading lastTest;
    private boolean miuix;
    private volatile boolean supportsCalibration;
    private int errorTitle;
    private int errorMessage;
    private int resumeCount;

    public record Status(BacklightRequest requested, BacklightRequest actual, float gain) {}

    public record ScreenState(BacklightOverridePreference preference, boolean editable, boolean supportsCalibration,
                              boolean miuix, int errorTitle, int errorMessage,
                              CalibrationReading lastTest, int resumeCount) {}

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        miuix = getPreferences(MODE_PRIVATE).getBoolean(APPEARANCE, false);
        ui = new SettingsUi(this);
        ui.attach();
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumeCount++;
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
        preference = null;
        try {
            if (service != null) preference = service.getPreference();
        } catch (RemoteException | RuntimeException e) {
            service = null;
            Log.w(TAG, "Could not read the live module settings", e);
        }
        supportsCalibration = service != null && discovery.supportsCalibration();

        remoteConfig = null;
        try {
            var config = ((ModuleApplication) getApplication()).getRemoteConfig();
            // Import legacy preferences through the running service before the first restart.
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
            setError(0, 0);
        }
        startStatusUpdates();
    }

    private void setError(int title, int message) {
        errorTitle = title;
        errorMessage = message;
        render();
    }

    private void render() {
        if (ui != null) {
            ui.show(new ScreenState(preference, preference != null && remoteConfig != null,
                    supportsCalibration, miuix, errorTitle, errorMessage, lastTest, resumeCount));
        }
    }

    private void renderStatus() {
        if (ui != null) ui.showStatus(latestStatus);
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

        BacklightOverridePreference next;
        try {
            next = service.getPreference();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not read the live module settings", e);
            setError(R.string.not_loaded_title, R.string.not_loaded_message);
            return false;
        }
        edit.accept(next);
        try {
            if (!writeConfig(remoteConfig, next)) {
                setError(R.string.no_prefs_title, R.string.no_prefs_message);
                return false;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not save the remote settings", e);
            setError(R.string.no_prefs_title, R.string.no_prefs_message);
            return false;
        }

        preference = next;
        try {
            service.putPreference(next);
            setError(0, 0);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Settings were saved but could not be applied to the live module", e);
            setError(R.string.not_loaded_title, R.string.not_loaded_message);
        }
        return true;
    }

    public void setEnabled(boolean enabled) {
        updatePreference(pref -> pref.enabled = enabled);
    }

    public void setDuplicateGain(boolean enabled) {
        updatePreference(pref -> pref.duplicateApplicationWorkaround = enabled);
    }

    public boolean setMinimum(float level) {
        return Float.isFinite(level) && level >= 0.0f && level <= 1.0f
                && updatePreference(pref -> pref.minimumOverrideBacklightLevel = level);
    }

    public void useMiuix(boolean enabled) {
        if (miuix == enabled) return;
        miuix = enabled;
        getPreferences(MODE_PRIVATE).edit().putBoolean(APPEARANCE, enabled).apply();
        render();
    }

    public CalibrationReading readCalibration() {
        var current = service;
        if (!supportsCalibration || current == null) return null;
        try {
            return current.getCalibrationReading();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not read calibration state", e);
            return null;
        }
    }

    public void testPercentage(float level) {
        if (supportsCalibration) calibrationLauncher.launch(CalibrationActivity.createIntent(this, level));
    }

    public void testDriverLevel(int level) {
        if (supportsCalibration) calibrationLauncher.launch(CalibrationActivity.createIntentForDriverLevel(this, level));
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
}
