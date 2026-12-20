package net.kdt.pojavlaunch.tools;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Headless installer for Forge and NeoForge installer jars.
 *
 * iOS cannot start a child process, but the official installers run their post-processors
 * (binarypatcher, jarsplitter, ...) by starting a new java process, so the GUI installer never
 * finishes. This class performs the same steps without the GUI, and runs each processor
 * inside this JVM in an isolated class loader, which mirrors the official installer's
 * IsolatedClassLoader. Processors whose outputs already exist with the right checksum are skipped,
 * so an interrupted install can be resumed.
 *
 * The in-process processor design follows ForgeProcessorRunner from
 * herbrine8403/Amethyst-iOS-MyRemastered (GPL-3.0).
 */
public final class HeadlessForgeInstaller {

    /** Receives progress. Methods may be called from any thread. */
    public interface Listener {
        void log(String line);
        void progress(int done, int total);
    }

    private static final String MOJANG_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String MOJANG_LIBRARIES = "https://libraries.minecraft.net/";

    private final File installerJar;
    private final File mcDir;
    private final File libDir;
    private final File dataDir;
    private final Listener listener;
    private ZipFile zip;
    private int done;
    private int total;
    private final Map<String, String> data = new HashMap<String, String>();

    private HeadlessForgeInstaller(File installerJar, File mcDir, Listener listener) {
        this.installerJar = installerJar;
        this.mcDir = mcDir;
        this.libDir = new File(mcDir, "libraries");
        this.dataDir = new File(mcDir, ".installer-data");
        this.listener = listener;
    }

    /** @return true if the jar is a Forge/NeoForge style installer (has install_profile.json). */
    public static boolean isInstaller(File jar) {
        try (ZipFile zf = new ZipFile(jar)) {
            return zf.getEntry("install_profile.json") != null;
        } catch (IOException e) {
            return false;
        }
    }

    /** Installs the client. Throws on any failure; safe to call again to resume. */
    public static void install(File installerJar, File mcDir, Listener listener) throws Exception {
        new HeadlessForgeInstaller(installerJar, mcDir, listener).run();
    }

    // ------------------------------------------------------------------------------------------

    private void run() throws Exception {
        zip = new ZipFile(installerJar);
        try {
            JsonObject profile = readJson("install_profile.json");
            if (profile.has("versionInfo")) {
                installLegacy(profile);
            } else {
                installModern(profile);
            }
        } finally {
            zip.close();
        }
    }

    private void installModern(JsonObject profile) throws Exception {
        String mcVersion = str(profile, "minecraft");
        String versionId = str(profile, "version");
        String jsonName = str(profile, "json");
        if (mcVersion == null || versionId == null || jsonName == null || !profile.has("processors")) {
            throw new IOException("This installer uses a format that the built-in installer does not support.");
        }
        log("Installing " + versionId + " for Minecraft " + mcVersion);

        byte[] versionBytes = readEntry(jsonName);
        JsonObject versionJson = parse(versionBytes);
        File versionDir = new File(mcDir, "versions/" + versionId);
        mkdirs(versionDir);
        writeFile(new File(versionDir, versionId + ".json"), versionBytes);

        List<JsonObject> profileLibs = libraries(profile);
        List<JsonObject> versionLibs = libraries(versionJson);
        JsonArray processors = profile.has("processors") ? profile.getAsJsonArray("processors") : new JsonArray();
        total = 2 + profileLibs.size() + versionLibs.size() + processors.size();
        done = 0;
        progress();

        ensureVanilla(mcVersion);
        done++;
        progress();

        extractMavenFolder();
        done++;
        progress();

        // Libraries the processors need must exist; game libraries may still be produced by processors.
        downloadLibraries(profileLibs, true);
        downloadLibraries(versionLibs, false);

        runProcessors(profile, mcVersion);

        deleteRecursive(dataDir);
        addProfile(mcDir, versionId);
        log("Added the launcher profile \"" + profileName(versionId) + "\".");
        log("Finished. " + versionId + " is installed.");
    }

