package neo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import neo.zoom.ZoomState;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * ズーム: 素手で右クリックを押し続けている間、handleKeybinds の使用 (startUseItem) の繰り返しを止める
 * (判定は ZoomState#allowUse。設定 zoom が OFF のときは、そのまま元の処理を呼ぶ)。
 * 注入先 (handleKeybinds 内の Minecraft#startUseItem()V の呼び出し。1.21 系では 2 か所 = 押した瞬間と押しっぱなしの繰り返し) は
 * 26.3 の jar では未確認 (P-32)。
 */
@Mixin(Minecraft.class)
public abstract class MixinMinecraftZoomUse {
    @WrapOperation(
        method = "handleKeybinds()V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;startUseItem()V"),
        require = 1
    )
    private void neo$zoomBlocksRepeatUse(Minecraft minecraft, Operation<Void> original) {
        if (ZoomState.allowUse()) {
            original.call(minecraft);
        }
    }
}
