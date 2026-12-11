package neo.mount;

import java.lang.ref.WeakReference;
import neo.menu.config.ModManagerConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;

/** 旧版の騎乗位置のクライアント側：自分がサーバーなら設定を、ほかのサーバーに入っている時はサーバーの値を {@link LegacyRide#enabled()} として返す。 */
public final class LegacyRideClient {
    /** 入っているサーバーから届いた値と、それを送ってきた接続。別のサーバーへ入り直したら古い値は使わない (MOD の無いサーバーでは届かない)。 */
    private static volatile boolean serverValue;
    /** 弱い参照で持つ (切断した後の古い接続とその ClientLevel を握り続けない)。 */
    private static volatile WeakReference<Object> serverConnection = new WeakReference<>(null);

    private LegacyRideClient() {}

    /** 設定 legacy_ride_position の写し。current() は内蔵サーバーのスレッドからも呼ばれるので、設定 (同期の無い表) を直接読まない (P-63)。 */
    private static volatile boolean localValue;

    public static void init() {
        localValue = ModManagerConfig.LEGACY_RIDE_POSITION.getValue();
        LegacyRide.setSource(LegacyRideClient::current);
        // 自分がサーバーの時に設定を変えたら、LAN の参加者へ知らせる (毎 tick 見張らない)
        ModManagerConfig.LEGACY_RIDE_POSITION.onChange(() -> {
            localValue = ModManagerConfig.LEGACY_RIDE_POSITION.getValue();
            MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
            if (server != null) {
                server.execute(() -> LegacyRide.broadcast(server));
            }
        });
    }

    /** 受け取った接続そのものを覚える (参加の途中は Minecraft#getConnection がまだ無いことがあるため)。 */
    public static void onPayload(LegacyRidePayload payload, Object connection) {
        serverValue = payload.enabled();
        serverConnection = new WeakReference<>(connection);
    }

    /** 自分がサーバー (シングル・LAN のホスト) なら設定、ほかのサーバーならそこから届いた値。ワールドの外では OFF。 */
    private static boolean current() {
        Minecraft client = Minecraft.getInstance();
        if (client.hasSingleplayerServer()) {
            return localValue;
        }
        Object connection = client.getConnection();
        return connection != null && connection == serverConnection.get() && serverValue;
    }
}
