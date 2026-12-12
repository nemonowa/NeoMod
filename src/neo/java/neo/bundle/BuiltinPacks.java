package neo.bundle;

import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.BuiltInPackSource;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.RepositorySource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * jar の中の resourcepacks/&lt;名前&gt;/ を、パックの選択画面にオン・オフできるパックとして出す。
 * assets/ を持つ物はリソースパック、data/ を持つ物はデータパックとして扱う (両方あれば両方に出る)。
 * データパックは新しいワールドで最初から有効 (PackSource の自動追加)。リソースパックの「最初から有効」は {@link BuiltinPackSelection} が行う。
 * jar の中の datapacks/&lt;名前&gt;/ は「常に有効」なデータパック (バニラの必須パック = PackSelectionConfig の required)。
 * どのワールド (既にあるワールドも) でも有効になり、選択画面・/datapack で外せない。data/ だけを読み、assets/ は読まない。
 * サーバーでも読み込まれるので、クライアント専用のクラスを触らない (P-63)。
 */
public final class BuiltinPacks {
    private static final Logger LOGGER = LoggerFactory.getLogger("neo");
    /** オン・オフできる同梱パックの置き場。 */
    private static final String ROOT = "resourcepacks";
    /** 常に有効な同梱データパックの置き場。 */
    private static final String REQUIRED_ROOT = "datapacks";
    /** 「最初から有効・外せる」の印。データパックは新しいワールドでこれが true の物だけ自動で有効になる。 */
    private static final PackSource SOURCE = PackSource.create(
        // 専用サーバーには Mod の翻訳が無いので、無い時も名前が出るよう訳文と同じ形を控えに持つ
        name -> Component.translatableWithFallback("neo.pack.source", "%s (NeoMods)", name), true);

    private static volatile List<Bundled> packDirs;
    private static volatile Path rootOverride;

    private BuiltinPacks() {}

    /**
     * PackRepository の作成時に、同梱パックの読み込み元を足す。
     * 組み込みのパック (バニラ) を読む元を持つ物だけが対象: ServerPacksSource ならデータパック、それ以外の BuiltInPackSource (ClientPackSource) ならリソースパック。
     */
    public static RepositorySource[] withBundled(RepositorySource[] sources) {
        PackType type = null;
        for (RepositorySource s : sources) {
            if (s instanceof ServerPacksSource) {
                type = PackType.SERVER_DATA;
                break;
            }
            if (s instanceof BuiltInPackSource) type = PackType.CLIENT_RESOURCES;
        }
        if (type == null || dirs().isEmpty()) return sources;
        RepositorySource[] out = Arrays.copyOf(sources, sources.length + 1);
        out[sources.length] = source(type);
        return out;
    }

    /** 指定した種類の同梱パックを読む元 (Forge 版は AddPackFindersEvent でこれを足す)。 */
    public static RepositorySource source(PackType type) {
        return consumer -> loadPacks(type, consumer);
    }

    /**
     * jar の根を外から渡す (Forge 版用。Forge は jar を独自のファイルシステムで開くので、クラスの置き場所から jar を開けない)。
     * 最初に同梱パックを探すより前に呼ぶ。
     */
    public static void setRoot(Path root) {
        rootOverride = root;
    }

    /** 同梱しているリソースパックの ID (resourcepacks/ の下で assets/ を持つ物)。 */
    public static List<String> clientPackIds() {
        List<String> ids = new ArrayList<>();
        for (Bundled b : dirs()) {
            if (!b.required() && Files.isDirectory(b.dir().resolve("assets"))) ids.add(id(b.dir()));
        }
        return ids;
    }

    private static void loadPacks(PackType type, java.util.function.Consumer<Pack> consumer) {
        String folder = type == PackType.CLIENT_RESOURCES ? "assets" : "data";
        for (Bundled b : dirs()) {
            // 常に有効にするのはデータパックだけ (リソースパックを外せなくしない)
            if (b.required() && type != PackType.SERVER_DATA) continue;
            Path dir = b.dir();
            if (!Files.isDirectory(dir.resolve(folder))) continue;
            String name = dir.getFileName().toString().replace("/", "");
            PackLocationInfo info = new PackLocationInfo(id(dir), Component.literal(name), SOURCE, Optional.empty());
            Pack pack = Pack.readMetaAndCreate(info, new PathPackResources.PathResourcesSupplier(dir), type,
                new PackSelectionConfig(b.required(), Pack.Position.TOP, false));
            if (pack != null) consumer.accept(pack);
        }
    }

    private static String id(Path dir) {
        return "neo/" + dir.getFileName().toString().replace("/", "");
    }

    /** 同梱パックのフォルダと、常に有効 (datapacks/ の下) かどうか。 */
    private record Bundled(Path dir, boolean required) {}

    /**
     * resourcepacks/ と datapacks/ の下の、pack.mcmeta を持つフォルダ。jar を開くのは最初の1回だけで、開いた jar は閉じずに使い続ける。
     * 両方に同じ名前のフォルダがあると ID (neo/&lt;名前&gt;) が重なるので、resourcepacks/ の物だけを使う。
     */
    private static List<Bundled> dirs() {
        List<Bundled> d = packDirs;
        if (d != null) return d;
        synchronized (BuiltinPacks.class) {
            if (packDirs == null) packDirs = scan();
            return packDirs;
        }
    }

    private static List<Bundled> scan() {
        try {
            Path code = codeRoot();
            List<Bundled> found = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (Path dir : packFolders(code.resolve(ROOT))) {
                found.add(new Bundled(dir, false));
                ids.add(id(dir));
            }
            for (Path dir : packFolders(code.resolve(REQUIRED_ROOT))) {
                if (ids.contains(id(dir))) {
                    LOGGER.warn("[NeoMods] 同梱パックの名前が resourcepacks/ と重なるので読まない: {}/{}", REQUIRED_ROOT, dir.getFileName());
                    continue;
                }
                found.add(new Bundled(dir, true));
            }
            if (!found.isEmpty()) {
                LOGGER.info("[NeoMods] 同梱パック: {}", found.stream().map(b -> id(b.dir()) + (b.required() ? " (常に有効)" : "")).toList());
            }
            return List.copyOf(found);
        } catch (Exception e) {
            LOGGER.warn("[NeoMods] 同梱パックを読めない", e);
            return List.of();
        }
    }

    /** root の直下の、pack.mcmeta を持つフォルダ (名前順)。root が無ければ空。 */
    private static List<Path> packFolders(Path root) throws java.io.IOException {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> children = Files.list(root)) {
            return children
                .filter(p -> Files.isDirectory(p) && Files.isRegularFile(p.resolve("pack.mcmeta")))
                .sorted()
                .toList();
        }
    }

    /** この Mod の jar (開発中はクラスのフォルダ) の根。同梱ワールド (BundledWorlds) も使う。 */
    static Path codeRoot() throws Exception {
        if (rootOverride != null) return rootOverride;
        Path location = Path.of(BuiltinPacks.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(location)) return location;
        URI uri = URI.create("jar:" + location.toUri());
        FileSystem fs;
        try {
            fs = FileSystems.getFileSystem(uri);
        } catch (java.nio.file.FileSystemNotFoundException e) {
            fs = FileSystems.newFileSystem(uri, Map.of());
        }
        return fs.getPath("/");
    }
}