    private void installLegacy(JsonObject profile) throws Exception {
        JsonObject install = profile.getAsJsonObject("install");
        JsonObject versionInfo = profile.getAsJsonObject("versionInfo");
        String versionId = str(versionInfo, "id");
        String mcVersion = install != null ? str(install, "minecraft") : null;
        if (install == null || versionId == null) {
            throw new IOException("This installer uses a format that the built-in installer does not support.");
        }
        log("Installing " + versionId + " (legacy installer)");
        List<JsonObject> libs = new ArrayList<JsonObject>();
        if (versionInfo.has("libraries")) {
            for (JsonElement e : versionInfo.getAsJsonArray("libraries")) {
                libs.add(e.getAsJsonObject());
            }
        }
        total = 3 + libs.size();
        done = 0;
        progress();

        File versionDir = new File(mcDir, "versions/" + versionId);
        mkdirs(versionDir);
        writeFile(new File(versionDir, versionId + ".json"), versionInfo.toString().getBytes(StandardCharsets.UTF_8));
        done++;
        progress();

        if (mcVersion != null) {
            ensureVanilla(mcVersion);
        }
        done++;
        progress();

        String filePath = str(install, "filePath");
        String path = str(install, "path");
        if (filePath != null && path != null) {
            File target = artifactFile(path);
            ZipEntry entry = zip.getEntry(filePath);
            if (entry == null) {
                throw new IOException("The installer does not contain " + filePath);
            }
            mkdirs(target.getParentFile());
            copyStream(zip.getInputStream(entry), new FileOutputStream(target));
            log("Extracted " + target.getName());
        }
        done++;
        progress();

        for (JsonObject lib : libs) {
            String name = str(lib, "name");
            done++;
            progress();
            if (name == null || (path != null && name.equals(path))) {
                continue;
            }
            File target = artifactFile(name);
            if (target.isFile()) {
                continue;
            }
            String base = lib.has("url") ? lib.get("url").getAsString() : MOJANG_LIBRARIES;
            if (!base.endsWith("/")) {
                base = base + "/";
            }
            String relative = libDir.toURI().relativize(target.toURI()).getPath();
            try {
                download(base + relative, target, null);
            } catch (IOException e) {
                // Some legacy entries are server-only or not hosted anymore.
                log("Could not download " + name + ": " + e.getMessage());
            }
        }
        addProfile(mcDir, versionId);
        log("Added the launcher profile \"" + profileName(versionId) + "\".");
        log("Finished. " + versionId + " is installed.");
    }

    // ------------------------------------------------------------------------------------------

    /**
     * Adds (or updates) a launcher profile for the installed version and selects it, as the official
     * installer does. Amethyst only offers versions that have a profile in launcher_profiles.json.
     */
    static void addProfile(File mcDir, String versionId) throws IOException {
        File file = new File(mcDir, "launcher_profiles.json");
        JsonObject root = null;
        if (file.isFile()) {
            try {
                root = parse(readFile(file));
            } catch (RuntimeException e) {
                root = null;
            }
        }
        if (root == null) {
            root = new JsonObject();
        }
        JsonObject profiles = root.has("profiles") && root.get("profiles").isJsonObject()
                ? root.getAsJsonObject("profiles") : new JsonObject();
        // Amethyst finds a profile by the name that the version picker shows, so the key must be the
        // name. Earlier builds keyed it by version id; drop that entry.
        String name = profileName(versionId);
        if (!name.equals(versionId)) {
            profiles.remove(versionId);
        }
        JsonObject profile = profiles.has(name) && profiles.get(name).isJsonObject()
                ? profiles.getAsJsonObject(name) : new JsonObject();
        profile.addProperty("name", name);
        profile.addProperty("lastVersionId", versionId);
        profiles.add(name, profile);
        root.add("profiles", profiles);
        root.addProperty("selectedProfile", name);
        writeFile(file, new GsonBuilder().setPrettyPrinting().create().toJson(root).getBytes(StandardCharsets.UTF_8));
    }

    static String profileName(String versionId) {
        if (versionId.startsWith("neoforge-")) {
            return "NeoForge " + versionId.substring("neoforge-".length());
        }
        int forge = versionId.indexOf("-forge-");
        if (forge > 0) {
            return "Forge " + versionId.substring(0, forge) + "-" + versionId.substring(forge + "-forge-".length());
        }
        return versionId;
    }

