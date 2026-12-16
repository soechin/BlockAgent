package blockagent.game.nav;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 一個方塊是不是靠旁邊某一格撐著：那一格挖掉之後它會不會掉落。
 * <p>
 * 判斷用原版自己的規則，26.3 {@code BlockStateBase.canSurvive(LevelReader, BlockPos)}(火把、鐵軌、門、地毯、告示牌、梯子、
 * 紅石元件、作物等各自實作)：問它「那一格變成空氣之後你還待得住嗎」。世界用一層代理包起來，只把那一格換成空氣，
 * 其餘照原本的世界回答。只在主執行緒用(搜尋在主執行緒逐 tick 推進)。
 */
final class SupportCheck {
	private SupportCheck() {
	}

	/** 位於 {@code at} 的 {@code state} 現在待得住，而 {@code support} 挖掉之後待不住。 */
	static boolean restsOn(Level level, BlockPos at, BlockState state, BlockPos support) {
		return state.canSurvive(level, at) && !state.canSurvive(without(level, support), at);
	}

	/** {@code level} 的唯讀視圖，只有 {@code gone} 這一格是空氣。 */
	private static LevelReader without(Level level, BlockPos gone) {
		BlockPos removed = gone.immutable();
		InvocationHandler handler = (proxy, method, args) -> {
			if (args != null && args.length == 1 && args[0] instanceof BlockPos at && at.equals(removed)) {
				if ("getBlockState".equals(method.getName())) return Blocks.AIR.defaultBlockState();
				if ("getFluidState".equals(method.getName())) return Fluids.EMPTY.defaultFluidState();
			}
			// 介面的預設方法照這層視圖算(它們會回頭問 getBlockState)；世界自己改寫過的與其餘的交給原本的世界
			if (method.isDefault() && !overriddenBy(level, method)) return InvocationHandler.invokeDefault(proxy, method, args);
			try {
				return method.invoke(level, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		};
		return (LevelReader) Proxy.newProxyInstance(LevelReader.class.getClassLoader(), new Class<?>[]{LevelReader.class}, handler);
	}

	private static boolean overriddenBy(Level level, Method method) throws NoSuchMethodException {
		return !level.getClass().getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass().isInterface();
	}
}
