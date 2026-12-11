package xyz.cirno.pseudodcdimming.xposed;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/** Supplies a calibration value to the native temporary strategy without writing its user slider slot. */
final class Os4CalibrationBrightness {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private static final String BRIGHTNESS = "com.android.server.display.brightness.";
    private final ThreadLocal<Pass> pass = new ThreadLocal<>();
    private final Method updateBrightness;
    private final Method getBrightnessInfo;
    private final Field adjustedBrightness;
    private final BacklightOverrideService service;

    Os4CalibrationBrightness(XposedInterface xposed, ClassLoader loader, Class<?> controller,
                             BacklightOverrideService service) throws ReflectiveOperationException {
        updateBrightness = Reflect.method(controller, "updateBrightness");
        getBrightnessInfo = Reflect.method(controller, "getBrightnessInfo");
        adjustedBrightness = Reflect.field(getBrightnessInfo.getReturnType(), "adjustedBrightness");
        this.service = service;
        var strategy = Reflect.type(loader, BRIGHTNESS + "strategy.TemporaryBrightnessStrategy");
        var getTemporary = Reflect.method(strategy, "getTemporaryScreenBrightness");
        var temporaryValue = Reflect.field(strategy, "mTemporaryScreenBrightness");
        int reason = (int) Reflect.field(Reflect.type(loader, BRIGHTNESS + "BrightnessReason"),
                "REASON_TEMPORARY").get(null);
        var applyTemporary = Reflect.method(strategy, "updateBrightness",
                Reflect.type(loader, BRIGHTNESS + "StrategyExecutionRequest"));
        var makeState = Reflect.method(Reflect.type(loader, BRIGHTNESS + "BrightnessUtils"),
                "constructDisplayBrightnessState", int.class, float.class, String.class);
        var animate = Reflect.method(controller, "animateScreenBrightness", float.class, float.class,
                float.class, boolean.class);
        xposed.hook(getTemporary).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            float nativeValue = (float) chain.proceed();
            var current = pass.get();
            if (Float.isNaN(nativeValue) && current != null && service.canApplyCalibration(current.state)) {
                return current.state.targetHal();
            }
            return nativeValue;
        });
        xposed.hook(applyTemporary).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            var current = pass.get();
            if (current == null || !service.canApplyCalibration(current.state)
                    || !Float.isNaN(temporaryValue.getFloat(chain.getThisObject()))) return chain.proceed();
            var state = makeState.invoke(null, reason, current.state.targetHal(), "PseudoDcCalibration");
            current.selected = true;
            service.onCalibrationTemporaryStrategy(current.state);
            return state;
        });
        xposed.hook(animate).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            var current = pass.get();
            if (current == null) return chain.proceed();
            float total = (float) chain.getArg(0);
            float sdr = (float) chain.getArg(1);
            boolean testing = current.selected && service.canApplyCalibration(current.state);
            if (testing) service.setCalibrationSelection(current.state, sdr, total);
            var result = testing ? chain.proceed(new Object[]{total, sdr, 0.0f, chain.getArg(3)}) : chain.proceed();
            if (testing || current.state.restoring() != null) {
                service.onCalibrationBrightnessSelected(current.state, sdr, total);
            }
            return result;
        });
    }

    void enter(BacklightOverrideService.CalibrationState state) {
        pass.set(new Pass(state));
    }

    void leave(Object controller) {
        var current = pass.get();
        pass.remove();
        if (current == null || (!current.selected && current.state.restoring() == null)) return;
        try {
            float target = adjustedBrightness.getFloat(getBrightnessInfo.invoke(controller));
            service.onCalibrationBrightnessSelected(current.state, target, target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not read the target selected for calibration", e);
        }
    }

    boolean requestUpdate(Object controller) {
        if (controller == null) return false;
        try {
            updateBrightness.invoke(controller);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not refresh display brightness for calibration", e);
            return false;
        }
    }

    private static final class Pass {
        private final BacklightOverrideService.CalibrationState state;
        private boolean selected;

        private Pass(BacklightOverrideService.CalibrationState state) {
            this.state = state;
        }
    }
}
