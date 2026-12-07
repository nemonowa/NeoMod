package neo.music;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Map;
import neo.menu.config.ModManagerConfig;
import neo.music.MusicTools.Track;
import net.minecraft.network.chat.Component;

/**
 * 音楽の再生の状態。音そのものは、OS の既定のブラウザで開いたページ (MusicBridge / MusicPage) が
 * YouTube の埋め込みプレーヤーで流す。ここは「いま何をどう流すべきか」(曲・一時停止・音量) を持ち、
 * ページからの問い合わせ ({@link #sync}) に答え、ページが返すプレーヤーの状態を受け取る。
 *
 * <p>流すべき物が変わるたびに rev を 1 つ進め、ページはそれを見て追いつく。曲を替えるたびに gen を進め、
 * ページが返す状態は、いまの gen の物だけを受け取る (前の曲の「終わった」で次へ進まないように)。
 * ゲームの毎 tick・毎フレームの処理は無い (ページからの問い合わせと、画面の操作のときだけ動く)。
 */
public final class MusicPlayer {
    public enum State { IDLE, LOADING, PLAYING, ERROR }

    /** YouTube のプレーヤーの状態の番号 (IFrame Player API)。 */
    private static final int YT_ENDED = 0, YT_PLAYING = 1, YT_PAUSED = 2;

    private static State state = State.IDLE;
    private static Track current;
    private static Component message = Component.empty();
    private static int volume = 30;
    private static boolean paused;
    private static boolean autoNext = true;
    private static List<Track> queue = List.of();
    private static int queueIndex = -1;
    /** 曲を替えるたびに進む番号。 */
    private static int gen;
    /** 流すべき物 (曲・一時停止・音量) が変わるたびに進む番号。 */
    private static int rev;

    /** 設定 music の写し。sync() は橋渡しのスレッドから呼ばれるので、設定 (同期の無い表) を直接読まない (P-63)。 */
    private static volatile boolean enabled;

    private MusicPlayer() {}

    /** 設定 music を写し、変わったら写し直す。ゲームのスレッドから 1 回呼ぶ。OFF にしたら止める。 */
    static void init() {
        enabled = ModManagerConfig.MUSIC.getValue();
        ModManagerConfig.MUSIC.onChange(() -> {
            enabled = ModManagerConfig.MUSIC.getValue();
            if (!enabled) {
                stop();
                MusicBridge.close();
            }
        });
    }

    public static synchronized State state() {
        return state;
    }

    public static synchronized Track current() {
        return current;
    }

    /** 失敗したときの説明 (state が ERROR のとき)。 */
    public static synchronized Component message() {
        return message;
    }

    public static synchronized boolean isPaused() {
        return paused;
    }

    /** 曲が終わったとき、一覧の次の曲を続けて流すか。 */
    public static synchronized boolean autoNext() {
        return autoNext;
    }

    public static synchronized void setAutoNext(boolean value) {
        autoNext = value;
    }

    /** 一時停止 / 再開。再生中でなければ何もしない。 */
    public static synchronized void togglePause() {
        if (state == State.PLAYING) {
            paused = !paused;
            changed();
        }
    }

    /** 音量 (0〜100 の設定値)。ページのプレーヤーの音量に送る。 */
    public static synchronized void setVolume(int percent) {
        int v = Math.max(0, Math.min(100, percent));
        if (v != volume) {
            volume = v;
            changed();
        }
    }

    /** 1 曲だけ再生する。 */
    public static void play(Track track) {
        play(List.of(track), 0);
    }

    /**
     * 一覧の index 番目から再生を始める (いま鳴っているものは替える)。ゲームのスレッドから呼ぶ。
     * ブラウザのページがつながっていなければ、開く。連続再生が ON なら、曲が終わったあと一覧の次の曲へ進む。
     */
    public static void play(List<Track> tracks, int index) {
        synchronized (MusicPlayer.class) {
            queue = List.copyOf(tracks);
            queueIndex = index;
            volume = Math.max(0, Math.min(100, ModManagerConfig.MUSIC_VOLUME.getValue()));
            startCurrent();
        }
        if (!MusicBridge.connected() && !MusicBridge.open()) {
            synchronized (MusicPlayer.class) {
                state = State.ERROR;
                message = Component.translatable("neo.music.error.server");
            }
        }
    }

