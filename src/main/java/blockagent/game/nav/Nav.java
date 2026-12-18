package blockagent.game.nav;

import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.List;

/**
 * 導航：設一個目標，它自己算路、走過去，路上需要時挖方塊或放方塊墊腳。只在 client thread 呼叫。
 * 要照的規矩與要避開的地方由 {@code Agent} 合成一份 {@link PathPolicy} 提供。
 */
public interface Nav {
	/**
	 * 往上墊這麼多格以上才算高處：照平常的墊腳成本，4 格(翻牆)以內算得出路，再高搜尋會逾時而回報無路。
	 * 確定要墊這麼高的任務用 {@code PathRules.cheapScaffold} 拿掉墊腳的額外成本。
	 */
	int TALL_CLIMB_BLOCKS = 5;

	/**
	 * 導航可拿來墊腳、搭橋與鋪路的常見便宜方塊清單(唯讀)。放的時候照這個順序挑背包裡有的第一種(設計取捨)：
	 * 最不值錢、沒什麼別的用途的先用(地獄石、泥土)，圓石這類還要拿來做工具、熔爐的排後面，要燒過才有的石頭與終界石最後。
	 */
	List<Item> SCAFFOLD_ITEMS = List.of(
		Items.NETHERRACK, Items.DIRT, Items.COBBLED_DEEPSLATE, Items.ANDESITE, Items.DIORITE, Items.GRANITE,
		Items.COBBLESTONE, Items.SANDSTONE, Items.STONE, Items.END_STONE
	);

	/** 導航目前的運作狀態。 */
	enum Activity {
		IDLE,
		SEARCHING,
		WALKING
	}

	/** 導航的當下狀態與最近一趟的結案原因。 */
	record State(Activity activity, NavOutcome outcome) {
		public static final State IDLE = new State(Activity.IDLE, null);

		/** 有目標還沒放掉，或正在照路徑走。 */
		public boolean active() {
			return activity != Activity.IDLE;
		}

		/** 正在分次推進搜尋、尚未踏出下一步(算路期間人站著，不應被脫困反射判成停滯)。 */
		public boolean searching() {
			return activity == Activity.SEARCHING;
		}

		/** 正在照一條算好的路徑走。 */
		public boolean walking() {
			return activity == Activity.WALKING;
		}
	}

	/** 往 {@code goal} 走；已經有目標就換成這個。 */
	void go(Goal goal);

	/** 停下來、放掉目標，並放開導航按著的鍵。 */
	void stop();

	/**
	 * 持有者判定到了：還有到達時要收尾的事(關剛穿過的門)就接著做，做完自己結案，回 true；
	 * 沒有就回 false，什麼都不動，由呼叫端照常 {@link #stop}。
	 */
	default boolean arrive() {
		return false;
	}

	/** 導航當下的狀態與最近一趟結案結果。 */
	State state();

	/** 正在走的這條路徑的終點；沒有路徑回 null。 */
	BlockPos routeEnd();

	/** 正在走的這條路徑從下一步起最多 {@code steps} 步；沒有路徑回空清單。 */
	List<BlockPos> routeAhead(int steps);

	/** 正在走的這一步能不能安全地中斷並重算(半空中不行)；沒有路徑回 false。 */
	boolean canReroute();

	/**
	 * 正在走的路徑從現在這一步起 {@code steps} 步都不用手：不挖方塊、不放方塊，現在也沒有按著左右鍵。
	 * 還沒有算好的路徑時回 false(不知道就當成要用)。
	 */
	boolean handsFree(int steps);

	/** 取消正在走的路徑(目標留著，會重新算路)；這一步要等走完才取消時回 false。 */
	boolean cancel();

	/** 導航認定腳在哪一格(薄地板、半磚上與 {@code player.blockPosition()} 可能差一格)。 */
	BlockPos feet();

	/**
	 * 現在的站位算不算到了 {@code goal}，和導航自己判斷這一趟走完了沒是同一份：
	 * 低地板上、中心探出方塊邊緣或落在柵欄格、被擠進關著的柵欄門格時都和 {@link #feet} 不同，任務判斷到了沒要用這個。
	 */
	boolean reached(Goal goal);

	/**
	 * 換上最新的一份 {@link PathPolicy} 並照它設定自己。每次 {@link #go} 之前導航自己會做；
	 * {@code Agent} 另外在每個 tick 結尾、進世界與工作階段改變時呼叫。任務與反射改了要求不用自己呼叫。
	 */
	void sync();

	/**
	 * 走路時鏡頭跟著前進方向；使用者用滑鼠看別的地方時傳 true，導航只改移動方向、不動鏡頭。
	 */
	void freeLook(boolean userLooking);

	/** 在 {@link #go} 之前由 {@link Walks} 登記目標持有者、目標版本與身分(是不是任務那一輪)。 */
	default void prepareGoal(Object holder, long goalVersion, boolean taskOwned) {
	}

	/** 每個 client tick 推進一次搜尋與執行；若任務身分的這一步遭反射搶佔通道，不出手並回傳 true 由上層暫停任務。 */
	default boolean tick(Minecraft mc) {
		return false;
	}
}
