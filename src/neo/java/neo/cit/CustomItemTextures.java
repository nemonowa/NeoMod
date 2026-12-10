package neo.cit;

import neo.util.NameMatcher;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import neo.menu.config.ModManagerConfig;
import neo.util.NameFile;
import neo.util.PropertiesText;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.MetadataSectionType;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OptiFine の CIT (optifine/cit/ の .properties、type=item) と同じ書き方で、アイテムの絵を名前などの条件で差し替える。
 * <pre>
 *   type=item                     (省略時も item。ほかの type は使わない)
 *   items=diamond_sword stick     (アイテムの種類)
 *   texture=fire_sword            (省略時は .properties と同じ名前の png。./x・相対・名前空間:パス も可)
 *   model=minecraft:item/stick    (texture の代わりに既存のモデルを使う。名前空間つきか item/ で始まる物だけ)
 *   nbt.display.Name=ipattern:*fire*   (components.custom_name= も同じ。pattern:・ipattern:・regex:・iregex:・先頭の !)
 *   stackSize=1-16  damage=0-50 または 50%  weight=10 (合う物が複数なら weight の大きい物)
 * </pre>
 * .properties が無くても、名前の画像を置けば名前で差し替える (.properties のルールに合わなかった時に見る)。
 * <pre>
 *   optifine/cit/names/fire_sword.png                 名前が「Fire Sword」のどのアイテムにも効く
 *   optifine/cit/names/diamond_sword/fire_sword.png   ダイヤの剣だけ (こちらが先)
 * </pre>
 * 名前からファイル名への変え方は {@link NameFile#key}。日本語などパックのファイル名に使えない文字の名前は、.properties で書く。
 * リソースの再読み込みの初めに、読む予定のパックから .properties と絵を集め、「neo_cit」の名前空間の小さなパック
 * (アイテムの定義・モデル・絵) を作って最後に足す。描く時はアイテムのモデルの名前だけを差し替える。
 * enchantments・hand・ほかの nbt/components の条件を持つルールは使わない。
 */
public final class CustomItemTextures {
    private static final Logger LOGGER = LoggerFactory.getLogger("neo");
    static final String NS = "neo_cit";
    private static final String[] UNSUPPORTED = {"enchantments", "enchantmentIDs", "enchantmentLevels", "hand", "nbt.", "components."};

    private static final String NAMES_DIR = "optifine/cit/names/";

    private static volatile Map<Identifier, List<Rule>> rulesByItem = Map.of();
    /** 名前の画像 (optifine/cit/names/)。キーは「アイテムの ID|名前」か「|名前」(どのアイテムにも効く)。値はアイテムの定義の名前。 */
    private static volatile Map<String, Identifier> nameModels = Map.of();
    /** OFF の間に再読み込みがあった (パックを作っていない)。ON に戻した時に1回だけ再読み込みする。 */
    private static volatile boolean skippedWhileOff;

    private CustomItemTextures() {}

    /** 描くアイテムのモデルの名前 (neo.mixin.MixinItemModelResolver)。合うルールが無い・OFF の時は元の名前。 */
    public static Identifier modelFor(ItemStack stack, Identifier original) {
        if (!ModManagerConfig.CUSTOM_ITEM_TEXTURES.getValue()) {
            if (!rulesByItem.isEmpty()) rulesByItem = Map.of(); // OFF にしたら溜めた物を捨てる (P-42)
            if (!nameModels.isEmpty()) nameModels = Map.of();
            return original;
        }
        if (skippedWhileOff) {
            skippedWhileOff = false;
            net.minecraft.client.Minecraft.getInstance().reloadResourcePacks();
            return original;
        }
        if (original == null || stack.isEmpty()) return original;
        Identifier item = BuiltInRegistries.ITEM.getKey(stack.getItem());
        List<Rule> rules = rulesByItem.get(item);
        Map<String, Identifier> names = nameModels;
        if (rules == null && names.isEmpty()) return original;
        Component custom = stack.getCustomName();
        String name = custom != null ? custom.getString() : null;
        if (rules != null) {
            for (Rule r : rules) { // weight の大きい順に並べてある
                if (r.matches(stack, name)) return r.model;
            }
        }
        // .properties のルールに合わなければ、名前の画像 (アイテムを決めた物 → どのアイテムにも効く物)
        if (name == null || names.isEmpty()) return original;
        String key = NameFile.key(name);
        if (key == null) return original;
        Identifier byName = names.get(item + "|" + key);
        if (byName == null) byName = names.get("|" + key);
        return byName != null ? byName : original;
    }

    /** リソースの再読み込みの初め (neo.mixin.MixinReloadableResourceManager)。差し替えのパックを足した一覧を返す。 */
    public static List<PackResources> withGeneratedPack(List<PackResources> packs) {
        if (!ModManagerConfig.CUSTOM_ITEM_TEXTURES.getValue()) { // OFF の間はパックを調べない (P-42)
            rulesByItem = Map.of();
            nameModels = Map.of();
            skippedWhileOff = true;
            return packs;
        }
        skippedWhileOff = false;
        Map<Identifier, List<Rule>> byItem = new HashMap<>();
        Map<String, Identifier> byName = new HashMap<>();
        Map<String, byte[]> files = new HashMap<>();
        try {
            // 後のパックほど優先 (同じ名前の .properties・名前の画像は上書き)
            Map<Identifier, IoSupplier<InputStream>> props = new LinkedHashMap<>();
            Map<String, IoSupplier<InputStream>> namePngs = new LinkedHashMap<>();
            for (PackResources pack : packs) {
                for (String ns : pack.getNamespaces(PackType.CLIENT_RESOURCES)) {
                    pack.listResources(PackType.CLIENT_RESOURCES, ns, "optifine/cit", (id, io) -> {
                        String path = id.getPath();
                        if (path.endsWith(".properties")) props.put(id, io);
                        else if (path.startsWith(NAMES_DIR) && path.endsWith(".png")) {
                            String key = nameKey(id);
                            if (key != null) namePngs.put(key, io);
                        }
                    });
                }
            }
            int named = 0;
            for (Map.Entry<String, IoSupplier<InputStream>> e : namePngs.entrySet()) {
                byte[] png;
                try (InputStream in = e.getValue().get()) {
                    png = in.readAllBytes();
                } catch (Exception ex) {
                    LOGGER.warn("[NeoMods] 名前の画像 {} を読めない", e.getKey(), ex);
                    continue;
                }
                byName.put(e.getKey(), addTextureModel(files, "n" + named, png, nameParent(packs, e.getKey())));
                named++;
            }
            if (named > 0) LOGGER.info("[NeoMods] カスタムアイテムテクスチャ (名前の画像): {} 件", named);
            int n = 0;
            for (Map.Entry<Identifier, IoSupplier<InputStream>> e : props.entrySet()) {
                Rule rule = parse(e.getKey(), e.getValue(), packs, files, n);
                if (rule == null) continue;
                n++;
                for (Identifier item : rule.items) byItem.computeIfAbsent(item, k -> new ArrayList<>()).add(rule);
            }
            byItem.values().forEach(l -> l.sort((a, b) -> Integer.compare(b.weight, a.weight)));
            if (n > 0) LOGGER.info("[NeoMods] カスタムアイテムテクスチャ: {} 件", n);
        } catch (Exception ex) {
            LOGGER.warn("[NeoMods] カスタムアイテムテクスチャの読み込みに失敗", ex);
            byItem.clear();
            byName.clear();
            files.clear();
        }
        rulesByItem = byItem;
        nameModels = byName;
        if (files.isEmpty()) return packs;
        List<PackResources> out = new ArrayList<>(packs);
        out.add(new GeneratedPack(files));
        return out;
    }

    private static Rule parse(Identifier propsId, IoSupplier<InputStream> io, List<PackResources> packs, Map<String, byte[]> files, int index) {
        Properties p;
        try (InputStream in = io.get()) {
            p = PropertiesText.load(in);
        } catch (Exception e) {
            LOGGER.warn("[NeoMods] {} を読めない", propsId, e);
            return null;
        }
        if (!p.getProperty("type", "item").trim().equals("item")) return null;
        for (String key : p.stringPropertyNames()) {
            if (key.equals("nbt.display.Name") || key.equals("components.custom_name") || key.equals("components.minecraft:custom_name")) continue;
            for (String u : UNSUPPORTED) {
                if (key.equals(u) || (u.endsWith(".") && key.startsWith(u))) {
                    LOGGER.info("[NeoMods] {} は対応していない条件 ({}) を持つので使わない", propsId, key);
                    return null;
                }
            }
        }
        String path = propsId.getPath();
        String dir = path.substring(0, path.lastIndexOf('/') + 1);
        String stem = path.substring(dir.length(), path.length() - ".properties".length());
        String itemList = p.getProperty("items", p.getProperty("matchItems"));
        if (itemList == null) return null;
        List<Identifier> items = new ArrayList<>();
        for (String s : itemList.trim().split("\\s+")) {
            Identifier id = Identifier.tryParse(s.contains(":") ? s : "minecraft:" + s);
            if (id != null) items.add(id);
        }
        if (items.isEmpty()) return null;

        String key = "r" + index;
        String modelProp = p.getProperty("model");
        if (modelProp != null && (modelProp.contains(":") || modelProp.startsWith("item/"))) {
            Identifier model = Identifier.tryParse(modelProp.contains(":") ? modelProp.trim() : "minecraft:" + modelProp.trim());
            if (model == null) return null;
            putItemDefinition(files, key, model);
        } else {
            Identifier texId = resolveTexture(propsId.getNamespace(), dir, p.getProperty("texture", stem).trim());
            byte[] png = read(packs, texId);
            if (png == null) {
                LOGGER.info("[NeoMods] {} の絵 {} が無い", propsId, texId);
                return null;
            }
            addTextureModel(files, key, png, flatParent(packs, items));
        }

        String nameRaw = p.getProperty("nbt.display.Name", p.getProperty("components.custom_name", p.getProperty("components.minecraft:custom_name")));
        int weight = 0;
        try {
            weight = Integer.parseInt(p.getProperty("weight", "0").trim());
        } catch (NumberFormatException ignored) {
        }
        return new Rule(items, Identifier.fromNamespaceAndPath(NS, key), weight,
            nameRaw != null ? NameMatcher.parse(nameRaw) : null,
            Range.parse(p.getProperty("stackSize")), Range.parse(p.getProperty("damage")));
    }

    /** 絵 1 枚から、平らなアイテムのモデルとアイテムの定義を作る。アイテムの定義の名前を返す。 */
    private static Identifier addTextureModel(Map<String, byte[]> files, String key, byte[] png, Identifier parent) {
        files.put("textures/item/" + key + ".png", png);
        files.put("models/item/" + key + ".json", ("{\"parent\":\"" + parent + "\",\"textures\":{\"layer0\":\"" + NS + ":item/" + key + "\"}}").getBytes(StandardCharsets.UTF_8));
        return putItemDefinition(files, key, Identifier.fromNamespaceAndPath(NS, "item/" + key));
    }

    private static final Identifier GENERATED = Identifier.fromNamespaceAndPath("minecraft", "item/generated");

    /** 名前の画像のキーがアイテムを決めている（"アイテム|名前"）時だけ、そのアイテムのモデルを親にする。 */
    private static Identifier nameParent(List<PackResources> packs, String nameKey) {
        int bar = nameKey.indexOf('|');
        if (bar <= 0) return GENERATED;
        Identifier item = Identifier.tryParse(nameKey.substring(0, bar));
        return item == null ? GENERATED : flatParent(packs, List.of(item));
    }

    /**
     * 元のアイテムのモデルを親にして、持ち方（display の handheld など）を受け継ぎ layer0 だけを替える（OptiFine の CIT と同じ）。
     * 立体のモデルや layer1 以上を持つ物（色を付ける上絵が色の無いまま重なる）は item/generated のまま。
     */
    private static Identifier flatParent(List<PackResources> packs, List<Identifier> items) {
        for (Identifier item : items) {
            Identifier model = item.withPrefix("item/");
            if (isFlat(packs, model)) return model;
        }
        return GENERATED;
    }

    private static boolean isFlat(List<PackResources> packs, Identifier model) {
        Identifier cur = model;
        for (int depth = 0; depth < 16 && cur != null; depth++) {
            if (cur.equals(GENERATED)) return true;
            if (cur.getNamespace().equals("minecraft") && cur.getPath().startsWith("builtin/")) return false;
            byte[] json = read(packs, cur.withPath(p -> "models/" + p + ".json"));
            if (json == null) return false;
            try {
                com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.has("elements")) return false;
                if (o.has("textures")) {
                    for (String k : o.getAsJsonObject("textures").keySet())
                        if (!k.equals("layer0") && !k.equals("particle")) return false;
                }
                if (!o.has("parent")) return false;
                cur = Identifier.tryParse(o.get("parent").getAsString());
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    private static Identifier putItemDefinition(Map<String, byte[]> files, String key, Identifier model) {
        files.put("items/" + key + ".json", ("{\"model\":{\"type\":\"minecraft:model\",\"model\":\"" + model + "\"}}").getBytes(StandardCharsets.UTF_8));
        return Identifier.fromNamespaceAndPath(NS, key);
    }

    /**
     * 名前の画像のパスから、照らす時のキーを作る。
     * optifine/cit/names/fire_sword.png → 「|fire_sword」(どのアイテムにも効く)、
     * optifine/cit/names/diamond_sword/fire_sword.png → 「minecraft:diamond_sword|fire_sword」(名前空間はパックのフォルダの物)。
     * それより深いフォルダ・名前の形にならないファイル名は使わない。
     */
    static String nameKey(Identifier id) {
        String rel = id.getPath().substring(NAMES_DIR.length(), id.getPath().length() - ".png".length());
        int slash = rel.indexOf('/');
        String item = slash < 0 ? "" : rel.substring(0, slash);
        String name = slash < 0 ? rel : rel.substring(slash + 1);
        if (name.indexOf('/') >= 0 || !name.equals(NameFile.key(name))) return null;
        if (item.isEmpty()) return "|" + name;
        Identifier itemId = Identifier.tryBuild(id.getNamespace(), item);
        return itemId == null ? null : itemId + "|" + name;
    }

    private static Identifier resolveTexture(String ns, String dir, String tex) {
        if (tex.endsWith(".png")) tex = tex.substring(0, tex.length() - 4);
        if (tex.startsWith("./")) return Identifier.fromNamespaceAndPath(ns, dir + tex.substring(2) + ".png");
        int colon = tex.indexOf(':');
        if (colon > 0) {
            String path = tex.substring(colon + 1);
            if (!path.startsWith("optifine/") && !path.startsWith("textures/")) path = "textures/" + path;
            return Identifier.fromNamespaceAndPath(tex.substring(0, colon), path + ".png");
        }
        if (tex.contains("/")) {
            String path = tex.startsWith("optifine/") || tex.startsWith("textures/") ? tex : dir + tex;
            return Identifier.fromNamespaceAndPath(ns, path + ".png");
        }
        return Identifier.fromNamespaceAndPath(ns, dir + tex + ".png");
    }

    private static byte[] read(List<PackResources> packs, Identifier id) {
        for (int i = packs.size() - 1; i >= 0; i--) {
            IoSupplier<InputStream> io = packs.get(i).getResource(PackType.CLIENT_RESOURCES, id);
            if (io == null) continue;
            try (InputStream in = io.get()) {
                return in.readAllBytes();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private record Rule(List<Identifier> items, Identifier model, int weight, NameMatcher name, Range stackSize, Range damage) {
        boolean matches(ItemStack stack, String customName) {
            if (name != null && !name.matches(customName)) return false;
            if (stackSize != null && !stackSize.test(stack.getCount(), 0)) return false;
            if (damage != null && !damage.test(stack.getDamageValue(), stack.getMaxDamage())) return false;
            return true;
        }
    }

    /** 「1-16 32」「50%」「-5」の形。% は最大の耐久値に対する割合。 */
    private record Range(int[][] spans, boolean percent) {
        static Range parse(String s) {
            if (s == null || s.isBlank()) return null;
            boolean percent = s.contains("%");
            List<int[]> out = new ArrayList<>();
            for (String part : s.replace("%", "").trim().split("[\\s,]+")) {
                try {
                    int dash = part.indexOf('-', 1);
                    if (dash > 0) {
                        String b = part.substring(dash + 1);
                        out.add(new int[]{Integer.parseInt(part.substring(0, dash)), b.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(b)});
                    } else if (part.startsWith("-")) {
                        out.add(new int[]{Integer.MIN_VALUE, Integer.parseInt(part.substring(1))});
                    } else {
                        int v = Integer.parseInt(part);
                        out.add(new int[]{v, v});
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return out.isEmpty() ? null : new Range(out.toArray(new int[0][]), percent);
        }

        boolean test(int value, int max) {
            int v = value;
            if (percent) {
                if (max <= 0) return false;
                v = (int) Math.round(100.0 * value / max);
            }
            for (int[] s : spans) {
                if (v >= s[0] && v <= s[1]) return true;
            }
            return false;
        }
    }

    /** 集めた絵とモデルを「neo_cit」の名前空間で返すだけのパック。 */
    private static final class GeneratedPack implements PackResources {
        private static final PackLocationInfo INFO = new PackLocationInfo("neo_cit", Component.literal("NeoMod CIT"), PackSource.BUILT_IN, Optional.empty());
        private final Map<String, byte[]> files;

        GeneratedPack(Map<String, byte[]> files) {
            this.files = files;
        }

        @Override public PackLocationInfo location() { return INFO; }
        @Override public IoSupplier<InputStream> getRootResource(String... path) { return null; }
        @Override public <T> T getMetadataSection(MetadataSectionType<T> type) { return null; }
        @Override public void close() {}

        @Override
        public IoSupplier<InputStream> getResource(PackType type, Identifier id) {
            if (type != PackType.CLIENT_RESOURCES || !id.getNamespace().equals(NS)) return null;
            byte[] b = files.get(id.getPath());
            return b == null ? null : () -> new ByteArrayInputStream(b);
        }

        @Override
        public void listResources(PackType type, String ns, String prefix, ResourceOutput out) {
            if (type != PackType.CLIENT_RESOURCES || !ns.equals(NS)) return;
            String pre = prefix.endsWith("/") ? prefix : prefix + "/";
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                if (!e.getKey().startsWith(pre)) continue;
                byte[] b = e.getValue();
                out.accept(Identifier.fromNamespaceAndPath(NS, e.getKey()), () -> new ByteArrayInputStream(b));
            }
        }

        @Override
        public Set<String> getNamespaces(PackType type) {
            return type == PackType.CLIENT_RESOURCES ? Set.of(NS) : Set.of();
        }
    }
}
