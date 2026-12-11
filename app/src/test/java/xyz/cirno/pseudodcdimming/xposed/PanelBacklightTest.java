package xyz.cirno.pseudodcdimming.xposed;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PanelBacklightTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void cachesMaximumAndContinuesReadingLiveLevelFromTheSelectedNode() throws IOException {
        var primary = panel("primary", "160\n", "4095\n");
        var fallback = panel("fallback", "48\n", "255\n");
        var reader = new PanelBacklight(primary.getPath(), fallback.getPath());

        assertEquals(new PanelBacklight.Reading(160, 4095), reader.read());
        write(primary, "max_brightness", "unreadable");
        write(primary, "brightness", "327\n");
        assertEquals(new PanelBacklight.Reading(327, 4095), reader.read());

        write(primary, "brightness", "invalid");
        assertEquals(new PanelBacklight.Reading(48, 255), reader.read());
    }

    @Test
    public void cannotPairOneNodesLevelWithAnotherNodesMaximum() throws IOException {
        var first = panel("level-only", "120\n", "0\n");
        var second = panel("invalid-level", "256\n", "255\n");

        assertEquals(new PanelBacklight.Reading(-1, -1),
                new PanelBacklight(first.getPath(), second.getPath()).read());
    }

    private File panel(String name, String level, String maximum) throws IOException {
        var directory = folder.newFolder(name);
        write(directory, "brightness", level);
        write(directory, "max_brightness", maximum);
        return directory;
    }

    private static void write(File directory, String name, String value) throws IOException {
        Files.writeString(new File(directory, name).toPath(), value);
    }
}
