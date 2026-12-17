package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.PathRules;
import blockagent.game.act.Moves;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** 建置接上正式 {@link OwnNav}、{@link Walks}、{@link Moves} 與 {@link FakeClient} 的離線執行環境。 */
final class NavRig implements AutoCloseable {
	final TaskHarness h = new TaskHarness();
	final FakeClient fc = new FakeClient(h);
	final AtomicReference<PathPolicy> policyRef = new AtomicReference<>(
		new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
			List.of(), Map.of(), List.of(), false));
	boolean userLooking;
	final OwnNav nav;
	final Walks walks;
	int preemptions;

	NavRig() {
		this(new NavTrace(null));
	}

	NavRig(NavTrace trace) {
		this(trace, OwnNav.defaultDrivers());
	}

	NavRig(NavTrace trace, Map<MoveKind, StepDriver> drivers) {
		this.nav = new OwnNav(policyRef::get, () -> userLooking, () -> h.tick,
			h.kit.claims, h.kit.body, h.kit.hands, h.kit.guard, h.kit.tracker,
			h.kit.log, _ -> false, _ -> {}, trace, drivers);
		this.walks = new Walks(nav, () -> h.tick, h.kit.claims);
		Moves.beforeAim(() -> {
			h.kit.claims.need(Channel.LOOK);
			if (walks.any()) walks.release();
		});
		Moves.navAimValidator((holder, version) -> {
			h.kit.claims.need(Channel.LOOK);
			return walks.isCurrent(holder, version);
		});
	}

	void stepOneTick() {
		h.tick++;
		h.beforeTick.run();
		nav.sync();
		if (nav.tick(fc.mc)) {
			preemptions++;
		}
		h.kit.body.commit(fc.mc);
		h.kit.hands.commit(fc.mc);
	}

	int runUntilDone(int maxTicks) {
		for (int i = 0; i < maxTicks; i++) {
			stepOneTick();
			if (!nav.state().active()) return i + 1;
		}
		return maxTicks;
	}

	void startAsTask(Walk walk, Goal goal) {
		h.kit.claims.taskTurn(true);
		try {
			walk.to(goal);
		} finally {
			h.kit.claims.taskTurn(false);
		}
	}

	void startAsReflex(Walk walk, Goal goal) {
		h.kit.claims.taskTurn(false);
		walk.to(goal);
	}

	@Override
	public void close() {
		FakeClient.release();
	}

	static void placeDoor(FakeClient fc, int x, int y, int z, Direction facing, DoorHingeSide hinge, boolean open) {
		BlockState lower = Blocks.OAK_DOOR.defaultBlockState()
			.setValue(DoorBlock.FACING, facing)
			.setValue(DoorBlock.HINGE, hinge)
			.setValue(DoorBlock.OPEN, open)
			.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
		BlockState upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
		fc.block(new BlockPos(x, y, z), lower);
		fc.block(new BlockPos(x, y + 1, z), upper);
	}
}
