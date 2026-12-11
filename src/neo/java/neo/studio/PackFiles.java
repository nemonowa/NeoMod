package neo.studio;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.pack.PackFormat;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.TagFile;
import net.minecraft.util.InclusiveRange;
import net.minecraft.util.Util;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.storage.LevelResource;

/**
 * データパックのファイルの種類・既存ファイルの一覧と読み出し・バニラのファイルから作る「書ける欄」の索引・保存。
 * 種類はゲームがデータパックを読む時と同じ一覧 (RegistryDataLoader の WORLD / DIMENSION / RELOADABLE とレシピ・タグ・関数) から作り、
 * 検査もそのコーデックで行うので、その版のゲームが実際に受け付ける形と一致する。
 */
final class PackFiles {
    enum Format { JSON, FUNCTION, TAG }

    /** dir = data/<名前空間>/ の下のフォルダ、group = 一覧の分類、registry = タグの対象。 */
    record Kind(String dir, String group, String ext, Codec<?> codec, ResourceKey<? extends Registry<?>> registry, Format format) {
        String label() {
            return dir;
        }
    }

    /** 1 つのファイル。source はパックの名前 (どこから来たか)。 */
    record Entry(Identifier id, String source, IoSupplier<InputStream> open) {}

    /** 欄の索引: オブジェクトの位置 → 欄の名前 → 情報。 */
    static final class Index {
        final Map<String, Map<String, KeyInfo>> keys = new HashMap<>();
        final Map<String, Map<String, Integer>> values = new HashMap<>();
        final Map<String, Map<String, JsonElement>> elements = new HashMap<>();
        int files;
    }

    static final class KeyInfo {
        int count;
        JsonElement example;
    }

    /** パック名。「.」と「..」だけの名前は datapacks/ そのもの・その外を指すので通さない。 */
    static final Pattern PACK_NAME = Pattern.compile("(?!\\.{1,2}$)[a-z0-9_.\\-]{1,64}");
    private static List<Kind> kinds;
    private static ResourceManager vanillaData;
    private static final Map<String, List<Entry>> LISTS = new ConcurrentHashMap<>();
    private static final Map<String, CompletableFuture<Index>> INDEXES = new ConcurrentHashMap<>();
    /** LISTS / INDEXES を作った時の読み込み元 (シングルはサーバーの ResourceManager、マルチは "vanilla")。ワールドを替える・/reload で変わる。 */
    private static Object cacheOwner;

    /** 読み込み元が変わっていたら (別のワールドに入った・/reload した)、前の一覧と索引を捨てる。 */
    private static synchronized void checkOwner() {
        IntegratedServer server = Studio.server();
        Object owner = server != null ? server.getResourceManager() : "vanilla";
        if (owner != cacheOwner) {
            LISTS.clear();
            INDEXES.clear();
            cacheOwner = owner;
        }
    }

    private PackFiles() {}

    // ---- 種類 ----

    static synchronized List<Kind> kinds() {
        if (kinds != null) return kinds;
        List<Kind> out = new ArrayList<>();
        out.add(new Kind("function", "function", ".mcfunction", null, null, Format.FUNCTION));
        for (RegistryDataLoader.RegistryData<?> d : RegistryDataLoader.RELOADABLE_REGISTRIES) {
            out.add(json(d.key(), d.elementCodec(), "data"));
        }
        out.add(json(Registries.RECIPE, Recipe.DIRECT_CODEC, "data"));
        for (RegistryDataLoader.RegistryData<?> d : RegistryDataLoader.WORLD_REGISTRIES) {
            String dir = Registries.elementsDirPath(d.key());
            out.add(json(d.key(), d.elementCodec(), dir.startsWith("worldgen/") ? "worldgen" : "registry"));
        }
        for (RegistryDataLoader.RegistryData<?> d : RegistryDataLoader.DIMENSION_REGISTRIES) {
            out.add(json(d.key(), d.elementCodec(), "worldgen"));
        }
        out.add(new Kind("tags/function", "tags", ".json", TagFile.CODEC, null, Format.TAG));
        HolderLookup.Provider lookup = Studio.lookup();
        List<ResourceKey<? extends Registry<?>>> keys = new ArrayList<>(lookup.listRegistryKeys().toList());
        keys.sort(Comparator.comparing(k -> k.identifier().toString()));
        for (ResourceKey<? extends Registry<?>> key : keys) {
            out.add(new Kind(Registries.tagsDirPath(key), "tags", ".json", TagFile.CODEC, key, Format.TAG));
        }
        // 同じフォルダが二度出ないように (先に足した物を残す)
        Map<String, Kind> unique = new LinkedHashMap<>();
        for (Kind k : out) unique.putIfAbsent(k.dir(), k);
        kinds = List.copyOf(unique.values());
        return kinds;
    }

