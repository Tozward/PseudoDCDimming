package xyz.cirno.pseudodcdimming.xposed;

import java.lang.reflect.Method;

public class DisplayDeviceConfigProxy {
    private final Object obj;
    private final Method getNitsFromBacklightMethod;
    final float minimumBacklightNits;

    DisplayDeviceConfigProxy(Object obj) throws NoSuchMethodException {
        this.obj = obj;
        getNitsFromBacklightMethod = Reflect.method(obj.getClass(), "getNitsFromBacklight", float.class);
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
