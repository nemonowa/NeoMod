package neo.event;

import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.slf4j.Logger;

/**
 * Fabric API (ClientTickEvents / ScreenEvents) の代替。Mixin から呼ばれる最小限のイベント置き場。
 * 1 つの処理が例外を出しても、ほかの処理とゲームは止めない (例外はその処理ごとに最初の 1 回だけログに書く。毎 tick・毎フレーム書かない)。
 */
public final class NeoClientEvents {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** 例外をログに書いた処理 (同じ処理の例外を繰り返し書かない)。 */
    private static final Set<Object> REPORTED = ConcurrentHashMap.newKeySet();

    private NeoClientEvents() {}

    @FunctionalInterface
    public interface ScreenInit {
        void afterInit(Minecraft client, Screen screen, int scaledWidth, int scaledHeight);
    }

    private static final List<Consumer<Minecraft>> END_CLIENT_TICK = new CopyOnWriteArrayList<>();
    private static final List<ScreenInit> AFTER_SCREEN_INIT = new CopyOnWriteArrayList<>();
    private static final List<ScreenInit> BEFORE_SCREEN_INIT = new CopyOnWriteArrayList<>();
    private static final List<Runnable> END_EXTRACTION = new CopyOnWriteArrayList<>();

    public static void registerEndClientTick(Consumer<Minecraft> listener) {
        END_CLIENT_TICK.add(listener);
    }

    public static void registerAfterScreenInit(ScreenInit listener) {
        AFTER_SCREEN_INIT.add(listener);
    }

    /** 画面を初めて初期化する直前 (ウィジェットを作る前。リサイズの作り直しでは呼ばない)。引数の幅・高さは初期化に使う値。 */
    public static void registerBeforeScreenInit(ScreenInit listener) {
        BEFORE_SCREEN_INIT.add(listener);
    }

    /** LevelExtractor#extract の末尾 (LevelExtractionEvents.END_EXTRACTION の代替)。 */
    public static void registerEndExtraction(Runnable listener) {
        END_EXTRACTION.add(listener);
    }

    // --- 以下は Mixin 専用 ---
    public static void fireEndExtraction() {
        for (Runnable l : END_EXTRACTION) {
            try {
                l.run();
            } catch (RuntimeException e) {
                report("end extraction", l, e);
            }
        }
    }

    public static void fireEndClientTick(Minecraft client) {
        for (Consumer<Minecraft> l : END_CLIENT_TICK) {
            try {
                l.accept(client);
            } catch (RuntimeException e) {
                report("end client tick", l, e);
            }
        }
    }

    public static void fireBeforeScreenInit(Minecraft client, Screen screen, int w, int h) {
        for (ScreenInit l : BEFORE_SCREEN_INIT) {
            try {
                l.afterInit(client, screen, w, h);
            } catch (RuntimeException e) {
                report("before screen init", l, e);
            }
        }
    }

    public static void fireAfterScreenInit(Minecraft client, Screen screen, int w, int h) {
        for (ScreenInit l : AFTER_SCREEN_INIT) {
            try {
                l.afterInit(client, screen, w, h);
            } catch (RuntimeException e) {
                report("after screen init", l, e);
            }
        }
    }

    private static void report(String event, Object listener, RuntimeException e) {
        if (REPORTED.add(listener)) {
            LOGGER.error("[NeoMod] {} の処理で例外が出ました (この処理の以降の例外はログに書きません): {}", event, listener, e);
        }
    }
}
