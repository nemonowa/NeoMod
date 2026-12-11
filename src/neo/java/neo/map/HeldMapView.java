package neo.map;

import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.platform.Window;
import neo.util.NeoAssets;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapDecoration;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapDecorationTypes;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * 「バニラの地図アイテムを手に持った見た目」を作る。バニラの描画をそのまま使うため、
 * 表示する範囲を 1 枚のバニラの地図データ (128x128 ピクセル、スケール 0〜4) に詰めて、クライアントの地図として登録し、
 * メインハンドに「その地図を持っている」ことにする (MixinFirstPersonHandsAndItems)。
 * あとは、バニラの両手持ちの地図 (両腕・紙の枠・チェッカーの下地・装飾アイコンと名前) がそのまま描かれる。
 *  - 色: 窓に重なる保存済みの地図 (MapStore の 1 枚) ごとのテクスチャ (MapTileTextures。中身が変わった時だけ送り直す) を、
 *    窓の中の位置に並べて貼る (MixinMapRenderer がバニラの 1 枚の四角の代わりに submitTiles を呼ぶ)。窓は RESOLUTION ピクセル四方
 *    (バニラの地図は 1 枚 128 ピクセルなので、1 ブロック 1 ドットだと見える範囲が 128 ブロックしかない)。
 *    動かしても絵は作り直さず、貼る位置をずらすだけ。紙の枠・両腕・装飾はバニラのまま
 *  - 装飾: 自分の矢印・ピン・旗を、バニラの装飾 (MapDecoration) として渡す。位置は 128x128 の座標系の半ピクセル単位 (バニラと同じ。
 *    中身が高解像度でも、装飾の座標系は変わらない)
 */
public final class HeldMapView {
    /** クライアントの地図として登録する ID (本物の地図と重ならない値)。 */
    static final MapId VIRTUAL_ID = new MapId(2_000_000_000);
    /** 中身の画像の一辺のピクセル数 (バニラは 128)。スケール s で見える範囲は RESOLUTION * 2^s ブロック四方。 */
    static final int RESOLUTION = 512;
    /** 手持ちの地図の座標系 (装飾の位置に使う) = バニラの 128。 */
    private static final int VANILLA_SIZE = 128;
    /** 1 フレームにディスクから読む地図の枚数の上限 (通常 / 開いた直後)。描画のスレッドで読むので、動かしている間は少しずつ。 */
    private static final int LOAD_BUDGET = 1;
    private static final int LOAD_BUDGET_FIRST = 36;
    /**
     * 1 フレームに読む時間の上限 (ナノ秒)。開いた直後の 36 枚を 1 フレームで読むと、ディスクが遅いときに画面が止まるので、
     * この時間を過ぎたら、そのフレームの読み込みはやめて、残りは次のフレームから少しずつ読む (P-24)。どのフレームでも 1 枚は読む。
     */
    private static final long LOAD_TIME_BUDGET_NANOS = 8_000_000L;
    /** この地図の目印として MapRenderState.texture に入れる名前 (テクスチャとしては使わない。見つけたら MixinMapRenderer が submitTiles で描く)。 */
    static final Identifier TEXTURE_ID = Identifier.fromNamespaceAndPath(NeoAssets.NAMESPACE, "map/held");
    private static final Identifier WHITE_ID = Identifier.fromNamespaceAndPath(NeoAssets.NAMESPACE, "map/white");
    private static final MapItemSavedData[] DATA = new MapItemSavedData[MapStore.MAX_SCALE + 1];
    /** 全画面: 下地 (チェッカー) を描かないので、未探索 (透明) の部分の下に敷く色 (ARGB)。 */
    static final int FULLSCREEN_BACKDROP = 0xFF1E1E1E;
    /** 窓に貼る地図の一覧 (show が毎フレーム作り直す)。 */
    private static final List<TileQuad> TILES = new ArrayList<>();

    private static DynamicTexture white;
    private static int loadsLeft;
    private static long loadDeadlineNanos;
    private static boolean loadedThisFrame;
    /** いま画面に出ている窓。 */
    private static View displayed;