    private static Kind json(ResourceKey<? extends Registry<?>> key, Codec<?> codec, String group) {
        return new Kind(Registries.elementsDirPath(key), group, ".json", codec, null, Format.JSON);
    }

    // ---- 既存のファイル ----

    /** そのフォルダの既存ファイル。シングルは読み込み中の全パック (バニラ + 有効なデータパック)、マルチはバニラだけ。 */
    static List<Entry> list(Kind kind) {
        checkOwner();
        return LISTS.computeIfAbsent(kind.dir() + (Studio.hasFullRegistries() ? "|sp" : "|mp"), k -> {
            List<Entry> out = new ArrayList<>();
            IntegratedServer server = Studio.server();
            String prefix = kind.dir() + "/";
            // シングルは読み込み中の全パック、マルチは本体の jar のバニラのデータだけ
            var manager = server != null ? server.getResourceManager() : vanillaData();
            Map<Identifier, Resource> map = manager.listResources(kind.dir(), id -> id.getPath().endsWith(kind.ext()));
            for (Map.Entry<Identifier, Resource> e : new TreeMap<>(map).entrySet()) {
                Resource r = e.getValue();
                out.add(new Entry(strip(e.getKey(), prefix, kind.ext()), r.sourcePackId(), r::open));
            }
            return out;
        });
    }

    static void forgetLists() {
        LISTS.clear();
    }

    private static Identifier strip(Identifier file, String prefix, String ext) {
        String p = file.getPath();
        if (p.startsWith(prefix)) p = p.substring(prefix.length());
        if (p.endsWith(ext)) p = p.substring(0, p.length() - ext.length());
        return Identifier.fromNamespaceAndPath(file.getNamespace(), p);
    }