    private List<JsonObject> libraries(JsonObject root) {
        List<JsonObject> list = new ArrayList<JsonObject>();
        if (root.has("libraries")) {
            for (JsonElement e : root.getAsJsonArray("libraries")) {
                list.add(e.getAsJsonObject());
            }
        }
        return list;
    }

    private void ensureVanilla(String mcVersion) throws IOException {
        File jsonFile = new File(mcDir, "versions/" + mcVersion + "/" + mcVersion + ".json");
        File jarFile = new File(mcDir, "versions/" + mcVersion + "/" + mcVersion + ".jar");
        JsonObject vanilla = null;
        if (jsonFile.isFile()) {
            try {
                vanilla = parse(readFile(jsonFile));
            } catch (RuntimeException e) {
                vanilla = null;
            }
        }
        if (vanilla == null) {
            log("Downloading the Minecraft " + mcVersion + " version information");
            JsonObject manifest = parse(fetch(MOJANG_MANIFEST));
            String url = null;
            for (JsonElement e : manifest.getAsJsonArray("versions")) {
                JsonObject v = e.getAsJsonObject();
                if (mcVersion.equals(str(v, "id"))) {
                    url = str(v, "url");
                    break;
                }
            }
            if (url == null) {
                throw new IOException("Minecraft " + mcVersion + " is not listed by Mojang");
            }
            byte[] bytes = fetch(url);
            mkdirs(jsonFile.getParentFile());
            writeFile(jsonFile, bytes);
            vanilla = parse(bytes);
        }
        JsonObject client = vanilla.getAsJsonObject("downloads").getAsJsonObject("client");
        String sha1 = str(client, "sha1");
        if (!jarFile.isFile() || (sha1 != null && !sha1.equalsIgnoreCase(sha1Of(jarFile)))) {
            log("Downloading Minecraft " + mcVersion + ".jar");
            download(str(client, "url"), jarFile, sha1);
        }
    }

