package org.dmcrecomp.port;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Checks ModManager without a phone. Needs Linux or macOS, because Windows blocks file links:
 *   javac -d out android/app/src/main/java/org/dmcrecomp/port/ModManager.java tools/ModManagerTest.java
 *   java -cp out org.dmcrecomp.port.ModManagerTest
 */
public final class ModManagerTest {

    private static final String COOKED = "DevilGame/CookedPCConsole/";
    private static final String PALACE = "DevilGame/Published/Content/DLCBloodyPalace";
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    private static byte[] zip(String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(name.getBytes("UTF-8"));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static ModManager.Mod add(ModManager mods, String name, String... files) throws IOException {
        return mods.importZip(new ByteArrayInputStream(zip(files)), name);
    }

    private static String importError(ModManager mods, byte[] data) {
        try {
            mods.importZip(new ByteArrayInputStream(data), "bad.zip");
            return "no error";
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    private static long links(File root) throws IOException {
        try (Stream<Path> paths = Files.walk(root.toPath())) {
            return paths.filter(Files::isSymbolicLink).count();
        }
    }

    public static void main(String[] args) throws Exception {
        /* Where files from an archive end up */
        check((COOKED + "A.upk").equals(ModManager.gamePath("My Mod/cookedpcconsole\\A.upk")), "wrapper folder, other case");
        check((COOKED + "A.upk").equals(ModManager.gamePath("A.upk")), "loose package");
        check((PALACE + "/X/DevilGame.ini").equals(ModManager.gamePath(PALACE + "/X/DevilGame.ini")), "DLC settings file");
        for (String name : new String[] {"DevilGame/../../x.upk", "Binaries/Win32/a.exe", "DevilGame/a.dll",
                "Engine/Config/BaseEngine.ini", "ReadMe.txt", "C:/DevilGame/x.upk"}) {
            check(ModManager.gamePath(name) == null, "refused: " + name);
        }

        File app = Files.createTempDirectory("dmcmods").toFile();
        File userData = new File(app, "UserData");
        File ownFile = new File(userData, "devilgame/cookedpcconsole/Own.upk");
        ownFile.getParentFile().mkdirs();
        Files.write(ownFile.toPath(), new byte[] {1});
        File game = new File(app, "game");
        game.mkdirs();
        ModManager mods = new ModManager(app);

        check(importError(mods, zip("New/CookedPCConsole/A.upk", "Old/CookedPCConsole/a.upk")).contains("two versions"), "two versions refused");
        check(importError(mods, "Rar!".getBytes("UTF-8")).contains("not a zip"), "non-zip refused");
        check(importError(mods, zip("skin.tpf")).contains("No supported"), "Texmod file refused");
        check(mods.list().isEmpty(), "failed imports leave nothing behind");

        /* Switching mods on and off */
        ModManager.Mod enemies = add(mods, "Enemies.zip", "CookedPCConsole/A.upk", "CookedPCConsole/B.upk");
        add(mods, "Costume.zip", PALACE + "/X/Costume.upk", PALACE + "/X/DevilGame.ini");
        List<String> problems = mods.apply(game);
        check(problems.size() == 1 && problems.get(0).contains("DLCBloodyPalace"), "missing DLC reported: " + problems);
        check(links(userData) == 2, "only the usable mod is linked");
        new File(game, PALACE).mkdirs();
        check(mods.apply(game).isEmpty() && links(userData) == 4, "both mods linked");
        check(mods.apply(game).isEmpty() && links(userData) == 4, "applying twice changes nothing");
        check(userData.list().length == 1, "existing folder spelling is reused");
        File linked = new File(userData, "devilgame/cookedpcconsole/A.upk");
        check(new String(Files.readAllBytes(linked.toPath()), "UTF-8").equals("CookedPCConsole/A.upk"), "linked file has the mod's content");
        mods.setEnabled(enemies, false);
        mods.apply(game);
        check(links(userData) == 2 && !linked.exists(), "switched off");
        mods.setEnabled(enemies, true);
        mods.apply(game);
        check(links(userData) == 4, "switched on again");

        /* Conflicts and removal */
        add(mods, "Zzz.zip", "A.upk", "Own.upk");
        problems = mods.apply(game);
        check(problems.size() == 1 && problems.get(0).startsWith("Zzz: 2 of 2"), "overlap reported: " + problems);
        check(Files.size(ownFile.toPath()) == 1 && !Files.isSymbolicLink(ownFile.toPath()), "the app's own file is never replaced");
        for (ModManager.Mod mod : mods.list()) mods.remove(mod);
        mods.apply(game);
        check(links(userData) == 0 && ownFile.exists() && !new File(userData, "devilgame/Published").exists(),
                "removing all mods cleans up and keeps own files");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
