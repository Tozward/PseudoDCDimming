package xyz.cirno.pseudodcdimming;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewPropertyAnimator;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Toast;

public final class CalibrationActivity extends Activity {
    public static final String EXTRA_TARGET_HAL = "xyz.cirno.pseudodcdimming.calibration.target_hal";
    public static final String EXTRA_MEASURED_HAL = "xyz.cirno.pseudodcdimming.calibration.measured_hal";
    public static final String EXTRA_MEASURED_NITS = "xyz.cirno.pseudodcdimming.calibration.measured_nits";
    public static final String EXTRA_MEASURED_TOTAL_HAL = "xyz.cirno.pseudodcdimming.calibration.measured_total_hal";
    public static final String EXTRA_MEASURED_TOTAL_NITS = "xyz.cirno.pseudodcdimming.calibration.measured_total_nits";
    public static final String EXTRA_MEASURED_MATRIX_GAIN = "xyz.cirno.pseudodcdimming.calibration.measured_matrix_gain";
    public static final String EXTRA_MEASURED_SUBMISSION_COMPLETE =
            "xyz.cirno.pseudodcdimming.calibration.measured_submission_complete";
    public static final String EXTRA_MEASURED_DBV = "xyz.cirno.pseudodcdimming.calibration.measured_dbv";
    public static final String EXTRA_MEASURED_DBV_MAX = "xyz.cirno.pseudodcdimming.calibration.measured_dbv_max";
    public static final String EXTRA_FAILURE_REASON = "xyz.cirno.pseudodcdimming.calibration.failure_reason";
    public static final String EXTRA_REQUESTED_HAL = "xyz.cirno.pseudodcdimming.calibration.requested_hal";
    public static final String EXTRA_APPROXIMATE = "xyz.cirno.pseudodcdimming.calibration.approximate";

    private static final String EXTRA_HARDWARE_DIM_PROBE = "hardware_dim_probe";
    private static final String TAG = "CalibrationActivity";
    private static final long SETTLE_DELAY_MS = 100;
    private static final long SAMPLE_INTERVAL_MS = 100;
    private static final long TEST_BUDGET_MS = 18_000;
    private static final long LEASE_RENEW_INTERVAL_MS = 5_000;
    private static final long WHITE_ENTER_MS = 350;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable sample = this::sampleReading;
    private final Runnable sampleTimeout = this::failTimedOut;
    private final Runnable renewLease = this::renewCalibrationLease;
    private TestSession session;
    private int exitNotice;

    public static Intent createIntent(Context context, float targetHalBrightness, boolean hardwareDimProbe) {
        return new Intent(context, CalibrationActivity.class)
                .putExtra(EXTRA_TARGET_HAL, targetHalBrightness)
                .putExtra(EXTRA_HARDWARE_DIM_PROBE, hardwareDimProbe);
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
        if (hasFocus && session != null) hideSystemBars();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (session != null) hideSystemBars();
    }

    @Override
    public void onMultiWindowModeChanged(boolean inMultiWindowMode, Configuration configuration) {
        super.onMultiWindowModeChanged(inMultiWindowMode, configuration);
        if (inMultiWindowMode && session != null) fail(R.string.calibration_test_primary_display);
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
        if (isFinishing() || session != null) return;
        if (!canTestOnDisplay()) {
            fail(R.string.calibration_test_primary_display);
            return;
        }
        float requestedHal = getIntent().getFloatExtra(EXTRA_TARGET_HAL, Float.NaN);
        if (!CalibrationTarget.isValid(requestedHal)) {
            fail(R.string.calibration_test_invalid_target);
            return;
        }
        setResult(RESULT_CANCELED);
        var test = new TestSession(requestedHal, getIntent().getBooleanExtra(EXTRA_HARDWARE_DIM_PROBE, false));
        session = test;
        try {
            prepareWindow(test);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not prepare the brightness test window", e);
            fail(R.string.calibration_test_service_unavailable);
            return;
        }
        handler.postDelayed(sampleTimeout, TEST_BUDGET_MS);
        application().runDisplayTask(() -> startCalibration(test));
    }

    private ModuleApplication application() {
        return (ModuleApplication) getApplication();
    }

    private boolean canTestOnDisplay() {
        var display = getDisplay();
        return display != null && display.getDisplayId() == Display.DEFAULT_DISPLAY
                && display.getState() == Display.STATE_ON && !isInMultiWindowMode();
    }

    private void startCalibration(TestSession test) {
        if (test.released) return;
        boolean started = false;
        try {
            var discovery = ServiceDiscovery.discover();
            if (!test.released && discovery.supportsCalibration() && discovery.service() != null) {
                test.service = discovery.service();
                started = test.service.startCalibration(test.owner, test.controller.candidate());
            }
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not begin the brightness test", e);
        }
        if (test.released) return;
        if (started) handler.post(() -> {
            if (session == test) {
                handler.postDelayed(sample, SETTLE_DELAY_MS);
                handler.postDelayed(renewLease, LEASE_RENEW_INTERVAL_MS);
            }
        });
        else handler.post(() -> failIfActive(test, R.string.calibration_test_service_unavailable));
    }

    private void renewCalibrationLease() {
        var test = session;
        if (test == null) return;
        application().runDisplayTask(() -> {
            if (test.released) return;
            boolean renewed;
            try {
                renewed = test.service.renewCalibration(test.owner);
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Could not renew the brightness test", e);
                renewed = false;
            }
            boolean accepted = renewed;
            handler.post(() -> {
                if (session != test) return;
                if (accepted) handler.postDelayed(renewLease, LEASE_RENEW_INTERVAL_MS);
                else fail(R.string.calibration_test_service_unavailable);
            });
        });
    }

