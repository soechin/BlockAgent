package blockagent.mixin;

import net.minecraft.client.ToggleKeyMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 切換模式的按鍵會忽略 setDown(false)，用原版的 reset 只清除指定鍵。 */
@Mixin(ToggleKeyMapping.class)
public interface ToggleKeyMappingInvoker {
	@Invoker("reset")
	void blockagent$reset();
}
