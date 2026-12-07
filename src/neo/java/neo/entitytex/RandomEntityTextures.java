package neo.entitytex;

import neo.util.NameMatcher;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import neo.menu.config.ModManagerConfig;
import neo.util.NameFile;
import neo.util.PropertiesText;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OptiFine のランダムエンティティ (名前の条件とランダム) と同じ書き方で、生き物の本体の絵と矢の絵を差し替える。
 * <pre>
 * 元の絵        textures/entity/creeper/creeper.png         (1 番)
 * 差し替える絵  optifine/random/entity/creeper/creeper2.png   (2 番、3 番…。名前が数字で終わる絵は creeper.2.png のように点で区切る)
 * ルール        optifine/random/entity/creeper/creeper.properties
 *   textures.1=2        name.1=Pinky          (上から順に見て、最初に合った物を使う。どれにも合わなければ元の絵)
 *   textures.2=3-5      weights.2=1 1 2       (複数あれば、個体の ID から決まった1つを選ぶ)
 * </pre>
 * .properties が無ければ、置いてある番号の絵 (1 番を含む) から、個体の ID で1つ選ぶ。
 * 名前の画像 optifine/random/entity/creeper/creeper/pinky.png を置けば、.properties が無くても名前「Pinky」の個体はその絵になる
 * (.properties のルールに合わなかった時に見る。日本語などファイル名に使えない文字の名前は .properties で書く)。
 * 名前以外の条件 (biomes・heights・baby・health・moonPhase・dayTime・weather・sizes・professions・colors・blocks) は、その個体を初めて見た時の状態 ({@link EntityConditions}) で比べる。
 * nbt を持つルールは対応していないので使わない。
 */
public final class RandomEntityTextures {
    private static final Logger LOGGER = LoggerFactory.getLogger("neo");
    private static final int MAX_TEXTURES = 64;
    /** 対応していない条件。これを持つルールは使わない。 */
    private static final String[] UNSUPPORTED = {"nbt"};

    /** 元の絵ごとの設定。リソースの再読み込みで捨てる。 */
    private static final Map<Identifier, Optional<Config>> CACHE = new ConcurrentHashMap<>();
    /** 個体ごとに選んだ絵。見なくなった個体の分は時間で捨てる。 */
    private static final com.google.common.cache.Cache<ChoiceKey, Choice> CHOICES = com.google.common.cache.CacheBuilder.newBuilder()
        .expireAfterAccess(java.time.Duration.ofMinutes(2)).maximumSize(4096).build();

    private RandomEntityTextures() {}

    /** 読み込み中のパックに optifine/random/ の物が 1 つでもあるか (null = まだ調べていない)。再読み込みで調べ直す。 */
    private static volatile Boolean anyPack;

    /**
     * 差し替えの絵を置いたパックがあるか。無ければ、描くたびの名前・状態の写し (MixinEntityRendererRandomTexture) を省く (P-45)。
     * 再読み込みの後に初めて呼ばれた時だけ、パックの中を 1 回調べる。描画のスレッドから呼ぶ。
     */
    public static boolean hasAnyPack() {
        Boolean known = anyPack;
        if (known == null) {
            known = !Minecraft.getInstance().getResourceManager().listResources("optifine/random", id -> true).isEmpty();
            anyPack = known;
        }
        return known;
    }

    /** リソースの再読み込みの始まり (neo.mixin.MixinReloadableResourceManager)。 */
    public static void clear() {
        anyPack = null;
        CACHE.clear();
        CHOICES.invalidateAll();
        EntityConditions.clear();
    }

