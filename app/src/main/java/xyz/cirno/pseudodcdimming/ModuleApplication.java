package xyz.cirno.pseudodcdimming;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class ModuleApplication extends Application {
    private static final String CONFIG_GROUP = "config";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Runnable> serviceListeners = new ArrayList<>();
    private XposedService xposedService;

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService service) {
                mainHandler.post(() -> updateService(service));
            }

            @Override
            public void onServiceDied(XposedService service) {
                mainHandler.post(() -> {
                    if (xposedService == service) updateService(null);
                });
            }
        });
    }

    SharedPreferences getRemoteConfig() {
        return xposedService == null ? null : xposedService.getRemotePreferences(CONFIG_GROUP);
    }

    void addServiceListener(Runnable listener) {
        serviceListeners.add(listener);
    }

    void removeServiceListener(Runnable listener) {
        serviceListeners.remove(listener);
    }

    private void updateService(XposedService service) {
        if (xposedService == service) return;
        xposedService = service;
        List.copyOf(serviceListeners).forEach(Runnable::run);
    }
}
