package net.kdt.pojavlaunch.uikit;

import java.io.*;
import java.lang.reflect.*;
import java.util.jar.*;
import net.kdt.pojavlaunch.*;
import net.kdt.pojavlaunch.tools.ForgeInstallerWindow;
import net.kdt.pojavlaunch.tools.HeadlessForgeInstaller;
import org.lwjgl.glfw.*;

public class UIKit {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;
    public static final int ACTION_MOVE_MOTION = 3;

    private static void patch_FlatLAF_setLinux() {
        String osName = System.getProperty("os.name");
        System.setProperty("os.name", "Linux");
        try {
            Class<?> clazz = ClassLoader.getSystemClassLoader().loadClass("com.formdev.flatlaf.util.SystemInfo");
            // trigger static init
            clazz.getField("isMacOS").get(null);
        } catch (Throwable e) {
            System.out.println("Skipped patch_FlatLAF_setLinux");
            //e.printStackTrace();
        }
        System.setProperty("os.name", osName);
    }

    public static void callback_JavaGUIViewController_launchJarFile(final String filepath, String[] args) throws Throwable {
        // Launch the JAR file
        // Forge and NeoForge installers start child java processes, which iOS does not allow, so the
        // official GUI never finishes. Use the built-in installer instead (set -Dpojav.installer.gui=true
        // to get the original installer GUI back).
        File installerFile = new File(filepath);
        if (System.getProperty("pojav.installer.gui") == null && args.length == 0
                && HeadlessForgeInstaller.isInstaller(installerFile)) {
            ForgeInstallerWindow.show(installerFile, new File(Tools.DIR_GAME_NEW));
            return;
        }

        String mainClassName = null;

        JarFile jarfile = new JarFile(filepath);
        String mainClass = jarfile.getManifest().getMainAttributes().getValue("Main-Class");
        jarfile.close();
        if (mainClass == null) {
            throw new IllegalArgumentException("no main manifest attribute, in \"" + filepath + "\"");
        }

        // LabyMod Installer uses FlatLAF which has some macOS-specific codes, so we make it think it's running on Linux.
        patch_FlatLAF_setLinux();

        Class<?> clazz = ClassLoader.getSystemClassLoader().loadClass(mainClass);
        Method method = clazz.getMethod("main", String[].class);
        method.invoke(null, new Object[]{args});
    }

    static {
        System.load(System.getenv("BUNDLE_PATH") + "/AngelAuraAmethyst");
    }


    // public static native void runOnUIThread(UIKitCallback callback);

    public static native void showError(String title, String message, boolean exitIfOk);
} 
