package blockagent.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 告示牌編輯畫面(write_sign 用)：原版關畫面時({@code removed})把 {@code messages} 這 4 行連同 {@code slot}
 * 送成 {@code ServerboundSignUpdatePacket}(javap 26.3 {@code AbstractSignEditScreen.removed})，
 * 所以填好 {@code messages} 再關畫面，就跟玩家打完字按完成一樣。
 */
@Mixin(AbstractSignEditScreen.class)
public interface SignEditScreenAccessor {
	@Accessor("messages")
	String[] blockagent$messages();

	@Accessor("slot")
	SignTextSlot blockagent$slot();

	@Accessor("sign")
	SignBlockEntity blockagent$sign();
}
