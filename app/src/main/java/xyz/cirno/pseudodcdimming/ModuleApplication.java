package xyz.cirno.pseudodcdimming;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class ModuleApplication extends Application {
    private static final String CONFIG_GROUP = "config";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Runnable> serviceListeners = new ArrayList<>();
    final RemotePreferenceCommitGuard<BacklightOverridePreference> preferenceCommits =
            new RemotePreferenceCommitGuard<>(); // Display worker only.
    private final ExecutorService displayWorker = new ThreadPoolExecutor(
            0, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            task -> new Thread(task, "PseudoDcClient"));
    private volatile XposedService xposedService;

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

    void runDisplayTask(Runnable task) {
        displayWorker.execute(task);
    }

    SharedPreferences getRemoteConfig() {
        var service = xposedService;
        return service == null ? null : service.getRemotePreferences(CONFIG_GROUP);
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
