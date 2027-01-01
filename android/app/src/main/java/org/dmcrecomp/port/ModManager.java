package org.dmcrecomp.port;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Installs file-replacement mods without touching the user's game folder.
 *
 * The engine looks for every file in the app-private UserData folder before the game folder
 * (dmc_vfs_resolve_read_path), and merges both when listing folders. Each mod is unpacked to
 * Mods/<name>/files/ and, while enabled, linked into the matching place under UserData.
 * Turning a mod off only removes its links, so the original file is used again.
 *
 * Plain Java on purpose (no Android classes), so it can be tested on a PC.
 */
final class ModManager {

    static final class Mod {
        final String       name;
        final File         dir;
        final boolean      enabled;
        final List<String> paths; /* relative to the game folder, '/' separated */
        final long         bytes;

        Mod(String name, File dir, boolean enabled, List<String> paths, long bytes) {
            this.name = name;
            this.dir = dir;
            this.enabled = enabled;
            this.paths = paths;
            this.bytes = bytes;
        }
    }

    private static final String DISABLED_MARKER = "disabled";
    private static final String FILES_DIR       = "files";
    private static final String STAGING_DIR     = ".staging";
    private static final String DLC_ROOT        = "DevilGame/Published/Content/";
    private static final long   MIN_FREE_BYTES  = 200L * 1024L * 1024L;
    private static final long   SPACE_CHECK_BYTES = 16L * 1024L * 1024L;

    private static final Set<String> GAME_EXTENSIONS = new HashSet<>(Arrays.asList(
            "upk", "tfc", "bik", "apk", "ini",
            "int", "esn", "fra", "deu", "ita", "dut", "pol", "ptb", "rus"));

    private static final String[] DLC_FOLDERS = {
            "DLCVergilsDownfall", "DLCBloodyPalace", "DLCDanteOriginal",
            "DLCWeaponsBone", "DLCWeaponsSamurai", "DLCWeaponsGold"
    };

    private final File modsRoot;
    private final File userData;

    ModManager(File appFilesDir) {
        modsRoot = new File(appFilesDir, "Mods");
        userData = new File(appFilesDir, "UserData");
    }

    synchronized List<Mod> list() {
        List<Mod> mods = new ArrayList<>();
        for (File dir : sortedChildren(modsRoot)) {
            File files = new File(dir, FILES_DIR);
            if (dir.getName().startsWith(".") || !files.isDirectory()) continue;
            List<String> paths = new ArrayList<>();
            long bytes = collectFiles(files, "", paths);
            mods.add(new Mod(dir.getName(), dir, !new File(dir, DISABLED_MARKER).exists(), paths, bytes));
        }
        return mods;
    }

    /** Unpacks a mod archive. Importing the same name again replaces the earlier copy. */
    synchronized Mod importZip(InputStream in, String archiveName) throws IOException {
        File staging = new File(modsRoot, STAGING_DIR);
        deleteRecursive(staging);
        File files = new File(staging, FILES_DIR);
        if (!files.mkdirs()) throw new IOException("Could not create the mod folder");
        try {
            unpack(in, files);
            File dir = new File(modsRoot, modName(archiveName));
            deleteRecursive(dir);
            if (!staging.renameTo(dir)) throw new IOException("Could not save the mod");
            List<String> paths = new ArrayList<>();
            long bytes = collectFiles(new File(dir, FILES_DIR), "", paths);
            return new Mod(dir.getName(), dir, true, paths, bytes);
        } finally {
            deleteRecursive(staging);
        }
    }

