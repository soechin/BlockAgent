package blockagent.game.nav;

import blockagent.core.nav.Goal;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;

import java.util.List;

/**
 * 導航：設一個目標，它自己算路、走過去，路上需要時挖方塊或放方塊墊腳。只在 client thread 呼叫。
 * 走路的一方對它的要求由 {@code Agent} 提供(見 {@link blockagent.core.nav.PathRules})。
 */
public interface Nav {
	/**
	 * 往上墊這麼多格以上才算高處：照平常的墊腳成本，4 格(翻牆)以內算得出路，再高搜尋會逾時而回報無路。
	 * 確定要墊這麼高的任務用 {@code PathRules.cheapScaffold} 拿掉墊腳的額外成本。
	 */
	int TALL_CLIMB_BLOCKS = 5;

	/** 往 {@code goal} 走；已經有目標就換成這個。 */
	void go(Goal goal);

	/** 停下來、放掉目標，並放開導航按著的鍵。 */
	void stop();

	/** 有目標還沒放掉，或正在照路徑走。 */
	boolean busy();

	/** 有目標還沒放掉(到了或確定到不了會自己放掉)。 */
	boolean hasGoal();

	/** {@link #busy} 之外，已經算好路或正在背景算路也算。 */
	boolean planning();

	/** 正在照一條算好的路徑走。 */
	boolean hasRoute();

	/** 正在走的這條路徑的終點；沒有路徑回 null。 */
	BlockPos routeEnd();

	/** 正在走的這條路徑從下一步起最多 {@code steps} 步；沒有路徑回空清單。 */
	List<BlockPos> routeAhead(int steps);

	/** 正在走的這一步能不能安全地中斷並重算(半空中不行)；沒有路徑回 false。 */
	boolean canReroute();

	/** 取消正在走的路徑(目標留著，會重新算路)；這一步要等走完才取消時回 false。 */
	boolean cancel();

	/** 導航認定腳在哪一格(薄地板、半磚上與 {@code player.blockPosition()} 可能差一格)。 */
	BlockPos feet();

	/** 站在 {@code floor} 這格地板上時，導航是不是認定腳就在地板這格(地毯、床這類薄地板)。 */
	boolean feetInFloor(Level level, BlockPos floor);

	/** 導航現在正自己按右鍵墊腳，而且 {@code pos} 不是任務預計要蓋的格子。 */
	boolean placing(BlockPos pos);

	/** 導航可以拿來墊腳的物品(唯讀)。 */
	List<Item> scaffoldItems();

	/** 照現在套用的要求，導航准不准放方塊墊腳。 */
	boolean mayPlace();

	/** 重新讀走路一方的要求並套用；要求變了(任務換階段、反射開始或結束)之後呼叫。 */
	void applyRules();

	/** 每 tick 呼叫：固定的設定被外力改掉時改回去。 */
	void enforce(long tick);

	/**
	 * 走路時鏡頭跟著前進方向；使用者用滑鼠看別的地方時傳 true，導航只改移動方向、不動鏡頭。
	 */
	void freeLook(boolean userLooking);
}