    private static boolean active;
    private static boolean fullscreen;
    private static ItemStack stack;
    private static ResourceKey<Level> dimension;
    private static MapItemSavedData registered;
    /** 仮 ID を登録した ClientLevel (ディメンション移動・再接続で別のレベルになったら、登録し直す)。 */
    private static ClientLevel registeredLevel;

    /** 手持ちの地図の表示に使う、表示位置を決めた窓。origin は左上 (ピクセル 0,0) のブロック座標。 */
    record View(int scale, int originX, int originZ) {
        int blocksPerPixel() {
            return 1 << scale;
        }
    }

    /**
     * 窓に貼る地図 1 枚: 窓のピクセル [x0, x1) x [z0, z1) に、その地図のピクセル (u0, v0) から同じ大きさを貼る。
     * 地図と窓のピクセルはどちらもスケールの倍数の位置なので、端は必ずピクセルの境目になる。
     */
    record TileQuad(Identifier texture, int x0, int z0, int x1, int z1, int u0, int v0) {}

    /** 1 つのマーカー (ピン・旗など)。world はブロック座標。 */
    record Marker(Holder<MapDecorationType> type, double worldX, double worldZ, int rotation, Optional<Component> name) {}

    private HeldMapView() {}

    // ---- バニラの手持ち描画への差し込み (Mixin から) ----

    public static boolean isActive() {
        return active;
    }

    /** 手持ちとして見せる地図 (毎回同じ ItemStack を返す: バニラは持ち替えを ItemStack の同一性で判定する)。 */
    public static ItemStack stack() {
        if (stack == null) {
            stack = new ItemStack(Items.FILLED_MAP);
            stack.set(DataComponents.MAP_ID, VIRTUAL_ID);
        }

        return stack;
    }

    /** 手の描画の視野角 (MixinCameraMapFullscreen から)。全画面のときだけ狭めて、地図が画面全体を覆うまで拡大する (画面の縦横比で決まる)。 */
    public static float hudFov(float vanilla) {
        if (!active || !fullscreen) {
            return vanilla;
        }

        Window window = Minecraft.getInstance().getWindow();
        return HandMapGeometry.fullscreenFov(window.getGuiScaledWidth(), window.getGuiScaledHeight());
    }

    /** 全画面か (地図を開いていて、全画面のとき)。 */
    public static boolean isFullscreen() {
        return active && fullscreen;
    }

    static void setFullscreen(boolean value) {
        fullscreen = value;
    }

    static void setActive(boolean value) {
        active = value;
        if (!value) {
            fullscreen = false;
            registered = null; // 次に開くとき、必ず登録し直す
            registeredLevel = null; // 古い ClientLevel を握り続けない
            displayed = null;
            TILES.clear();
            MapTileTextures.clear();
            if (white != null) {
                Minecraft.getInstance().getTextureManager().release(WHITE_ID);
                white = null;
            }
        }
    }

    /** MixinMapRenderer から: この地図に目印を付ける (描く時に submitTiles へ回す)。 */
    public static void overrideTexture(MapId mapId, MapRenderState state) {
        if (active && VIRTUAL_ID.equals(mapId)) {
            state.texture = TEXTURE_ID;
        }
    }

    /** MixinMapRenderer から: この地図か (バニラの 1 枚の四角を描かず、submitTiles で描く)。 */
    public static boolean isOurs(MapRenderState state) {
        return TEXTURE_ID.equals(state.texture);
    }

