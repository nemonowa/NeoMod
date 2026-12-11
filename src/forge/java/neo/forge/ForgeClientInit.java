package neo.forge;

import neo.event.NeoClientEvents;
import neo.event.NeoKeyMappings;
import neo.bundle.BundledWorlds;
import neo.bundle.PresetWorldScreen;
import neo.menu.ModManagerBootstrap;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.event.TickEvent;

/** クライアント側の Forge 固有の配線 (Mod Menu 本体と、配布ワールドのボタン・同梱ワールド)。 */
final class ForgeClientInit {
    private ForgeClientInit() {}

    static void run() {
        // Mod Menu の初期化は、キー登録イベントの中で行う。
        //  - Mod Menu が作る「メニューを開く」キーを、同じタイミングで Options に登録できる
        //  - 他 Mod の設定画面の拡張ポイントなど、全 Mod の構築が終わった後に読める
        RegisterKeyMappingsEvent.BUS.addListener(event -> {
            ModManagerBootstrap.init(new ForgePlatform());
            for (KeyMapping key : NeoKeyMappings.registered()) {
                event.register(key);
            }
        });

        // Fabric 版では MixinMinecraft が呼んでいるクライアント tick。キー入力 (メニューを開く) に使われる。
        TickEvent.ClientTickEvent.Post.BUS.addListener(event -> {
            NeoClientEvents.fireEndClientTick(Minecraft.getInstance());
        });

        // 同梱ワールドを saves/ へ入れる。ワールド選択画面が一覧を読む前 (初期化の前) に呼ぶ。Fabric 版の MixinScreen (初期化の先頭) の代わり
        // 取り消せるイベントの BUS は Consumer と Predicate の両方を受けるので、値を返さない形 (ブロック) にして Consumer を選ばせる
        ScreenEvent.Init.Pre.BUS.addListener(event -> {
            BundledWorlds.beforeScreenInit(Minecraft.getInstance(), event.getScreen());
        });

        // 配布ワールドのボタン。Fabric 版の MixinScreen (画面の初期化) の代わり
        ScreenEvent.Init.Post.BUS.addListener(event -> {
            Button button = PresetWorldScreen.openButton(Minecraft.getInstance(), event.getScreen(), event.getScreen().width);
            if (button != null) event.addListener(button);
        });
    }
}
