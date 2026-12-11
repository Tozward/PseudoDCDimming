package xyz.cirno.pseudodcdimming.xposed;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class PanelBacklight {
    private static final String[] PRIMARY_PATHS = {
            "/sys/class/backlight/panel0-backlight",
            "/sys/class/leds/lcd-backlight",
    };
    private static final long PROBE_RETRY_NANOS = 2_000_000_000L;
    private static final Reading UNAVAILABLE = new Reading(-1, -1);
    private final String[] paths;
    private Source source;
    private boolean probeFailed;
    private long probeFailedAt;

    PanelBacklight() {
        this(PRIMARY_PATHS);
    }

    PanelBacklight(String... paths) {
        this.paths = paths;
    }

    synchronized Reading read() {
        if (source != null) {
            int level = readInteger(source.level());
            if (level >= 0 && level <= source.maximum()) return new Reading(level, source.maximum());
            source = null;
        }
        if (probeFailed && System.nanoTime() - probeFailedAt < PROBE_RETRY_NANOS) return UNAVAILABLE;
        for (String path : paths) {
            int maximum = readInteger(new File(path, "max_brightness"));
            if (maximum <= 0) continue;
            var levelFile = new File(path, "brightness");
            int level = readInteger(levelFile);
            if (level < 0 || level > maximum) continue;
            source = new Source(levelFile, maximum);
            probeFailed = false;
            return new Reading(level, maximum);
        }
        probeFailedAt = System.nanoTime();
        probeFailed = true;
        return UNAVAILABLE;
    }

    private static int readInteger(File attribute) {
        try (var input = new FileInputStream(attribute)) {
            var buffer = new byte[32];
            int size = input.read(buffer);
            if (size <= 0 || size == buffer.length) return -1;
            int value = Integer.parseInt(new String(buffer, 0, size, StandardCharsets.US_ASCII).trim());
            return value >= 0 ? value : -1;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            return -1;
        }
    }

    record Reading(int level, int maximum) {}

    private record Source(File level, int maximum) {}
}