    /**
     * MixinMapRenderer から: バニラの地図の四角 (0〜128、z = -0.01) の代わりに、窓に重なる地図を 1 枚ずつ貼る。
     * 全画面のときは、未探索 (透明) の部分が透けないよう、その奥に暗い色を敷く。
     */
    public static void submitTiles(PoseStack poseStack, SubmitNodeCollector collector, int light) {
        float k = (float) VANILLA_SIZE / RESOLUTION;
        if (fullscreen) {
            collector.submitCustomGeometry(poseStack, RenderTypes.text(whiteTexture()),
                (pose, vc) -> quad(vc, pose, 0f, 0f, VANILLA_SIZE, VANILLA_SIZE, 0f, 0f, 1f, 1f, -0.005f, FULLSCREEN_BACKDROP, light));
        }

        float t = 1f / MapStore.SIZE;
        for (TileQuad q : TILES) {
            float u0 = q.u0() * t, v0 = q.v0() * t, u1 = (q.u0() + q.x1() - q.x0()) * t, v1 = (q.v0() + q.z1() - q.z0()) * t;
            collector.submitCustomGeometry(poseStack, RenderTypes.text(q.texture()),
                (pose, vc) -> quad(vc, pose, q.x0() * k, q.z0() * k, q.x1() * k, q.z1() * k, u0, v0, u1, v1, -0.01f, -1, light));
        }
    }

    /** バニラの地図の四角と同じ並び (左下・右下・右上・左上)。 */
    private static void quad(VertexConsumer vc, PoseStack.Pose pose, float x0, float y0, float x1, float y1,
                             float u0, float v0, float u1, float v1, float z, int color, int light) {
        vc.addVertex(pose, x0, y1, z).setColor(color).setUv(u0, v1).setLight(light);
        vc.addVertex(pose, x1, y1, z).setColor(color).setUv(u1, v1).setLight(light);
        vc.addVertex(pose, x1, y0, z).setColor(color).setUv(u1, v0).setLight(light);
        vc.addVertex(pose, x0, y0, z).setColor(color).setUv(u0, v0).setLight(light);
    }

    private static Identifier whiteTexture() {
        if (white == null) {
            white = new DynamicTexture(() -> "NeoMod map backdrop", 1, 1, false);
            white.getPixels().setPixel(0, 0, 0xFFFFFFFF);
            white.upload();
            Minecraft.getInstance().getTextureManager().register(WHITE_ID, white);
        }

        return WHITE_ID;
    }

    /** 窓に貼る地図の一覧 (全画面の平らな地図を GUI で描く時に使う)。 */
    static List<TileQuad> tiles() {
        return TILES;
    }

    // ---- 表示 ----

    /** 中心 (ブロック) をピクセルの升目に合わせた窓。ピクセル単位でしか動かせない (バニラの地図と同じ)。 */
    static View viewOf(int scale, double centerX, double centerZ) {
        int bpp = 1 << scale;
        int snapX = Math.floorDiv(Mth.floor(centerX), bpp) * bpp;
        int snapZ = Math.floorDiv(Mth.floor(centerZ), bpp) * bpp;
        return new View(scale, snapX - RESOLUTION / 2 * bpp, snapZ - RESOLUTION / 2 * bpp);
    }

    /**
     * 窓の内容を、手持ちの地図に反映する (毎フレーム呼ぶ)。色が変わったときだけテクスチャを作り直す。
     * markers: 窓の中に描くマーカー (ピン・旗以外)。player: 自分の矢印用。
     */
    static void show(Minecraft client, MapStore store, ResourceKey<Level> dimensionKey, View view, List<Marker> markers, Player player) {
        ClientLevel level = client.level;
        if (level == null) {
            return;
        }

        if (dimension != dimensionKey) {
            Arrays.fill(DATA, null);
            dimension = dimensionKey;
            registered = null;
            registeredLevel = null;
            MapTileTextures.clear();
            displayed = null;
        }

        // 絵: 窓に重なる地図のテクスチャを並べる (中身が変わった地図だけ送り直す)
        loadsLeft = displayed == null ? LOAD_BUDGET_FIRST : LOAD_BUDGET;
        loadDeadlineNanos = System.nanoTime() + LOAD_TIME_BUDGET_NANOS;
        loadedThisFrame = false;
        MapTileTextures.beginFrame();
        collectTiles(store, dimensionKey, view);
        MapTileTextures.trim();
        displayed = view;

        // 装飾 (矢印・ピン・旗)
        View shown = displayed;
        MapItemSavedData shownData = dataFor(shown.scale(), dimensionKey);
        List<MapDecoration> decorations = new ArrayList<>();
        collectTileDecorations(store, dimensionKey, shown, decorations);
        for (Marker marker : markers) {
            addDecoration(decorations, shown, marker.type(), marker.worldX(), marker.worldZ(), marker.rotation(), marker.name());
        }

        addPlayer(decorations, shown, player);
        shownData.addClientSideDecorations(decorations);

        // バニラの地図として登録する (装飾と、手に持つ ItemStack の MAP_ID の行き先)。絵は MixinMapRenderer が submitTiles で描く
        if (registered != shownData || registeredLevel != level) {
            level.overrideMapData(VIRTUAL_ID, shownData);
            registered = shownData;
            registeredLevel = level;
        }
    }