    /** 本体の絵を選ぶ (neo.mixin.MixinLivingEntityRendererRandomTexture・MixinArrowRendererRandomTexture)。機能が OFF・差し替えが無い時は元の絵をそのまま返す。 */
    public static Identifier choose(Identifier base, Object renderState) {
        if (!ModManagerConfig.RANDOM_ENTITY_TEXTURES.getValue()) {
            if (!CACHE.isEmpty()) clear(); // OFF にしたら溜めた物を捨てる (P-42)
            return base;
        }
        if (!(renderState instanceof NamedRenderState state)) return base;
        UUID id = state.neo$entityId();
        if (id == null) return base;
        Optional<Config> config = CACHE.computeIfAbsent(base, RandomEntityTextures::load);
        if (config.isEmpty()) return base;
        // 名前以外の条件は初めて見た時の写しで固定なので、名前が同じ間は前の結果をそのまま使う (毎フレームのルールの照合を省く)
        String name = state.neo$customName();
        ChoiceKey key = new ChoiceKey(base, id);
        Choice previous = CHOICES.getIfPresent(key);
        if (previous != null && java.util.Objects.equals(previous.name(), name)) return previous.texture();
        Identifier chosen = config.get().choose(name, EntityConditions.get(id), id);
        Identifier texture = chosen != null ? chosen : base;
        CHOICES.put(key, new Choice(name, texture));
        return texture;
    }

    private record ChoiceKey(Identifier base, UUID id) {}

    private record Choice(String name, Identifier texture) {}

    private static Optional<Config> load(Identifier base) {
        String path = base.getPath();
        if (!path.startsWith("textures/") || !path.endsWith(".png")) return Optional.empty();
        String stem = "optifine/random/" + path.substring("textures/".length(), path.length() - ".png".length());
        ResourceManager resources = Minecraft.getInstance().getResourceManager();
        String separator = Character.isDigit(stem.charAt(stem.length() - 1)) ? "." : "";

        // 置いてある番号の絵 (2 番から、途切れるまで)
        List<Identifier> textures = new ArrayList<>();
        textures.add(base);
        for (int n = 2; n <= MAX_TEXTURES; n++) {
            Identifier alt = base.withPath(stem + separator + n + ".png");
            if (resources.getResource(alt).isEmpty()) break;
            textures.add(alt);
        }
        Map<String, Identifier> names = loadNames(resources, base, stem);
        Optional<Resource> props = resources.getResource(base.withPath(stem + ".properties"));
        if (props.isEmpty()) {
            return textures.size() > 1 || !names.isEmpty() ? Optional.of(new Config(textures, List.of(), names)) : Optional.empty();
        }
        try (InputStream in = props.get().open()) {
            Properties p = PropertiesText.load(in);
            List<Rule> rules = Rule.parseAll(p, textures.size(), base);
            return rules.isEmpty() && names.isEmpty() ? Optional.empty() : Optional.of(new Config(textures, rules, names));
        } catch (Exception e) {
            LOGGER.warn("[NeoMods] {} を読めない", stem + ".properties", e);
            return names.isEmpty() ? Optional.empty() : Optional.of(new Config(textures, List.of(), names));
        }
    }

    /**
     * 名前の画像: 元の絵と同じ名前のフォルダの下の png (optifine/random/entity/creeper/creeper/pinky.png → 名前「Pinky」)。
     * 名前からファイル名への変え方は {@link NameFile#key}。その下のフォルダ・名前の形にならないファイル名は使わない。
     */
    private static Map<String, Identifier> loadNames(ResourceManager resources, Identifier base, String stem) {
        String dir = stem + "/";
        Map<String, Identifier> names = new java.util.HashMap<>();
        for (Identifier id : resources.listResources(stem, f -> f.getPath().endsWith(".png")).keySet()) {
            if (!id.getNamespace().equals(base.getNamespace()) || !id.getPath().startsWith(dir)) continue;
            String name = id.getPath().substring(dir.length(), id.getPath().length() - ".png".length());
            if (name.indexOf('/') < 0 && name.equals(NameFile.key(name))) names.put(name, id);
        }
        return names.isEmpty() ? Map.of() : names;
    }

    /** 個体の ID から決まる 0 以上 bound 未満の数 (同じ個体はいつも同じ絵になる)。 */
    static int pick(UUID id, int salt, int bound) {
        long h = id.getMostSignificantBits() * 31 + id.getLeastSignificantBits() + salt * 0x9E3779B97F4A7C15L;
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return (int) Math.floorMod(h, (long) bound);
    }

