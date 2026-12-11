package neo.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import neo.tooltip.EnchantToolTipClient;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * EnchantToolTip: Fabric API の ItemTooltipCallback の代替。
 * 戻り値の一覧は変更できないこともある (ツールチップを隠す設定のアイテムでは List.of()) ので、
 * 直接足さずに、足した一覧を戻り値として返す。
 */
@Mixin(ItemStack.class)
public abstract class MixinItemStack {
    @ModifyReturnValue(method = "getTooltipLines", at = @At("RETURN"), require = 1)
    private List<Component> neo$enchantTooltip(List<Component> lines) {
        return EnchantToolTipClient.appendLines((ItemStack) (Object) this, lines);
    }
}