    /** 画面に出ている窓。画面の部品の位置・クリック位置は、これを基準にする。まだ無ければ null。 */
    static View displayedView() {
        return displayed;
    }

    private static MapItemSavedData dataFor(int scale, ResourceKey<Level> dimensionKey) {
        MapItemSavedData data = DATA[scale];
        if (data == null) {
            data = MapItemSavedData.createForClient((byte) scale, true, dimensionKey);
            DATA[scale] = data;
        }

        return data;
    }

    /** 窓に重なる升目の範囲 (両端を含む)。 */
    private record CellRange(int firstX, int lastX, int firstZ, int lastZ) {
        static CellRange of(View view) {
            int span = (RESOLUTION - 1) * view.blocksPerPixel();
            return new CellRange(
                MapStore.cellOf(view.originX(), view.scale()),
                MapStore.cellOf(view.originX() + span, view.scale()),
                MapStore.cellOf(view.originZ(), view.scale()),
                MapStore.cellOf(view.originZ() + span, view.scale())
            );
        }
    }

    /** このフレームで、まだディスクから地図を読んでよいか (枚数と時間の上限。最初の 1 枚は時間を問わない)。 */
    private static boolean canLoad() {
        return loadsLeft > 0 && (!loadedThisFrame || System.nanoTime() < loadDeadlineNanos);
    }

    /** 窓に重なる地図を TILES に並べる (読み込み済みの物と、1 フレームに loadsLeft 枚・LOAD_TIME_BUDGET_NANOS までディスクから読んだ物)。 */
    private static void collectTiles(MapStore store, ResourceKey<Level> dimensionKey, View view) {
        TILES.clear();
        int bpp = view.blocksPerPixel();
        CellRange cells = CellRange.of(view);
        for (int cellX = cells.firstX(); cellX <= cells.lastX(); cellX++) {
            for (int cellZ = cells.firstZ(); cellZ <= cells.lastZ(); cellZ++) {
                MapStore.MapRef tile = store.peek(dimensionKey, view.scale(), cellX, cellZ);
                if (tile == null && canLoad() && store.has(dimensionKey, view.scale(), cellX, cellZ)) {
                    loadsLeft--;
                    loadedThisFrame = true;
                    tile = store.find(dimensionKey, view.scale(), cellX, cellZ);
                }

                if (tile == null) {
                    continue;
                }

                // 窓のピクセル i ↔ 地図のピクセル i - shiftX。どちらも bpp の倍数なので割り切れる
                int shiftX = (tile.originX() - view.originX()) / bpp;
                int shiftZ = (tile.originZ() - view.originZ()) / bpp;
                int x0 = Math.max(0, shiftX), x1 = Math.min(RESOLUTION, shiftX + MapStore.SIZE);
                int z0 = Math.max(0, shiftZ), z1 = Math.min(RESOLUTION, shiftZ + MapStore.SIZE);
                if (x0 < x1 && z0 < z1) {
                    TILES.add(new TileQuad(MapTileTextures.textureOf(tile), x0, z0, x1, z1, x0 - shiftX, z0 - shiftZ));
                }
            }
        }
    }

