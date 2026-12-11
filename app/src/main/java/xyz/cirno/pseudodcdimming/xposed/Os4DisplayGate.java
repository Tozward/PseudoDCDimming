package xyz.cirno.pseudodcdimming.xposed;

import android.view.Display;

import java.lang.reflect.Field;

import io.github.libxposed.api.XposedInterface;

final class Os4DisplayGate {
    static final int NORMAL_REQUEST = 1;
    static final int READY = 2;
    static final int FULLY_READY = NORMAL_REQUEST | READY;
    private final Field displayId;
    private final Field powerRequest;
    private final Field policy;
    private final int dimPolicy;
    private final int brightPolicy;
    private final Field controllerEarly;
    private final Field requestEarly;
    private final Field powerState;
    private final Field stateEarly;
    private final Field fadeLevel;
    private final Field reportedState;
    private final int reportedOn;
    private final Field onUnblocker;
    private final Field waitingForDoze;
    private volatile Object controller;

    Object controller() {
        return controller;
    }

    Os4DisplayGate(Class<?> controllerClass) throws ReflectiveOperationException {
        displayId = Reflect.field(controllerClass, "mDisplayId");
        powerRequest = Reflect.field(controllerClass, "mPowerRequest");
        var requestClass = powerRequest.getType();
        policy = Reflect.field(requestClass, "policy");
        dimPolicy = Reflect.field(requestClass, "POLICY_DIM").getInt(null);
        brightPolicy = Reflect.field(requestClass, "POLICY_BRIGHT").getInt(null);
        controllerEarly = Reflect.field(controllerClass, "mScreenActiveEarly");
        requestEarly = Reflect.field(requestClass, "mScreenActiveEarly");
        powerState = Reflect.field(controllerClass, "mPowerState");
        stateEarly = Reflect.field(powerState.getType(), "mScreenActiveEarly");
        fadeLevel = Reflect.field(powerState.getType(), "mColorFadeLevel");
        reportedState = Reflect.field(controllerClass, "mReportedScreenStateToPolicy");
        reportedOn = Reflect.field(controllerClass, "REPORTED_TO_POLICY_SCREEN_ON").getInt(null);
        onUnblocker = Reflect.field(controllerClass, "mPendingScreenOnUnblocker");
        waitingForDoze = Reflect.field(controllerClass, "mWaitingForScreenOnFromDozeReady");
    }

    void observe(XposedInterface xposed, Class<?> controllerClass, BacklightOverrideService service)
            throws NoSuchMethodException {
        xposed.hook(Reflect.method(controllerClass, "updatePowerState"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    var target = chain.getThisObject();
                    if (target != controller) {
                        if (displayId.getInt(target) != Display.DEFAULT_DISPLAY) return chain.proceed();
                        controller = target;
                    }
                    var calibration = service.calibrationBrightnessPass();
                    Object result;
                    if (calibration == null) {
                        result = chain.proceed();
                    } else {
                        try {
                            result = chain.proceed();
                        } finally {
                            calibration.leave(target);
                        }
                    }
                    service.onPowerStateUpdated();
                    return result;
                });
    }

    private boolean isNormalRequest(Object current, Object request, Object state)
            throws IllegalAccessException {
        int currentPolicy = policy.getInt(request);
        return (currentPolicy == dimPolicy || currentPolicy == brightPolicy)
                && !controllerEarly.getBoolean(current) && !requestEarly.getBoolean(request)
                && !stateEarly.getBoolean(state);
    }

    int admission() {
        var current = controller;
        if (current == null) return 0;
        try {
            var request = powerRequest.get(current);
            var state = powerState.get(current);
            if (request == null || state == null || !isNormalRequest(current, request, state)) return 0;
            boolean ready = DimmingPolicy.isWakeDisplayReady(reportedState.getInt(current) == reportedOn,
                    onUnblocker.get(current) != null || waitingForDoze.getBoolean(current),
                    fadeLevel.getFloat(state));
            return ready ? FULLY_READY : NORMAL_REQUEST;
        } catch (IllegalAccessException e) {
            return 0;
        }
    }
}