    private void unpack(InputStream in, File files) throws IOException {
        Set<String> seen = new HashSet<>();
        boolean anyEntry = false;
        long untilSpaceCheck = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(in, 256 * 1024))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                anyEntry = true;
                String path = entry.isDirectory() ? null : gamePath(entry.getName());
                if (path == null) continue;
                if (!seen.add(path.toLowerCase(Locale.ROOT))) {
                    throw new IOException("This zip contains two versions of "
                            + path.substring(path.lastIndexOf('/') + 1)
                            + ". Zip only the version you want to use.");
                }
                File out = new File(files, path);
                File parent = out.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("Could not create a folder for " + path);
                }
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = zip.read(buffer)) > 0) {
                        if (untilSpaceCheck <= 0) { /* asking the system is slow, so not every block */
                            if (files.getUsableSpace() < MIN_FREE_BYTES) {
                                throw new IOException("Not enough free storage");
                            }
                            untilSpaceCheck = SPACE_CHECK_BYTES;
                        }
                        os.write(buffer, 0, n);
                        untilSpaceCheck -= n;
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("The zip has file names that cannot be read");
        }
        if (!anyEntry) {
            throw new IOException("This is not a zip file. Unpack .rar or .7z mods on a PC and zip the contents.");
        }
        if (seen.isEmpty()) {
            throw new IOException("No supported game files found. Settings (.ini) and Texmod (.tpf) mods cannot be added here.");
        }
    }

    /**
     * Works out where a file from a mod archive belongs in the game folder.
     * Returns null for files that are not replaceable game content (readmes, programs, settings).
     */
    static String gamePath(String entryName) {
        String[] raw = entryName.replace('\\', '/').split("/");
        List<String> parts = new ArrayList<>();
        for (String part : raw) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.startsWith(".") || part.contains(":") || part.equals("__MACOSX")) return null;
            parts.add(part);
        }
        if (parts.isEmpty()) return null;
        String file = parts.get(parts.size() - 1);
        int dot = file.lastIndexOf('.');
        if (dot <= 0) return null;
        String ext = file.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!GAME_EXTENSIONS.contains(ext)) return null;

        String path = null;
        for (int i = 0; i < parts.size() - 1 && path == null; i++) {
            String part = parts.get(i);
            String rest = String.join("/", parts.subList(i + 1, parts.size()));
            if (part.equalsIgnoreCase("DevilGame"))            path = "DevilGame/" + rest;
            else if (part.equalsIgnoreCase("Engine"))          path = "Engine/" + rest;
            else if (part.equalsIgnoreCase("CookedPCConsole")) path = "DevilGame/CookedPCConsole/" + rest;
            else if (part.equalsIgnoreCase("Published"))       path = "DevilGame/Published/" + rest;
            else if (part.equalsIgnoreCase("Movies"))          path = "DevilGame/Movies/" + rest;
            else {
                for (String dlc : DLC_FOLDERS) {
                    if (part.equalsIgnoreCase(dlc)) path = DLC_ROOT + dlc + "/" + rest;
                }
            }
        }
        if (path == null) {
            return ext.equals("upk") ? "DevilGame/CookedPCConsole/" + file : null;
        }
        /* The launcher writes the main settings itself on every start. */
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("devilgame/config/") || lower.startsWith("engine/config/")) return null;
        return path;
    }

    synchronized void setEnabled(Mod mod, boolean enabled) throws IOException {
        File marker = new File(mod.dir, DISABLED_MARKER);
        if (enabled) {
            Files.deleteIfExists(marker.toPath());
        } else if (!marker.exists() && !marker.createNewFile()) {
            throw new IOException("Could not save the mod setting");
        }
    }

    synchronized void remove(Mod mod) {
        deleteRecursive(mod.dir);
    }

    /**
     * Makes UserData match the enabled mods. Safe to call repeatedly, but not while the game runs.
     * Returns a message for every mod that could not be fully applied.
     */
    synchronized List<String> apply(File gameDir) throws IOException {
        removeLinks(userData);
        List<String> problems = new ArrayList<>();
        for (Mod mod : list()) {
            if (!mod.enabled) continue;
            String missing = missingDlc(mod, gameDir);
            if (missing != null) {
                problems.add(mod.name + " needs " + missing + ", which is not in your game folder.");
                continue;
            }
            int skipped = 0;
            for (String path : mod.paths) {
                File target = resolveIgnoringCase(userData, path);
                if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    skipped++;
                    continue;
                }
                Files.createDirectories(target.getParentFile().toPath());
                Files.createSymbolicLink(target.toPath(),
                        new File(new File(mod.dir, FILES_DIR), path).getAbsoluteFile().toPath());
            }
            if (skipped > 0) {
                problems.add(mod.name + ": " + skipped + " of " + mod.paths.size()
                        + " files skipped because another mod or the app already replaces them.");
            }
        }
        return problems;
    }

    private static String missingDlc(Mod mod, File gameDir) {
        if (gameDir == null) return null;
        for (String path : mod.paths) {
            for (String dlc : DLC_FOLDERS) {
                if (path.startsWith(DLC_ROOT + dlc + "/") && !new File(gameDir, DLC_ROOT + dlc).isDirectory()) {
                    return dlc;
                }
            }
        }
        return null;
    }

    /** Deletes links into the Mods folder, and folders that become empty because of that. */
    private boolean removeLinks(File dir) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return false;
        Path mods = modsRoot.getAbsoluteFile().toPath();
        boolean removed = false;
        for (File child : children) {
            Path path = child.toPath();
            if (Files.isSymbolicLink(path)) {
                if (Files.readSymbolicLink(path).startsWith(mods)) {
                    Files.delete(path);
                    removed = true;
                }
            } else if (child.isDirectory() && removeLinks(child)) {
                removed = true;
            }
        }
        if (removed && !dir.equals(userData)) {
            String[] left = dir.list();
            if (left != null && left.length == 0) Files.delete(dir.toPath());
        }
        return removed;
    }

    /** The engine ignores case, so reuse existing folders instead of adding a second spelling. */
    private static File resolveIgnoringCase(File root, String path) {
        File current = root;
        for (String part : path.split("/")) {
            File next = new File(current, part);
            if (!Files.exists(next.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                String[] names = current.list();
                if (names != null) {
                    for (String name : names) {
                        if (name.equalsIgnoreCase(part)) {
                            next = new File(current, name);
                            break;
                        }
                    }
                }
            }
            current = next;
        }
        return current;
    }

    private static String modName(String archiveName) {
        String name = archiveName == null ? "" : archiveName.trim();
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) name = name.substring(0, name.length() - 4);
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").replaceAll("^[. ]+", "").trim();
        if (name.length() > 60) name = name.substring(0, 60).trim();
        return name.isEmpty() ? "Mod" : name;
    }

    private static long collectFiles(File dir, String prefix, List<String> out) {
        long bytes = 0L;
        for (File child : sortedChildren(dir)) {
            if (child.isDirectory()) {
                bytes += collectFiles(child, prefix + child.getName() + "/", out);
            } else {
                out.add(prefix + child.getName());
                bytes += child.length();
            }
        }
        return bytes;
    }

    private static File[] sortedChildren(File dir) {
        File[] children = dir.listFiles();
        if (children == null) return new File[0];
        Arrays.sort(children);
        return children;
    }

    private static void deleteRecursive(File file) {
        if (!Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        file.delete();
    }
}
