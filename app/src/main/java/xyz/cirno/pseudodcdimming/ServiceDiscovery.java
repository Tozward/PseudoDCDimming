package xyz.cirno.pseudodcdimming;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

public class ServiceDiscovery {
    public static final int TRANSACTION_SERVICE_DISCOVERY = 0x67000000 | 114514;
    private static final String TAG = "ServiceDiscovery";
    private static final Result UNAVAILABLE = new Result(null, false, false, false);
    private static volatile IBinder displayManager;

    record Result(IBacklightOverrideService service, boolean versionMismatch, boolean remoteConfig, boolean supportsCalibration) {}

    private static IBinder getDisplayManager() {
        var cached = displayManager;
        if (cached != null && cached.isBinderAlive()) return cached;
        try {
            var service = ServiceManager.getService(Context.DISPLAY_SERVICE);
            displayManager = service;
            return service;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not obtain the display service", e);
            return null;
        }
    }

    static Result discover() {
        final var ds = getDisplayManager();
        if (ds == null) return UNAVAILABLE;

        final var req = Parcel.obtain();
        final var resp = Parcel.obtain();
        try {
            if (!ds.transact(TRANSACTION_SERVICE_DISCOVERY, req, resp, 0)) return UNAVAILABLE;

            var reply = ServiceDiscoveryResult.CREATOR.createFromParcel(resp);
            if (reply.version == 0) return UNAVAILABLE;
            if (reply.version != IBacklightOverrideService.VERSION) {
                return new Result(null, true, false, false);
            }
            return new Result(IBacklightOverrideService.Stub.asInterface(reply.service),
                    false, reply.remoteConfig, reply.supportsCalibration);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Could not discover the module service", e);
        } finally {
            req.recycle();
            resp.recycle();
        }
        return UNAVAILABLE;
    }
}
