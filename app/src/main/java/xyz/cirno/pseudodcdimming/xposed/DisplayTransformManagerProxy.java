package xyz.cirno.pseudodcdimming.xposed;

import java.lang.reflect.Method;

final class DisplayTransformManagerProxy {
    private final Object manager;
    private final Method setColorMatrix;
    private final Method getColorMatrix;

    DisplayTransformManagerProxy(Object manager) throws NoSuchMethodException {
        this.manager = manager;
        var type = manager.getClass();
        setColorMatrix = type.getMethod("setColorMatrix", int.class, float[].class);
        getColorMatrix = type.getMethod("getColorMatrix", int.class);
    }

    boolean hasColorMatrix(int level) throws ReflectiveOperationException {
        return getColorMatrix.invoke(manager, level) != null;
    }

    void setColorMatrix(int level, float[] value) throws ReflectiveOperationException {
        setColorMatrix.invoke(manager, level, value);
    }
}