    /** 窓に重なる地図が持っている装飾 (本物の旗など) を、窓の座標に直して加える。 */
    private static void collectTileDecorations(MapStore store, ResourceKey<Level> dimensionKey, View view, List<MapDecoration> out) {
        int bpp = view.blocksPerPixel();
        CellRange cells = CellRange.of(view);
        for (int cellX = cells.firstX(); cellX <= cells.lastX(); cellX++) {
            for (int cellZ = cells.firstZ(); cellZ <= cells.lastZ(); cellZ++) {
                MapStore.MapRef tile = store.peek(dimensionKey, view.scale(), cellX, cellZ);
                if (tile == null) {
                    continue;
                }

                for (MapDecoration decoration : tile.data.getDecorations()) {
                    // 装飾の位置は、その地図の中心からの半ピクセル単位
                    double worldX = tile.data.centerX + decoration.x() / 2.0 * bpp;
                    double worldZ = tile.data.centerZ + decoration.y() / 2.0 * bpp;
                    addDecoration(out, view, decoration.type(), worldX, worldZ, decoration.rot(), decoration.name());
                }
            }
        }
    }

    /** 自分の矢印。窓の外にいるときは、バニラと同じく縁に寄せた「地図の外」のアイコンにする。 */
    private static void addPlayer(List<MapDecoration> out, View view, Player player) {
        double deltaX = fromCenter(player.getX() - view.originX(), view);
        double deltaZ = fromCenter(player.getZ() - view.originZ(), view);
        double yaw = Mth.wrapDegrees(player.getYRot());
        byte rotation = (byte) ((int) ((yaw + (yaw < 0.0 ? -8.0 : 8.0)) * 16.0 / 360.0));
        if (Math.abs(deltaX) <= 63.0 && Math.abs(deltaZ) <= 63.0) {
            out.add(new MapDecoration(MapDecorationTypes.PLAYER, halfPixel(deltaX), halfPixel(deltaZ), rotation, Optional.empty()));
        } else {
            Holder<MapDecorationType> type = Math.abs(deltaX) < 320.0 && Math.abs(deltaZ) < 320.0
                ? MapDecorationTypes.PLAYER_OFF_MAP : MapDecorationTypes.PLAYER_OFF_LIMITS;
            out.add(new MapDecoration(type, clampedHalfPixel(deltaX), clampedHalfPixel(deltaZ), (byte) 0, Optional.empty()));
        }
    }

    /** 窓の中にある地点だけ、バニラの装飾にして加える。 */
    private static void addDecoration(List<MapDecoration> out, View view, Holder<MapDecorationType> type, double worldX, double worldZ,
                                      int rotation, Optional<Component> name) {
        double deltaX = fromCenter(worldX - view.originX(), view);
        double deltaZ = fromCenter(worldZ - view.originZ(), view);
        if (Math.abs(deltaX) <= 63.0 && Math.abs(deltaZ) <= 63.0) {
            out.add(new MapDecoration(type, halfPixel(deltaX), halfPixel(deltaZ), (byte) rotation, name));
        }
    }

    /** 窓の左上からのブロック数 → 窓の中心からの距離 (バニラの 128 の座標系のピクセル)。装飾はこの座標系で渡す。 */
    private static double fromCenter(double blocksFromOrigin, View view) {
        return (blocksFromOrigin / view.blocksPerPixel() - RESOLUTION / 2.0) * VANILLA_SIZE / RESOLUTION;
    }

    /** バニラと同じ: 中心からのピクセル数 → 半ピクセル単位の byte。 */
    private static byte halfPixel(double pixelsFromCenter) {
        return (byte) (pixelsFromCenter * 2.0F + 0.5F);
    }

    private static byte clampedHalfPixel(double pixelsFromCenter) {
        return pixelsFromCenter <= -63.0 ? -127 : pixelsFromCenter >= 63.0 ? 127 : halfPixel(pixelsFromCenter);
    }
}