    private void extractMavenFolder() throws IOException {
        int count = 0;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || !name.startsWith("maven/")) {
                continue;
            }
            File out = new File(libDir, name.substring("maven/".length()));
            requireInside(libDir, out);
            if (out.isFile() && out.length() == entry.getSize()) {
                continue;
            }
            mkdirs(out.getParentFile());
            copyStream(zip.getInputStream(entry), new FileOutputStream(out));
            count++;
        }
        if (count > 0) {
            log("Extracted " + count + " bundled librar" + (count == 1 ? "y" : "ies"));
        }
    }

    private void downloadLibraries(List<JsonObject> libs, boolean required) throws IOException {
        List<String> missing = new ArrayList<String>();
        for (JsonObject lib : libs) {
            done++;
            progress();
            String path;
            String url;
            String sha1;
            JsonObject downloads = lib.has("downloads") ? lib.getAsJsonObject("downloads") : null;
            JsonObject artifact = downloads != null && downloads.has("artifact") ? downloads.getAsJsonObject("artifact") : null;
            if (artifact != null) {
                path = str(artifact, "path");
                url = str(artifact, "url");
                sha1 = str(artifact, "sha1");
            } else {
                String name = str(lib, "name");
                if (name == null) {
                    continue;
                }
                path = libDir.toURI().relativize(artifactFile(name).toURI()).getPath();
                String base = lib.has("url") ? lib.get("url").getAsString() : MOJANG_LIBRARIES;
                url = (base.endsWith("/") ? base : base + "/") + path;
                sha1 = null;
            }
            if (path == null) {
                continue;
            }
            File target = new File(libDir, path);
            requireInside(libDir, target);
            if (target.isFile() && (sha1 == null || sha1.isEmpty() || sha1.equalsIgnoreCase(sha1Of(target)))) {
                continue;
            }
            if (url == null || url.isEmpty()) {
                missing.add(path);
                continue;
            }
            log("Downloading " + target.getName());
            download(url, target, sha1);
        }
        if (required && !missing.isEmpty()) {
            throw new IOException("The installer is missing " + missing.size() + " librar"
                    + (missing.size() == 1 ? "y" : "ies") + ", for example " + missing.get(0));
        }
    }

    // ------------------------------------------------------------------------------------------

    private void runProcessors(JsonObject profile, String mcVersion) throws Exception {
        data.put("SIDE", "client");
        data.put("MINECRAFT_JAR", new File(mcDir, "versions/" + mcVersion + "/" + mcVersion + ".jar").getAbsolutePath());
        data.put("MINECRAFT_VERSION", mcVersion);
        data.put("ROOT", mcDir.getAbsolutePath());
        data.put("INSTALLER", installerJar.getAbsolutePath());
        data.put("LIBRARY_DIR", libDir.getAbsolutePath());

        if (profile.has("data")) {
            for (Map.Entry<String, JsonElement> entry : profile.getAsJsonObject("data").entrySet()) {
                JsonObject sides = entry.getValue().getAsJsonObject();
                if (sides.has("client")) {
                    data.put(entry.getKey(), resolveDataValue(sides.get("client").getAsString()));
                }
            }
        }

        JsonArray processors = profile.getAsJsonArray("processors");
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        System.setOut(new PrintStream(new LineSink(oldOut, false), true));
        System.setErr(new PrintStream(new LineSink(oldErr, true), true));
        try {
            int index = 0;
            for (JsonElement element : processors) {
                index++;
                JsonObject processor = element.getAsJsonObject();
                if (processor.has("sides")) {
                    boolean client = false;
                    for (JsonElement side : processor.getAsJsonArray("sides")) {
                        client |= "client".equals(side.getAsString());
                    }
                    if (!client) {
                        done++;
                        progress();
                        continue;
                    }
                }
                runProcessor(processor, index, processors.size());
                done++;
                progress();
            }
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
    }

    private void runProcessor(JsonObject processor, int index, int count) throws Exception {
        File jar = artifactFile(str(processor, "jar"));
        List<File> classpath = new ArrayList<File>();
        classpath.add(jar);
        if (processor.has("classpath")) {
            for (JsonElement e : processor.getAsJsonArray("classpath")) {
                classpath.add(artifactFile(e.getAsString()));
            }
        }
        for (File file : classpath) {
            if (!file.isFile()) {
                throw new IOException("Processor library is missing: " + file.getPath());
            }
        }

        List<String> args = new ArrayList<String>();
        if (processor.has("args")) {
            for (JsonElement e : processor.getAsJsonArray("args")) {
                args.add(substitute(e.getAsString()));
            }
        }
        Map<File, String> outputs = new HashMap<File, String>();
        if (processor.has("outputs")) {
            for (Map.Entry<String, JsonElement> e : processor.getAsJsonObject("outputs").entrySet()) {
                outputs.put(new File(substitute(e.getKey())), substitute(e.getValue().getAsString()));
            }
        }

        String mainClass;
        try (JarFile jf = new JarFile(jar)) {
            mainClass = jf.getManifest() == null ? null : jf.getManifest().getMainAttributes().getValue("Main-Class");
        }
        if (mainClass == null) {
            throw new IOException("Processor " + jar.getName() + " has no Main-Class");
        }

        String label = jar.getName();
        if (!outputs.isEmpty() && outputsValid(outputs)) {
            log("Step " + index + "/" + count + ": " + label + " (already done)");
            return;
        }
        log("Step " + index + "/" + count + ": " + label);
        for (File out : outputs.keySet()) {
            mkdirs(out.getParentFile());
        }

        List<URL> urls = new ArrayList<URL>();
        for (File file : classpath) {
            urls.add(file.toURI().toURL());
        }
        // Parent = platform loader: the app's own libraries must not shadow the processor's classpath.
        URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), platformLoader());
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            Class<?> main = loader.loadClass(mainClass);
            Method method = main.getMethod("main", String[].class);
            method.invoke(null, (Object) args.toArray(new String[0]));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IOException("Step " + index + " (" + label + ") failed: " + describe(cause), cause);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
            try {
                loader.close();
            } catch (IOException ignored) {
            }
        }

        for (Map.Entry<File, String> e : outputs.entrySet()) {
            File file = e.getKey();
            if (!file.isFile()) {
                throw new IOException("Step " + index + " (" + label + ") did not create " + file.getPath());
            }
            String actual = sha1Of(file);
            if (!actual.equalsIgnoreCase(e.getValue())) {
                file.delete();
                throw new IOException("Step " + index + " (" + label + ") produced a wrong file: " + file.getName()
                        + " (expected " + e.getValue() + ", got " + actual + ")");
            }
        }
    }

    private boolean outputsValid(Map<File, String> outputs) {
        for (Map.Entry<File, String> e : outputs.entrySet()) {
            if (!e.getKey().isFile()) {
                return false;
            }
            try {
                if (!sha1Of(e.getKey()).equalsIgnoreCase(e.getValue())) {
                    return false;
                }
            } catch (IOException ex) {
                return false;
            }
        }
        return true;
    }

    private static ClassLoader platformLoader() {
        try {
            return (ClassLoader) ClassLoader.class.getMethod("getPlatformClassLoader").invoke(null);
        } catch (Throwable ignored) {
            // Java 8: the extension loader is the last loader before the bootstrap loader.
            ClassLoader last = ClassLoader.getSystemClassLoader();
            for (ClassLoader c = last; c != null; c = c.getParent()) {
                last = c;
            }
            return last;
        }
    }

    // ------------------------------------------------------------------------------------------
    // install_profile.json value syntax: [maven:coordinate], 'literal', /file/in/installer, {VARIABLE}

    private String resolveDataValue(String raw) throws IOException {
        if (raw.length() >= 2 && raw.charAt(0) == '[' && raw.charAt(raw.length() - 1) == ']') {
            return artifactFile(raw.substring(1, raw.length() - 1)).getAbsolutePath();
        }
        if (raw.length() >= 2 && raw.charAt(0) == '\'' && raw.charAt(raw.length() - 1) == '\'') {
            return raw.substring(1, raw.length() - 1);
        }
        if (raw.startsWith("/")) {
            return extractData(raw.substring(1)).getAbsolutePath();
        }
        return raw;
    }

    private String substitute(String input) throws IOException {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' && i + 1 < input.length()) {
                out.append(input.charAt(++i));
            } else if (c == '{') {
                int end = input.indexOf('}', i);
                if (end < 0) {
                    throw new IOException("Unclosed { in " + input);
                }
                String key = input.substring(i + 1, end);
                String value = data.get(key);
                if (value == null) {
                    throw new IOException("Unknown installer variable {" + key + "}");
                }
                out.append(value);
                i = end;
            } else if (c == '[') {
                int end = input.indexOf(']', i);
                if (end < 0) {
                    throw new IOException("Unclosed [ in " + input);
                }
                out.append(artifactFile(input.substring(i + 1, end)).getAbsolutePath());
                i = end;
            } else if (c == '\'') {
                int end = input.indexOf('\'', i + 1);
                if (end < 0) {
                    throw new IOException("Unclosed ' in " + input);
                }
                out.append(input, i + 1, end);
                i = end;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private File extractData(String entryName) throws IOException {
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null) {
            throw new IOException("The installer does not contain " + entryName);
        }
        File out = new File(dataDir, entryName);
        requireInside(dataDir, out);
        mkdirs(out.getParentFile());
        copyStream(zip.getInputStream(entry), new FileOutputStream(out));
        return out;
    }

    /** group:artifact:version[:classifier][@extension] to a file in the libraries folder. */
    private File artifactFile(String coordinate) throws IOException {
        if (coordinate == null) {
            throw new IOException("Missing library name");
        }
        String extension = "jar";
        int at = coordinate.indexOf('@');
        if (at >= 0) {
            extension = coordinate.substring(at + 1);
            coordinate = coordinate.substring(0, at);
        }
        String[] parts = coordinate.split(":");
        if (parts.length < 3) {
            throw new IOException("Bad library name: " + coordinate);
        }
        String file = parts[1] + "-" + parts[2] + (parts.length > 3 ? "-" + parts[3] : "") + "." + extension;
        File out = new File(libDir, parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + file);
        requireInside(libDir, out);
        return out;
    }

    // ------------------------------------------------------------------------------------------
    // small helpers

    private void log(String line) {
        if (listener != null) {
            listener.log(line);
        }
    }

    private void progress() {
        if (listener != null) {
            listener.progress(Math.min(done, total), total);
        }
    }

    private static String str(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    private static JsonObject parse(byte[] bytes) {
        return new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private JsonObject readJson(String name) throws IOException {
        return parse(readEntry(name));
    }

    private byte[] readEntry(String name) throws IOException {
        ZipEntry entry = zip.getEntry(name.startsWith("/") ? name.substring(1) : name);
        if (entry == null) {
            throw new IOException("The installer does not contain " + name);
        }
        return readAll(zip.getInputStream(entry));
    }

    private static byte[] readFile(File file) throws IOException {
        return readAll(new FileInputStream(file));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        mkdirs(file.getParentFile());
        OutputStream out = new FileOutputStream(file);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        try {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        } finally {
            in.close();
            out.close();
        }
    }

    private static void mkdirs(File dir) throws IOException {
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Could not create " + dir.getPath());
        }
    }

    private static void requireInside(File root, File file) throws IOException {
        String base = root.getCanonicalPath() + File.separator;
        if (!file.getCanonicalPath().startsWith(base)) {
            throw new IOException("Refusing to write outside " + root.getPath() + ": " + file.getPath());
        }
    }

    private static void deleteRecursive(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        file.delete();
    }

    private static String sha1Of(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest()) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getName());
        if (t.getMessage() != null) {
            sb.append(": ").append(t.getMessage());
        }
        return sb.toString();
    }

    private static byte[] fetch(String url) throws IOException {
        HttpURLConnection c = open(url);
        int code = c.getResponseCode();
        if (code / 100 != 2) {
            throw new IOException("HTTP " + code + " for " + url);
        }
        return readAll(c.getInputStream());
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "Amethyst-iOS headless installer");
        return c;
    }

    private void download(String url, File target, String sha1) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            File part = new File(target.getPath() + ".part");
            try {
                mkdirs(target.getParentFile());
                HttpURLConnection c = open(url);
                int code = c.getResponseCode();
                if (code / 100 != 2) {
                    throw new IOException("HTTP " + code + " for " + url);
                }
                copyStream(c.getInputStream(), new FileOutputStream(part));
                if (sha1 != null && !sha1.isEmpty() && !sha1.equalsIgnoreCase(sha1Of(part))) {
                    throw new IOException("Checksum mismatch for " + url);
                }
                if (target.exists() && !target.delete()) {
                    throw new IOException("Could not replace " + target.getPath());
                }
                if (!part.renameTo(target)) {
                    throw new IOException("Could not move " + part.getPath());
                }
                return;
            } catch (IOException e) {
                last = e;
                part.delete();
                if (attempt < 3) {
                    log("Retrying (" + attempt + "/3): " + e.getMessage());
                }
            }
        }
        throw last;
    }

    /** Forwards what processors print to the listener (and the original stream), one line at a time. */
    private final class LineSink extends OutputStream {
        private final PrintStream original;
        private final boolean error;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        LineSink(PrintStream original, boolean error) {
            this.original = original;
            this.error = error;
        }

        @Override
        public synchronized void write(int b) {
            if (b == '\n') {
                flushLine();
            } else if (b != '\r') {
                buffer.write(b);
            }
        }

        private void flushLine() {
            String line = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            buffer.reset();
            if (!line.isEmpty()) {
                original.println(line);
                if (listener != null) {
                    listener.log((error ? "! " : "  ") + line);
                }
            }
        }
    }

    /** Command line entry point, mainly for testing: HeadlessForgeInstaller installer.jar minecraftDir. */
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: HeadlessForgeInstaller <installer.jar> <minecraft dir>");
            return;
        }
        final PrintStream console = System.out;
        install(new File(args[0]), new File(args[1]), new Listener() {
            @Override
            public void log(String line) {
                console.println("[installer] " + line);
            }

            @Override
            public void progress(int done, int total) {
            }
        });
    }
}