    /** 止める。 */
    public static synchronized void stop() {
        current = null;
        paused = false;
        queue = List.of();
        queueIndex = -1;
        state = State.IDLE;
        message = Component.empty();
        gen++;
        changed();
    }

    private static void startCurrent() {
        current = queue.get(queueIndex);
        paused = false;
        state = State.LOADING;
        message = Component.empty();
        gen++;
        changed();
    }

    private static void changed() {
        rev++;
        MusicPlayer.class.notifyAll();
    }

    /**
     * ページからの問い合わせ。ページが返した状態を受け取り、w=1 なら流すべき物が変わるまで (長くても MusicBridge.WAIT_MS) 待ってから、
     * いま流すべき物を JSON で返す。引数: g = ページが読み込んだ曲の番号、r = ページが追いついた rev、s = プレーヤーの状態、e = エラーの番号、ev = 状態が変わった知らせか。
     */
    static String sync(Map<String, String> params) throws InterruptedException {
        int g = number(params.get("g"), -1);
        int r = number(params.get("r"), -1);
        int s = number(params.get("s"), -1);
        int e = number(params.get("e"), 0);
        boolean wait = "1".equals(params.get("w"));
        boolean event = "1".equals(params.get("ev"));
        synchronized (MusicPlayer.class) {
            if (!enabled && current != null) {
                stop(); // 音楽を OFF にしたら、ブラウザ側も止める
            }
            if (g == gen && current != null) {
                report(s, e, event && r == rev);
            }
            if (wait && r == rev) {
                long end = System.currentTimeMillis() + MusicBridge.WAIT_MS;
                long left;
                while (r == rev && (left = end - System.currentTimeMillis()) > 0) {
                    MusicPlayer.class.wait(left);
                }
            }
            JsonObject o = new JsonObject();
            o.addProperty("g", gen);
            o.addProperty("r", rev);
            o.addProperty("id", current == null ? "" : current.id());
            o.addProperty("p", paused);
            o.addProperty("v", volume);
            o.addProperty("title", current == null ? "" : current.title());
            return o.toString();
        }
    }

    /** いまの曲についての、ページのプレーヤーの状態を受け取る。fromBrowser = プレーヤーの状態が変わった知らせで、ページが最新の指示まで反映済み (ブラウザ側での一時停止・再開を写してよい)。
     * 定期の問い合わせの状態は、指示を出した直後の古い状態のことがあるので、一時停止の向きには使わない。 */
    private static void report(int s, int e, boolean fromBrowser) {
        if (e > 0) {
            if (state != State.ERROR) {
                state = State.ERROR;
                message = Component.translatable(e == 101 || e == 150 || e == 153 ? "neo.music.error.embed" : "neo.music.error.unavailable", e);
            }
            return;
        }
        if (state == State.ERROR) {
            return;
        }
        switch (s) {
            case YT_PLAYING -> {
                state = State.PLAYING;
                if (fromBrowser && paused) {
                    paused = false; // ブラウザ側で再開された
                }
            }
            case YT_PAUSED -> {
                if (state == State.PLAYING && fromBrowser && !paused) {
                    paused = true; // ブラウザ側で一時停止された
                }
            }
            case YT_ENDED -> {
                if (state == State.PLAYING) {
                    ended();
                }
            }
            default -> {
                // 読み込み中・バッファ中は、そのまま待つ
            }
        }
    }

    /** 曲が終わった。連続再生が ON で、一覧に次の曲があれば続ける。 */
    private static void ended() {
        if (autoNext && queueIndex + 1 < queue.size()) {
            queueIndex++;
            startCurrent();
        } else {
            stop();
        }
    }

    private static int number(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
