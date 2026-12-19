package blockagent.game.tasks.build;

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
 * 開路沿路在人站的那一格插火把：記插了幾支、插不了的位置，
 * 以及送出後還沒看到的那一支(被反射打斷後回來，那一格有火把就算插好了)。什麼時候該插由 {@link MakePathTask} 決定。
 */
final class Torches {
	/** 沿路插的火把；開路看身上還有沒有時讀同一個。 */
	static final Item TORCH = Items.TORCH;

	private final Kit kit;
	private int placed;
	/** 已經送出、還在等伺服器回報的火把位置。 */
	private BlockPos sentAt;
	private final Set<BlockPos> missed = new LinkedHashSet<>();

	Torches(Kit kit) {
		this.kit = kit;
	}

	int placed() {
		return placed;
	}

	/** 該插卻插不了的位置(格子不空、地板撐不住、規矩不准、伺服器沒收)。 */
	Set<BlockPos> missed() {
		return missed;
	}

	/** 送出、伺服器還沒回報的那一支(被反射打斷，{@link #place} 沒等到回報)；沒有是 null。 */
	BlockPos unconfirmed() {
		return sentAt;
	}

	/**
	 * 先結算上一次送出的：送出的就是 {@code at}，伺服器回報過了、那一格有火把，算插好了，回 true。
	 * 還在等回報時不結算、回 false(接著用 {@link #place} 接回去等)；其餘情形忘掉送出的那一支(它在別處，或沒插成)，回 false。
	 */
	boolean settle(Level level, BlockPos at) {
		boolean sentHere = at.equals(sentAt);
		if (sentHere && kit.tracker.pendingPlacement(at) != null) return false;
		sentAt = null;
		if (sentHere && confirmedTorchAt(level, at)) {
			placedOne();
			return true;
		}
		return false;
	}

	/** {@code at} 有火把，而且不是還在等伺服器回報(或等不到回報)的預測。 */
	boolean confirmedTorchAt(Level level, BlockPos at) {
		return torchAt(level, at) && kit.tracker.pendingPlacement(at) == null && !kit.tracker.placementUnanswered(at);
	}

	/** {@code at} 已經有火把(立著或貼牆的)。 */
	static boolean torchAt(Level level, BlockPos at) {
		return isTorch(read(level, at));
	}

	/** 火把(立著或貼牆的)。 */
	static boolean isTorch(BlockState s) {
		return s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH);
	}

	/**
	 * 在 {@code at}(人站的那一格)插一支。格子不是空的、地板頂面撐不住火把、規矩不准放，就記成插不了、回 null。
	 * 先前送出的那一支還在等伺服器回報時不再檢查(格子裡是它的預測)，{@link PlaceBlock} 接回去等那一下的回報。
	 * 送出後伺服器沒收也記成插不了；沒火把時的結果({@code MISSING_MATERIALS}，訊息 {@code outOfTorches})與其他失敗交給 {@code onFail} 改寫。
	 */
	Step place(Level level, BlockPos at, String outOfTorches, UnaryOperator<Outcome> onFail) {
		BlockState cur = read(level, at);
		BlockPos floor = at.below();
		boolean waitingHere = kit.tracker.pendingPlacement(at) != null;
		if (!waitingHere && (!cur.isAir() && !cur.canBeReplaced() || !read(level, floor).isFaceSturdy(level, floor, Direction.UP)
			|| !kit.guard.canPlaceInto(level, at).allowed())) {
			missed.add(at);
			return null;
		}
		PlaceBlock torch = new PlaceBlock(kit.guard, kit.tracker, kit.hands, at, s -> s.is(TORCH)).offhandToo().unlessAlready(Torches::isTorch)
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
	}
}
