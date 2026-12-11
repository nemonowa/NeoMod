package neo.map;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.InputConstants.Type;
import neo.data.NeoData;
import neo.event.NeoClientEvents;
import neo.event.NeoKeyMappings;
import neo.menu.config.ModManagerConfig;
import neo.util.PermissionGate;
import net.minecraft.util.Mth;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * ワールドマップ (M キー) のクライアント側の入口。
 * 設定 world_map が OFF の間は、更新も保存もせず、tick では設定を 1 回引いて戻るだけ。
 * 地図データは、バニラのワールドの data フォルダへ、バニラの地図と同じ階層・形式 (minecraft/maps/&lt;id&gt;.dat) で蓄積し、
 * 索引・ピンなど Mod 固有のデータは data/neo/ の下に置く (保存の共通規約: {@link neo.data.NeoData})。
 */
public final class WorldMapClient {
    private static final KeyMapping OPEN_KEY = NeoKeyMappings.register(new KeyMapping("key.neo.map", Type.KEYBOARD, InputConstants.KEY_M, NeoKeyMappings.MAIN));
    private static final int SAVE_INTERVAL_TICKS = 600;
    /** 高所へ移動してから、地面の高さが分かるまで待つ最大 tick 数。 */
    private static final int TELEPORT_WAIT_TICKS = 100;

    private static final MapUpdater UPDATER = new MapUpdater();
    // 終了時の保存 (別スレッド) からも読むので volatile
    private static volatile MapStore store;
    private static volatile MapPins pins;
    private static volatile MapMarkers markers;
    private static String worldKey;
    private static long lastPlayerChunk = Long.MIN_VALUE;
    private static net.minecraft.client.multiplayer.ClientLevel sessionLevel;
    private static int saveTimer;
    private static PendingTeleport pendingTeleport;

    private record PendingTeleport(int x, int z, int deadlineTick) {}

    private static int clientTicks;

    private WorldMapClient() {}