    /** 優先順: .properties のルール → 名前の画像 → (.properties が無い時) 番号の絵からランダム → 元の絵。 */
    private record Config(List<Identifier> textures, List<Rule> rules, Map<String, Identifier> names) {
        Identifier choose(String name, EntityConditions conditions, UUID id) {
            for (Rule rule : rules) {
                if (!rule.matches(name, conditions)) continue;
                int index = rule.pickIndex(id);
                return index >= 1 && index <= textures.size() ? textures.get(index - 1) : null;
            }
            if (!names.isEmpty() && name != null) {
                String key = NameFile.key(name);
                Identifier byName = key != null ? names.get(key) : null;
                if (byName != null) return byName;
            }
            if (rules.isEmpty() && textures.size() > 1) return textures.get(pick(id, 0, textures.size()));
            return null;
        }
    }

    private record Rule(int number, int[] indices, int[] weights, NameMatcher name, List<Predicate<EntityConditions>> conditions) {
        boolean matches(String customName, EntityConditions state) {
            if (name != null && !name.matchesOrEmpty(customName)) return false;
            if (conditions.isEmpty()) return true;
            if (state == null) return false;
            for (Predicate<EntityConditions> c : conditions) {
                if (!c.test(state)) return false;
            }
            return true;
        }

        int pickIndex(UUID id) {
            if (indices.length == 1) return indices[0];
            if (weights == null) return indices[pick(id, number, indices.length)];
            int total = 0;
            for (int w : weights) total += w;
            int r = pick(id, number, total);
            for (int i = 0; i < indices.length; i++) {
                r -= weights[i];
                if (r < 0) return indices[i];
            }
            return indices[indices.length - 1];
        }

        static List<Rule> parseAll(Properties p, int available, Identifier base) {
            List<Rule> rules = new ArrayList<>();
            for (int n = 1; n <= 256; n++) {
                String textures = first(p, "textures." + n, "skins." + n);
                if (textures == null) continue;
                if (hasUnsupported(p, n)) {
                    LOGGER.info("[NeoMods] {} のルール {} は対応していない条件 (nbt) を持つので使わない", base, n);
                    continue;
                }
                int[] indices = parseIndices(textures);
                if (indices.length == 0) continue;
                int[] weights = null;
                String w = p.getProperty("weights." + n);
                if (w != null) {
                    int[] parsed = parseNumbers(w);
                    if (parsed.length == indices.length && java.util.Arrays.stream(parsed).sum() > 0) weights = parsed; // 合計 0 の重みは無視する (選べない)
                }
                String name = p.getProperty("name." + n);
                rules.add(new Rule(n, indices, weights, name != null ? NameMatcher.parse(name) : null, Conditions.parse(p, n)));
            }
            return rules;
        }

        private static boolean hasUnsupported(Properties p, int n) {
            for (String key : p.stringPropertyNames()) {
                for (String u : UNSUPPORTED) {
                    if (key.equals(u + "." + n) || key.startsWith(u + "." + n + ".")) return true;
                }
            }
            return false;
        }

        private static String first(Properties p, String a, String b) {
            String v = p.getProperty(a);
            return v != null ? v : p.getProperty(b);
        }

        /** 「2 3 5-7」の形。 */
        static int[] parseIndices(String s) {
            List<Integer> out = new ArrayList<>();
            for (String part : s.trim().split("[\\s,]+")) {
                if (part.isEmpty()) continue;
                try {
                    int dash = part.indexOf('-');
                    if (dash > 0) {
                        int a = Integer.parseInt(part.substring(0, dash)), b = Integer.parseInt(part.substring(dash + 1));
                        for (int i = a; i <= b && out.size() < MAX_TEXTURES; i++) out.add(i);
                    } else {
                        out.add(Integer.parseInt(part));
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return out.stream().mapToInt(Integer::intValue).toArray();
        }

        private static int[] parseNumbers(String s) {
            List<Integer> out = new ArrayList<>();
            for (String part : s.trim().split("[\\s,]+")) {
                try {
                    out.add(Math.max(0, Integer.parseInt(part)));
                } catch (NumberFormatException ignored) {
                }
            }
            return out.stream().mapToInt(Integer::intValue).toArray();
        }
    }
}
