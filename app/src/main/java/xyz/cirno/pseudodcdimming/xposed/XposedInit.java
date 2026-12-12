package xyz.cirno.pseudodcdimming.xposed;

import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.Trace;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedModule;
import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.ServiceDiscovery;
import xyz.cirno.pseudodcdimming.ServiceDiscoveryResult;

public class XposedInit extends XposedModule {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private static final String DISPLAY_ADAPTER = "com.android.server.display.LocalDisplayAdapter";
    private static final String HBM_HDR_LISTENER = "com.android.server.display.HighBrightnessModeController$HdrListener";
    private static final String DMS_HDR_LISTENER = "com.android.server.display.DisplayManagerService$HdrListener";
    private final ThreadLocal<BacklightSubmission<IBinder>> backlightSubmission = new ThreadLocal<>();
    private volatile boolean observesBacklightSubmission;
    private final NativeSdrPolicy.Privacy privacy = new NativeSdrPolicy.Privacy();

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
        var version = (String) Reflect.method(systemProperties, "get", String.class)
                .invoke(null, "ro.mi.os.version.name");
        boolean hyperOs4 = HyperOsVersion.isOs4(version);
        var hookTarget = findBacklightMethod(backlightAdapter, hyperOs4);

        Os4DisplayGate displayGate = null;
        Class<?> controllerClass = null;
        if (hyperOs4) {
            try {
                controllerClass = Reflect.type(loader, "com.android.server.display.DisplayPowerController");
                displayGate = new Os4DisplayGate(controllerClass);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                log(Log.WARN, TAG, "HyperOS display readiness is unavailable, keeping native brightness", e);
                return;
            }
        }
        var service = new BacklightOverrideService(displayGate, preference);
        if (displayGate != null) {
            try {
                displayGate.observe(this, service);
            } catch (RuntimeException | LinkageError e) {
                log(Log.WARN, TAG, "Could not observe HyperOS display readiness, keeping native brightness", e);
                return;
            }
        }
        if (displayGate != null) {
            hookDozeBrightness(loader, service);
            try {
                service.setCalibrationBrightness(new Os4CalibrationBrightness(this, loader, controllerClass, service));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                log(Log.WARN, TAG, "Native temporary brightness is unavailable for calibration", e);
            }
            hookCommittedOn(loader, service);
            hookEarlyScreenExit(loader, service);
        }
        boolean observesHdr = false;
        if (hyperOs4 || Build.VERSION.SDK_INT >= 33) {
            boolean observesHbm = hookHdrLayers(loader, service, HBM_HDR_LISTENER, HdrContent.Source.HBM);
            boolean observesDms = hookHdrLayers(loader, service, DMS_HDR_LISTENER, HdrContent.Source.DISPLAY);
            observesHdr = observesHbm || observesDms;
            if (observesHdr) hookHdrRegistration(loader, service, observesHbm, observesDms);
        }
        var nativeSdrSupport = observesHdr && hyperOs4 && hookTarget.getParameterCount() == 5
                ? nativeSdrSupport(loader, systemProperties, localDisplayAdapter, backlightAdapter) : null;
        hookDisplayDevice(loader, localDisplayAdapter, localDisplayDevice, hookTarget, service,
                observesHdr || !hyperOs4, nativeSdrSupport);
        hookPowerMode(surfaceControlProxy, service);
        if (hyperOs4) observeBacklightProxy(surfaceControlProxy, hookTarget.getParameterCount() == 5);
        hookBacklight(hookTarget, service);
        hookServiceDiscovery(loader, service);
    }

    private Field nativeSdrSupport(ClassLoader loader, Class<?> properties, Class<?> displayAdapter,
                                   Class<?> backlightAdapter) {
        try {
            var get = Reflect.method(properties, "get", String.class);
            var getBoolean = Reflect.method(properties, "getBoolean", String.class, boolean.class);
            if (!"OS4.0.2.0.XNBCNXM".equals(get.invoke(null, "ro.build.version.incremental"))
                    || !"shennong".equals(get.invoke(null, "ro.product.device"))
                    || !Boolean.TRUE.equals(getBoolean.invoke(null, "vendor.display.disable_sdr_dimming", false))
                    || !Boolean.TRUE.equals(getBoolean.invoke(null, "persist.sys.disable_sdr_dimming", false))
                    || Reflect.field(displayAdapter, "mDisableSdrBrightness").getBoolean(null)) return null;
            var useSurfaceControl = Reflect.field(backlightAdapter, "mUseSurfaceControlBrightness");
            var surfaceControl = Reflect.type(loader, "android.view.SurfaceControl");
            observePrivacyRatio(surfaceControl, "setPrivacyBoostRatio", false);
            observePrivacyRatio(surfaceControl, "setPrivacyBoostTargetRatio", true);
            return useSurfaceControl;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "Native SDR trial requirements could not be verified", e);
            return null;
        }
    }

    private void observePrivacyRatio(Class<?> surfaceControl, String method, boolean target)
            throws NoSuchMethodException {
        install(Reflect.method(surfaceControl, method, float.class), chain -> {
            var result = chain.proceed();
            boolean neutral = (float) chain.getArg(0) == 1.0f;
            if (target) privacy.targetNeutral = neutral;
            else privacy.currentNeutral = neutral;
            return result;
        });
    }

    private void hookDisplayDevice(ClassLoader loader, Class<?> localDisplayAdapter, Class<?> localDisplayDevice,
                                   Method backlightMethod, BacklightOverrideService service,
                                   boolean allowInitiallyMatchedSdr, Field nativeSdrSupport)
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
                        (long) chain.getArg(2), backlightMethod, requestedState, committedState,
                        allowInitiallyMatchedSdr, nativeSdrSupport != null && nativeSdrSupport.getBoolean(adapter)
                                ? new NativeSdrPolicy(privacy) : null),
                        new DisplayDeviceConfigProxy(config));
            }
            return result;
        });
    }

    private void hookPowerMode(Class<?> surfaceControlProxy, BacklightOverrideService service) throws NoSuchMethodException {
        install(Reflect.method(surfaceControlProxy, "setDisplayPowerMode", IBinder.class, int.class), chain -> {
            int mode = (int) chain.getArg(1);
            long power = service.beginPowerModeChange((IBinder) chain.getArg(0), mode);
            if (power < 0) return chain.proceed();
            if (BuildConfig.DISPLAY_TRACE) Trace.beginSection("PDC/power");
            try {
                return chain.proceed();
            } finally {
                if (BuildConfig.DISPLAY_TRACE) Trace.endSection();
                service.endPowerModeChange();
            }
        });
    }

    private boolean hookHdrLayers(ClassLoader loader, BacklightOverrideService service,
                                  String listenerClass, HdrContent.Source source) {
        try {
            // Reuse the platform listener before HBM applies its screen-coverage threshold.
            var listener = Reflect.type(loader, listenerClass);
            Method callback;
            try {
                callback = Reflect.method(listener, "onHdrInfoChanged", IBinder.class,
                        int.class, int.class, int.class, int.class, float.class);
            } catch (NoSuchMethodException e) {
                callback = Reflect.method(listener, "onHdrInfoChanged", IBinder.class,
                        int.class, int.class, int.class, int.class);
            }
            install(callback, chain -> {
                boolean changed = service.onHdrLayersChanged((IBinder) chain.getArg(0), source, (int) chain.getArg(1));
                try {
                    return chain.proceed();
                } finally {
                    if (changed) service.scheduleReplay();
                }
            });
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "HDR layer callback unavailable: " + listenerClass, e);
            return false;
        }
    }

    private void hookHdrRegistration(ClassLoader loader, BacklightOverrideService service,
                                     boolean observesHbm, boolean observesDms) {
        try {
            var listener = Reflect.type(loader, "android.view.SurfaceControlHdrLayerInfoListener");
            for (String method : new String[]{"register", "unregister"}) {
                boolean active = method.equals("register");
                install(Reflect.method(listener, method, IBinder.class), chain -> {
                    String name = chain.getThisObject().getClass().getName();
                    var source = observesHbm && name.equals(HBM_HDR_LISTENER) ? HdrContent.Source.HBM
                            : observesDms && name.equals(DMS_HDR_LISTENER) ? HdrContent.Source.DISPLAY : null;
                    if (source == null) return chain.proceed();
                    var token = (IBinder) chain.getArg(0);
                    boolean changed = service.onHdrRegistration(token, source, active);
                    try {
                        return chain.proceed();
                    } catch (Throwable failure) {
                        if (active) changed |= service.onHdrRegistration(token, source, false);
                        throw failure;
                    } finally {
                        if (changed) service.scheduleReplay();
                    }
                });
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "HDR listener registration observation unavailable", e);
        }
    }

    private void hookCommittedOn(ClassLoader loader, BacklightOverrideService service) {
        try {
            var task = Reflect.type(loader, DISPLAY_ADAPTER + "$LocalDisplayDevice$2");
            var device = Reflect.field(task, "this$1");
            install(Reflect.method(task, "setCommittedState", int.class), chain -> {
                var result = chain.proceed();
                if ((int) chain.getArg(0) == Display.STATE_ON) {
                    service.onDisplayCommitted(device.get(chain.getThisObject()));
                }
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "Committed display-state observation is unavailable", e);
        }
    }

    private void hookEarlyScreenExit(ClassLoader loader, BacklightOverrideService service) {
        try {
            var local = Reflect.type(loader, "com.android.server.display.DisplayManagerService$LocalService");
            install(Reflect.method(local, "setEarlyScreenUpdate", boolean.class), chain -> {
                var result = chain.proceed();
                if (!(boolean) chain.getArg(0)) service.onPowerStateUpdated();
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "Early screen exit observation is unavailable", e);
        }
    }

    private void observeBacklightProxy(Class<?> proxy, boolean hasVendorArgument) {
        observeBacklightProxy(proxy, IBinder.class, float.class);
        if (hasVendorArgument) {
            observeBacklightProxy(proxy, IBinder.class, float.class, float.class, float.class, float.class,
                    boolean.class);
        } else {
            observeBacklightProxy(proxy, IBinder.class, float.class, float.class, float.class, float.class);
        }
    }

    private void observeBacklightProxy(Class<?> proxy, Class<?>... parameters) {
        try {
            var method = Reflect.method(proxy, "setDisplayBrightness", parameters);
            if (method.getReturnType() != boolean.class) return;
            install(method, chain -> {
                Object result = chain.proceed();
                var submission = backlightSubmission.get();
                if (submission != null && result instanceof Boolean accepted) {
                    submission.observe((IBinder) chain.getArg(0), accepted);
                }
                return result;
            });
            observesBacklightSubmission = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log(Log.WARN, TAG, "Platform brightness result is unavailable for this overload", e);
        }
    }

    private void hookBacklight(Method method, BacklightOverrideService service) {
        boolean hasVendorArgument = method.getParameterCount() == 5;
        install(method, chain -> {
            var adapter = service.getAdapter(chain.getThisObject());
            var replay = service.currentReplay();
            if (adapter == null) return replay == null ? chain.proceed() : null;
            if (replay != null && (replay.adapter() != adapter || !service.allowReplay(replay))) {
                service.reconcile(replay, replay.request().powerEpoch());
                return null;
            }
            long sequence = replay == null ? service.beginSystemCall() : replay.request().sequence();
            long power = replay == null ? service.powerEpoch() : replay.request().powerEpoch();
            if (BuildConfig.DISPLAY_TRACE) Trace.beginSection(replay == null ? "PDC/system" : "PDC/replay");
            try {
                return submitBacklight(chain, service, adapter, hasVendorArgument, sequence, power, replay);
            } finally {
                if (BuildConfig.DISPLAY_TRACE) Trace.endSection();
                if (replay == null) service.endSystemCall();
            }
        });
    }

    private Object submitBacklight(Chain chain, BacklightOverrideService service, BacklightAdapterProxy adapter,
                                   boolean hasVendorArgument, long sequence, long power,
                                   BacklightOverrideService.ReplayContext replay) throws Throwable {
        var calibration = service.calibrationState();
        var content = adapter.content();
        boolean vendorArgument = hasVendorArgument && (boolean) chain.getArg(4);
        var update = service.calculate(adapter, calibration, content, (float) chain.getArg(0), (float) chain.getArg(1),
                (float) chain.getArg(2), (float) chain.getArg(3), vendorArgument);
        boolean needsRetry = false;
        Object[] args = null;
        if (update.overrideRequest != update.request) {
            var brightness = update.overrideRequest;
            args = new Object[hasVendorArgument ? 5 : 4];
            args[0] = brightness.sdrBacklightLevel;
            args[1] = brightness.sdrBacklightNits;
            args[2] = brightness.backlightLevel;
            args[3] = brightness.backlightNits;
            // Use the per-request client dimming flag only for an admitted SDR override.
            if (hasVendorArgument) args[4] = true;
        }
        BacklightSubmission<IBinder> observation = null;
        if (observesBacklightSubmission) {
            observation = backlightSubmission.get();
            if (observation == null) {
                observation = new BacklightSubmission<>();
                backlightSubmission.set(observation);
            }
            observation.begin(adapter.displayToken());
        }
        Object result;
        var submission = BacklightSubmission.Result.UNOBSERVED;
        try {
            boolean obsolete = args != null
                    ? !service.canSubmitOverride(adapter, calibration, update, content, sequence, power, replay)
                    : replay != null && !service.canSubmitNativeReplay(replay, update, content);
            if (obsolete) {
                if (replay != null) {
                    service.reconcile(replay, power);
                    return null;
                }
                update = BacklightOverrideState.unchanged(update.request, update.effectivePreference, false);
                args = null;
                needsRetry = true;
            }
            if (BuildConfig.DISPLAY_TRACE) Trace.beginSection("PDC/vendor");
            try {
                result = args == null ? chain.proceed() : chain.proceed(args);
            } finally {
                if (BuildConfig.DISPLAY_TRACE) Trace.endSection();
            }
        } catch (Throwable failure) {
            if (args != null && adapter.nativeSdr != null) adapter.nativeSdr.reject();
            if (replay == null) {
                service.systemCallFailed(adapter, sequence, power, args == null ? null : update.request);
            } else {
                service.reconcileAfterBacklight(replay, power);
            }
            throw failure;
        } finally {
            if (observation != null) submission = observation.end();
        }
        service.finishBacklight(adapter, calibration, content, update, vendorArgument, needsRetry,
                sequence, power, replay, submission);
        return result;
    }

    private void hookDozeBrightness(ClassLoader loader, BacklightOverrideService service) {
        try {
            var featureService = Reflect.type(loader, "com.android.server.display.DisplayFeatureManagerService");
            var wrapper = Reflect.field(featureService, "mWrapper");
            install(Reflect.method(featureService, "setDozeBrightness", long.class, int.class), chain -> {
                long power = service.powerEpoch();
                Object result = chain.proceed();
                if ((int) chain.getArg(1) > 0 && wrapper.get(chain.getThisObject()) != null) {
                    service.onDozeBrightnessApplied((long) chain.getArg(0), power);
                }
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Separate AOD brightness method is unavailable", e);
        }
    }

    private static Method findBacklightMethod(Class<?> adapter, boolean hyperOs4) throws NoSuchMethodException {
        if (hyperOs4) {
            try {
                var method = findBacklightOverload(adapter,
                        float.class, float.class, float.class, float.class, boolean.class);
                Log.i(TAG, "HyperOS 4 detected, using five-argument backlight hook");
                return method;
            } catch (NoSuchMethodException e) {
                Log.w(TAG, "HyperOS 4 backlight overload is unavailable", e);
            }
        }
        return findBacklightOverload(adapter, float.class, float.class, float.class, float.class);
    }

    private static Method findBacklightOverload(Class<?> adapter, Class<?>... parameters)
            throws NoSuchMethodException {
        var method = Reflect.method(adapter, "setBacklight", parameters);
        if (method.getReturnType() != void.class || Modifier.isStatic(method.getModifiers())) {
            throw new NoSuchMethodException(method.toString());
        }
        return method;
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
            if ((int) chain.getArg(0) != ServiceDiscovery.TRANSACTION_SERVICE_DISCOVERY
                    || chain.getThisObject().getClass() != binderServiceClass) return chain.proceed();

            var reply = (Parcel) chain.getArg(2);
            if (reply == null) return false;
            if (!service.isModuleCaller(Binder.getCallingUid())) return chain.proceed();
            var response = new ServiceDiscoveryResult();
            response.version = IBacklightOverrideService.VERSION;
            response.service = service.binderService.asBinder();
            response.remoteConfig = true;
            response.supportsCalibration = service.supportsCalibration();
            response.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            return true;
        });
    }

    private void install(Executable target, Hooker hooker) {
        hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(hooker);
    }
}
