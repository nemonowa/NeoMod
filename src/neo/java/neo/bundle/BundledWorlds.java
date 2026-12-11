package neo.bundle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import neo.event.NeoClientEvents;
import neo.menu.config.ModManagerConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * jar の中の worlds/&lt;フォルダ名&gt;/ (中に level.dat) を、シングルプレイのワールド選択画面に、ふつうのワールドとして出す (クライアントのみ)。
 * jar の中は書き換えられないので、ワールド選択画面を開いた時 (一覧を読む前) に、まだ入れていない物だけを saves/&lt;フォルダ名&gt;/ へ写す。
 * 写した後はふつうのワールドで、遊んだ結果は saves/ の側に保存される (jar の中の物は変わらない)。
 * 一度写したフォルダ名は options.txt の neo_bundled_worlds_seen 行に覚え、使う人が消した後は写し直さない。
 * saves/ に同じ名前のフォルダが既にあれば写さない (上書きしない)。
 */
public final class BundledWorlds {
    private static final Logger LOGGER = LoggerFactory.getLogger("neo");
    /** 同梱ワールドの置き場 (jar の根からの相対)。 */
    private static final String ROOT = "worlds";

    /** jar の中の同梱ワールド。jar を見るのは最初の1回だけ。 */
    private static volatile List<Path> worldDirs;

    private BundledWorlds() {}

    public static void register() {
        NeoClientEvents.registerBeforeScreenInit((client, screen, w, h) -> beforeScreenInit(client, screen));
    }

    /** 画面の初期化の前に呼ぶ (Forge 版は ScreenEvent.Init.Pre から)。ワールド選択画面のときだけ、新しい同梱ワールドを saves/ へ写す。 */
    public static void beforeScreenInit(Minecraft client, Screen screen) {
        if (!(screen instanceof SelectWorldScreen)) return;
        List<Path> dirs = dirs();
        if (dirs.isEmpty()) return;
        Set<String> seen = new HashSet<>(ModManagerConfig.BUNDLED_WORLDS_SEEN.getValue());
        boolean changed = false;
        Path saves = client.getLevelSource().getBaseDir();
        for (Path dir : dirs) {
            String name = folderName(dir);
            if (seen.contains(name)) continue;
            try {
                if (copy(dir, saves, name)) LOGGER.info("[NeoMods] 同梱ワールドを入れた: {}", name);
                else LOGGER.info("[NeoMods] saves/ に同じ名前のフォルダがあるので、同梱ワールドを入れない: {}", name);
                seen.add(name);
                changed = true;
            } catch (IOException e) {
                // 覚えないので、次にワールド選択画面を開いた時にもう一度試す
                LOGGER.warn("[NeoMods] 同梱ワールドを入れられない: {}", name, e);
            }
        }
        if (changed) {
            ModManagerConfig.BUNDLED_WORLDS_SEEN.setValue(seen);
            client.options.save(); // options.txt の neo_bundled_worlds_seen 行に保存される (MixinOptions)
        }
    }

    /**
     * dir の中身を saves/&lt;name&gt;/ へ写す。一時フォルダに写してから名前を変えるので、途中で失敗しても半端なワールドは一覧に出ない。
     * @return 写したら true、同じ名前のフォルダが既にあって写さなかったら false
     */
    private static boolean copy(Path dir, Path saves, String name) throws IOException {
        Path base = saves.normalize();
        Path target = base.resolve(name).normalize();
        if (!base.equals(target.getParent())) throw new IOException("フォルダ名が不正: " + name);
        if (Files.exists(target)) return false;
        Files.createDirectories(base);
        Path tmp = Files.createTempDirectory(base, ".neo-bundled-");
        try {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path src : (Iterable<Path>) walk::iterator) {
                    String rel = dir.relativize(src).toString().replace('\\', '/');
                    if (rel.isEmpty() || rel.endsWith("session.lock")) continue;
                    Path out = tmp.resolve(rel).normalize();
                    if (!out.startsWith(tmp)) throw new IOException("ワールドの外を指す項目: " + rel);
                    if (Files.isDirectory(src)) Files.createDirectories(out);
                    else {
                        Files.createDirectories(out.getParent());
                        Files.copy(src, out);
                    }
                }
            }
            if (Files.exists(target)) return false;
            Files.move(tmp, target);
            return true;
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static String folderName(Path dir) {
        return dir.getFileName().toString().replace("/", "");
    }

    private static List<Path> dirs() {
        List<Path> d = worldDirs;
        if (d != null) return d;
        synchronized (BundledWorlds.class) {
            if (worldDirs == null) worldDirs = scan();
            return worldDirs;
        }
    }

    /** worlds/ の直下の、level.dat を持ち、名前が saves/ のフォルダ名として使えるフォルダ (名前順)。 */
    private static List<Path> scan() {
        try {
            Path root = BuiltinPacks.codeRoot().resolve(ROOT);
            if (!Files.isDirectory(root)) return List.of();
            List<Path> found = new ArrayList<>();
            try (Stream<Path> children = Files.list(root)) {
                for (Path p : children.sorted().toList()) {
                    if (!Files.isDirectory(p) || !Files.isRegularFile(p.resolve("level.dat"))) continue;
                    if (!PresetWorlds.SAFE_FOLDER.matcher(folderName(p)).matches()) {
                        LOGGER.warn("[NeoMods] 同梱ワールドのフォルダ名が使えないので出さない: {}", folderName(p));
                        continue;
                    }
                    found.add(p);
                }
            }
            if (!found.isEmpty()) LOGGER.info("[NeoMods] 同梱ワールド: {}", found.stream().map(BundledWorlds::folderName).toList());
            return List.copyOf(found);
        } catch (Exception e) {
            LOGGER.warn("[NeoMods] 同梱ワールドを読めない", e);
            return List.of();
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || Files.notExists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
