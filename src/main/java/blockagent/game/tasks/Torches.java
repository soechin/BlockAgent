package blockagent.game.tasks;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.act.PlaceBlock;
import blockagent.game.step.Kit;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 沿路在人站的那一格插火把(挖隧道、開路共用)：記離上一支走了幾步、插了幾支、插不了的位置，
 * 以及送出後還沒看到的那一支(被反射打斷後回來，那一格有火把就算插好了)。什麼時候該插由呼叫的任務決定。
 */
public final class Torches {
	/** 沿路插的火把；工具回報帶了幾支時讀同一個。 */
	public static final Item TORCH = Items.TORCH;

	private final Kit kit;
	private int sinceLast;
	private int placed;
	/** 已經送出、還在等伺服器回報的火把位置。 */
	private BlockPos sentAt;
	private final Set<BlockPos> missed = new LinkedHashSet<>();

	public Torches(Kit kit) {
		this.kit = kit;
	}

	/** 往前走了一步(一欄)。 */
	public void stepped() {
		sinceLast++;
	}

	/** 離上一支火把走了幾步。 */
	public int sinceLast() {
		return sinceLast;
	}

	public int placed() {
		return placed;
	}

	/** 該插卻插不了的位置(格子不空、地板撐不住、規矩不准、伺服器沒收)。 */
	public Set<BlockPos> missed() {
		return missed;
	}

	/** 送出、還沒確認的那一支；沒有是 null。 */
	public BlockPos unconfirmed() {
		return sentAt;
	}

	/**
	 * 先結算上一次送出的：送出的就是 {@code at} 而那一格已經有火把，算插好了，回 true。
	 * 其餘情形忘掉送出的那一支(它在別處，或沒插成)，回 false。
	 */
	public boolean settle(Level level, BlockPos at) {
		boolean sentHere = at.equals(sentAt);
		sentAt = null;
		if (sentHere && torchAt(level, at)) {
			placedOne();
			return true;
		}
		return false;
	}

	/** {@code at} 已經有火把(立著或貼牆的)。 */
	public static boolean torchAt(Level level, BlockPos at) {
		return isTorch(read(level, at));
	}

	/** 火把(立著或貼牆的)。 */
	public static boolean isTorch(BlockState s) {
		return s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH);
	}

	/** 這裡已經亮了(已經有火把)：間距從這裡重算。 */
	public void resetSpacing() {
		sinceLast = 0;
	}

	/**
	 * 在 {@code at}(人站的那一格)插一支。格子不是空的、地板頂面撐不住火把、規矩不准放，就記成插不了、回 null。
	 * 送出後伺服器沒收也記成插不了；沒火把時的結果({@code MISSING_MATERIALS}，訊息 {@code outOfTorches})與其他失敗交給 {@code onFail} 改寫。
	 */
	public Step place(Level level, BlockPos at, String outOfTorches, UnaryOperator<Outcome> onFail) {
		BlockState cur = read(level, at);
		BlockPos floor = at.below();
		if (!cur.isAir() && !cur.canBeReplaced() || !read(level, floor).isFaceSturdy(level, floor, Direction.UP)
			|| !kit.guard.canPlaceInto(level, at).allowed()) {
			missed.add(at);
			return null;
		}
		PlaceBlock torch = new PlaceBlock(kit.guard, kit.tracker, kit.hands, at, s -> s.is(TORCH)).offhandToo()
			.failing(ErrorCode.MISSING_MATERIALS, outOfTorches, "could not place a torch at " + Fmt.pos(at));
		Step step = Steps.seq(Steps.run(_ -> sentAt = at), Steps.perform(torch), Steps.run(_ -> {
			sentAt = null;
			placedOne();
		}));
		return Steps.mapFailure(step, o -> {
			sentAt = null;
			missed.add(at);
			return onFail.apply(o);
		});
	}

	private static BlockState read(Level level, BlockPos pos) {
		return level.getBlockState(pos);
	}

	private void placedOne() {
		placed++;
		sinceLast = 0;
	}
}
