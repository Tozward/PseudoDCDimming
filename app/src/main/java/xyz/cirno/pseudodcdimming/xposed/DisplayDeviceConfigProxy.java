package xyz.cirno.pseudodcdimming.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XposedHelpers;

public class DisplayDeviceConfigProxy {
    private final Object obj;
    private final Method getNitsFromBacklightMethod;
    final float minimumBacklightNits;

    public DisplayDeviceConfigProxy(Object obj) {
        this.obj = obj;
        getNitsFromBacklightMethod = XposedHelpers.findMethodExact(obj.getClass(), "getNitsFromBacklight", float.class);
        minimumBacklightNits = getNitsFromBacklight(0.0f);
    }

    float getNitsFromBacklight(float backlight) {
        try {
            var value = getNitsFromBacklightMethod.invoke(obj, backlight);
            if (value != null) {
                return (float)value;
            }
        } catch (Exception e) {
            // ignore
        }
        return Float.NaN;
    }
}