    private void prepareWindow(TestSession test) {
        var window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        window.setDecorFitsSystemWindows(false);
        var attributes = window.getAttributes();
        attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        window.setAttributes(attributes);
        hideSystemBars();
        View pattern;
        if (test.hardwareDimProbe) {
            pattern = HardwareDimProbe.pattern(this);
        } else {
            pattern = new View(this);
            pattern.setBackgroundColor(Color.WHITE);
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            pattern.setAlpha(0.0f);
            test.reveal = pattern.animate().alpha(1.0f).setDuration(WHITE_ENTER_MS);
        }
        setContentView(pattern);
        if (test.reveal != null) test.reveal.start();
    }

    private void updateCalibration(TestSession test, float candidate) {
        application().runDisplayTask(() -> {
            if (test.released) return;
            boolean updated = false;
            try {
                updated = test.service.updateCalibration(test.owner, candidate);
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Could not update the brightness test", e);
            }
            boolean applied = updated;
            handler.post(() -> {
                if (session != test) return;
                if (applied) handler.postDelayed(sample, SETTLE_DELAY_MS);
                else fail(R.string.calibration_test_service_unavailable);
            });
        });
    }

    private void hideSystemBars() {
        hideSystemBars(getWindow());
    }

    private static void hideSystemBars(Window window) {
        var insetsController = window.getInsetsController();
        if (insetsController == null) return;
        insetsController.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        insetsController.hide(WindowInsets.Type.systemBars());
    }

    private void sampleReading() {
        var test = session;
        if (test == null) return;
        application().runDisplayTask(() -> {
            if (test.released) return;
            try {
                var reading = test.service.getCalibrationReading();
                handler.post(() -> {
                    if (session == test) acceptReading(test, reading);
                });
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Could not read the display during the brightness test", e);
                handler.post(() -> failIfActive(test, R.string.calibration_test_service_unavailable));
            }
        });
    }

    private void acceptReading(TestSession test, CalibrationReading reading) {
        if (reading == null) {
            handler.postDelayed(sample, SAMPLE_INTERVAL_MS);
            return;
        }
        try {
            switch (test.controller.observe(reading.available, reading.halBrightness,
                    reading.driverLevel, reading.requestSequence, reading.contentSequence)) {
                case WAIT -> handler.postDelayed(sample, SAMPLE_INTERVAL_MS);
                case CHANGE_TARGET -> updateCalibration(test, test.controller.candidate());
                case MATCH -> complete(test, reading, false);
                case CLOSEST -> complete(test, reading, true);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not apply the display reading during the brightness test", e);
            fail(R.string.calibration_test_service_unavailable);
        }
    }

    private void complete(TestSession test, CalibrationReading reading, boolean approximate) {
        stopSampling();
        hideSystemBars();
        if (test.hardwareDimProbe) {
            if (reading.driverLevel < 0) {
                fail(R.string.calibration_test_hal_unstable);
                return;
            }
            test.dimControls = HardwareDimProbe.controls(this, reading.driverLevel, this::finish);
            test.dimControls.show();
            hideSystemBars(test.dimControls.getWindow());
        }
        setResult(RESULT_OK, new Intent()
                .putExtra(EXTRA_REQUESTED_HAL, test.requestedHal)
                .putExtra(EXTRA_APPROXIMATE, approximate)
                .putExtra(EXTRA_MEASURED_HAL, reading.halBrightness)
                .putExtra(EXTRA_MEASURED_NITS, reading.nits)
                .putExtra(EXTRA_MEASURED_TOTAL_HAL, reading.totalHalBrightness)
                .putExtra(EXTRA_MEASURED_TOTAL_NITS, reading.totalNits)
                .putExtra(EXTRA_MEASURED_MATRIX_GAIN, reading.matrixGain)
                .putExtra(EXTRA_MEASURED_SUBMISSION_COMPLETE, reading.submissionComplete)
                .putExtra(EXTRA_MEASURED_DBV, reading.driverLevel)
                .putExtra(EXTRA_MEASURED_DBV_MAX, reading.driverMaximum));
    }

    private void failTimedOut() {
        fail(R.string.calibration_test_hal_unstable);
    }

    private void failIfActive(TestSession test, int message) {
        if (session == test) fail(message);
    }

    private void fail(int message) {
        setResult(RESULT_CANCELED, new Intent().putExtra(EXTRA_FAILURE_REASON, getString(message)));
        exitNotice = message;
        finish();
    }

    private void stopSampling() {
        handler.removeCallbacks(sample);
        handler.removeCallbacks(sampleTimeout);
    }

    private void releaseTest() {
        var test = session;
        if (test == null) return;
        session = null;
        test.released = true;
        stopSampling();
        handler.removeCallbacks(renewLease);
        if (test.reveal != null) test.reveal.cancel();

        try {
            if (test.dimControls != null) test.dimControls.dismiss();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not restore the calibration window", e);
        } finally {
            application().runDisplayTask(test::stopCalibration);
        }
    }

    private static final class TestSession {
        private final Binder owner = new Binder();
        private final float requestedHal;
        private final CalibrationController controller;
        private ViewPropertyAnimator reveal;
        private Dialog dimControls;
        private final boolean hardwareDimProbe;
        private volatile boolean released;
        private IBacklightOverrideService service;

        private TestSession(float requestedHal, boolean hardwareDimProbe) {
            this.requestedHal = requestedHal;
            this.hardwareDimProbe = hardwareDimProbe;
            controller = new CalibrationController(requestedHal);
        }

        private void stopCalibration() {
            if (service == null) return;
            try {
                service.stopCalibration(owner);
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Could not release the calibration session", e);
            }
        }
    }
}
