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

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.ServiceDiscovery;
import xyz.cirno.pseudodcdimming.ServiceDiscoveryResult;

public class XposedInit extends XposedModule {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private static final String DISPLAY_ADAPTER = "com.android.server.display.LocalDisplayAdapter";

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        var preference = readPreferences();
        try {
            hookDisplay(param.getClassLoader(), preference);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.ERROR, TAG, "Could not install display hooks", e);
        }
    }

    private BacklightOverridePreference readPreferences() {
        try {
            var settings = getRemotePreferences("config");
            var preference = new BacklightOverridePreference();
            preference.enabled = settings.getBoolean("enabled", false);
            preference.minimumOverrideBacklightLevel = settings.getFloat("minimum_brightness", 0.0f);
            preference.duplicateApplicationWorkaround = settings.getBoolean("gain_applied_twice", false);
            return preference;
        } catch (RuntimeException e) {
            log(Log.WARN, TAG, "Remote preferences are unavailable, starting with dimming disabled", e);
            return null;
        }
    }

    private void hookDisplay(ClassLoader loader, BacklightOverridePreference preference)
            throws ReflectiveOperationException {
        var localDisplayAdapter = Reflect.type(loader, DISPLAY_ADAPTER);
        var localDisplayDevice = Reflect.type(loader, DISPLAY_ADAPTER + "$LocalDisplayDevice");
        var backlightAdapter = Reflect.type(loader, DISPLAY_ADAPTER + "$BacklightAdapter");
        var surfaceControlProxy = Reflect.type(loader, DISPLAY_ADAPTER + "$SurfaceControlProxy");
        var systemProperties = Reflect.type(loader, "android.os.SystemProperties");
        var version = Reflect.method(systemProperties, "get", String.class)
                .invoke(null, "ro.mi.os.version.name");
        boolean hyperOs4 = "OS4.0".equals(version);
        var hookTarget = findBacklightMethod(backlightAdapter, hyperOs4);

        var controllerClass = hyperOs4
                ? Reflect.type(loader, "com.android.server.display.DisplayPowerController") : null;
        var displayGate = hyperOs4 ? new Os4DisplayGate(controllerClass) : null;
        var service = new BacklightOverrideService(loader, findDisplayHandler(loader), displayGate, preference);
        boolean separateDozeBrightness = displayGate != null && hookDozeBrightness(loader, service);
        if (displayGate != null) {
            displayGate.observe(this, controllerClass, service);
            hookHdrLayers(loader, service);
        }
        hookDisplayDevice(loader, localDisplayAdapter, localDisplayDevice, hookTarget, service);
        hookPowerMode(surfaceControlProxy, separateDozeBrightness, service);
        hookBacklight(hookTarget, service);
        hookServiceDiscovery(loader, service);
    }

    private void hookDisplayDevice(ClassLoader loader, Class<?> localDisplayAdapter, Class<?> localDisplayDevice,
                                   Method backlightMethod, BacklightOverrideService service)
            throws ReflectiveOperationException {
        var deviceAdapter = Reflect.field(localDisplayDevice, "mBacklightAdapter");
        var requestedState = Reflect.field(localDisplayDevice, "mState");
        var committedState = Reflect.field(localDisplayDevice, "mCommittedState");
        var staticDisplayInfo = Reflect.type(loader, "android.view.SurfaceControl$StaticDisplayInfo");
        var isInternal = Reflect.field(staticDisplayInfo, "isInternal");
        var getConfig = Reflect.method(localDisplayDevice, "getDisplayDeviceConfig");
        var constructor = localDisplayDevice.getDeclaredConstructor(localDisplayAdapter, IBinder.class, long.class,
                staticDisplayInfo, Reflect.type(loader, "android.view.SurfaceControl$DynamicDisplayInfo"),
                Reflect.type(loader, "android.view.SurfaceControl$DesiredDisplayModeSpecs"), boolean.class);
        install(constructor, chain -> {
            Object result = chain.proceed();
            if (!(boolean) chain.getArg(6)) return result;
            var token = (IBinder) chain.getArg(1);
            if (!isInternalDisplay(chain.getArg(3), isInternal, token, loader)) return result;
            var device = chain.getThisObject();
            var adapter = deviceAdapter.get(device);
            var config = getConfig.invoke(device);
            if (adapter != null && config != null) {
                service.attachDisplay(new BacklightAdapterProxy(adapter, device, token,
                        (long) chain.getArg(2), backlightMethod, requestedState, committedState),
                        new DisplayDeviceConfigProxy(config));
            }
            return result;
        });
    }

    private void hookPowerMode(Class<?> surfaceControlProxy, boolean separateDozeBrightness,
                               BacklightOverrideService service) throws NoSuchMethodException {
        install(Reflect.method(surfaceControlProxy, "setDisplayPowerMode", IBinder.class, int.class), chain -> {
            int mode = (int) chain.getArg(1);
            boolean clearBefore = !separateDozeBrightness && mode == DimmingPolicy.POWER_MODE_NORMAL;
            if (!service.beginPowerModeChange((IBinder) chain.getArg(0), clearBefore)) return chain.proceed();
            boolean applied = false;
            try {
                Object result = chain.proceed();
                applied = true;
                return result;
            } finally {
                service.endPowerModeChange(applied && DimmingPolicy.clearGainAfterPowerMode(
                        mode, separateDozeBrightness));
            }
        });
    }

    private void hookHdrLayers(ClassLoader loader, BacklightOverrideService service) {
        try {
            // Reuse the platform listener before HBM applies its screen-coverage threshold.
            var listener = Reflect.type(loader,
                    "com.android.server.display.HighBrightnessModeController$HdrListener");
            install(Reflect.method(listener, "onHdrInfoChanged", IBinder.class,
                    int.class, int.class, int.class, int.class, float.class), chain -> {
                boolean changed = service.onHdrLayersChanged((IBinder) chain.getArg(0), (int) chain.getArg(1));
                try {
                    return chain.proceed();
                } finally {
                    if (changed) service.scheduleReplay();
                }
            });
            log(Log.INFO, TAG, "Observing visible HDR layers on the internal display");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "HDR layer callback unavailable, using the vendor brightness flag", e);
        }
    }

    private void hookBacklight(Method method, BacklightOverrideService service) {
        boolean hasVendorArgument = method.getParameterCount() == 5;
        install(method, chain -> {
            var adapter = service.getAdapter(chain.getThisObject());
            if (adapter == null) return chain.proceed();
            var calibration = service.calibrationState();
            if (service.isObsoleteReplay(calibration)) return null;
            boolean vendorArgument = hasVendorArgument && (boolean) chain.getArg(4);
            var update = service.calculate(adapter, calibration, (float) chain.getArg(0), (float) chain.getArg(1),
                    (float) chain.getArg(2), (float) chain.getArg(3), vendorArgument);
            float previousGain = 1.0f;
            boolean gainSetEarly = false;
            if (update.gain < 1.0f) {
                previousGain = service.appliedGain();
                var previous = service.lastUpdate().overrideRequest;
                boolean gainBeforeBacklight = DimmingPolicy.lowerGainBeforeBrightness(previous,
                        update.overrideRequest, previousGain, update.transformGain());
                if (adapter.hasHdrLayers() || !service.hasGainControl()
                        || (gainBeforeBacklight && !service.setDimmingGain(adapter, update.transformGain()))) {
                    update = BacklightOverrideState.unchanged(update.request, update.effectivePreference, false);
                } else {
                    gainSetEarly = gainBeforeBacklight;
                }
            }
            Object result;
            try {
                if (update.overrideRequest == update.request) {
                    result = chain.proceed();
                } else {
                    var brightness = update.overrideRequest;
                    var args = new Object[hasVendorArgument ? 5 : 4];
                    args[0] = brightness.sdrBacklightLevel;
                    args[1] = brightness.sdrBacklightNits;
                    args[2] = brightness.backlightLevel;
                    args[3] = brightness.backlightNits;
                    if (hasVendorArgument) args[4] = vendorArgument;
                    result = chain.proceed(args);
                }
            } catch (Throwable failure) {
                if (gainSetEarly) service.restoreDimmingGain(adapter, update.transformGain(), previousGain);
                throw failure;
            }
            service.finishBacklight(adapter, calibration, update, vendorArgument);
            return result;
        });
    }

    private boolean hookDozeBrightness(ClassLoader loader, BacklightOverrideService service) {
        try {
            var featureService = Reflect.type(loader, "com.android.server.display.DisplayFeatureManagerService");
            var wrapper = Reflect.field(featureService, "mWrapper");
            install(Reflect.method(featureService, "setDozeBrightness", long.class, int.class), chain -> {
                Object result = chain.proceed();
                if ((int) chain.getArg(1) > 0 && wrapper.get(chain.getThisObject()) != null) {
                    service.onDozeBrightnessApplied((long) chain.getArg(0));
                }
                return result;
            });
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Separate AOD brightness method is unavailable", e);
            return false;
        }
    }

    private static Method findBacklightMethod(Class<?> adapter, boolean hyperOs4) throws NoSuchMethodException {
        if (hyperOs4) {
            try {
                var method = Reflect.method(adapter, "setBacklight",
                        float.class, float.class, float.class, float.class, boolean.class);
                Log.i(TAG, "HyperOS 4 detected, using five-argument backlight hook");
                return method;
            } catch (NoSuchMethodException e) {
                Log.w(TAG, "HyperOS 4 backlight overload is unavailable", e);
            }
        }
        return Reflect.method(adapter, "setBacklight", float.class, float.class, float.class, float.class);
    }

    private static Handler findDisplayHandler(ClassLoader loader) {
        try {
            var displayThread = Reflect.type(loader, "com.android.server.DisplayThread");
            return (Handler) Reflect.method(displayThread, "getHandler").invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Display handler unavailable, preferences will apply on the next brightness update", e);
            return null;
        }
    }

    private static boolean isInternalDisplay(Object staticInfo, Field isInternal, IBinder token, ClassLoader loader)
            throws IllegalAccessException {
        if (staticInfo != null) return isInternal.getBoolean(staticInfo);
        if (token == null) return false;
        if (Build.VERSION.SDK_INT >= 34) DisplayControlProxy.initialize(loader);
        var info = SurfaceControlCompat.getStaticDisplayInfo(token);
        return info != null && info.isInternal;
    }

    private void hookServiceDiscovery(ClassLoader loader, BacklightOverrideService service)
            throws ReflectiveOperationException {
        var binderServiceClass = Reflect.type(loader, "com.android.server.display.DisplayManagerService$BinderService");
        var displayStub = Reflect.type(loader, "android.hardware.display.IDisplayManager$Stub");
        install(Reflect.method(displayStub, "onTransact", int.class, Parcel.class, Parcel.class, int.class), chain -> {
            if (chain.getThisObject().getClass() != binderServiceClass
                    || (int) chain.getArg(0) != ServiceDiscovery.TRANSACTION_SERVICE_DISCOVERY) return chain.proceed();
            var packageBinder = ServiceManager.getService("package");
            if (packageBinder == null) return chain.proceed();
            var pm = IPackageManager.Stub.asInterface(packageBinder);
            int uid = Binder.getCallingUid();
            if (!BuildConfig.APPLICATION_ID.equals(pm.getNameForUid(uid))) return chain.proceed();

            var reply = (Parcel) chain.getArg(2);
            if (reply == null) return false;
            service.authorizeClient(uid);
            var response = new ServiceDiscoveryResult();
            response.version = IBacklightOverrideService.VERSION;
            response.service = service.binderService.asBinder();
            response.remoteConfig = true;
            response.supportsCalibration = true;
            response.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            return true;
        });
    }

    private void install(Executable target, Hooker hooker) {
        hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(hooker);
    }
}
