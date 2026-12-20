package blockagent.game.step;

import blockagent.core.result.Kv;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.WorldEvents;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * {@code goto} 與 {@code make_path} 的導航沿路改了世界什麼：墊腳與搭橋放了幾格、挖掉幾格原本就在的方塊、放的還留著哪幾格。
 * <p>
 * 放下與挖掉都只是客戶端的預測，等那一格的伺服器回送({@code events.whenServerBlock}，有預測的格子在 ack 時才以最後的伺服器狀態通知；挖掉後回送原本方塊的，所有權追蹤等過延後挖才通知)
 * 才算數：放的回送是放下的那種方塊才算放了，挖的回送不再是原本的方塊才算挖了；被伺服器放回、或到結案都沒有回送的不算。
 * 只旁聽回送、不用 {@code OwnershipTracker.confirmBlockUpdate}：導航的驅動自己在等同一格的回送，這裡再登記一次會把它的等待蓋掉。
 * 只記任務自己在跑的時候(反射接手期間的挖放不算任務的)。{@code goto} 放下的只記尋路墊腳({@code OwnershipTracker.isPlacingPathScaffold})；
 * {@code make_path} 放的是路面(正式放置)，全部都記，沿路插的火把除外({@link #road})。
 * 挖掉自己這一趟放的墊腳不算挖了，只是它不再留著；別人或落沙改掉那一格同樣從留著的格子拿掉。打滅火不算挖了(滅火反射走路時順手打，不暫停任務)。
 */
public final class PathChanges {
	private final OwnershipTracker tracker;
	private final BooleanSupplier counting;
	/** 放下的全部都記(開路的路面)，不只尋路墊腳。 */
	private final boolean everyPlacement;
	/** 放下了也不記的方塊(開路沿路插的火把：不是路面，另外回報)。 */
	private final Predicate<BlockState> notCounted;
	/** 放下、等伺服器回送的格子與放下的方塊。 */
	private final Map<BlockPos, Block> placing = new HashMap<>();
	/** 挖掉、等伺服器回送的格子與挖之前的方塊。 */
	private final Map<BlockPos, Block> breaking = new HashMap<>();
	/** 伺服器確認放下的格子。 */
	private final Set<BlockPos> placed = new HashSet<>();
	/** 放下後到現在還是那種方塊的格子(依放下的先後)。 */
	private final Map<BlockPos, Block> standing = new LinkedHashMap<>();
	/** 伺服器確認挖掉、原本就在的方塊。同一格挖好幾次(落沙補上)算一格。 */
	private final Set<BlockPos> dug = new HashSet<>();

	/**
	 * @param events   任務的世界事件
	 * @param counting 現在的挖放算不算這個任務的(任務沒被反射暫停)
	 */
	public PathChanges(WorldEvents events, OwnershipTracker tracker, BooleanSupplier counting) {
		this(events, tracker, counting, false, _ -> false);
	}

	private PathChanges(WorldEvents events, OwnershipTracker tracker, BooleanSupplier counting, boolean everyPlacement,
		Predicate<BlockState> notCounted) {
		this.tracker = tracker;
		this.counting = counting;
		this.everyPlacement = everyPlacement;
		this.notCounted = notCounted;
		events.whenSelfPlaced(this::onSelfPlaced);
		events.whenSelfBroke(this::onSelfBroke);
		events.whenServerBlock((_, pos, state) -> onServerBlock(pos, state));
	}

	private void onSelfPlaced(BlockPos pos, BlockState state) {
		if (!counting.getAsBoolean() || notCounted.test(state)) return;
		if (everyPlacement || tracker.isPlacingPathScaffold()) placing.put(pos.immutable(), state.getBlock());
	}

	private void onSelfBroke(BlockPos pos, BlockState before) {
		// 打滅火(滅火反射順手打的，不中斷任務)不是挖掉方塊：地形沒變
		if (counting.getAsBoolean() && !(before.getBlock() instanceof BaseFireBlock)) breaking.put(pos.immutable(), before.getBlock());
	}

	private void onServerBlock(BlockPos pos, BlockState state) {
		Block put = placing.remove(pos);
		if (put != null && state.is(put)) {
			BlockPos cell = pos.immutable();
			placed.add(cell);
			standing.put(cell, put);
			return;
		}
		Block was = breaking.remove(pos);
		boolean ours = placed.contains(pos);
		if (was != null && !state.is(was) && !ours) dug.add(pos.immutable());
		Block still = standing.get(pos);
		if (still != null && !state.is(still)) standing.remove(pos);
	}

	/** 開路({@code make_path})用：放下的路面全部都記；{@code notCounted} 的方塊(沿路插的火把)不記。 */
	public static PathChanges road(WorldEvents events, OwnershipTracker tracker, BooleanSupplier counting, Predicate<BlockState> notCounted) {
		return new PathChanges(events, tracker, counting, true, notCounted);
	}

	/** 伺服器確認放下的格數。 */
	public int placed() {
		return placed.size();
	}

	/** 伺服器確認挖掉、原本就在的格數。 */
	public int dug() {
		return dug.size();
	}

	/** 回報欄位 {@code placed=N dug=N scaffold_left=…}，各自是 0 或沒有時不寫；沒改世界時回空字串。 */
	public String note() {
		return Kv.of().putIf(!placed.isEmpty(), "placed", placed.size()).putIf(!dug.isEmpty(), "dug", dug.size())
			.raw(RemoveScaffold.leftField(standing.keySet())).toString();
	}
}