    /** neo のクライアント初期化 (NeoCore) から呼ばれる。 */
    public static void init() {
        NeoClientEvents.registerEndClientTick(WorldMapClient::onClientTick);
        // ワールドの途中でゲームを閉じても、直近の探索分を失わないようにする
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // 1 つが失敗しても残りは保存する。クライアントのスレッドが同時に一覧を書き換えて走査が失敗したら、少し待ってやり直す
            MapStore currentStore = store;
            if (currentStore != null) {
                saveOnExit(currentStore::saveNow);
            }
            MapMarkers currentMarkers = markers;
            if (currentMarkers != null) {
                saveOnExit(currentMarkers::saveIfDirty);
            }
            MapPins currentPins = pins;
            if (currentPins != null) {
                saveOnExit(currentPins::saveIfChanged);
            }
        }, "NeoMod-Map-Shutdown"));
    }

    /** 終了時の保存を 1 つ行う。一覧の同時書き換えで失敗したら、3 回までやり直す (どの保存も、済んだ分は書かないので重ねて呼んでよい)。 */
    private static void saveOnExit(Runnable save) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                save.run();
                return;
            } catch (java.util.ConcurrentModificationException e) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } catch (RuntimeException e) {
                System.err.println("[NeoMod] map save on exit failed: " + e);
                return;
            }
        }
        System.err.println("[NeoMod] map save on exit failed: concurrent modification");
    }

    /** M の長押しとみなす時間 (F5 の自由視点と同じ)。 */
    private static final long HOLD_MILLIS = neo.freelook.FreeLookState.HOLD_MILLIS;
    /** M を押した時刻 (単押しか長押しか決まるまで。0 = 押していない)。 */
    private static long openPressedAt;

    static boolean isOpenKey(KeyEvent event) {
        return OPEN_KEY.matches(event);
    }

    private static void onClientTick(Minecraft client) {
        if (!ModManagerConfig.WORLD_MAP.getValue() || client.level == null || client.player == null) {
            endSession();
            while (OPEN_KEY.consumeClick()) {
                // OFF のとき・ワールド外のときは押下を捨てる
            }

            return;
        }

        clientTicks++;
        ensureSession(client);
        // 地図の塗り直しは、別のチャンクへ移った時だけ (同じチャンクの中で動いても塗り直さない)
        long chunk = net.minecraft.world.level.ChunkPos.pack(client.player.getBlockX() >> 4, client.player.getBlockZ() >> 4);
        if (chunk != lastPlayerChunk) {
            lastPlayerChunk = chunk;
            UPDATER.trigger();
        }
        UPDATER.tick(client, store);
        WideMapScan.tick(client, store);
        tickPendingTeleport(client);
        if (++saveTimer >= SAVE_INTERVAL_TICKS) {
            saveTimer = 0;
            // 一定間隔の保存は、どれもディスクへの書き込みを別のスレッドに任せる (クライアントを止めない。P-24)
            store.saveAsync();
            markers.saveIfDirtyAsync();
            pins.saveIfChangedAsync();
        }

        // 単押し = 手持ちの地図 / HOLD_MILLIS より長く押す = 押している間だけ全体地図
        while (OPEN_KEY.consumeClick()) {
            if (openPressedAt == 0L) {
                openPressedAt = System.currentTimeMillis();
            }
        }

        if (openPressedAt != 0L && client.gui.screen() == null) {
            // スペクテイターはバニラの手が描かれないので、単押しでも全体地図 (もう一度 M か Esc で閉じる)
            boolean spectator = client.gameMode != null && client.gameMode.getPlayerMode() == GameType.SPECTATOR;
            if (!OPEN_KEY.isDown()) {
                openPressedAt = 0L;
                markers.onMapOpened(client);
                UPDATER.trigger();
                client.gui.setScreen(new WorldMapScreen(store, pins, markers, client.level.dimension(), spectator, false));
            } else if (System.currentTimeMillis() - openPressedAt > HOLD_MILLIS) {
                openPressedAt = 0L;
                markers.onMapOpened(client);
                UPDATER.trigger();
                client.gui.setScreen(new WorldMapScreen(store, pins, markers, client.level.dimension(), true, true));
            }
        } else if (client.gui.screen() != null) {
            openPressedAt = 0L;
        }
    }

    private static void ensureSession(Minecraft client) {
        // 同じ ClientLevel の間はワールドも同じなので、名前 (正規表現・文字列の整形を含む) を毎 tick 作り直さない
        if (store != null && client.level == sessionLevel) {
            return;
        }
        sessionLevel = client.level;
        String key = worldKey(client);
        if (store != null && key.equals(worldKey)) {
            return;
        }

        endSession();
        worldKey = key;
        sessionLevel = client.level;
        Path dataFolder = dataFolder(client, key);
        store = new MapStore(dataFolder, client.getFixerUpper(), client.level.registryAccess());
        pins = new MapPins(dataFolder); // ピン (保存する)
        markers = new MapMarkers(dataFolder); // 発見した構造物・見つけた旗 (保存する)
        UPDATER.reset();
        saveTimer = 0;
        pendingTeleport = null;
    }

    /**
     * データの置き場 (NeoData の規約): バニラのワールドの data フォルダ。
     * シングルは <ワールド>/data (バニラの地図は minecraft/maps/、この Mod 固有の索引は neo/ の下)。
     * マルチはワールドのフォルダが無いので、クライアント側に同じ構造 (gameDir/neo/<サーバー>/data) を作る。
     */
    private static Path dataFolder(Minecraft client, String key) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server != null) {
            return server.getWorldPath(LevelResource.DATA);
        }

        Path root = client.gameDirectory.toPath().resolve("neo");
        Path folder = root.resolve(key);
        moveLegacyFolder(client.getCurrentServer(), root, folder);
        return folder.resolve("data");
    }

    /**
     * サーバーの識別を正規化する前 (アドレスをそのまま使っていた) のフォルダが残っていて、新しい名前のフォルダがまだ無ければ、
     * 蓄積した地図を失わないように新しい名前へ移す。移せなかったときは、新しい場所を空から始める。
     */
    private static void moveLegacyFolder(ServerData data, Path root, Path folder) {
        if (data == null || Files.exists(folder)) {
            return;
        }

        // 旧い名前: アドレスをそのまま / 正規化だけした名前 (どちらも旧い sanitize で作ったもの)。大文字小文字だけ違うフォルダも対象にする
        Set<String> legacyNames = new HashSet<>();
        legacyNames.add(("mp_" + legacySanitize(data.ip)).toLowerCase(Locale.ROOT));
        legacyNames.add(("mp_" + legacySanitize(normalizeAddress(data.ip))).toLowerCase(Locale.ROOT));
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                String name = child.getFileName().toString();
                if (!name.equals(folder.getFileName().toString()) && Files.isDirectory(child)
                        && legacyNames.contains(name.toLowerCase(Locale.ROOT))) {
                    if (NeoData.moveFolder(child, folder)) {
                        return; // 複数残っていても、移すのは 1 つだけ (後のものは手動で統合する)
                    }
                }
            }
        } catch (IOException e) {
            // 一覧を読めなければ、移行はしない (新しい場所を空から始める)
        }
    }

    private static void endSession() {
        pendingTeleport = null;
        sessionLevel = null;
        if (store == null) {
            return;
        }

        WideMapScan.abort();
        store.close();
        markers.saveIfDirty();
        pins.saveIfChanged();
        store = null;
        pins = null;
        markers = null;
        worldKey = null;
        UPDATER.reset();
    }

    public static void onWideScanStatus(WideScanStatusPayload payload, net.minecraft.client.multiplayer.ClientPacketListener from) {
        WideMapScan.onStatus(payload, from);
    }

    public static void onWideScanCell(WideScanCellPayload payload) {
        WideMapScan.onCell(payload);
    }

    /** マルチ: サーバーが見つけた構造物 (クライアントのスレッドで呼ばれる)。マップが閉じている・OFF のときは捨てる。 */
    public static void onStructureMarkers(StructureMarkersPayload payload) {
        MapMarkers currentMarkers = markers;
        if (currentMarkers != null) {
            currentMarkers.onServerStructures(payload);
        }
    }

    private static String worldKey(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server != null) {
            return "sp_" + sanitize(server.getWorldData().getLevelName());
        }

        ServerData data = client.getCurrentServer();
        if (data != null) {
            return "mp_" + sanitize(normalizeAddress(data.ip));
        }

        return "unknown";
    }

    /**
     * サーバーのアドレスの正規化: 同じサーバーが別のワールドとして分かれないようにする。
     * 大文字小文字を区別せず、末尾の「.」と既定のポート (:25565) は付けても付けなくても同じ。
     */
    static String normalizeAddress(String address) {
        String value = address.trim().toLowerCase(Locale.ROOT);
        if (value.endsWith(":25565")) {
            value = value.substring(0, value.length() - ":25565".length());
        }

        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }

        return value;
    }

    /**
     * フォルダ名に使える形にする。変えずに済む名前はそのまま。記号を置き換えたり長さを切ったりした名前は、
     * 元の名前のハッシュを付けて、別のサーバー (a:1 と a_1 など) が同じフォルダにならないようにする。
     */
    static String sanitize(String name) {
        String safe = legacySanitize(name);
        if (safe.equals(name) && safe.length() <= 80) {
            return safe;
        }

        String hash = String.format(Locale.ROOT, "%08x", name.hashCode());
        return (safe.length() > 64 ? safe.substring(0, 64) : safe) + "_" + hash;
    }

    /** ハッシュを付ける前の名前の付け方 (旧フォルダの移行用)。 */
    private static String legacySanitize(String name) {
        String safe = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }

    // ---- 地面の高さ / テレポート ----

    /** そのブロック列の地面の上 (最初の空き Y)。チャンクが読み込まれていなければ null。 */
    static Integer loadedGround(ClientLevel level, int worldX, int worldZ) {
        if (level == null) {
            return null;
        }

        ChunkAccess access = level.getChunk(worldX >> 4, worldZ >> 4, ChunkStatus.FULL, false);
        if (access instanceof LevelChunk chunk && !chunk.isEmpty()) {
            return level.getHeight(Heightmap.Types.MOTION_BLOCKING, worldX, worldZ);
        }

        return null;
    }

    /**
     * (x, z) へ /tp で移動する。y が分かっていれば 1 回で移動。
     * 分からない (NO_Y) ときは、地面の高さを調べられるまで 2 段階:
     * ① チャンクが読み込まれていればその高さへ / ② 未読み込みなら最高高度へ → チャンクが来たら地面へ。
     * 天井のある次元 (ネザー) では高所が使えないので、y 不明のときは断る。
     * 権限が無ければサーバーが /tp を断る (確認はしない)。
     */
    static void teleport(int x, int y, int z) {
        Minecraft client = Minecraft.getInstance();
        ClientLevel level = client.level;
        LocalPlayer player = client.player;
        if (level == null || player == null || !PermissionGate.allowed(player)) {
            return; // 権限が無いときは /tp を送らない (サーバーに断られるだけで、座標不明のときは待ち続けてしまう)
        }

        pendingTeleport = null;
        if (y != MapPins.NO_Y) {
            sendTp(player, x, y, z);
            return;
        }

        Integer ground = loadedGround(level, x, z);
        if (ground != null) {
            sendTp(player, x, ground, z);
            return;
        }

        if (level.dimensionType().hasCeiling()) {
            if (player.isSpectator()) {
                sendTp(player, x, Mth.floor(player.getY()), z); // 天井のある次元は上から地面を探せない。スペクテイターは今の高さのまま飛ぶ (埋まっても動ける)
            } else {
                player.sendOverlayMessage(Component.translatable("neo.map.unknown_height"));
            }
            return;
        }

        sendTp(player, x, level.getMaxY(), z);
        pendingTeleport = new PendingTeleport(x, z, clientTicks + TELEPORT_WAIT_TICKS);
    }

    private static void tickPendingTeleport(Minecraft client) {
        PendingTeleport pending = pendingTeleport;
        if (pending == null || client.level == null || client.player == null) {
            return;
        }

        Integer ground = loadedGround(client.level, pending.x(), pending.z());
        if (ground != null) {
            pendingTeleport = null;
            sendTp(client.player, pending.x(), ground, pending.z());
        } else if (clientTicks >= pending.deadlineTick()) {
            pendingTeleport = null;
            client.player.sendOverlayMessage(Component.translatable("neo.map.teleport_timeout"));
        }
    }

    private static void sendTp(LocalPlayer player, int x, int y, int z) {
        player.connection.sendCommand(String.format(Locale.ROOT, "tp @s %.1f %d %.1f", x + 0.5, y, z + 0.5));
    }
}
