package xyz.cirno.pseudodcdimming;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CalibrationActivity extends Activity {
    public static final String EXTRA_TARGET_HAL = "xyz.cirno.pseudodcdimming.calibration.target_hal";
    public static final String EXTRA_TARGET_DBV = "xyz.cirno.pseudodcdimming.calibration.target_dbv";
    public static final String EXTRA_MEASURED_HAL = "xyz.cirno.pseudodcdimming.calibration.measured_hal";
    public static final String EXTRA_MEASURED_NITS = "xyz.cirno.pseudodcdimming.calibration.measured_nits";
    public static final String EXTRA_MEASURED_DBV = "xyz.cirno.pseudodcdimming.calibration.measured_dbv";
    public static final String EXTRA_FAILURE_REASON = "xyz.cirno.pseudodcdimming.calibration.failure_reason";

    private static final String TAG = "CalibrationActivity";
    private static final long SETTLE_DELAY_MS = 320;
    private static final long SAMPLE_INTERVAL_MS = 175;
    private static final long TEST_BUDGET_MS = 13_000;

    private final Binder owner = new Binder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable sample = this::sampleReading;
    private final Runnable sampleTimeout = this::failTimedOut;
    private IBacklightOverrideService service;
    private CalibrationController controller;
    private ExecutorService sampleWorker;
    private boolean brightnessApplied;
    private int requestedDbv;
    private int exitNotice;

    public static Intent createIntent(Context context, float targetHalBrightness) {
        return new Intent(context, CalibrationActivity.class)
                .putExtra(EXTRA_TARGET_HAL, targetHalBrightness);
    }

    public static Intent createIntentForDriverLevel(Context context, int requestedDbv) {
        return new Intent(context, CalibrationActivity.class).putExtra(EXTRA_TARGET_DBV, requestedDbv);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        beginTest();
    }

    @Override
    protected void onPause() {
        releaseTest();
        super.onPause();
    }

    @Override
    protected void onStop() {
        releaseTest();
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && brightnessApplied) hideSystemBars();
    }

    @Override
    public void finish() {
        releaseTest();
        super.finish();
        if (exitNotice != 0) {
            Toast.makeText(getApplicationContext(), exitNotice, Toast.LENGTH_LONG).show();
            exitNotice = 0;
        }
    }

    private void beginTest() {
        if (isFinishing() || service != null) return;
        var display = getDisplay();
        if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY
                || display.getState() != Display.STATE_ON || isInMultiWindowMode()) {
            fail(R.string.calibration_test_primary_display);
            return;
        }

        var intent = getIntent();
        requestedDbv = intent.getIntExtra(EXTRA_TARGET_DBV, -1);
        float requestedHal = intent.getFloatExtra(EXTRA_TARGET_HAL, Float.NaN);
        if ((intent.hasExtra(EXTRA_TARGET_DBV) && requestedDbv <= 0)
                || (intent.hasExtra(EXTRA_TARGET_HAL) && !CalibrationController.validTarget(requestedHal))
                || (requestedDbv <= 0 && !CalibrationController.validTarget(requestedHal))) {
            fail(R.string.calibration_test_invalid_target);
            return;
        }

        var discovery = ServiceDiscovery.discover();
        if (!discovery.supportsCalibration() || discovery.service() == null) {
            fail(R.string.calibration_test_service_unavailable);
            return;
        }

        var candidate = discovery.service();
        try {
            float initialWindow = requestedHal;
            if (!CalibrationController.validTarget(initialWindow)) {
                var stored = CalibrationProfile.findHalBrightness(this, requestedDbv);
                initialWindow = stored == null ? initialSearchTarget(candidate) : stored;
                if (!CalibrationController.validTarget(initialWindow)) {
                    fail(R.string.calibration_test_dbv_range);
                    return;
                }
            }
            if (!candidate.startCalibration(owner)) {
                fail(R.string.calibration_test_service_unavailable);
                return;
            }
            service = candidate;

            var window = getWindow();
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            window.setDecorFitsSystemWindows(false);
            var attributes = window.getAttributes();
            attributes.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            window.setAttributes(attributes);
            controller = new CalibrationController(initialWindow, requestedHal, requestedDbv);
            applyBrightness(controller.windowCandidate());

            var white = new View(this);
            white.setBackgroundColor(Color.WHITE);
            setContentView(white);
            hideSystemBars();

            exitNotice = 0;
            sampleWorker = Executors.newSingleThreadExecutor(task -> new Thread(task, "DisplayCalibration"));
            handler.postDelayed(sampleTimeout, TEST_BUDGET_MS);
            handler.postDelayed(sample, SETTLE_DELAY_MS);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not begin the brightness test", e);
            fail(R.string.calibration_test_service_unavailable);
        }
    }

    private float initialSearchTarget(IBacklightOverrideService candidate) throws RemoteException {
        var reading = candidate.getCalibrationReading();
        if (reading != null && reading.driverMaximum > 0) {
            if (requestedDbv > reading.driverMaximum) return Float.NaN;
            // Seed the search only. A result is saved only after the driver returns the exact level.
            return (float) requestedDbv / reading.driverMaximum;
        }
        if (reading != null && CalibrationController.validTarget(reading.halBrightness)) {
            return reading.halBrightness;
        }
        return 0.1f;
    }

    private void applyBrightness(float brightness) {
        var window = getWindow();
        var attributes = window.getAttributes();
        attributes.screenBrightness = brightness;
        window.setAttributes(attributes);
        brightnessApplied = true;
    }

    private void hideSystemBars() {
        var insetsController = getWindow().getInsetsController();
        if (insetsController == null) return;
        insetsController.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        insetsController.hide(WindowInsets.Type.systemBars());
    }

    private void sampleReading() {
        var worker = sampleWorker;
        var current = service;
        if (worker == null || current == null) return;
        worker.execute(() -> {
            try {
                var reading = current.getCalibrationReading();
                handler.post(() -> {
                    if (sampleWorker == worker) acceptReading(reading);
                });
            } catch (RemoteException | RuntimeException e) {
                handler.post(() -> {
                    if (sampleWorker != worker) return;
                    Log.w(TAG, "Could not read the display during the brightness test", e);
                    fail(R.string.calibration_test_service_unavailable);
                });
            }
        });
    }

    private void acceptReading(CalibrationReading reading) {
        if (reading == null) {
            handler.postDelayed(sample, SAMPLE_INTERVAL_MS);
            return;
        }
        try {
            switch (controller.observe(reading.available, reading.halBrightness,
                    reading.driverLevel, reading.driverMaximum)) {
                case WAIT -> handler.postDelayed(sample, SAMPLE_INTERVAL_MS);
                case CHANGE_TARGET -> {
                    applyBrightness(controller.windowCandidate());
                    handler.postDelayed(sample, SETTLE_DELAY_MS);
                }
                case MATCH -> complete(reading, true);
                case MATCH_WITHOUT_DBV -> complete(reading, false);
                case DRIVER_UNAVAILABLE -> fail(R.string.calibration_test_driver_unavailable);
                case OUT_OF_RANGE -> fail(R.string.calibration_test_dbv_range);
                case UNREACHABLE -> fail(requestedDbv > 0 ? R.string.calibration_test_dbv_unreachable
                        : R.string.calibration_test_hal_unstable);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not apply the display reading during the brightness test", e);
            fail(R.string.calibration_test_service_unavailable);
        }
    }

    private void complete(CalibrationReading reading, boolean driverAvailable) {
        stopSampling();
        if (driverAvailable) {
            CalibrationProfile.remember(this, reading.driverLevel, reading.halBrightness);
        } else {
            exitNotice = R.string.calibration_test_driver_unavailable;
        }
        setResult(RESULT_OK, new Intent()
                .putExtra(EXTRA_MEASURED_HAL, reading.halBrightness)
                .putExtra(EXTRA_MEASURED_NITS, reading.nits)
                .putExtra(EXTRA_MEASURED_DBV, driverAvailable ? reading.driverLevel : -1));
    }

    private void failTimedOut() {
        if (requestedDbv > 0) {
            fail(controller.sawDriverLevel() ? R.string.calibration_test_dbv_unreachable
                    : R.string.calibration_test_driver_unavailable);
        } else {
            fail(R.string.calibration_test_hal_unstable);
        }
    }

    private void fail(int message) {
        setResult(RESULT_CANCELED, new Intent().putExtra(EXTRA_FAILURE_REASON, getString(message)));
        exitNotice = message;
        finish();
    }

    private void stopSampling() {
        handler.removeCallbacks(sample);
        handler.removeCallbacks(sampleTimeout);
        var worker = sampleWorker;
        sampleWorker = null;
        if (worker != null) worker.shutdownNow();
    }

    private void releaseTest() {
        stopSampling();
        var current = service;
        service = null;
        controller = null;

        try {
            if (brightnessApplied) {
                brightnessApplied = false;
                var window = getWindow();
                var attributes = window.getAttributes();
                attributes.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                window.setAttributes(attributes);
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } finally {
            if (current != null) {
                try {
                    current.stopCalibration(owner);
                } catch (RemoteException | RuntimeException e) {
                    Log.w(TAG, "Could not release the calibration session", e);
                }
            }
        }
    }
}
