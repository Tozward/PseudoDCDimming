package xyz.cirno.pseudodcdimming.xposed;

import android.view.Display;

import java.lang.reflect.Field;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

final class Os4DisplayGate {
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

    Os4DisplayGate(Class<?> controllerClass) {
        displayId = XposedHelpers.findField(controllerClass, "mDisplayId");
        powerRequest = XposedHelpers.findField(controllerClass, "mPowerRequest");
        var requestClass = powerRequest.getType();
        policy = XposedHelpers.findField(requestClass, "policy");
        dimPolicy = XposedHelpers.getStaticIntField(requestClass, "POLICY_DIM");
        brightPolicy = XposedHelpers.getStaticIntField(requestClass, "POLICY_BRIGHT");
        controllerEarly = XposedHelpers.findField(controllerClass, "mScreenActiveEarly");
        requestEarly = XposedHelpers.findField(requestClass, "mScreenActiveEarly");
        powerState = XposedHelpers.findField(controllerClass, "mPowerState");
        stateEarly = XposedHelpers.findField(powerState.getType(), "mScreenActiveEarly");
        fadeLevel = XposedHelpers.findField(powerState.getType(), "mColorFadeLevel");
        reportedState = XposedHelpers.findField(controllerClass, "mReportedScreenStateToPolicy");
        reportedOn = XposedHelpers.getStaticIntField(controllerClass, "REPORTED_TO_POLICY_SCREEN_ON");
        onUnblocker = XposedHelpers.findField(controllerClass, "mPendingScreenOnUnblocker");
        waitingForDoze = XposedHelpers.findField(controllerClass, "mWaitingForScreenOnFromDozeReady");
    }

    void observe(Class<?> controllerClass, BacklightOverrideService service) {
        XposedHelpers.findAndHookMethod(controllerClass, "updatePowerState", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws IllegalAccessException {
                if (displayId.getInt(param.thisObject) != Display.DEFAULT_DISPLAY) return;
                if (controller == null) XposedBridge.log("Pseudo DC: observing the HyperOS 4 display policy");
                controller = param.thisObject;
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject == controller && !param.hasThrowable()) {
                    service.onPowerStateUpdated();
                }
            }
        });
    }

    boolean hasNormalBrightnessRequest() {
        var current = controller;
        if (current == null) return false;
        try {
            var request = powerRequest.get(current);
            var state = powerState.get(current);
            return request != null && state != null && isNormalRequest(current, request, state);
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    private boolean isNormalRequest(Object current, Object request, Object state)
            throws IllegalAccessException {
        int currentPolicy = policy.getInt(request);
        return (currentPolicy == dimPolicy || currentPolicy == brightPolicy)
                && !controllerEarly.getBoolean(current) && !requestEarly.getBoolean(request)
                && !stateEarly.getBoolean(state);
    }

    boolean isReady() {
        var current = controller;
        if (current == null) return false;
        try {
            var request = powerRequest.get(current);
            var state = powerState.get(current);
            if (request == null || state == null || !isNormalRequest(current, request, state)) {
                return false;
            }
            return DimmingPolicy.isWakeDisplayReady(reportedState.getInt(current) == reportedOn,
                    onUnblocker.get(current) != null || waitingForDoze.getBoolean(current),
                    fadeLevel.getFloat(state));
        } catch (IllegalAccessException e) {
            return false;
        }
    }
}
