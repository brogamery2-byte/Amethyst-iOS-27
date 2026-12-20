package net.kdt.pojavlaunch.tools;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forge (1.17+) and NeoForge open an early loading window with their own GL context before
 * Minecraft starts. That window crashes in Amethyst's GL layer, so launchers turn it off with
 * {@code earlyWindowControl = false} in config/fml.toml.
 */
public final class FmlEarlyWindow {
    private static final String KEY = "earlyWindowControl";
    private static final Pattern EXISTING = Pattern.compile("(?m)^([ \\t]*)" + KEY + "[ \\t]*=.*$");

    private FmlEarlyWindow() {
    }

    /** Sets earlyWindowControl = false in the given fml.toml, creating the file if needed. */
    public static void disable(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create " + parent.getPath());
        }
        String text = file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
        String updated;
        Matcher matcher = EXISTING.matcher(text);
        if (matcher.find()) {
            updated = matcher.replaceAll("$1" + KEY + " = false");
        } else {
            // A key at the top of the file stays outside any [table], so the loader still reads it.
            updated = KEY + " = false\n" + text;
        }
        if (!updated.equals(text)) {
            Files.write(file.toPath(), updated.getBytes(StandardCharsets.UTF_8));
        }
    }
}
