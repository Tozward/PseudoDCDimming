package xyz.cirno.pseudodcdimming;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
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
    private static final String ENABLED = "enabled";
    private static final String MINIMUM = "minimum_brightness";
    private static final String DUPLICATE_GAIN = "gain_applied_twice";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final HandlerTimer updateTimer = new HandlerTimer(mainHandler, 100, this::renderStatus);
    private final Runnable onRemoteServiceChanged = this::refreshSettings;

    private final ActivityResultLauncher<Intent> calibrationLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                var data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                var reading = new CalibrationReading();
                reading.halBrightness = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_HAL, Float.NaN);
                reading.nits = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_NITS, Float.NaN);
                reading.totalHalBrightness = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_TOTAL_HAL, Float.NaN);
                reading.totalNits = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_TOTAL_NITS, Float.NaN);
                reading.matrixGain = data.getFloatExtra(CalibrationActivity.EXTRA_MEASURED_MATRIX_GAIN, Float.NaN);
                reading.submissionComplete = data.getBooleanExtra(
                        CalibrationActivity.EXTRA_MEASURED_SUBMISSION_COMPLETE, false);
                reading.driverLevel = data.getIntExtra(CalibrationActivity.EXTRA_MEASURED_DBV, -1);
                reading.driverMaximum = data.getIntExtra(CalibrationActivity.EXTRA_MEASURED_DBV_MAX, -1);
                reading.available = isBrightnessLevel(reading.halBrightness)
                        && Float.isFinite(reading.nits) && reading.nits >= 0.0f;
                if (reading.available) {
                    lastTest = new TestResult(reading,
                            data.getFloatExtra(CalibrationActivity.EXTRA_REQUESTED_HAL, Float.NaN),
                            data.getBooleanExtra(CalibrationActivity.EXTRA_APPROXIMATE, false));
                    render();
                }
            });

    private SettingsUi ui;
    private volatile Session activeSession;
    private Connection displayed = new Connection(null, null, false,
            new PreferencesState(null, null, 0, 0));
    private TestResult lastTest;
    private boolean miuix;
    private boolean refreshing;
    private boolean saving;
    private int resumeCount;

    public record Status(BacklightRequest requested, BacklightRequest submitted, float gain, float matrixGain,
                         boolean submissionComplete, boolean confirmedByProxy) {}

    public record TestResult(CalibrationReading reading, float requested, boolean approximate) {}

    public enum SaveResult { APPLIED, FAILED, INACTIVE }

    public record ScreenState(BacklightOverridePreference preference,
                              BacklightOverridePreference appliedPreference,
                              boolean editable, boolean supportsCalibration,
                              boolean miuix, int errorTitle, int errorMessage,
                              TestResult lastTest, int resumeCount) {}

    private record PreferencesState(BacklightOverridePreference desired, BacklightOverridePreference live,
                                    int errorTitle, int errorMessage) {}

    private record Connection(IBacklightOverrideService service, SharedPreferences config,
                              boolean supportsCalibration, PreferencesState settings) {}

    private static final class Session {
        volatile long refreshVersion;
        volatile StatusSubscription subscription;
        Connection connection; // Settings worker only.
    }

    private final class StatusSubscription extends IBacklightOverrideStateListener.Stub
            implements IBinder.DeathRecipient {
        private final Session session;
        private final IBacklightOverrideService service;
        private volatile Status latest;
        private volatile boolean disconnected;
        private boolean watching; // Settings worker only.

        StatusSubscription(Session session, IBacklightOverrideService service) {
            this.session = session;
            this.service = service;
        }

        @Override
        public void onBacklightUpdated(BacklightRequest request, BacklightRequest submitted, float gain,
                                       float matrixGain, boolean submissionComplete, boolean confirmedByProxy) {
            if (disconnected) return;
            latest = new Status(request, submitted, gain, matrixGain, submissionComplete, confirmedByProxy);
            if (activeSession == session && session.subscription == this) updateTimer.request();
        }

        @Override
        public void binderDied() {
            if (disconnected) return;
            disconnected = true;
            mainHandler.post(() -> {
                if (activeSession != session || session.subscription != this) return;
                renderStatus();
                refreshSettings();
            });
        }
    }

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
        activeSession = new Session();
        resumeCount++;
        saving = false;
        updateTimer.start();
        application().addServiceListener(onRemoteServiceChanged);
        refreshSettings();
    }

    @Override
    protected void onPause() {
        application().removeServiceListener(onRemoteServiceChanged);
        var session = activeSession;
        activeSession = null;
        updateTimer.stop();
        if (session != null) application().runDisplayTask(() -> stopStatusUpdates(session));
        renderStatus();
        super.onPause();
    }

    private ModuleApplication application() {
        return (ModuleApplication) getApplication();
    }

    private void refreshSettings() {
        var session = activeSession;
        if (session == null) return;
        long refreshVersion = ++session.refreshVersion;
        refreshing = true;
        render();
        application().runDisplayTask(() -> {
            if (!isCurrentRefresh(session, refreshVersion)) return;
            var connection = loadSettings();
            if (!isCurrentRefresh(session, refreshVersion)) return;
            session.connection = connection;
            startStatusUpdates(session, connection.service());
            mainHandler.post(() -> {
                if (!isCurrentRefresh(session, refreshVersion)) return;
                displayed = connection;
                refreshing = false;
                render();
                renderStatus();
            });
        });
    }

    private boolean isCurrentRefresh(Session session, long refreshVersion) {
        return activeSession == session && session.refreshVersion == refreshVersion;
    }

    private Connection loadSettings() {
        var discovery = ServiceDiscovery.discover();
        var service = discovery.service();
        BacklightOverridePreference live = null;
        try {
            if (service != null) live = service.getPreference();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not read the live module settings", e);
        }
        if (live == null) service = null;

        SharedPreferences config = null;
        BacklightOverridePreference desired = live;
        var commits = application().preferenceCommits;
        try {
            var candidate = application().getRemoteConfig();
            if (candidate != null) {
                // Import legacy preferences through the running service before the first restart.
                if (live != null && !discovery.remoteConfig() && !commits.isUnconfirmed(candidate)
                        && candidate.getAll().isEmpty() && !storeConfig(candidate, live, live)) {
                    Log.w(TAG, "Could not import the live legacy settings");
                }
                var defaults = live;
                desired = commits.read(candidate, () -> readConfig(candidate, defaults));
                config = candidate;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not open or import the remote settings", e);
        }

        PreferencesState settings;
        if (discovery.versionMismatch()) {
            settings = new PreferencesState(desired, live,
                    R.string.version_mismatch_title, R.string.version_mismatch_message);
        } else if (service == null) {
            settings = new PreferencesState(desired, live, R.string.not_loaded_title, R.string.not_loaded_message);
        } else if (config == null) {
            settings = new PreferencesState(desired, live, R.string.no_prefs_title, R.string.no_prefs_message);
        } else if (commits.isUnconfirmed(config)) {
            settings = unconfirmedSettings(desired, live);
        } else if (!samePreference(desired, live)) {
            settings = pendingSettings(desired, live);
        } else {
            settings = new PreferencesState(desired, live, 0, 0);
        }
        return new Connection(service, config, service != null && discovery.supportsCalibration(), settings);
    }

    private static BacklightOverridePreference readConfig(SharedPreferences config, BacklightOverridePreference live) {
        if (live == null && !config.contains(ENABLED) && !config.contains(MINIMUM)
                && !config.contains(DUPLICATE_GAIN)) return null;
        var defaults = live == null ? new BacklightOverridePreference() : live;
        var stored = new BacklightOverridePreference();
        stored.enabled = config.getBoolean(ENABLED, defaults.enabled);
        float level = config.getFloat(MINIMUM, defaults.minimumOverrideBacklightLevel);
        stored.minimumOverrideBacklightLevel = isBrightnessLevel(level) ? level : defaults.minimumOverrideBacklightLevel;
        stored.duplicateApplicationWorkaround = config.getBoolean(DUPLICATE_GAIN, defaults.duplicateApplicationWorkaround);
        return stored;
    }

    private static boolean samePreference(BacklightOverridePreference first, BacklightOverridePreference second) {
        return first != null && second != null
                && first.enabled == second.enabled
                && first.minimumOverrideBacklightLevel == second.minimumOverrideBacklightLevel
                && first.duplicateApplicationWorkaround == second.duplicateApplicationWorkaround;
    }

    private static boolean isBrightnessLevel(float level) {
        return Float.isFinite(level) && level >= 0.0f && level <= 1.0f;
    }

    private static boolean writeConfig(SharedPreferences config, BacklightOverridePreference pref) {
        return config.edit()
                .putBoolean(ENABLED, pref.enabled)
                .putFloat(MINIMUM, pref.minimumOverrideBacklightLevel)
                .putBoolean(DUPLICATE_GAIN, pref.duplicateApplicationWorkaround)
                .commit();
    }

    private boolean storeConfig(SharedPreferences config, BacklightOverridePreference previous,
                                BacklightOverridePreference proposed) {
        try {
            return application().preferenceCommits.commit(config, previous, proposed,
                    value -> writeConfig(config, value));
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not save the remote settings", e);
            return false;
        }
    }

    private static PreferencesState unconfirmedSettings(BacklightOverridePreference confirmed,
                                                        BacklightOverridePreference live) {
        return new PreferencesState(confirmed, live, R.string.prefs_save_unconfirmed_title,
                R.string.prefs_save_unconfirmed_message);
    }

    private static PreferencesState pendingSettings(BacklightOverridePreference saved, BacklightOverridePreference live) {
        return new PreferencesState(saved, live, R.string.prefs_saved_pending_title,
                R.string.prefs_saved_pending_message);
    }

    private void render() {
        if (ui == null) return;
        var settings = displayed.settings();
        boolean ready = activeSession != null && !refreshing;
        ui.show(new ScreenState(settings.desired(), settings.live(), ready && !saving
                && displayed.service() != null && displayed.config() != null, ready && displayed.supportsCalibration(),
                miuix, settings.errorTitle(), settings.errorMessage(), lastTest, resumeCount));
    }

    private void renderStatus() {
        if (ui == null) return;
        var session = activeSession;
        var subscription = session == null ? null : session.subscription;
        ui.showStatus(subscription == null || subscription.disconnected ? null : subscription.latest);
    }

    private void updatePreference(Consumer<BacklightOverridePreference> edit, Consumer<SaveResult> completed) {
        var session = activeSession;
        if (session == null || refreshing || saving || displayed.service() == null || displayed.config() == null) {
            if (completed != null) completed.accept(SaveResult.FAILED);
            return;
        }
        saving = true;
        render();
        long refreshVersion = session.refreshVersion;
        application().runDisplayTask(() -> {
            // Finish accepted writes before the queued pause cleanup or next session's read.
            var next = savePreference(session.connection, edit);
            session.connection = next;
            mainHandler.post(() -> {
                if (activeSession != session) {
                    if (completed != null) completed.accept(SaveResult.INACTIVE);
                    return;
                }
                saving = false;
                if (!isCurrentRefresh(session, refreshVersion)) {
                    render();
                    if (completed != null) completed.accept(SaveResult.INACTIVE);
                    return;
                }
                displayed = next;
                render();
                if (completed != null) {
                    completed.accept(next.settings().errorTitle() == 0 ? SaveResult.APPLIED : SaveResult.FAILED);
                }
            });
        });
    }

    private Connection savePreference(Connection current, Consumer<BacklightOverridePreference> edit) {
        if (current.service() == null || current.config() == null) return current;
        var previous = current.settings();
        var desired = previous.desired();
        var next = new BacklightOverridePreference();
        next.enabled = desired.enabled;
        next.minimumOverrideBacklightLevel = desired.minimumOverrideBacklightLevel;
        next.duplicateApplicationWorkaround = desired.duplicateApplicationWorkaround;
        edit.accept(next);

        PreferencesState settings;
        if (storeConfig(current.config(), desired, next)) {
            try {
                current.service().putPreference(next);
                settings = new PreferencesState(next, next, 0, 0);
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Settings were saved but could not be applied to the live module", e);
                settings = pendingSettings(next, null);
            }
        } else {
            settings = unconfirmedSettings(desired, previous.live());
        }
        return new Connection(current.service(), current.config(), current.supportsCalibration(), settings);
    }

    public void setEnabled(boolean enabled) {
        updatePreference(pref -> pref.enabled = enabled, null);
    }

    public void setDuplicateGain(boolean enabled) {
        updatePreference(pref -> pref.duplicateApplicationWorkaround = enabled, null);
    }

    public void setMinimum(float level, Consumer<SaveResult> completed) {
        if (isBrightnessLevel(level)) {
            updatePreference(pref -> pref.minimumOverrideBacklightLevel = level, completed);
        } else {
            completed.accept(SaveResult.FAILED);
        }
    }

    public void useMiuix(boolean enabled) {
        if (miuix == enabled) return;
        miuix = enabled;
        getPreferences(MODE_PRIVATE).edit().putBoolean(APPEARANCE, enabled).apply();
        render();
    }

    public void readCalibration(Consumer<CalibrationReading> completed) {
        var session = activeSession;
        if (session == null || refreshing || !displayed.supportsCalibration()) {
            completed.accept(null);
            return;
        }
        long refreshVersion = session.refreshVersion;
        application().runDisplayTask(() -> {
            CalibrationReading reading = null;
            if (isCurrentRefresh(session, refreshVersion) && session.connection.supportsCalibration()) {
                try {
                    reading = session.connection.service().getCalibrationReading();
                } catch (RemoteException | RuntimeException e) {
                    Log.w(TAG, "Could not read calibration state", e);
                }
            }
            var result = reading != null && reading.available && isBrightnessLevel(reading.halBrightness)
                    && Float.isFinite(reading.nits) && reading.nits >= 0.0f ? reading : null;
            mainHandler.post(() -> completed.accept(isCurrentRefresh(session, refreshVersion) ? result : null));
        });
    }

    public void testPercentage(float level, boolean hardwareDimProbe) {
        if (activeSession != null && !refreshing && displayed.supportsCalibration()) {
            calibrationLauncher.launch(CalibrationActivity.createIntent(this, level, hardwareDimProbe));
        }
    }

    private void startStatusUpdates(Session session, IBacklightOverrideService service) {
        var current = session.subscription;
        if (current != null && !current.disconnected && service != null
                && current.service.asBinder().equals(service.asBinder())) return;
        stopStatusUpdates(session);
        if (activeSession != session || service == null) return;

        var subscription = new StatusSubscription(session, service);
        session.subscription = subscription;
        try {
            service.asBinder().linkToDeath(subscription, 0);
            subscription.watching = true;
            service.registerBacklightOverrideStateListener(subscription);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not register the status listener", e);
            if (service.asBinder().isBinderAlive()) stopStatusUpdates(session);
            else subscription.binderDied();
        }
        if (activeSession != session) stopStatusUpdates(session);
    }

    private void stopStatusUpdates(Session session) {
        var subscription = session.subscription;
        if (subscription == null) return;
        session.subscription = null;
        if (subscription.watching) subscription.service.asBinder().unlinkToDeath(subscription, 0);
        if (subscription.disconnected) return;
        try {
            subscription.service.removeBacklightOverrideStateListener(subscription);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not unregister the status listener", e);
        }
    }
}
