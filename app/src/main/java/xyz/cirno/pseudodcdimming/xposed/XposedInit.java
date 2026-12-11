package xyz.cirno.pseudodcdimming.xposed;

import android.content.pm.IPackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.ServiceDiscovery;
import xyz.cirno.pseudodcdimming.ServiceDiscoveryResult;

public class XposedInit implements IXposedHookLoadPackage {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private static final String DISPLAY_ADAPTER = "com.android.server.display.LocalDisplayAdapter";
    private static final String BACKLIGHT_UPDATE = "pseudodcdimming.update";
    private static final String POWER_MODE_CHANGED = "pseudodcdimming.powerMode";
    private static final String GAIN_SET_EARLY = "pseudodcdimming.gainSetEarly";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam param) {
        if (!"android".equals(param.packageName)) return;
        try {
            hookDisplay(param.classLoader);
        } catch (RuntimeException | LinkageError e) {
            XposedBridge.log(e);
        }
    }

    private void hookDisplay(ClassLoader classLoader) {
        var localDisplayAdapter = XposedHelpers.findClass(DISPLAY_ADAPTER, classLoader);
        var localDisplayDevice = XposedHelpers.findClass(DISPLAY_ADAPTER + "$LocalDisplayDevice", classLoader);
        var backlightAdapter = XposedHelpers.findClass(DISPLAY_ADAPTER + "$BacklightAdapter", classLoader);
        var surfaceControlProxy = XposedHelpers.findClass(DISPLAY_ADAPTER + "$SurfaceControlProxy", classLoader);
        var deviceAdapter = XposedHelpers.findField(localDisplayDevice, "mBacklightAdapter");
        var requestedState = XposedHelpers.findField(localDisplayDevice, "mState");
        var committedState = XposedHelpers.findField(localDisplayDevice, "mCommittedState");
        var version = XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.os.SystemProperties", classLoader),
                "get", "ro.mi.os.version.name");
        boolean hyperOs4 = "OS4.0".equals(version);
        var hookTarget = findBacklightMethod(backlightAdapter, hyperOs4);

        var controllerClass = hyperOs4
                ? XposedHelpers.findClass("com.android.server.display.DisplayPowerController", classLoader)
                : null;
        var displayGate = hyperOs4 ? new Os4DisplayGate(controllerClass) : null;
        var service = new BacklightOverrideService(classLoader, findDisplayHandler(classLoader), displayGate);
        boolean separateDozeBrightness = displayGate != null
                && hookDozeBrightness(classLoader, service);
        if (displayGate != null) displayGate.observe(controllerClass, service);
        XposedHelpers.findAndHookConstructor(localDisplayDevice,
                localDisplayAdapter,
                IBinder.class,
                long.class,
                "android.view.SurfaceControl$StaticDisplayInfo",
                "android.view.SurfaceControl$DynamicDisplayInfo",
                "android.view.SurfaceControl$DesiredDisplayModeSpecs",
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws IllegalAccessException {
                        if (param.hasThrowable() || !((boolean) param.args[6])) return;
                        var token = (IBinder) param.args[1];
                        if (!isInternalDisplay(param.args[3], token, classLoader)) return;
                        var device = param.thisObject;
                        var adapter = deviceAdapter.get(device);
                        var config = XposedHelpers.callMethod(device, "getDisplayDeviceConfig");
                        if (adapter == null || config == null) return;
                        service.attachDisplay(new BacklightAdapterProxy(adapter, device, token,
                                (long) param.args[2], hookTarget, requestedState, committedState),
                                new DisplayDeviceConfigProxy(config));
                    }
                });

        XposedHelpers.findAndHookMethod(surfaceControlProxy, "setDisplayPowerMode", IBinder.class, int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        int mode = (int) param.args[1];
                        boolean clearBefore = !separateDozeBrightness
                                && mode == DimmingPolicy.POWER_MODE_NORMAL;
                        if (service.beginPowerModeChange((IBinder) param.args[0], clearBefore)) {
                            param.setObjectExtra(POWER_MODE_CHANGED,
                                    DimmingPolicy.clearGainAfterPowerMode(mode, separateDozeBrightness));
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.getObjectExtra(POWER_MODE_CHANGED) instanceof Boolean clearAfter) {
                            service.endPowerModeChange(clearAfter && !param.hasThrowable());
                        }
                    }
                });

        XposedBridge.hookMethod(hookTarget, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                var adapter = service.getAdapter(param.thisObject);
                if (adapter == null) return;
                var request = new BacklightRequest((float) param.args[0], (float) param.args[1],
                        (float) param.args[2], (float) param.args[3]);

                boolean canDim = service.canDimDisplay(adapter) && DimmingPolicy.isValidLevel(request.backlightLevel);
                var result = service.calculate(request, canDim);
                if (result.gain < 1.0f) {
                    var last = service.lastUpdate().overrideRequest;
                    boolean gainBeforeBacklight = result.overrideRequest.backlightLevel > last.backlightLevel
                            || !DimmingPolicy.isValidLevel(last.backlightLevel);
                    if (!service.hasGainControl()
                            || (gainBeforeBacklight && !service.setDimmingGain(adapter, result.transformGain()))) {
                        result = BacklightOverrideState.unchanged(request, result.effectivePreference);
                    } else if (gainBeforeBacklight) {
                        param.setObjectExtra(GAIN_SET_EARLY, Boolean.TRUE);
                    }
                }
                if (result.overrideRequest != request) {
                    var brightness = result.overrideRequest;
                    param.args[0] = brightness.sdrBacklightLevel;
                    param.args[1] = brightness.sdrBacklightNits;
                    param.args[2] = brightness.backlightLevel;
                    param.args[3] = brightness.backlightNits;
                }
                param.setObjectExtra(BACKLIGHT_UPDATE, result);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                var adapter = service.getAdapter(param.thisObject);
                if (adapter == null) return;
                var result = (BacklightOverrideState) param.getObjectExtra(BACKLIGHT_UPDATE);
                if (result == null) return;

                boolean canDim = service.canDimDisplay(adapter)
                        && DimmingPolicy.isValidLevel(result.request.backlightLevel);
                if (param.hasThrowable()) {
                    if (param.getObjectExtra(GAIN_SET_EARLY) != null) {
                        service.setDimmingGain(adapter, canDim ? service.lastUpdate().transformGain() : 1.0f);
                    }
                    return;
                }
                if (canDim) {
                    service.setDimmingGain(adapter, result.transformGain());
                } else if (result.overrideRequest == result.request) {
                    // The platform has just submitted its own brightness. A request already
                    // clamped before a power-state change may still be using our higher floor.
                    service.setTransformGain(1.0f);
                }
                if (DimmingPolicy.isValidLevel(result.request.backlightLevel)
                        && service.canRememberBacklight(adapter)) {
                    adapter.remember(result.request, param.args.length == 5 && (boolean) param.args[4]);
                } else {
                    adapter.forget();
                }
                service.publish(result);
            }
        });

        hookServiceDiscovery(classLoader, service);
    }

    private static boolean hookDozeBrightness(ClassLoader classLoader, BacklightOverrideService service) {
        try {
            var featureService = XposedHelpers.findClass(
                    "com.android.server.display.DisplayFeatureManagerService", classLoader);
            var wrapper = XposedHelpers.findField(featureService, "mWrapper");
            XposedHelpers.findAndHookMethod(featureService, "setDozeBrightness", long.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws IllegalAccessException {
                            if (!param.hasThrowable() && (int) param.args[1] > 0
                                    && wrapper.get(param.thisObject) != null) {
                                service.onDozeBrightnessApplied((long) param.args[0]);
                            }
                        }
                    });
            return true;
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "Separate AOD brightness method is unavailable", e);
            return false;
        }
    }

    private static Method findBacklightMethod(Class<?> adapter, boolean hyperOs4) {
        if (hyperOs4) {
            try {
                var method = XposedHelpers.findMethodExact(adapter, "setBacklight",
                        float.class, float.class, float.class, float.class, boolean.class);
                Log.i(TAG, "HyperOS 4 detected, using five-argument backlight hook");
                return method;
            } catch (NoSuchMethodError e) {
                Log.w(TAG, "HyperOS 4 backlight overload is unavailable", e);
            }
        }
        return XposedHelpers.findMethodExact(adapter, "setBacklight",
                float.class, float.class, float.class, float.class);
    }

    private static Handler findDisplayHandler(ClassLoader classLoader) {
        try {
            var displayThread = XposedHelpers.findClass("com.android.server.DisplayThread", classLoader);
            return (Handler) XposedHelpers.callStaticMethod(displayThread, "getHandler");
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "Display handler unavailable, preferences will apply on the next brightness update", e);
            return null;
        }
    }

    private static boolean isInternalDisplay(Object staticInfo, IBinder token, ClassLoader classLoader) {
        if (staticInfo != null) return XposedHelpers.getBooleanField(staticInfo, "isInternal");
        if (token == null) return false;
        if (Build.VERSION.SDK_INT >= 34) DisplayControlProxy.initialize(classLoader);
        var info = SurfaceControlCompat.getStaticDisplayInfo(token);
        return info != null && info.isInternal;
    }

    private void hookServiceDiscovery(ClassLoader classLoader, BacklightOverrideService service) {
        var binderServiceClass = XposedHelpers.findClass(
                "com.android.server.display.DisplayManagerService$BinderService", classLoader);
        XposedHelpers.findAndHookMethod("android.hardware.display.IDisplayManager$Stub", classLoader,
                "onTransact", int.class, Parcel.class, Parcel.class, int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.thisObject.getClass() != binderServiceClass
                                || (int) param.args[0] != ServiceDiscovery.TRANSACTION_SERVICE_DISCOVERY) return;

                        var packageBinder = ServiceManager.getService("package");
                        if (packageBinder == null) return;
                        var pm = IPackageManager.Stub.asInterface(packageBinder);
                        if (!BuildConfig.APPLICATION_ID.equals(pm.getNameForUid(Binder.getCallingUid()))) return;

                        var reply = (Parcel) param.args[2];
                        if (reply == null) {
                            param.setResult(false);
                            return;
                        }
                        var response = new ServiceDiscoveryResult();
                        response.version = IBacklightOverrideService.VERSION;
                        response.service = service.binderService.asBinder();
                        response.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        param.setResult(true);
                    }
                });
    }
}
