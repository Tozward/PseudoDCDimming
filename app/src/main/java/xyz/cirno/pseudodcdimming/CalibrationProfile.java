package xyz.cirno.pseudodcdimming;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;

public final class CalibrationProfile {
    private static final String PREFERENCES = "display_calibration";
    private static final String VERIFIED_DEVICE = "shennong";
    private static final String VERIFIED_FIRMWARE = "OS4.0.2.0.XNBCNXM";
    private static final float VERIFIED_327_HAL = 0.07207f;

    private CalibrationProfile() {}

    /** Returns the verified HAL value for an exact physical level on this display, if known. */
    public static Float findHalBrightness(Context context, int driverLevel) {
        if (driverLevel <= 0) return null;
        String key = sampleKey(context, driverLevel);
        if (key == null) return null;
        float saved = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getFloat(key, Float.NaN);
        if (CalibrationController.validTarget(saved)) return saved;
        if (driverLevel == 327 && VERIFIED_DEVICE.equals(Build.DEVICE)
                && VERIFIED_FIRMWARE.equals(Build.VERSION.INCREMENTAL)) return VERIFIED_327_HAL;
        return null;
    }

    static void remember(Context context, int driverLevel, float targetHal) {
        if (driverLevel <= 0 || !CalibrationController.validTarget(targetHal)) return;
        String key = sampleKey(context, driverLevel);
        if (key == null) return;
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putFloat(key, targetHal).apply();
    }

    private static String sampleKey(Context context, int driverLevel) {
        var manager = context.getSystemService(DisplayManager.class);
        var display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return null;
        var product = display.getDeviceProductInfo();
        String panelId = product == null ? "" : product.getManufacturerPnpId() + "/" + product.getProductId();
        return Build.FINGERPRINT + "|" + display.getDisplayId() + "|" + panelId + "|" + driverLevel;
    }
}