    /** 本体の jar のデータ (data/)。VanillaPackResources#asResourceManager は assets 側なので、データ用の管理を作る。 */
    private static synchronized ResourceManager vanillaData() {
        if (vanillaData == null) {
            vanillaData = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(ServerPacksSource.createVanillaPackSource().fullResources()));
        }
        return vanillaData;
    }

    static String read(Entry e) throws IOException {
        try (InputStream in = e.open().get(); BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        }
    }

    // ---- 欄の索引 (バニラ・読み込み中のパックのファイルから、その版で実際に使われている欄と値を集める) ----

    static CompletableFuture<Index> index(Kind kind) {
        if (kind.format() == Format.FUNCTION) {
            return CompletableFuture.completedFuture(new Index());
        }
        List<Entry> entries = list(kind);
        return INDEXES.computeIfAbsent(kind.dir(), k -> CompletableFuture.supplyAsync(() -> {
            Index index = new Index();
            for (Entry e : entries) {
                try {
                    Node root = Node.fromJson(Node.parseJson(read(e)));
                    walk(root, index);
                    index.files++;
                } catch (Exception ignored) {
                    // 読めないファイルは索引に入れない
                }
            }
            return index;
        }, Util.backgroundExecutor()));
    }

    private static void walk(Node n, Index index) {
        String p = n.pattern();
        switch (n.kind) {
            case OBJECT -> {
                Map<String, KeyInfo> keys = index.keys.computeIfAbsent(p, k -> new TreeMap<>());
                for (Node c : n.children) {
                    KeyInfo info = keys.computeIfAbsent(c.key, k -> new KeyInfo());
                    info.count++;
                    if (info.example == null) info.example = c.toJson();
                    walk(c, index);
                }
            }
            case LIST -> {
                Map<String, JsonElement> el = index.elements.computeIfAbsent(p, k -> new LinkedHashMap<>());
                for (Node c : n.children) {
                    String disc = c.discriminator();
                    String label = disc != null ? disc : c.kind == Node.Kind.STRING ? c.value : c.kind.name().toLowerCase(java.util.Locale.ROOT);
                    if (el.size() < 60) el.putIfAbsent(label, c.toJson());
                    walk(c, index);
                }
            }
            case STRING -> index.values.computeIfAbsent(p, k -> new HashMap<>()).merge(n.value, 1, Integer::sum);
            default -> {
            }
        }
    }

    // ---- 検査 ----

    /** 形の検査 (ゲームのコーデック)。正しければ null。タグは中の ID が実在するかも見る。 */
    static String validate(Kind kind, JsonElement json) {
        if (kind.codec() == null) return null;
        String err = Studio.error(kind.codec().parse(Studio.ops(JsonOps.INSTANCE), json));
        if (err != null || kind.format() != Format.TAG || kind.registry() == null) return err;
        Optional<? extends HolderLookup.RegistryLookup<?>> reg = Studio.lookup().lookup(kind.registry());
        if (reg.isEmpty() || !json.isJsonObject() || !json.getAsJsonObject().has("values")) return null;
        List<String> missing = new ArrayList<>();
        for (JsonElement v : json.getAsJsonObject().getAsJsonArray("values")) {
            String id;
            boolean required = true;
            if (v.isJsonObject()) {
                JsonObject o = v.getAsJsonObject();
                id = o.has("id") ? o.get("id").getAsString() : "";
                required = !o.has("required") || o.get("required").getAsBoolean();
            } else {
                id = v.getAsString();
            }
            if (id.startsWith("#") || !required) continue;
            Identifier ident = Identifier.tryParse(id);
            if (ident == null || !exists(reg.get(), ident)) missing.add(id);
        }
        return missing.isEmpty() ? null : Component.translatable("neo.studio.pack.missing_ids", String.join(", ", missing)).getString();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean exists(HolderLookup.RegistryLookup<?> reg, Identifier id) {
        ResourceKey key = ResourceKey.create((ResourceKey) reg.key(), id);
        return reg.get(key).isPresent();
    }

    /** ID の候補に使うレジストリ (欄の名前から推す)。 */
    static ResourceKey<? extends Registry<?>> registryFor(String key) {
        if (key == null) return null;
        return switch (key) {
            case "item", "items", "result_item" -> Registries.ITEM;
            case "block", "blocks" -> Registries.BLOCK;
            case "enchantment", "enchantments" -> Registries.ENCHANTMENT;
            case "biome", "biomes" -> Registries.BIOME;
            case "sound", "sound_event" -> Registries.SOUND_EVENT;
            case "attribute" -> Registries.ATTRIBUTE;
            case "entity_type", "entity" -> Registries.ENTITY_TYPE;
            case "effect", "effects", "mob_effect" -> Registries.MOB_EFFECT;
            case "structure", "structures" -> Registries.STRUCTURE;
            case "trigger" -> Registries.TRIGGER_TYPE;
            case "function" -> Registries.LOOT_FUNCTION_TYPE;
            case "condition" -> Registries.LOOT_CONDITION_TYPE;
            case "damage_type" -> Registries.DAMAGE_TYPE;
            case "fluid", "fluids" -> Registries.FLUID;
            case "particle", "particle_type" -> Registries.PARTICLE_TYPE;
            case "potion" -> Registries.POTION;
            case "instrument" -> Registries.INSTRUMENT;
            case "game_event", "event" -> Registries.GAME_EVENT;
            default -> null;
        };
    }

    static List<String> registryIds(ResourceKey<? extends Registry<?>> key) {
        return Studio.lookup().lookup(key).map(r -> r.listElementIds().map(k -> k.identifier().toString()).sorted().toList()).orElse(List.of());
    }

    // ---- 保存 ----

    /** ワールドの datapacks フォルダ (シングルのみ)。 */
    static Path datapacks() {
        IntegratedServer server = Studio.server();
        return server == null ? null : server.getWorldPath(LevelResource.DATAPACK_DIR);
    }

    static Path filePath(String pack, Kind kind, Identifier id) {
        Path root = datapacks();
        if (root == null || !PACK_NAME.matcher(pack).matches()) return null;
        Path packDir = root.resolve(pack).normalize();
        Path file = packDir.resolve("data").resolve(id.getNamespace()).resolve(kind.dir()).resolve(id.getPath() + kind.ext()).normalize();
        // Identifier の検証済みの名前だけで組み立てるが、念のためパックの外へ出ないことを確かめる
        return file.startsWith(packDir) && packDir.startsWith(root) ? file : null;
    }

    /** ファイルと (無ければ) pack.mcmeta を書く。上書きするかは呼び出し側で確かめる。 */
    static void save(String pack, Path file, String text) throws IOException {
        Path packDir = datapacks().resolve(pack);
        Files.createDirectories(file.getParent());
        Path meta = packDir.resolve("pack.mcmeta");
        if (!Files.exists(meta)) {
            writeAtomic(meta, Node.prettyJson(packMeta(pack)));
        }
        writeAtomic(file, text);
        forgetLists();
        INDEXES.clear();
    }

    /** 一時ファイルに書いてから置き換える。原子的な移動ができない場所では普通に置き換え、失敗したら一時ファイルを残さない。 */
    private static void writeAtomic(Path file, String text) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 消せなくても次の保存で上書きする
            }
            throw e;
        }
    }

    /** pack.mcmeta をゲームのコーデックで作る (この版のデータパックの版番号の範囲)。 */
    static JsonElement packMeta(String pack) {
        PackFormat format = SharedConstants.getCurrentVersion().packVersion(PackType.SERVER_DATA);
        PackMetadataSection section = new PackMetadataSection(Component.literal(pack + " (NeoMod)"), new InclusiveRange<>(format, format));
        JsonObject root = new JsonObject();
        root.add(PackMetadataSection.SERVER_TYPE.name(), PackMetadataSection.SERVER_TYPE.codec()
                .encodeStart(Studio.ops(JsonOps.INSTANCE), section).getOrThrow());
        return root;
    }

    /** 保存したファイルを試すコマンド (無ければ null)。 */
    static String tryCommand(Kind kind, Identifier id) {
        return switch (kind.dir()) {
            case "function" -> "function " + id;
            case "loot_table" -> "loot give @s loot " + id;
            case "advancement" -> "advancement grant @s only " + id;
            case "predicate" -> "execute if predicate " + id + " run say ok";
            case "item_modifier" -> "item modify entity @s weapon.mainhand " + id;
            case "recipe" -> "recipe give @s " + id;
            case "dialog" -> "dialog show @s " + id;
            default -> null;
        };
    }

    static Stream<Kind> search(String q) {
        String n = q.strip().toLowerCase(java.util.Locale.ROOT);
        return kinds().stream().filter(k -> n.isEmpty() || k.dir().contains(n) || k.group().contains(n));
    }

    /** 新しいファイルの最初の中身。 */
    static String template(Kind kind) {
        return switch (kind.format()) {
            case FUNCTION -> "# " + Component.translatable("neo.studio.pack.function_comment").getString() + "\nsay hello\n";
            case TAG -> "{\n  \"values\": []\n}";
            case JSON -> "{}";
        };
    }
}
