package xyz.cirno.pseudodcdimming.xposed;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class PanelBacklight {
    private static final String NODE = "/sys/class/backlight/panel0-backlight/";

    private PanelBacklight() {}

    static int readLevel() {
        return readInteger("brightness");
    }

    static int readMaximum() {
        int maximum = readInteger("max_brightness");
        return maximum > 0 ? maximum : -1;
    }

    private static int readInteger(String attribute) {
        try (var input = new FileInputStream(NODE + attribute)) {
            var buffer = new byte[32];
            int size = input.read(buffer);
            if (size <= 0 || size == buffer.length) return -1;
            int value = Integer.parseInt(new String(buffer, 0, size, StandardCharsets.US_ASCII).trim());
            return value >= 0 ? value : -1;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            return -1;
        }
    }
}
