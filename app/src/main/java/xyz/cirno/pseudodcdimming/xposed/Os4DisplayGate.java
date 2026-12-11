package xyz.cirno.pseudodcdimming.xposed;

import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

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
    private final Method updatePowerState;
    private volatile Object controller;

    Object controller() {
        return controller;
    }

    Os4DisplayGate(Class<?> controllerClass) throws ReflectiveOperationException {
        displayId = instanceField(controllerClass, "mDisplayId", int.class);
        powerRequest = instanceField(controllerClass, "mPowerRequest", null);
        var requestClass = powerRequest.getType();
        policy = instanceField(requestClass, "policy", int.class);
        dimPolicy = Reflect.field(requestClass, "POLICY_DIM").getInt(null);
        brightPolicy = Reflect.field(requestClass, "POLICY_BRIGHT").getInt(null);
        controllerEarly = instanceField(controllerClass, "mScreenActiveEarly", boolean.class);
        requestEarly = instanceField(requestClass, "mScreenActiveEarly", boolean.class);
        powerState = instanceField(controllerClass, "mPowerState", null);
        stateEarly = instanceField(powerState.getType(), "mScreenActiveEarly", boolean.class);
        fadeLevel = instanceField(powerState.getType(), "mColorFadeLevel", float.class);
        reportedState = instanceField(controllerClass, "mReportedScreenStateToPolicy", int.class);
        reportedOn = Reflect.field(controllerClass, "REPORTED_TO_POLICY_SCREEN_ON").getInt(null);
        onUnblocker = instanceField(controllerClass, "mPendingScreenOnUnblocker", null);
        waitingForDoze = instanceField(controllerClass, "mWaitingForScreenOnFromDozeReady", boolean.class);
        updatePowerState = Reflect.method(controllerClass, "updatePowerState");
        if (updatePowerState.getReturnType() != void.class || Modifier.isStatic(updatePowerState.getModifiers())) {
            throw new NoSuchMethodException(controllerClass.getName() + ".updatePowerState");
        }
    }

    private static Field instanceField(Class<?> owner, String name, Class<?> primitiveType)
            throws NoSuchFieldException {
        var field = Reflect.field(owner, name);
        var type = field.getType();
        if (Modifier.isStatic(field.getModifiers())
                || (primitiveType == null ? type.isPrimitive() : type != primitiveType)) {
            throw new NoSuchFieldException(owner.getName() + "." + name + " has an unexpected type");
        }
        return field;
    }

    void observe(XposedInterface xposed, BacklightOverrideService service) {
        xposed.hook(updatePowerState)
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
