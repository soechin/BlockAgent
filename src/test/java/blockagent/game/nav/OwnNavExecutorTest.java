package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.StuckPolicy;
import blockagent.core.body.Channel;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.SearchDump;
import blockagent.core.nav.SearchResult;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.core.world.Hazards;
import blockagent.game.act.Moves;
import blockagent.game.step.StepHost;
import blockagent.game.step.WalkTo;
import blockagent.game.scan.DangerZones;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.tasks.move.GotoTask;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 離線執行器驗證(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：
 * 涵蓋基本移動、斜走牆角、上下台階、墜落、低天花板樓梯、偏離中線過門、木門/柵欄門/壓力板、
 * 邊吃邊走遇門搶佔、暫停中確認不重送、任務/反射身分、導航瞄準不取消自己的路、
 * 每兩 tick 亂轉視角、Walk 帶原因結果與 WalkTo 立即結案、實體阻擋短暫懲罰與 Task.start 守衛。
 */
class OwnNavExecutorTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	/** 建置接上正式 {@link OwnNav}、{@link Walks}、{@link Moves} 與 {@link FakeClient} 的離線執行環境。 */
	private static final class Rig implements AutoCloseable {
		final TaskHarness h = new TaskHarness();
		final FakeClient fc = new FakeClient(h);
		final AtomicReference<PathPolicy> policyRef = new AtomicReference<>(
			new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false));
		boolean userLooking;
		final OwnNav nav;
		final Walks walks;
		int preemptions;

		Rig() {
			this(new NavTrace(null));
		}

		Rig(NavTrace trace) {
			this(trace, OwnNav.defaultDrivers());
		}

		Rig(NavTrace trace, Map<MoveKind, StepDriver> drivers) {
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
	}

	/** 照原本的驅動執行，另外數 {@link #tick} 被呼叫了幾次。 */
	private static final class CountingDriver implements StepDriver {
		private final StepDriver delegate;
		int ticks;

		CountingDriver(StepDriver delegate) {
			this.delegate = delegate;
		}

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return delegate.requiredChannels(ctx, step);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return delegate.canReroute(ctx, step);
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			delegate.begin(ctx, step);
		}

		@Override
		public void reset(Minecraft mc) {
			delegate.reset(mc);
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			ticks++;
			return delegate.tick(ctx, step);
		}
	}

	private static PathPolicy walkOnlyPolicy(Map<BlockPos, Double> burnCosts, List<DragonPolicy.Cloud> clouds) {
		return new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
			List.of(), burnCosts, clouds, false);
	}

	private static void placeDoor(FakeClient fc, int x, int y, int z, Direction facing, DoorHingeSide hinge, boolean open) {
		BlockState lower = Blocks.OAK_DOOR.defaultBlockState()
			.setValue(DoorBlock.FACING, facing)
			.setValue(DoorBlock.HINGE, hinge)
			.setValue(DoorBlock.OPEN, open)
			.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
		BlockState upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
		fc.block(new BlockPos(x, y, z), lower);
		fc.block(new BlockPos(x, y + 1, z), upper);
	}

	// ---- 1. 基本移動、斜走、上下台階、墜落 ----

	@Test
	void basicWalkDiagonalStepUpStepDownAndFall() {
		try (Rig r = new Rig()) {
			// 平走 6 格 -> 上 1 格台階 -> 再走 3 格 -> 墜落 3 格落地 -> 斜走 3 格
			r.fc.floor(-2, -2, 16, 10, 63, Blocks.STONE);
			// x=7..10 高台 y=64 (從 x=6 上 1 格到 x=7)
			for (int x = 7; x <= 10; x++) {
				for (int z = -2; z <= 10; z++) r.fc.block(new BlockPos(x, 64, z), Blocks.STONE);
			}
			// x=11..15 降回 y=62 (從 x=10,y=65 墜落 2 格到 x=11,y=63；挖掉 y=63 讓落地在 y=62)
			for (int x = 11; x <= 16; x++) {
				for (int z = -2; z <= 10; z++) {
					r.fc.block(new BlockPos(x, 63, z), Blocks.AIR);
					r.fc.block(new BlockPos(x, 62, z), Blocks.STONE);
				}
			}
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(14, 63, 3));

			int ticks = r.runUntilDone(300);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-basic] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應順利完成平走+上台階+墜落+斜走：" + out);
			assertEquals(new BlockPos(14, 63, 3), r.nav.feet());
		}
	}

	// ---- 2. 低天花板樓梯(對照 FakeWalking，不撞頭不拆頂) ----

	@Test
	void lowCeilingStairsClimbsSmoothlyWithoutBreakingCeiling() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -1, 10, 2, 63, Blocks.STONE);
			// 3 格淨空標準地下室樓梯：x=2,3,4,5 上升，上方留 3 格空間
			for (int i = 0; i < 4; i++) {
				int sx = 2 + i;
				int sy = 64 + i;
				for (int y = 63; y < sy; y++) r.fc.block(new BlockPos(sx, y, 0), Blocks.STONE);
				r.fc.block(new BlockPos(sx, sy, 0), Blocks.OAK_STAIRS.defaultBlockState()
					.setValue(StairBlock.FACING, Direction.EAST)
					.setValue(StairBlock.HALF, Half.BOTTOM));
				// 樓梯格在 sy，玩家站上後腳在 sy+1；標準 3 格淨空(sy+1, sy+2, sy+3 空)天花板落在 sy+4
				r.fc.block(new BlockPos(sx, sy + 4, 0), Blocks.STONE);
			}
			// 頂部平台 x=6..8, y=67 地板
			for (int x = 6; x <= 8; x++) {
				for (int y = 63; y <= 67; y++) r.fc.block(new BlockPos(x, y, 0), Blocks.STONE);
			}
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(7, 68, 0));

			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-stairs] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "低天花板樓梯應不拆頂順利走上：" + out);
			assertEquals(new BlockPos(7, 68, 0), r.nav.feet());
		}
	}

	// ---- 3. 偏離中線過門(開門狀態 0.0125 格餘裕 + 關門狀態木門 + 柵欄門) ----

	@Test
	void offCenterDoorwayEntryClearsOpenLeafAndClosedDoorAndFenceGate() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 10, 2, 63, Blocks.STONE);
			// x=3 一道完整牆，只在 z=0 留開著的木門(向右開，門板貼在北側或南側，旁僅剩 0.0125 格餘裕)
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(3, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 3, 64, 0, Direction.EAST, DoorHingeSide.LEFT, true);

			// x=6 另一道牆，z=0 留關著的木門
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(6, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 6, 64, 0, Direction.EAST, DoorHingeSide.RIGHT, false);

			// x=8 另一道牆，z=0 留關著的柵欄門
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(8, y, z), Blocks.OAK_FENCE);
			}
			r.fc.block(new BlockPos(8, 64, 0), Blocks.OAK_FENCE_GATE.defaultBlockState()
				.setValue(FenceGateBlock.FACING, Direction.EAST)
				.setValue(FenceGateBlock.OPEN, false));

			// 故意偏離中線起步(z=0.92，偏向門板那一側)
			r.fc.standAt(2.3, 64.0, 0.92);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(9, 64, 0));

			int ticks = r.runUntilDone(260);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-doors] ticks=%d pos=(%.2f,%.2f,%.2f) sent=%s out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), r.fc.sent, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應偏離中線仍穿過開著的門、開關著的木門與柵欄門：" + out);
			assertEquals(new BlockPos(9, 64, 0), r.nav.feet());
			// 自己點開的木門與柵欄門穿過後關回去(各點兩下：開、關)，本來就開著的門不動
			assertTrue(r.fc.level.getBlockState(new BlockPos(3, 64, 0)).getValue(DoorBlock.OPEN), "本來就開著的門應維持開著");
			assertEquals(0, clicksOn(r, new BlockPos(3, 64, 0)), "本來就開著的門不該點：" + r.fc.sent);
			assertFalse(r.fc.level.getBlockState(new BlockPos(6, 64, 0)).getValue(DoorBlock.OPEN), "自己開的木門穿過後應關上");
			assertEquals(2, clicksOn(r, new BlockPos(6, 64, 0)), "木門應開一次、關一次：" + r.fc.sent);
			assertFalse(gateOpen(r, new BlockPos(8, 64, 0)), "自己開的柵欄門穿過後應關上");
			assertEquals(2, clicksOn(r, new BlockPos(8, 64, 0)), "柵欄門應開一次、關一次：" + r.fc.sent);
		}
	}

	// ---- 3b. 穿過自己點開的門後回頭關上(DoorClosing 的各條件) ----

	/** 南北向一道柵欄(x = {@code gx}、y = 64)，z = 0 是朝東的柵欄門；地板只鋪到柵欄兩端，繞不過去。 */
	private static BlockPos fenceWithGate(Rig r, int gx, boolean open) {
		r.fc.floor(-1, -2, 12, 2, 63, Blocks.STONE);
		for (int z = -2; z <= 2; z++) {
			if (z != 0) r.fc.block(new BlockPos(gx, 64, z), Blocks.OAK_FENCE);
		}
		BlockPos g = new BlockPos(gx, 64, 0);
		r.fc.block(g, Blocks.OAK_FENCE_GATE.defaultBlockState()
			.setValue(FenceGateBlock.FACING, Direction.EAST)
			.setValue(FenceGateBlock.OPEN, open));
		return g;
	}

	private static boolean gateOpen(Rig r, BlockPos g) {
		return r.fc.level.getBlockState(g).getValue(FenceGateBlock.OPEN);
	}

	/** 送出過幾次對這一格按右鍵。 */
	private static long clicksOn(Rig r, BlockPos pos) {
		String at = " on " + pos.toShortString() + " ";
		return r.fc.sent.stream().filter(s -> s.contains(" use ") && s.contains(at)).count();
	}

	/** 從柵欄門西邊走到東邊 x = 9；{@code everyTick} 在每個 tick 之前跑。 */
	private static NavOutcome walkThroughGate(Rig r, boolean asTask, Runnable everyTick) {
		r.fc.standAt(0.5, 64.0, 0.5);
		Walk walk = r.walks.open();
		if (asTask) {
			r.startAsTask(walk, new Goal.Block(9, 64, 0));
		} else {
			r.startAsReflex(walk, new Goal.Block(9, 64, 0));
		}
		for (int i = 0; i < 300 && r.nav.state().active(); i++) {
			everyTick.run();
			r.stepOneTick();
		}
		return walk.outcome();
	}

	@Test
	void gateOpenedOnTheWayIsClosedBehindWithoutWalkingBack() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			double[] farthest = {0};
			boolean[] steppedBack = {false};
			NavOutcome out = walkThroughGate(r, true, () -> {
				double x = r.fc.player.getX();
				if (x < farthest[0] - 0.05 && farthest[0] > 4.5) steppedBack[0] = true;
				farthest[0] = Math.max(farthest[0], x);
			});
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "關門不影響抵達：" + out);
			assertFalse(gateOpen(r, g), "穿過自己開的柵欄門後應回頭關上");
			assertEquals(2, clicksOn(r, g), "開一次、關一次：" + r.fc.sent);
			assertFalse(steppedBack[0], "不為了關門走回頭路");
		}
	}

	@Test
	void gateThatWasAlreadyOpenIsLeftOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, true);
			NavOutcome out = walkThroughGate(r, true, () -> {
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(gateOpen(r, g), "本來就開著的門不關");
			assertEquals(0, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void taskThatKeepsDoorsLeavesTheGateOpen() {
		try (Rig r = new Rig()) {
			r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly().closesDoors(false), (_, _, _) -> false,
				(_, _, _, _) -> false, List.of(), Map.of(), List.of(), false));
			BlockPos g = fenceWithGate(r, 3, false);
			NavOutcome out = walkThroughGate(r, true, () -> {
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(gateOpen(r, g), "自己管門的任務宣告不關門時，導航不關");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void reflexWalkLeavesTheGateOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			NavOutcome out = walkThroughGate(r, false, () -> {
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(gateOpen(r, g), "反射走的路不停下來關門");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void leadingAnimalLeavesTheGateOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			net.minecraft.world.entity.animal.cow.Cow cow = r.fc.spawn(EntityTypes.COW, -0.5, 64.0, -1.5);
			cow.setLeashedTo(r.fc.player, false);
			NavOutcome out = walkThroughGate(r, true, () -> {
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(gateOpen(r, g), "牽著動物時不關門，免得把牠關在另一邊");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void handsBusyAfterPassingClosesOnceFreeWhileStillInReach() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			boolean[] taken = {false};
			NavOutcome out = walkThroughGate(r, true, () -> {
				double x = r.fc.player.getX();
				// 門開了以後手被進食反射拿走，走到 x = 5.5(離門約兩格)才放開
				if (!taken[0] && gateOpen(r, g) && x < 5.5) {
					r.h.kit.claims.take(Set.of(Channel.HANDS));
					taken[0] = true;
				}
				if (taken[0] && x >= 5.5 && !r.h.kit.claims.taken().isEmpty()) r.h.kit.claims.giveBack();
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertFalse(gateOpen(r, g), "手空出來時還搆得到門就關");
			assertEquals(2, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void gateOutOfReachByTheTimeHandsAreFreeIsLeftOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			boolean[] taken = {false};
			NavOutcome out = walkThroughGate(r, true, () -> {
				if (!taken[0] && gateOpen(r, g)) {
					r.h.kit.claims.take(Set.of(Channel.HANDS));
					taken[0] = true;
				}
			});
			r.h.kit.claims.giveBack();
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(gateOpen(r, g), "走遠了(到了 x = 9，搆不到門)就不關，不走回頭路");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void gateClosedBySomeoneElseIsNotClickedAgain() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			boolean[] taken = {false};
			boolean[] closedByOther = {false};
			BlockState shut = r.fc.level.getBlockState(g).setValue(FenceGateBlock.OPEN, false);
			NavOutcome out = walkThroughGate(r, true, () -> {
				double x = r.fc.player.getX();
				if (!taken[0] && gateOpen(r, g)) {
					r.h.kit.claims.take(Set.of(Channel.HANDS));
					taken[0] = true;
				}
				// 走過門以後別人把門關上，接著手才空出來
				if (taken[0] && !closedByOther[0] && x >= 5.0) {
					r.fc.serverSets(g, shut);
					closedByOther[0] = true;
				} else if (closedByOther[0] && !r.h.kit.claims.taken().isEmpty()) {
					r.h.kit.claims.giveBack();
				}
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertTrue(closedByOther[0]);
			assertFalse(gateOpen(r, g));
			assertEquals(1, clicksOn(r, g), "門已經被別人關了就不再點(點下去會把它打開)：" + r.fc.sent);
		}
	}

	@Test
	void mobInTheGatewayKeepsTheGateOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			net.minecraft.world.entity.animal.cow.Cow[] cow = {null};
			NavOutcome out = walkThroughGate(r, true, () -> {
				// 人一離開門格，就有一頭牛站進門格裡
				if (cow[0] == null && r.fc.player.getX() - 0.3 > g.getX() + 1) {
					cow[0] = r.fc.spawn(EntityTypes.COW, g.getX() + 0.5, 64.0, g.getZ() + 0.5);
				}
				if (cow[0] != null) r.fc.move(cow[0], g.getX() + 0.5, 64.0, g.getZ() + 0.5);
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason());
			assertNotNull(cow[0]);
			assertTrue(gateOpen(r, g), "門口有生物時不關");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void serverIgnoringTheCloseGivesUpWithoutRetryingOrFailing() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			boolean[] ignoring = {false};
			NavOutcome out = walkThroughGate(r, true, () -> {
				// 人踏進門格時開門已經確認(導航等伺服器回報才往前走)；之後伺服器不再理會點這扇門
				if (!ignoring[0] && r.fc.player.getX() > g.getX() + 0.5) {
					r.fc.ignore(g);
					ignoring[0] = true;
				}
			});
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "關門沒確認不讓這一趟失敗：" + out);
			assertEquals(2, clicksOn(r, g), "等不到確認就放棄，不重試：" + r.fc.sent);
		}
	}

	@Test
	void replanAfterPassingStillClosesTheGate() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			boolean[] taken = {false};
			boolean[] blocked = {false};
			NavOutcome out = walkThroughGate(r, true, () -> {
				double x = r.fc.player.getX();
				if (!taken[0] && gateOpen(r, g)) {
					r.h.kit.claims.take(Set.of(Channel.HANDS));
					taken[0] = true;
				}
				// 穿過門、還沒關的時候前方被堵住，導航重算繞過去；重算之後手才空出來
				if (taken[0] && !blocked[0] && x >= 4.6) {
					r.fc.serverSets(new BlockPos(7, 64, 0), Blocks.STONE.defaultBlockState());
					r.fc.serverSets(new BlockPos(7, 65, 0), Blocks.STONE.defaultBlockState());
					blocked[0] = true;
				} else if (blocked[0] && x >= 5.5 && !r.h.kit.claims.taken().isEmpty()) {
					r.h.kit.claims.giveBack();
				}
			});
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "繞過堵住的地方抵達：" + out);
			assertTrue(r.nav.routesAdopted() >= 2, "應該重算過路線");
			assertFalse(gateOpen(r, g), "重算不會忘了要關的門");
			assertEquals(2, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void doubleDoorClosesOnlyTheLeafItOpened() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 10, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0 || z == 1) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(3, y, z), Blocks.STONE);
			}
			r.fc.block(new BlockPos(3, 66, 0), Blocks.STONE);
			r.fc.block(new BlockPos(3, 66, 1), Blocks.STONE);
			// 一對朝東的雙門：z = 0 鉸鏈在左、z = 1 鉸鏈在右
			placeDoor(r.fc, 3, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			placeDoor(r.fc, 3, 64, 1, Direction.EAST, DoorHingeSide.RIGHT, false);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(7, 64, 0));
			r.runUntilDone(240);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應穿過雙門抵達：" + out);
			BlockPos used = new BlockPos(3, 64, 0);
			BlockPos other = new BlockPos(3, 64, 1);
			assertEquals(2, clicksOn(r, used), "點開的那一扇開一次、關一次：" + r.fc.sent);
			assertEquals(0, clicksOn(r, other), "另一扇不動：" + r.fc.sent);
			assertFalse(r.fc.level.getBlockState(used).getValue(DoorBlock.OPEN));
			assertFalse(r.fc.level.getBlockState(other).getValue(DoorBlock.OPEN));
		}
	}

	@Test
	void holderArrivingRightPastTheGateLetsTheNavCloseItFirst() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			Goal past = new Goal.Block(g.getX() + 1, g.getY(), g.getZ());
			r.startAsTask(walk, past);
			boolean winding = false;
			// 任務比導航先 tick、用同一份到達判斷：一到就交給導航收尾
			for (int i = 0; i < 300 && r.nav.state().active(); i++) {
				if (!winding && r.nav.reached(past)) {
					winding = walk.arrive();
					assertTrue(winding, "還記著剛點開的門，導航要收尾");
				}
				r.stepOneTick();
			}
			assertTrue(winding);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertFalse(gateOpen(r, g), "目的地就在門後第一格也要關門");
			assertEquals(2, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	@Test
	void arrivingInsideTheGatewayLeavesTheGateOpen() {
		try (Rig r = new Rig()) {
			BlockPos g = fenceWithGate(r, 3, false);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(g.getX(), g.getY(), g.getZ()));
			r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "到了門格照常結案，不等關門：" + out);
			assertTrue(gateOpen(r, g), "人站在門格裡不關門(會把自己卡在門板裡)");
			assertEquals(1, clicksOn(r, g), r.fc.sent.toString());
		}
	}

	// ---- 4. 斜走牆角：寬敞時斜走，窄縫時繞過不撞角 ----

	@Test
	void diagonalCornerWideVsNarrowClearsWithoutSnagging() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -1, 8, 8, 63, Blocks.STONE);
			// 在 (2,64,1) 與 (1,64,2) 設兩根柱子構成窄斜縫，只能從 z=0..3 外側繞行
			for (int y = 64; y <= 65; y++) {
				r.fc.block(new BlockPos(2, y, 1), Blocks.STONE);
				r.fc.block(new BlockPos(1, y, 2), Blocks.STONE);
			}
			r.fc.standAt(1.5, 64.0, 1.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 4));

			r.runUntilDone(180);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "窄斜縫應自動繞過不卡角：" + out);
			assertEquals(new BlockPos(4, 64, 4), r.nav.feet());
		}
	}

	// ---- 5. 壓力板木門：等紅石開門不搶點右鍵 ----

	@Test
	void pressurePlateDoorWaitsForRedstoneWithoutClicking() {
		try (Rig r = new Rig()) {
			r.fc.floor(-4, -2, 7, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(2, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 2, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.block(new BlockPos(3, 64, 0), Blocks.OAK_PRESSURE_PLATE);
			r.fc.standAt(5.5, 64.0, 0.5);

			// 模擬原版木壓力板：第一次踩上時開啟並排程 20 tick 後檢查(若已離開就關門)
			int openAt = -1;
			int plateScheduledCheck = -1;
			int openChanges = 0;
			boolean lastOpen = false;
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(-2, 64, 0));

			for (int i = 0; i < 160 && r.nav.state().active(); i++) {
				r.stepOneTick();
				double px = r.fc.player.getX();
				boolean touchingPlate = px + 0.3 > 3.0625 && px - 0.3 < 3.9375;
				if (touchingPlate && openAt < 0) {
					openAt = i + 2;
					plateScheduledCheck = i + 20;
				}
				if (openAt == i) {
					BlockState openLower = Blocks.OAK_DOOR.defaultBlockState()
						.setValue(DoorBlock.FACING, Direction.EAST)
						.setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
						.setValue(DoorBlock.OPEN, true)
						.setValue(DoorBlock.POWERED, true)
						.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
					r.fc.serverSets(new BlockPos(2, 64, 0), openLower);
					r.fc.serverSets(new BlockPos(2, 65, 0), openLower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
				}
				if (plateScheduledCheck == i && !touchingPlate) {
					BlockState closedLower = Blocks.OAK_DOOR.defaultBlockState()
						.setValue(DoorBlock.FACING, Direction.EAST)
						.setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
						.setValue(DoorBlock.OPEN, false)
						.setValue(DoorBlock.POWERED, false)
						.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
					r.fc.serverSets(new BlockPos(2, 64, 0), closedLower);
					r.fc.serverSets(new BlockPos(2, 65, 0), closedLower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
				}
				boolean nowOpen = r.fc.level.getBlockState(new BlockPos(2, 64, 0)).getValue(DoorBlock.OPEN);
				if (nowOpen != lastOpen) openChanges++;
				lastOpen = nowOpen;
			}

			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應由壓力板開門通過：" + out);
			assertTrue(r.fc.sent.isEmpty(), "壓力板開門期間不應搶先送右鍵：" + r.fc.sent);
			assertTrue(openChanges >= 1 && openChanges <= 2,
				"壓力板只應開門一次(離開滿 20 tick 後最多再關一次)，實際 openChanges=" + openChanges);
		}
	}

	// ---- 6. 進食與純走路並行，遇關門立刻讓出不轉頭不點擊不失敗，交還後重算抵達 ----

	@Test
	void eatWhileWalkingYieldsAtClosedDoorWithoutClickingOrFailingThenResumes() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(4, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 4, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.standAt(0.5, 64.0, 0.5);

			// 進食反射拿著 HANDS，MOVE 與 LOOK 自由
			r.h.kit.claims.take(Set.of(Channel.HANDS));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));

			int flatWalkTicks = 0;
			boolean preemptedAtDoor = false;
			float yawBeforePreempt = r.fc.player.getYRot();
			for (int i = 0; i < 120; i++) {
				yawBeforePreempt = r.fc.player.getYRot();
				r.stepOneTick();
				if (r.preemptions > 0) {
					preemptedAtDoor = true;
					break;
				}
				flatWalkTicks++;
			}

			assertTrue(flatWalkTicks >= 4, "純走路段應與進食並行推進，flatWalkTicks=" + flatWalkTicks);
			assertTrue(preemptedAtDoor, "走到關著的門需要 HANDS 時，應回報遭搶佔而非硬點門");
			assertTrue(r.fc.sent.isEmpty(), "被進食搶佔時不可先點門：" + r.fc.sent);
			assertEquals(yawBeforePreempt, r.fc.player.getYRot(), 1e-4f, "被搶佔的當 tick 不可先轉頭");
			assertNull(walk.outcome(), "遭搶佔時不應結案為受阻");

			// 模擬 Agent 呼叫 reflexes.pauseTask() 暫停任務、進食結束交還 HANDS 後任務恢復並重算
			r.walks.release();
			r.h.kit.claims.giveBack();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));
			r.runUntilDone(160);

			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "交還 HANDS 後應順利開門抵達：" + out);
			assertEquals(new BlockPos(6, 64, 0), r.nav.feet());
		}
	}

	// ---- 7. 暫停期間收到的伺服器確認，恢復後不重送 ----

	@Test
	void confirmationArrivingDuringPauseDoesNotResendClickOnResume() {
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 4;
			r.fc.floor(-1, -2, 6, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(2, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 2, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.standAt(1.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 0));

			// 跑到送出第一次開門點擊
			for (int i = 0; i < 30 && r.fc.sent.isEmpty(); i++) r.stepOneTick();
			assertEquals(1, r.fc.sent.size(), "應已送出一次開門點擊：" + r.fc.sent);

			// 立刻暫停導航，讓伺服器確認在暫停期間送達客戶端
			r.walks.release();
			for (int i = 0; i < 6; i++) {
				r.h.tick++;
				r.h.beforeTick.run();
			}
			assertTrue(r.fc.level.getBlockState(new BlockPos(2, 64, 0)).getValue(DoorBlock.OPEN),
				"暫停期間伺服器應已確認開門");

			// 恢復後繼續走到終點：不可再送第二次點擊
			r.startAsTask(walk, new Goal.Block(4, 64, 0));
			r.runUntilDone(120);

			assertEquals(1, r.fc.sent.size(), "暫停期間已確認開門，恢復後絕不可重送點擊：" + r.fc.sent);
			assertNotNull(walk.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason());
		}
	}

	// ---- 8. 狩獵任務 vs 自衛反射身分 ----

	@Test
	void taskIdentityPreemptedWhileReflexIdentityProceeds() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 6, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(2, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 2, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.standAt(1.5, 64.0, 0.5);

			// 通道被反射拿走 HANDS
			r.h.kit.claims.take(Set.of(Channel.HANDS));

			// (a) 任務身分(例如狩獵任務)在門口應遭搶佔
			Walk taskWalk = r.walks.open();
			r.startAsTask(taskWalk, new Goal.Block(4, 64, 0));
			for (int i = 0; i < 10 && r.preemptions == 0; i++) r.stepOneTick();
			assertTrue(r.preemptions > 0, "任務身分的走路在反射拿著 HANDS 時應遭搶佔");
			assertTrue(r.fc.sent.isEmpty());
			r.walks.release();

			// (b) 反射身分(例如自衛反射)自己走路不應被自己的 claims.taken() 擋下
			r.preemptions = 0;
			Walk reflexWalk = r.walks.open();
			r.startAsReflex(reflexWalk, new Goal.Block(4, 64, 0));
			r.runUntilDone(120);
			assertEquals(0, r.preemptions, "反射身分的走路不應被搶佔");
			assertNotNull(reflexWalk.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, reflexWalk.outcome().reason());
		}
	}

	// ---- 9. 導航瞄準不取消自己的路 vs 外部 Moves.lookAt 停走 vs 舊版本不得再出手 ----

	@Test
	void navAimPreservesOwnRouteExternalAimStopsRouteAndStaleVersionRefused() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -1, 12, 2, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(10, 64, 0));

			// 跑 2 tick 讓導航開始走並自己瞄準方向
			r.stepOneTick();
			r.stepOneTick();
			assertTrue(walk.active(), "導航自己瞄準時應保留路徑");

			// 記下目前版本後，外部任務呼叫 Moves.lookAt 應觸發 beforeAim 停走
			long staleVersion = 1L;
			Moves.lookAt(r.fc.player, new Vec3(0.5, 65.0, 5.5));
			assertFalse(walk.active(), "任務外部呼叫 Moves.lookAt 仍應停走");

			// 取消後舊持有者與舊版本呼叫 Moves.navLookAngles 必須被拒絕且不轉頭
			float yawAfterStop = r.fc.player.getYRot();
			boolean allowed = Moves.navLookAngles(r.fc.player, yawAfterStop + 90f, 10f, walk, staleVersion);
			assertFalse(allowed, "取消後的舊版本不得再瞄準");
			assertEquals(yawAfterStop, r.fc.player.getYRot(), 1e-4f);
		}
	}

	// ---- 10. 每兩個 tick 之間亂轉視角，開木門與柵欄門仍點準預期格子 ----

	@Test
	void randomCameraRotationEveryTwoTicksStillClicksExactDoorAndGate() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(3, y, z), Blocks.STONE);
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(6, y, z), Blocks.OAK_FENCE);
			}
			placeDoor(r.fc, 3, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.block(new BlockPos(6, 64, 0), Blocks.OAK_FENCE_GATE.defaultBlockState()
				.setValue(FenceGateBlock.FACING, Direction.EAST)
				.setValue(FenceGateBlock.OPEN, false));
			r.fc.standAt(0.5, 64.0, 0.5);
			// 即使使用者正在轉視角也不等待、不點錯格
			r.userLooking = true;

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(7, 64, 0));

			Random rng = new Random(42);
			for (int i = 0; i < 240 && r.nav.state().active(); i++) {
				if (i % 2 == 0) {
					r.fc.player.setYRot(rng.nextFloat() * 360f - 180f);
					r.fc.player.setXRot(rng.nextFloat() * 140f - 70f);
				}
				r.stepOneTick();
			}

			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "每兩 tick 亂轉視角仍應開門並抵達：" + out);
			assertEquals(new BlockPos(7, 64, 0), r.nav.feet());
			assertTrue(r.fc.sent.stream().allMatch(s -> s.contains("3, 64, 0") || s.contains("6, 64, 0")),
				"所有右鍵點擊必須落在目標門或柵欄門，不得點錯格：" + r.fc.sent);
		}
	}

	// ---- 11. Walk 帶原因結果、WalkTo 立即結案(不等 40 tick)、換目標不收到舊失敗 ----

	@Test
	void walkOutcomeDeliversReasonImmediatelyToWalkToAndClearsOnNewGoal() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -1, 10, 4, 63, Blocks.STONE);
			// 封閉基岩牆隔開目標
			for (int z = -1; z <= 4; z++) {
				for (int y = 64; y <= 67; y++) r.fc.block(new BlockPos(4, y, z), Blocks.BEDROCK);
			}
			for (int x = -1; x <= 4; x++) {
				for (int y = 64; y <= 67; y++) {
					r.fc.block(new BlockPos(x, y, -1), Blocks.BEDROCK);
					r.fc.block(new BlockPos(x, y, 4), Blocks.BEDROCK);
				}
			}
			for (int z = -1; z <= 4; z++) {
				for (int y = 64; y <= 67; y++) r.fc.block(new BlockPos(-1, y, z), Blocks.BEDROCK);
			}
			r.fc.standAt(1.5, 64.0, 1.5);

			Walk walk = r.walks.open();
			StepHost host = new StepHost() {
				@Override
				public Walk walk() {
					return walk;
				}

				@Override
				public void resetApproach() {
				}

				@Override
				public void trackApproach(Minecraft mc, BlockPos target) {
				}

				@Override
				public void markOpenedContainer(boolean opened) {
				}
			};
			WalkTo step = WalkTo.onto(host, new BlockPos(8, 64, 1),
				m -> m.player.blockPosition().equals(new BlockPos(8, 64, 1)),
				_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "blocked"));

			Outcome result = Outcome.PENDING;
			int elapsed = 0;
			for (int i = 0; i < 30; i++) {
				r.h.tick++;
				r.h.beforeTick.run();
				r.h.kit.claims.taskTurn(true);
				try {
					result = step.tick(r.fc.mc);
				} finally {
					r.h.kit.claims.taskTurn(false);
				}
				r.nav.sync();
				r.nav.tick(r.fc.mc);
				r.h.kit.body.commit(r.fc.mc);
				elapsed++;
				if (!result.pending()) break;
			}

			assertFalse(result.pending(), "OwnNav 明確回報 NO_PATH 時，WalkTo 應立即結案不必等 40 tick");
			assertEquals(Outcome.Kind.UNMET, result.kind());
			assertTrue(elapsed < 10, "應立即結案，實際 elapsed=" + elapsed);

			// 驗證換新目標後不會收到上一趟的失敗
			r.startAsTask(walk, new Goal.Block(2, 64, 1));
			assertNull(walk.outcome(), "換新目標後應清掉上一趟的失敗結果");
			r.runUntilDone(60);
			assertNotNull(walk.outcome());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason());
		}
	}

	// ---- 12. 連續換上等效 PathPolicy 不會中斷進行中的搜尋 ----

	@Test
	void equivalentPolicyRefreshDoesNotRestartActiveSearch() {
		try (Rig r = new Rig()) {
			r.fc.floor(0, 0, 50, 50, 63, Blocks.STONE);
			for (int i = 0; i <= 50; i++) {
				for (int y = 64; y <= 66; y++) {
					r.fc.block(new BlockPos(i, y, 0), Blocks.BEDROCK);
					r.fc.block(new BlockPos(i, y, 50), Blocks.BEDROCK);
					r.fc.block(new BlockPos(0, y, i), Blocks.BEDROCK);
					r.fc.block(new BlockPos(50, y, i), Blocks.BEDROCK);
				}
			}
			r.fc.floor(60, 23, 64, 27, 63, Blocks.STONE);
			r.fc.standAt(25.5, 64.0, 25.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(62, 64, 25));

			int ticks = 0;
			while (r.nav.state().active() && ticks < 40) {
				// 模擬 Agent.pathPolicy 每 tick 建立新的等效 PathPolicy 物件
				r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false,
					(_, _, _, _) -> false, List.of(), Map.of(), List.of(), false));
				r.stepOneTick();
				ticks++;
			}

			assertFalse(r.nav.state().active(), "連續換上等效 PathPolicy 搜尋仍應在有限 tick 內完成");
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.NO_PATH, out.reason());
			assertEquals("pathfinder", out.decidedBy());
		}
	}

	// ---- 13. 實體阻擋門口時施加短暫懲罰重算改走替代通道 ----

	@Test
	void entityBlockingNarrowGapAddsTransientPenaltyAndReroutes() {
		try (Rig r = new Rig()) {
			r.fc.floor(0, -1, 8, 5, 63, Blocks.STONE);
			// x=3 一道牆，留 z=1(近)與 z=4(繞遠一點)兩個 1 格通道
			for (int z = -1; z <= 5; z++) {
				if (z == 1 || z == 4) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(3, y, z), Blocks.STONE);
			}
			// 在較近的 z=1 通道塞一頭不會讓開的牛(每 tick 固定在 (3.5, 64, 1.5))
			var cow = r.fc.spawn(EntityTypes.COW, 3.5, 64.0, 1.5);
			r.fc.eachTick(() -> cow.setPos(3.5, 64.0, 1.5));
			r.fc.standAt(1.5, 64.0, 1.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 1));
			int ticks = r.runUntilDone(260);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-entity] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "實體堵死近門後應以短暫懲罰重算繞走另一通道：" + out);
			assertEquals(new BlockPos(5, 64, 1), r.nav.feet());
		}
	}

	// ---- 14. 守衛測試：Task.start 不啟動導航 ----

	@Test
	void taskStartDoesNotInvokeNavigationBeforeFirstTick() {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			fc.floor(0, 0, 10, 10, 63, Blocks.STONE);
			fc.standAt(0.5, 64.0, 0.5);
			GotoTask task = new GotoTask(h.kit, "goto", new Goal.Block(8, 64, 0), "8,64,0", new BlockPos(8, 64, 0));
			assertTrue(h.start(task).isOk());
			assertEquals(0, h.nav.started, "Task.start 內不得啟動導航(須在 taskTurn 的 tick 內啟動)");
		} finally {
			FakeClient.release();
		}
	}

	// ---- 游泳、上岸、梯子與藤蔓 ----

	@Test
	void swimAcrossDeepPoolAndExitOntoHigherBank() {
		try (Rig r = new Rig()) {
			// y=60 池底，x=1..6, z=-1..1 灌 3 格深水(y=61..63)，x=7..10 為 y=63 實心高岸(腳在 y=64)
			r.fc.floor(-1, -2, 11, 2, 60, Blocks.STONE);
			for (int x = -1; x <= 11; x++) {
				for (int z = -2; z <= 2; z++) {
					boolean inPool = x >= 1 && x <= 6 && z >= -1 && z <= 1;
					for (int y = 61; y <= 63; y++) {
						r.fc.block(new BlockPos(x, y, z), inPool ? Blocks.WATER : Blocks.STONE);
					}
				}
			}
			// 玩家在水面下(y=62)起步，游過深水池再跳上高一格的 y=64 岸邊
			r.fc.standAt(2.5, 62.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(9, 64, 0));

			int ticks = r.runUntilDone(300);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-swim-bank] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應游過深水池並跳上高一格岸邊：" + out);
			assertEquals(new BlockPos(9, 64, 0), r.nav.feet());
		}
	}

	@Test
	void shallowWaterExitOntoFlatDryGround() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 9, 2, 63, Blocks.STONE);
			for (int x = 0; x <= 4; x++) {
				for (int z = -1; z <= 1; z++) {
					r.fc.block(new BlockPos(x, 64, z), Blocks.WATER);
				}
			}
			r.fc.standAt(1.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(7, 64, 0));

			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-shallow] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應從淺水直接走上同高度乾地：" + out);
			assertEquals(new BlockPos(7, 64, 0), r.nav.feet());
		}
	}

	@Test
	void trappedInBedrockWaterPitReportsNoPathImmediately() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -1, 5, 5, 60, Blocks.BEDROCK);
			for (int x = 0; x <= 4; x++) {
				for (int z = 0; z <= 4; z++) {
					boolean wall = x == 0 || x == 4 || z == 0 || z == 4;
					for (int y = 61; y <= 65; y++) {
						if (wall) r.fc.block(new BlockPos(x, y, z), Blocks.BEDROCK);
						else if (y <= 62) r.fc.block(new BlockPos(x, y, z), Blocks.WATER);
					}
				}
			}
			r.fc.floor(7, 0, 10, 4, 65, Blocks.STONE);
			r.fc.standAt(2.5, 62.0, 2.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(8, 66, 2));

			int ticks = r.runUntilDone(60);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.NO_PATH, out.reason(), "被高牆水井困住應由尋路器回報無路：" + out);
			assertEquals("pathfinder", out.decidedBy());
			assertTrue(ticks < 20, "應快速收斂為 NO_PATH，ticks=" + ticks);
		}
	}

	@Test
	void climbUpLadderAndStepOntoTopPlatform() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			// x=4 建高 5 格的塔牆(y=64..68)，x=4..7 頂部為平台(腳在 y=69)
			for (int x = 4; x <= 7; x++) {
				for (int y = 64; y <= 68; y++) {
					for (int z = -1; z <= 1; z++) {
						r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
					}
				}
			}
			// 在 x=3, z=0 貼滿朝西的梯子(y=64..68)
			BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
			for (int y = 64; y <= 68; y++) {
				r.fc.block(new BlockPos(3, y, 0), ladder);
			}

			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 69, 0));

			int ticks = r.runUntilDone(260);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-ladder-up] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應爬上 5 格梯子並踏上頂部平台：" + out);
			assertEquals(new BlockPos(6, 69, 0), r.nav.feet());
		}
	}

	@Test
	void climbDownLadderFromTopPlatformWithoutFallDamage() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			for (int x = 4; x <= 7; x++) {
				for (int y = 64; y <= 68; y++) {
					for (int z = -1; z <= 1; z++) {
						r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
					}
				}
			}
			BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
			for (int y = 64; y <= 68; y++) {
				r.fc.block(new BlockPos(3, y, 0), ladder);
			}

			r.fc.standAt(6.5, 69.0, 0.5);
			float hpBefore = r.fc.player.getHealth();
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 64, 0));

			int ticks = r.runUntilDone(260);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-ladder-down] ticks=%d pos=(%.2f,%.2f,%.2f) hp=%.1f out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), r.fc.player.getHealth(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應沿 5 格梯子安全爬下到地面：" + out);
			assertEquals(new BlockPos(0, 64, 0), r.nav.feet());
			assertEquals(hpBefore, r.fc.player.getHealth(), "沿梯子爬下不應受摔落傷害");
		}
	}

	@Test
	void climbUpAndDownVines() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			for (int x = 4; x <= 7; x++) {
				for (int y = 64; y <= 67; y++) {
					for (int z = -1; z <= 1; z++) {
						r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
					}
				}
			}
			// 在 x=3, z=0 貼附在東側牆面上的藤蔓(y=64..67)
			BlockState vine = Blocks.VINE.defaultBlockState().setValue(VineBlock.EAST, true);
			for (int y = 64; y <= 67; y++) {
				r.fc.block(new BlockPos(3, y, 0), vine);
			}

			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 68, 0));

			int upTicks = r.runUntilDone(260);
			NavOutcome upOut = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-vine-up] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				upTicks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), upOut);
			assertNotNull(upOut);
			assertEquals(NavOutcome.Reason.ARRIVED, upOut.reason(), "應沿藤蔓爬上頂部平台：" + upOut);
			assertEquals(new BlockPos(6, 68, 0), r.nav.feet());

			float hpBefore = r.fc.player.getHealth();
			r.startAsTask(walk, new Goal.Block(0, 64, 0));
			int downTicks = r.runUntilDone(260);
			NavOutcome downOut = walk.outcome();
			System.out.printf(Locale.ROOT, "[nav-vine-down] ticks=%d pos=(%.2f,%.2f,%.2f) hp=%.1f out=%s%n",
				downTicks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), r.fc.player.getHealth(), downOut);
			assertNotNull(downOut);
			assertEquals(NavOutcome.Reason.ARRIVED, downOut.reason(), "應沿藤蔓安全爬下地面：" + downOut);
			assertEquals(new BlockPos(0, 64, 0), r.nav.feet());
			assertEquals(hpBefore, r.fc.player.getHealth(), "沿藤蔓爬下不應受摔落傷害");
		}
	}
	// ---- 起點不是可站格：站在方塊邊緣、人在半空、踩在比半格高的方塊上 ----

	@Test
	void startsFromBlockEdgeWhereCenterHangsOverTheDrop() {
		try (Rig r = new Rig()) {
			// x < 1 沒有地板；人的中心在 x=0 那一格(懸空)，碰撞箱還踩著 x=1 的方塊
			r.fc.floor(1, -2, 8, 2, 63, Blocks.STONE);
			r.fc.standAt(0.8, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));

			r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "站在方塊邊緣起步應從踩著的那一格算路：" + out);
			assertEquals(new BlockPos(6, 64, 0), r.nav.feet());
		}
	}

	@Test
	void goalSetWhileFallingWaitsForLandingThenWalks() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 8, 2, 63, Blocks.STONE);
			r.fc.standAt(0.5, 67.0, 0.5);
			r.fc.player.setOnGround(false);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));
			assertNull(walk.outcome(), "人在半空時設目標不該立刻回報無路");

			r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "落地之後應照常算路走到：" + out);
		}
	}

	@Test
	void startsOnTallPartialBlockAndArrivesAtGoalWrittenAboveSlab() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 8, 2, 63, Blocks.STONE);
			// 切石機頂面 0.5625 格：站在上面時站位算在它上面那一格
			r.fc.block(new BlockPos(0, 64, 0), Blocks.STONECUTTER);
			r.fc.block(new BlockPos(6, 64, 0), Blocks.STONE_SLAB);
			r.fc.standAt(0.5, 64.5625, 0.5);
			assertEquals(new BlockPos(0, 65, 0), r.nav.feet());
			assertFalse(NavWindow.isLowFloor(r.fc.mc.level, new BlockPos(0, 64, 0)));
			assertTrue(NavWindow.isLowFloor(r.fc.mc.level, new BlockPos(6, 64, 0)));

			// 目標寫的是半磚上面那一格(呼叫端挑落腳格常用「方塊的上面那格」)
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 65, 0));
			r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應從切石機上走下來並站上半磚：" + out);
			assertEquals(new BlockPos(6, 64, 0), r.nav.feet(), "站在半磚上時站位算在半磚那一格");
		}
	}

	// ---- 從平台橫向踏上底下懸空的梯子 ----

	@Test
	void stepsFromPlatformOntoLadderWithNoFloorBelowAndClimbs() {
		try (Rig r = new Rig()) {
			r.fc.floor(-1, -2, 8, 2, 63, Blocks.STONE);
			// 中層平台 x=0..2(腳在 y=67)；塔牆 x=4..7、y=64..70；梯子貼在 x=3、y=67..70，最底下那格底下是空的
			for (int x = 0; x <= 2; x++) {
				for (int z = -1; z <= 1; z++) r.fc.block(new BlockPos(x, 66, z), Blocks.STONE);
			}
			for (int x = 4; x <= 7; x++) {
				for (int y = 64; y <= 70; y++) {
					for (int z = -1; z <= 1; z++) r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
				}
			}
			BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
			for (int y = 67; y <= 70; y++) r.fc.block(new BlockPos(3, y, 0), ladder);

			r.fc.standAt(0.5, 67.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 71, 0));

			r.runUntilDone(300);
			NavOutcome out = walk.outcome();
			assertNotNull(out, "踏上懸空的梯子不該一直重算");
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應踏上梯子爬到塔頂：" + out);
			assertEquals(new BlockPos(6, 71, 0), r.nav.feet());
		}
	}

	// ---- 一直被推離路線：重算有上限 ----

	@Test
	void beingMovedOffRouteEveryTimeEndsWithPathInvalidatedInsteadOfReplanningForever() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -12, 30, 12, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(28, 64, 0));

			// 每次路線開始走就把人搬到 8 格外：永遠偏離路線，沒有任何一步走得完
			boolean north = true;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (r.nav.state().walking()) {
					r.fc.standAt(0.5, 64.0, north ? 8.5 : -8.5);
					north = !north;
				}
			}
			NavOutcome out = walk.outcome();
			assertNotNull(out, "連續重算應該有上限");
			assertEquals(NavOutcome.Reason.PATH_INVALIDATED, out.reason(), out.toString());
			assertTrue(out.detail().contains("replan_limit:off_path"), out.toString());
		}
	}

	// ---- 失敗傾印：只記搜尋讀過的格子，離線重播結果與遊戲裡一致 ----

	@Test
	void searchFailureDumpReplaysToSameResult(@TempDir Path dir) throws IOException {
		try (Rig r = new Rig(new NavTrace(dir, Runnable::run))) {
			r.fc.floor(-1, -1, 5, 5, 60, Blocks.BEDROCK);
			for (int x = 0; x <= 4; x++) {
				for (int z = 0; z <= 4; z++) {
					boolean wall = x == 0 || x == 4 || z == 0 || z == 4;
					for (int y = 61; y <= 65; y++) {
						if (wall) r.fc.block(new BlockPos(x, y, z), Blocks.BEDROCK);
						else if (y <= 62) r.fc.block(new BlockPos(x, y, z), Blocks.WATER);
					}
				}
			}
			r.fc.floor(7, 0, 10, 4, 65, Blocks.STONE);
			r.fc.standAt(2.5, 62.0, 2.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(8, 66, 2));
			r.runUntilDone(60);
			assertEquals(NavOutcome.Reason.NO_PATH, walk.outcome().reason());

			List<Path> files;
			try (Stream<Path> listed = Files.list(dir)) {
				files = listed.toList();
			}
			List<Path> searches = files.stream().filter(f -> f.getFileName().toString().endsWith(".search.json")).toList();
			assertEquals(1, searches.size(), files.toString());
			assertEquals(2, files.size(), "一次失敗是搜尋傾印加逐 tick 紀錄兩個檔：" + files);

			SearchDump.Snapshot snapshot = SearchDump.fromJson(Files.readString(searches.get(0)));
			assertTrue(snapshot.grid().entries().size() < 2_000,
				"只記搜尋讀過的格子，cells=" + snapshot.grid().entries().size());
			SearchResult replayed = snapshot.replay();
			assertEquals(SearchResult.Status.NO_PATH, replayed.status());
			assertEquals(snapshot.expectedStatus(), replayed.status().name());
			assertEquals(snapshot.expectedExpanded(), replayed.stats().expandedNodes(), "離線重播展開的節點數應與遊戲裡相同");
		}
	}

	// ---- 開門等伺服器回覆、停下不多走一步、走近時重查危險、禁停格與龍息的傾印 ----

	@Test
	void doorRefusedByServerIsNeverWalkedIntoOnTheClientPrediction() {
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 6;
			r.fc.floor(-1, -2, 6, 2, 63, Blocks.STONE);
			for (int z = -2; z <= 2; z++) {
				if (z == 0) continue;
				for (int y = 64; y <= 66; y++) r.fc.block(new BlockPos(2, y, z), Blocks.STONE);
			}
			placeDoor(r.fc, 2, 64, 0, Direction.EAST, DoorHingeSide.LEFT, false);
			r.fc.refuse(new BlockPos(2, 64, 0));
			r.fc.refuse(new BlockPos(2, 65, 0));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 0));
			double maxX = r.fc.player.getX();
			for (int i = 0; i < 600 && r.nav.state().active(); i++) {
				r.stepOneTick();
				maxX = Math.max(maxX, r.fc.player.getX());
			}

			assertFalse(r.fc.sent.isEmpty(), "應該點過門");
			assertFalse(r.fc.serverBlock(new BlockPos(2, 64, 0)).getValue(DoorBlock.OPEN), "伺服器上門一直是關的");
			assertTrue(maxX < 2.0, "本機先把門畫成開的那幾個 tick 不該往門裡走，最遠到 x=" + maxX);
			assertFalse(r.nav.state().active(), "被拒絕後要在有限次數內結案");
			assertNotNull(walk.outcome());
			assertFalse(walk.outcome().reason() == NavOutcome.Reason.ARRIVED, "門沒開不可能到：" + walk.outcome());
		}
	}

	@Test
	void stopWhileFallingEndsAtLandingWithoutStartingTheNextStep() {
		Map<MoveKind, StepDriver> drivers = new EnumMap<>(OwnNav.defaultDrivers());
		CountingDriver walking = new CountingDriver(drivers.get(MoveKind.WALK));
		drivers.put(MoveKind.WALK, walking);
		try (Rig r = new Rig(new NavTrace(null), drivers)) {
			r.fc.floor(-2, -2, 12, 2, 63, Blocks.STONE);
			// x=-2..2 是高 2 格的台子，從台緣掉下去之後還要再走 6 格
			for (int x = -2; x <= 2; x++) {
				for (int z = -2; z <= 2; z++) {
					r.fc.block(new BlockPos(x, 64, z), Blocks.STONE);
					r.fc.block(new BlockPos(x, 65, z), Blocks.STONE);
				}
			}
			r.fc.standAt(0.5, 66.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(9, 64, 0));

			boolean falling = false;
			for (int i = 0; i < 100 && !falling; i++) {
				r.stepOneTick();
				falling = !r.fc.player.onGround() && r.fc.player.getY() < 65.7;
			}
			assertTrue(falling, "應該走到台緣開始往下掉，pos=" + r.fc.player.position());

			r.walks.release();
			int walkTicksAtStop = walking.ticks;
			for (int i = 0; i < 40; i++) r.stepOneTick();

			assertTrue(r.fc.player.onGround(), "停下的要求要等落地才兌現");
			assertEquals(walkTicksAtStop, walking.ticks, "落地後不該開始下一步");
			assertFalse(r.nav.state().active());
		}
	}

	@Test
	void breathCloudBeyondLookaheadIsAvoidedOnceThePlayerGetsNear() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -8, 34, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(30, 64, 0));
			for (int i = 0; i < 8; i++) r.stepOneTick();
			assertTrue(r.fc.player.getX() < 4.0, "還在起點附近：x=" + r.fc.player.getX());

			// 路走到一半才出現龍息雲，落在前方十幾步之外；之後政策不再變
			List<DragonPolicy.Cloud> clouds = List.of(new DragonPolicy.Cloud(20.5, 64.0, 0.5, 3.0));
			r.policyRef.set(walkOnlyPolicy(Map.of(), clouds));
			double closest = Double.POSITIVE_INFINITY;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				closest = Math.min(closest, Hazards.breathEdge(r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), clouds));
			}

			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertTrue(closest > 0, "人不該走進龍息雲，離雲邊最近 " + closest);
		}
	}

	@Test
	void burnCostAddedBeyondLookaheadIsAvoidedOnceThePlayerGetsNear() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -8, 34, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(30, 64, 0));
			for (int i = 0; i < 8; i++) r.stepOneTick();

			// 直線上十幾步之外的一格變成貼著火的落腳格；之後政策不再變
			BlockPos hot = new BlockPos(20, 64, 0);
			r.policyRef.set(walkOnlyPolicy(Map.of(hot, 10.0), List.of()));
			boolean steppedOnHot = false;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				steppedOnHot |= r.fc.player.blockPosition().equals(hot);
			}

			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertFalse(steppedOnHot, "走近後要重算，繞開貼著火的那一格");
		}
	}

	/** 一大片平地，x ≥ 100 是三格高、沒有坡道的高台，寬到搜尋預算內繞不完也查不完。 */
	private static void plateauAcrossTheField(FakeClient fc) {
		fc.floor(-10, -75, 150, 75, 63, Blocks.STONE);
		for (int x = 100; x <= 150; x++) {
			for (int z = -75; z <= 75; z++) {
				for (int y = 64; y <= 66; y++) fc.block(new BlockPos(x, y, z), Blocks.STONE);
			}
		}
	}

	private static PathPolicy walkOnlyPolicy(boolean approach) {
		return new PathPolicy(PathRules.FREE.walkOnly().approach(approach), (_, _, _) -> false, (_, _, _, _) -> false,
			List.of(), Map.of(), List.of(), false);
	}

	/** 准許先靠近的一趟：算不出完整路線時先走到高台腳下，之後照實回報預算用完；靠近不算抵達，也不來回走。 */
	@Test
	void approachWalksCloserThenReportsTheBudgetRanOut() {
		try (Rig r = new Rig()) {
			plateauAcrossTheField(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(true));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(105, 67, 0));
			int firstMoveTick = -1;
			double farthest = 0.0;
			for (int i = 0; i < 2000 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (firstMoveTick < 0 && r.fc.player.getX() > 1.5) firstMoveTick = i + 1;
				farthest = Math.max(farthest, r.fc.player.getX());
			}
			System.out.printf(Locale.ROOT, "[approach] first_move_tick=%d end_x=%.1f routes=%d outcome=%s%n",
				firstMoveTick, r.fc.player.getX(), r.nav.routesAdopted(), walk.outcome());

			assertFalse(r.nav.state().active(), "要有結論");
			assertEquals(NavOutcome.Reason.BUDGET_EXHAUSTED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(1, r.nav.routesAdopted(), "只靠近一次，不來回走");
			assertTrue(r.fc.player.getX() > 97.0, "要走到高台腳下：x=" + r.fc.player.getX());
			assertEquals(r.fc.player.getX(), farthest, 1.0, "停在走到的最近處，沒有折返");
			assertTrue(firstMoveTick > 0 && firstMoveTick < StuckPolicy.Category.WALK.ticks(), "踏出第一步前等了 " + firstMoveTick + " tick");
		}
	}

	/** 沒有准許先靠近的一趟：同一張地圖，預算用完就停在原地。 */
	@Test
	void withoutApproachTheWalkStopsWhereItIs() {
		try (Rig r = new Rig()) {
			plateauAcrossTheField(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(false));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(105, 67, 0));
			r.runUntilDone(400);

			assertEquals(NavOutcome.Reason.BUDGET_EXHAUSTED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(0, r.nav.routesAdopted());
			assertTrue(r.fc.player.getX() < 1.5, "沒有路線就不動：x=" + r.fc.player.getX());
		}
	}

	/** 一道 241 格長、兩格高的牆擋在正前方：繞過去的搜尋要算 5 tick 以上。 */
	private static void wallAcross241(FakeClient fc) {
		fc.floor(-2, -126, 24, 126, 63, Blocks.STONE);
		for (int z = -120; z <= 120; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
		}
	}

	/**
	 * 任務身分追會動的對象時，對象每換一格、最快每 {@link Walk#REPATH_TICKS} tick 就重新下達目標。
	 * 繞過這道牆的搜尋要算超過 5 tick：進行中的搜尋不跟著丟掉，算出來的路線也不是走幾個 tick 就丟掉重算，人照樣繞到牆後。
	 */
	@Test
	void movingTargetBehindALongWallIsStillReached() {
		try (Rig r = new Rig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			int firstRouteTick = -1;
			for (int i = 1; i <= 200 && firstRouteTick < 0; i++) {
				r.stepOneTick();
				if (r.nav.routesAdopted() > 0) firstRouteTick = i;
			}
			System.out.printf(Locale.ROOT, "[moving-target] static target: first route at tick %d%n", firstRouteTick);
			assertTrue(firstRouteTick > Walk.REPATH_TICKS, "前提：不動的對象要算超過 5 tick 才有路線：" + firstRouteTick);
		}
		try (Rig r = new Rig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			int ticks = 0;
			for (; ticks < 3000 && (ticks == 0 || r.nav.state().active()); ticks++) {
				if (ticks % Walk.REPATH_TICKS == 0) {
					r.startAsTask(walk, new Goal.Block(16, 64, (ticks / Walk.REPATH_TICKS) % 2));
				}
				r.stepOneTick();
			}
			System.out.printf(Locale.ROOT, "[moving-target] moving target: ticks=%d routes=%d pos=(%.2f,%.2f) out=%s%n",
				ticks, r.nav.routesAdopted(), r.fc.player.getX(), r.fc.player.getZ(), walk.outcome());
			assertNotNull(walk.outcome(), "對象在牆後每 5 tick 換一格，人也要繞得過去：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertTrue(r.fc.player.getX() > 15.0, "人到了牆後：x=" + r.fc.player.getX());
			// 繞牆那一條路線照走到底，只有靠近對象之後才為它挪的那一格重算；每 5 tick 重算一次的話會是幾百條
			assertTrue(r.nav.routesAdopted() <= 10, "採用了 " + r.nav.routesAdopted() + " 條路線");
		}
	}

	/** 同一個任務把目標換到別的方向：算到一半的結果不採用、走到一半的路線不照走，立刻照新目標算。 */
	@Test
	void sameTaskTurningElsewhereDropsTheStaleSearchAndRoute() {
		// 搜尋還在算的時候換目標：舊目標的結果算出來也不走
		try (Rig r = new Rig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			r.stepOneTick();
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：換目標時搜尋還沒算完");
			r.startAsTask(walk, new Goal.Block(0, 64, -40));
			int ticks = r.runUntilDone(600);
			assertNotNull(walk.outcome(), "ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(new BlockPos(0, 64, -40), r.nav.feet());
			assertEquals(1, r.nav.routesAdopted(), "往牆後那條過期的路線不該被採用");
		}
		// 繞牆的路走到一半，目標換回起點：不把繞牆的路走完
		try (Rig r = new Rig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 0; i < 400 && Math.abs(r.fc.player.getZ()) < 12.0; i++) r.stepOneTick();
			assertTrue(Math.abs(r.fc.player.getZ()) >= 12.0, "前提：已經沿著牆走出去一段：z=" + r.fc.player.getZ());
			r.startAsTask(walk, new Goal.Block(0, 64, 0));
			int ticks = r.runUntilDone(200);
			assertNotNull(walk.outcome(), "200 tick 內要走回起點(繞牆的路還剩一千多 tick)：ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(new BlockPos(0, 64, 0), r.nav.feet());
		}
	}

	/** 路線不到 8 步：採用之後怪物的威脅圈才移到路上，走完第一步就要重算，不能照原路走進去。 */
	@Test
	void shortRouteReplansWhenAThreatZoneMovesOntoIt() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -6, 10, 6, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(false));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));
			for (int i = 0; i < 40 && r.fc.player.getX() < 1.6; i++) r.stepOneTick();
			assertEquals(1, r.nav.routesAdopted(), "前提：第一條路線走完第一步，還沒重算過");
			assertTrue(r.nav.state().active(), "前提：還在路上");

			r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(new DangerZones.Zone(7, new BlockPos(4, 64, 0), 1, "zombie", "overworld", Long.MAX_VALUE)),
				Map.of(), List.of(), false));
			for (int i = 0; i < 3; i++) r.stepOneTick();
			assertEquals(2, r.nav.routesAdopted(), "威脅圈蓋到前方的路，要重算一條");

			int ticks = r.runUntilDone(200);
			assertNotNull(walk.outcome(), "ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
		}
	}

	/** 一道長牆擋在起點與終點之間：繞過去的搜尋要展開的節點超過一個 tick 的配額。 */
	private static void longWallDetour(FakeClient fc) {
		fc.floor(-2, -30, 24, 30, 63, Blocks.STONE);
		for (int z = -28; z <= 28; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
		}
	}

	@Test
	void searchSpanningSeveralTicksFinishesWhileBreathCloudKeepsGrowing() {
		try (Rig r = new Rig()) {
			longWallDetour(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(20, 64, 0));
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：這次搜尋一個 tick 算不完");

			// 遠處的龍息雲每個 tick 變大一點，從頭到尾不擋路
			for (int i = 0; i < 1500 && r.nav.state().active(); i++) {
				r.policyRef.set(walkOnlyPolicy(Map.of(),
					List.of(new DragonPolicy.Cloud(-40.5, 64.0, 0.5, 3.0 + i * 0.005))));
				r.stepOneTick();
			}

			assertNotNull(walk.outcome(), "雲每個 tick 都在變，搜尋不能每個 tick 從頭來：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
		}
	}

	@Test
	void routeKeepsMovingWhileThreatZonesKeepShifting() {
		try (Rig r = new Rig()) {
			longWallDetour(r.fc);
			// 起點在一格寬的走廊裡：頭幾步只有一種走法，繞不開威脅圈
			for (int x = -1; x <= 6; x++) {
				for (int y = 64; y <= 65; y++) {
					r.fc.block(new BlockPos(x, y, -1), Blocks.STONE);
					r.fc.block(new BlockPos(x, y, 1), Blocks.STONE);
				}
			}
			r.fc.block(new BlockPos(-1, 64, 0), Blocks.STONE);
			r.fc.block(new BlockPos(-1, 65, 0), Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(20, 64, 0));
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：這次搜尋一個 tick 算不完");

			// 威脅圈每個 tick 換到走廊裡的另一格：算路那一刻沒蓋到的格子，算完時多半已經蓋到
			for (int i = 0; i < 1500 && r.nav.state().active(); i++) {
				BlockPos center = new BlockPos(2 + i % 3, 64, 0);
				r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
					List.of(new DangerZones.Zone(7, center, 0, "zombie", "overworld", Long.MAX_VALUE)),
					Map.of(), List.of(), false));
				r.stepOneTick();
			}

			assertNotNull(walk.outcome(), "成本一直在變，也不能一直重算而原地不動：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			// 威脅圈只落在 x=2–4：人從 x=0 走到 x=4 是四步，每走完一步最多重算一次，加上第一條路線
			assertTrue(r.nav.routesAdopted() <= 5, "每條路線至少要走完一步才再因成本重算，採用了 " + r.nav.routesAdopted() + " 條");
		}
	}

	@Test
	void partialPathsMayNotStopBesideBreathOrFire() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 20, 2, 63, Blocks.STONE);
			PathPolicy policy = walkOnlyPolicy(Map.of(new BlockPos(3, 64, 0), 10.0),
				List.of(new DragonPolicy.Cloud(10.5, 64.0, 0.5, 2.0)));
			NavWindow window = new NavWindow(r.fc.level, policy, r.h.kit.tracker,
				CellClassifier.snapshotTools(r.fc.player), Map.of());

			assertFalse(window.partialStopAllowed(3, 64, 0), "貼著火的落腳格");
			assertFalse(window.partialStopAllowed(13, 64, 0), "離雲邊 1 格，不到落腳要的 1.5 格");
			assertTrue(window.partialStopAllowed(15, 64, 0), "離雲邊 3 格");
			assertTrue(window.partialStopAllowed(0, 64, 0));
		}
	}

	@Test
	void searchBlockedByBreathReplaysToSameResult(@TempDir Path dir) throws IOException {
		try (Rig r = new Rig(new NavTrace(dir, Runnable::run))) {
			// 兩側是牆的走道，中段被龍息雲整個擋住
			r.fc.floor(-1, -1, 12, 1, 63, Blocks.STONE);
			for (int x = -1; x <= 12; x++) {
				for (int y = 64; y <= 65; y++) {
					r.fc.block(new BlockPos(x, y, -1), Blocks.STONE);
					r.fc.block(new BlockPos(x, y, 1), Blocks.STONE);
				}
			}
			for (int y = 64; y <= 65; y++) r.fc.block(new BlockPos(-1, y, 0), Blocks.STONE);
			r.policyRef.set(walkOnlyPolicy(Map.of(), List.of(new DragonPolicy.Cloud(6.5, 64.0, 0.5, 2.0))));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(11, 64, 0));
			r.runUntilDone(60);
			assertEquals(NavOutcome.Reason.NO_PATH, walk.outcome().reason(), walk.outcome().toString());

			Path search;
			try (Stream<Path> listed = Files.list(dir)) {
				search = listed.filter(f -> f.getFileName().toString().endsWith(".search.json")).findFirst().orElseThrow();
			}
			String json = Files.readString(search);
			assertTrue(json.contains("\"breathBlocked\""), "傾印要記下被龍息擋住的移動");
			SearchDump.Snapshot snapshot = SearchDump.fromJson(json);
			SearchResult replayed = snapshot.replay();
			assertEquals(SearchResult.Status.NO_PATH, replayed.status(), "少了龍息的阻擋，離線會算出一條遊戲裡不存在的路");
			assertEquals(snapshot.expectedExpanded(), replayed.stats().expandedNodes());
		}
	}

	// ---- 只挖不放的執行器：水平挖、削一格、往上挖階梯、往下挖、伺服器確認與亂轉視角 ----

	private static PathPolicy digPolicy(PathPolicy.BreakRule breaks) {
		return new PathPolicy(PathRules.FREE, (_, _, _) -> false, breaks, List.of(), Map.of(), List.of(), false);
	}

	/**
	 * 唯一的出口被碰了會受傷、但挖得掉的方塊擋住(岩漿塊、蜘蛛網、甜莓叢)：搜尋排的是挖掉它，
	 * 執行端要照挖，挖開、確認清空之後才走過去，不能一下都不挖就重算到路徑失效。
	 */
	@Test
	void digsThroughHarmfulButBreakableBlocksInsteadOfReplanningForever() {
		for (var wallBlock : List.of(Blocks.MAGMA_BLOCK, Blocks.COBWEB, Blocks.SWEET_BERRY_BUSH)) {
			try (Rig r = new Rig()) {
				r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
				// 三面與屋頂用基岩圍起，只剩東側 x=1 兩格高的牆
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
						if (dx == 0 && dz == 0) continue;
						var wall = dx == 1 && dz == 0 ? wallBlock : Blocks.BEDROCK;
						r.fc.block(new BlockPos(dx, 64, dz), wall);
						r.fc.block(new BlockPos(dx, 65, dz), wall);
					}
				}
				r.fc.give(0, Items.IRON_PICKAXE, 1);
				r.fc.give(1, Items.IRON_SWORD, 1);
				r.policyRef.set(digPolicy((_, _, _, st) -> r.h.kit.guard.isNatural(st)));
				r.fc.standAt(0.5, 64.0, 0.5);
				Walk walk = r.walks.open();
				r.startAsTask(walk, new Goal.Block(3, 64, 0));

				// 走進牆那一格的每個 tick，那一格都要已經挖開：不踏進還會傷人的方塊
				boolean enteredWhileHarmful = false;
				int ticks = 0;
				for (; ticks < 400 && r.nav.state().active(); ticks++) {
					r.stepOneTick();
					boolean inWallCell = r.fc.player.getX() > 0.7 && r.fc.player.getX() < 2.3;
					if (inWallCell && !r.fc.level.getBlockState(new BlockPos(1, 64, 0)).isAir()) enteredWhileHarmful = true;
				}
				NavOutcome out = walk.outcome();
				System.out.printf(Locale.ROOT, "[dig-harmful] wall=%s ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
					wallBlock, ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
				assertNotNull(out, wallBlock.toString());
				assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), wallBlock + " 應該挖開走過去：" + out);
				assertEquals(new BlockPos(3, 64, 0), r.nav.feet(), wallBlock.toString());
				assertTrue(r.fc.level.getBlockState(new BlockPos(1, 64, 0)).isAir(), wallBlock + " 腳的那一格應該挖掉");
				assertTrue(r.fc.level.getBlockState(new BlockPos(1, 65, 0)).isAir(), wallBlock + " 頭的那一格應該挖掉");
				assertFalse(enteredWhileHarmful, wallBlock + " 還沒挖開就踏進去了");
			}
		}
	}

	/** 出口是岩漿：岩漿不是挖得掉的東西，搜尋就回報無路，不送出任何挖掘。 */
	@Test
	void lavaInTheOnlyExitIsNeverDug() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.LAVA : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.policyRef.set(digPolicy((_, _, _, _) -> true));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.NO_PATH, out.reason(), out.toString());
			assertTrue(r.fc.sent.stream().noneMatch(s -> s.contains("start_break")), "不可對岩漿出手：" + r.fc.sent);
			assertEquals(new BlockPos(0, 64, 0), r.nav.feet());
		}
	}

	@Test
	void digHorizontalBreaksWallWithToolFromInventoryAndAvoidsProtectedBlocks() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			// 三面與屋頂用基岩圍起，只剩東側 x=1 是一層天然地獄岩牆(與 goto_breaks_wall_with_tool 同佈置)
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.NETHERRACK : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			// 快捷列塞滿非工具(含劍)，主背包第 15 格才有鐵鎬
			r.fc.give(0, Items.IRON_BOOTS, 1);
			r.fc.give(1, Items.COOKED_MUTTON, 2);
			r.fc.give(2, Items.IRON_SWORD, 1);
			r.fc.give(3, Items.STONE_SWORD, 1);
			r.fc.give(4, Items.SOUL_SOIL, 4);
			r.fc.give(5, Items.FISHING_ROD, 1);
			r.fc.give(6, Items.COAL, 4);
			r.fc.give(7, Items.COOKED_SALMON, 2);
			r.fc.give(8, Items.OAK_PLANKS, 3);
			r.fc.give(14, Items.STONE_PICKAXE, 1);
			r.fc.give(15, Items.IRON_PICKAXE, 1);

			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));

			int ticks = r.runUntilDone(240);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-wall] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應自動換上背包鐵鎬挖穿地獄岩牆：" + out);
			assertEquals(new BlockPos(3, 64, 0), r.nav.feet());
			assertTrue(r.fc.level.getBlockState(new BlockPos(1, 64, 0)).isAir());
			assertTrue(r.fc.level.getBlockState(new BlockPos(1, 65, 0)).isAir());
			boolean ironPickInHotbar = false;
			for (int slot = 0; slot < 9; slot++) {
				if (r.fc.player.getInventory().getItem(slot).is(Items.IRON_PICKAXE)) ironPickInHotbar = true;
			}
			assertTrue(ironPickInHotbar, "鐵鎬應從主背包被換進快捷列使用");
		}
	}

	@Test
	void shaveAndStepCutsExposedOverhangWhenDetourLongAndWalksNaturalStairsWhenShort() {
		// (A) 露天石坡上單格泥土突出擋路，繞行要來回各走 80 格(比挖一格的加價貴) -> 就地削掉那 1 格再跨上；
		// 手上是鏟子，挖石坡本體比削泥土慢，所以不動本體
		try (Rig r = new Rig()) {
			r.fc.floor(0, -1, 6, 85, 63, Blocks.STONE);
			for (int x = 0; x <= 6; x++) {
				for (int y = 64; y <= 68; y++) r.fc.block(new BlockPos(x, y, -1), Blocks.BEDROCK);
			}
			for (int z = 0; z <= 85; z++) {
				for (int x = 3; x <= 5; x++) r.fc.block(new BlockPos(x, 64, z), Blocks.STONE);
			}
			BlockPos overhang = new BlockPos(2, 66, 0);
			r.fc.block(overhang, Blocks.DIRT);
			for (int z = 1; z <= 79; z++) {
				for (int y = 64; y <= 67; y++) r.fc.block(new BlockPos(2, y, z), Blocks.BEDROCK);
			}
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(2.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 65, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-shave-long] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "繞行太遠時應就地削掉單格突出物：" + out);
			assertTrue(r.fc.level.getBlockState(overhang).isAir(), "擋路的一格泥土應被削掉");
			assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(3, 64, 0)).getBlock(), "高台本體地板應保持完整");
		}

		// (B) 同段山坡只多走 3 格就有自然階梯 -> 不挖放，直接走自然階梯
		try (Rig r = new Rig()) {
			r.fc.floor(0, -1, 6, 8, 63, Blocks.STONE);
			for (int x = 0; x <= 6; x++) {
				for (int y = 64; y <= 68; y++) r.fc.block(new BlockPos(x, y, -1), Blocks.BEDROCK);
			}
			for (int z = 0; z <= 8; z++) {
				for (int x = 3; x <= 5; x++) r.fc.block(new BlockPos(x, 64, z), Blocks.DIRT);
			}
			BlockPos overhang = new BlockPos(2, 66, 0);
			r.fc.block(overhang, Blocks.DIRT);
			for (int z = 1; z <= 2; z++) {
				for (int y = 64; y <= 67; y++) r.fc.block(new BlockPos(2, y, z), Blocks.BEDROCK);
			}
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(2.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 65, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-shave-short] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "多走 3 格就有自然階梯時應走階梯：" + out);
			assertEquals(Blocks.DIRT, r.fc.level.getBlockState(overhang).getBlock(), "自然階梯很近時不應削掉突出物");
		}
	}

	@Test
	void digAscendEscapesFourBlockDeepPitWithoutExit() {
		try (Rig r = new Rig()) {
			// y=60 坑底，四周 y=61..64 全是天然泥土，只有起點 (0,61,0) 上方是 1×1 坑口，目標在地面 (6,65,0)
			for (int x = -3; x <= 9; x++) {
				for (int z = -3; z <= 3; z++) {
					r.fc.block(new BlockPos(x, 60, z), Blocks.STONE);
					for (int y = 61; y <= 64; y++) {
						if (x == 0 && z == 0) continue;
						r.fc.block(new BlockPos(x, y, z), Blocks.DIRT);
					}
				}
			}
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 61.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 65, 0));
			int ticks = r.runUntilDone(400);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-ascend-pit] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "沒有出口的坑應靠往上挖階梯脫困：" + out);
			assertEquals(new BlockPos(6, 65, 0), r.nav.feet());
		}
	}

	@Test
	void digDescendAndDigDownRespectMaxFallWithoutDamage() {
		// (A) 6 格高土台下到地面(與 goto_keeps_fall_limit 同佈置)，不可超過 3 格摔落、零傷害
		try (Rig r = new Rig()) {
			r.fc.floor(-6, -6, 10, 6, 63, Blocks.STONE);
			for (int x = -1; x <= 1; x++) {
				for (int z = -1; z <= 1; z++) {
					for (int y = 64; y <= 69; y++) r.fc.block(new BlockPos(x, y, z), Blocks.DIRT);
				}
			}
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 70.0, 0.5);

			float hpBefore = r.fc.player.getHealth();
			double top = 70.0;
			double worstDrop = 0.0;
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 0));

			int ticks = 0;
			for (; ticks < 400 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				if (r.fc.player.onGround()) top = r.fc.player.getY();
				else worstDrop = Math.max(worstDrop, top - r.fc.player.getY());
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-fall-limit] ticks=%d worstDrop=%.2f hp=%.1f out=%s%n",
				ticks, worstDrop, r.fc.player.getHealth(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應從 6 格高土台安全挖下到地面：" + out);
			assertEquals(new BlockPos(5, 64, 0), r.nav.feet());
			assertTrue(worstDrop <= 3.05, "單次摔落不應超過 3 格，實際 worstDrop=" + worstDrop);
			assertEquals(hpBefore, r.fc.player.getHealth(), "下台不應受到摔落傷害");
		}

		// (B) 純 DIG_DOWN：封閉 1×1 房間地板下就是下層房間，挖掉腳下 1 格直接落下抵達
		try (Rig r = new Rig()) {
			for (int x = -1; x <= 1; x++) {
				for (int z = -1; z <= 1; z++) {
					r.fc.block(new BlockPos(x, 60, z), Blocks.BEDROCK);
					for (int y = 61; y <= 66; y++) {
						if (x == 0 && z == 0) continue;
						r.fc.block(new BlockPos(x, y, z), Blocks.BEDROCK);
					}
				}
			}
			// 上下兩層之間只有 (0,63,0) 一塊泥土地板
			r.fc.block(new BlockPos(0, 63, 0), Blocks.DIRT);
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			// 故意站在靠近邊緣的 (0.82, 64.0, 0.5)，驗證會先居中再挖腳下
			r.fc.standAt(0.82, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 61, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-down-shaft] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應居中挖掉腳下地板並落到下層：" + out);
			assertEquals(new BlockPos(0, 61, 0), r.nav.feet());
			assertTrue(r.fc.level.getBlockState(new BlockPos(0, 63, 0)).isAir());
		}
	}

	@Test
	void digWaitsForServerConfirmHandlesRefusalIgnoreAndRandomCameraRotation() {
		// (A) serverDelay=4 + 每 2 tick 亂轉視角：依然準確挖掉地獄岩牆並抵達
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 4;
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.STONE : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			Random rng = new Random(606);
			int ticks = 0;
			for (; ticks < 260 && r.nav.state().active(); ticks++) {
				if (ticks % 2 == 0) {
					r.fc.player.setYRot(rng.nextFloat() * 360f - 180f);
					r.fc.player.setXRot(rng.nextFloat() * 140f - 70f);
				}
				r.stepOneTick();
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-random-cam] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "每 2 tick 亂轉視角仍應準確挖通目標格：" + out);
			assertEquals(new BlockPos(3, 64, 0), r.nav.feet());
		}

		// (B) 伺服器拒絕挖掘(refuse)：不踏入未確認格、不無限重挖，明確失敗結案
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 4;
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.DIRT : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.refuse(new BlockPos(1, 65, 0));
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			int ticks = r.runUntilDone(120);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-refused] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.EXECUTION_BLOCKED, out.reason(), "伺服器拒絕挖掘應立即回報執行受阻：" + out);
			assertEquals(Blocks.DIRT, r.fc.level.getBlockState(new BlockPos(1, 65, 0)).getBlock());
			assertTrue(r.fc.player.getX() < 1.0, "伺服器退回的方塊前不應往前踏出");
		}

		// (C) 伺服器對挖掘完全不回應(ignore)：絕不當成挖掉踏進，確認視窗到期回報受阻
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 4;
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.DIRT : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.ignore(new BlockPos(1, 65, 0));
			r.fc.give(0, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-ignored] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.EXECUTION_BLOCKED, out.reason(), "伺服器不回應挖掘時不得當成成功：" + out);
			assertTrue(r.fc.player.getX() < 1.0, "未收到伺服器確認前不得往前踏出");
		}
	}

	@Test
	void digInCollapsedMineTunnelClearsOnlyCollapseAndPreservesStorageFloor() {
		try (Rig r = new Rig()) {
			int half = 16;
			// 建置與 NavExperimentsTest 相同的礦坑(y=60) + 正上方儲藏室(y=65) + 中段 2 格礫石坍塌
			for (int x = -2; x <= half + 6; x++) {
				for (int z = -2; z <= 3; z++) {
					for (int y = 59; y <= 68; y++) r.fc.block(new BlockPos(x, y, z), Blocks.STONE);
				}
			}
			for (int x = 0; x <= half; x++) {
				r.fc.block(new BlockPos(x, 60, 0), Blocks.AIR);
				r.fc.block(new BlockPos(x, 61, 0), Blocks.AIR);
			}
			r.fc.block(new BlockPos(half, 62, 0), Blocks.AIR);
			BlockState stairEast = Blocks.COBBLESTONE_STAIRS.defaultBlockState()
				.setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.HALF, Half.BOTTOM);
			for (int step = 0; step < 5; step++) {
				int sx = half + 1 + step, sy = 60 + step;
				r.fc.block(new BlockPos(sx, sy, 0), stairEast);
				for (int clear = 1; clear <= 3; clear++) r.fc.block(new BlockPos(sx, sy + clear, 0), Blocks.AIR);
			}
			for (int x = 0; x <= half + 5; x++) {
				r.fc.block(new BlockPos(x, 65, 1), Blocks.AIR);
				r.fc.block(new BlockPos(x, 66, 1), Blocks.AIR);
			}
			r.fc.block(new BlockPos(half + 5, 65, 0), Blocks.AIR);
			r.fc.block(new BlockPos(half + 5, 66, 0), Blocks.AIR);
			for (int x = -1; x <= 1; x++) {
				for (int z = -1; z <= 1; z++) {
					r.fc.block(new BlockPos(x, 65, z), Blocks.AIR);
					r.fc.block(new BlockPos(x, 66, z), Blocks.AIR);
				}
			}
			placeDoor(r.fc, 2, 65, 1, Direction.WEST, DoorHingeSide.LEFT, false);
			int mid = half / 2;
			r.fc.block(new BlockPos(mid, 60, 0), Blocks.GRAVEL);
			r.fc.block(new BlockPos(mid, 61, 0), Blocks.GRAVEL);

			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.fc.give(1, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 60.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 65, 0));
			int ticks = r.runUntilDone(600);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-collapsed-mine] ticks=%d pos=(%.2f,%.2f,%.2f) door=%s/%s sent=%s out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(),
				r.fc.level.getBlockState(new BlockPos(2, 65, 1)),
				r.fc.level.getBlockState(new BlockPos(2, 66, 1)),
				r.fc.sent, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "局部坍塌礦道應清掉阻塞後沿礦道進門回儲藏室：" + out);
			assertEquals(new BlockPos(0, 65, 0), r.nav.feet());
			assertTrue(r.fc.level.getBlockState(new BlockPos(mid, 60, 0)).isAir());
			assertTrue(r.fc.level.getBlockState(new BlockPos(mid, 61, 0)).isAir());
			// 儲藏室正下方地板與礦道頂板 (y=62..64) 必須完全完好
			for (int x = -1; x <= 1; x++) {
				for (int z = -1; z <= 1; z++) {
					for (int y = 62; y <= 64; y++) {
						assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(x, y, z)).getBlock(),
							"儲藏室地板不可被挖穿：" + x + "," + y + "," + z);
					}
				}
			}
		}
	}

	/**
	 * TaskGameTest.goto_iron_door_switches 後半的佈置：沒有開關的鐵門、別人的木板牆、石頭地面底下是泥土。
	 * 平地比受困判定看的範圍大，人在屋外不算被關住。
	 */
	private static void sealedIronDoorHouse(Rig r) {
		r.fc.floor(-16, -16, 20, 16, 60, Blocks.BEDROCK);
		r.fc.floor(-16, -16, 20, 16, 61, Blocks.DIRT);
		r.fc.floor(-16, -16, 20, 16, 62, Blocks.DIRT);
		r.fc.floor(-16, -16, 20, 16, 63, Blocks.STONE);
		for (int x = 2; x <= 7; x++) {
			for (int z = -3; z <= 3; z++) {
				for (int y = 64; y <= 67; y++) {
					boolean wall = x == 2 || x == 7 || z == -3 || z == 3 || y == 67;
					if (wall) r.fc.block(new BlockPos(x, y, z), Blocks.OAK_PLANKS);
				}
			}
		}
		BlockState lower = Blocks.IRON_DOOR.defaultBlockState()
			.setValue(DoorBlock.FACING, Direction.EAST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
		r.fc.block(new BlockPos(2, 64, 0), lower);
		r.fc.block(new BlockPos(2, 65, 0), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
		r.fc.give(0, Items.OAK_PLANKS, 8);
		r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
		r.fc.standAt(-1.5, 64.0, 0.5);
	}

	@Test
	void sealedIronDoorHouseWithoutToolReturnsNoPathAndNeverBreaksDoorSupport() {
		try (Rig r = new Rig()) {
			sealedIronDoorHouse(r);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 0));
			int ticks = r.runUntilDone(120);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[iron-house-sealed] ticks=%d out=%s%n", ticks, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.NO_PATH, out.reason(), "無開關鐵門屋且無鎬時應回報無路，不破牆也不空手挖石頭：" + out);
			assertEquals("pathfinder", out.decidedBy());
			assertEquals(Blocks.IRON_DOOR, r.fc.level.getBlockState(new BlockPos(2, 64, 0)).getBlock());
			assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(2, 63, 0)).getBlock());
		}
	}

	/** 同一間屋子、身上有鎬：從天然地面底下挖進去，門和別人的牆照樣不碰。 */
	@Test
	void sealedIronDoorHouseWithPickaxeNeverBreaksDoorOrWalls() {
		try (Rig r = new Rig()) {
			sealedIronDoorHouse(r);
			r.fc.give(1, Items.IRON_PICKAXE, 1);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 0));
			int ticks = r.runUntilDone(600);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[iron-house-pickaxe] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			// 門不通、牆不能拆，但石頭地面和底下的泥土是天然地形：有鎬就從地面底下挖進屋裡
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), out.toString());
			assertEquals(Blocks.IRON_DOOR, r.fc.level.getBlockState(new BlockPos(2, 64, 0)).getBlock());
			for (int x = 2; x <= 7; x++) {
				for (int z = -3; z <= 3; z++) {
					for (int y = 64; y <= 67; y++) {
						boolean wall = x == 2 || x == 7 || z == -3 || z == 3 || y == 67;
						if (!wall || (x == 2 && z == 0 && y <= 65)) continue;
						assertEquals(Blocks.OAK_PLANKS, r.fc.level.getBlockState(new BlockPos(x, y, z)).getBlock(),
							"別人的牆不可挖：" + x + "," + y + "," + z);
					}
				}
			}
		}
	}

	/** 空手掉在三格深的石頭坑裡：不挖哪裡都去不了，這時才徒手慢慢挖出去。 */
	@Test
	void bareHandedInAStonePitDigsOutSlowly() {
		try (Rig r = new Rig()) {
			for (int y = 60; y <= 64; y++) r.fc.floor(-6, -6, 8, 6, y, Blocks.STONE);
			for (int y = 62; y <= 64; y++) r.fc.block(new BlockPos(0, y, 0), Blocks.AIR);
			r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 62.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 65, 0));
			int ticks = r.runUntilDone(6000);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[pit-bare-hand] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "被關在坑裡時要徒手挖出去：" + out);
			assertEquals(new BlockPos(5, 65, 0), r.nav.feet());
		}
	}

	/** 挖開的那一格被上面掉下來的方塊補滿，而那一塊不准尋路拆：不照挖，重算。 */
	/** 算完路、牆挖到一半時，別人在牆的另一面掛上火把：剩下那一格撐著火把，不能再挖。 */
	@Test
	void digStopsWhenATorchIsHungOnTheWallAfterPlanning() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.NETHERRACK : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> st.is(Blocks.NETHERRACK)));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));

			BlockPos upper = new BlockPos(1, 65, 0);
			BlockPos lower = new BlockPos(1, 64, 0);
			BlockPos torch = new BlockPos(2, 64, 0);
			boolean hung = false;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (!hung && r.fc.level.getBlockState(upper).isAir() && r.fc.level.getBlockState(lower).is(Blocks.NETHERRACK)) {
					r.fc.block(torch, Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, Direction.EAST));
					hung = true;
				}
			}
			System.out.printf(Locale.ROOT, "[dig-torch-hung] hung=%s out=%s%n", hung, walk.outcome());
			assertTrue(hung, "應先挖開牆的上半格");
			assertTrue(r.fc.level.getBlockState(lower).is(Blocks.NETHERRACK), "撐著火把的那一格不能挖");
			assertTrue(r.fc.level.getBlockState(torch).is(Blocks.WALL_TORCH), "火把要留著");
			assertNotNull(walk.outcome());
			assertFalse(walk.outcome().reason() == NavOutcome.Reason.ARRIVED, "唯一的路要挖掉撐著火把的那一格，不該抵達：" + walk.outcome());
		}
	}

	@Test
	void digDoesNotBreakAProtectedBlockThatRefillsTheTarget() {
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
					if (dx == 0 && dz == 0) continue;
					var wall = dx == 1 && dz == 0 ? Blocks.NETHERRACK : Blocks.BEDROCK;
					r.fc.block(new BlockPos(dx, 64, dz), wall);
					r.fc.block(new BlockPos(dx, 65, dz), wall);
				}
			}
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.fc.give(1, Items.IRON_SHOVEL, 1);
			r.policyRef.set(digPolicy((x, y, z, st) -> st.is(Blocks.NETHERRACK)));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));

			// 替身世界不模擬落沙：牆的上半格挖開、伺服器也確認之後(下半格還沒挖)，在那一格補上一塊沙，當成上面掉下來的
			BlockPos upper = new BlockPos(1, 65, 0);
			BlockPos lower = new BlockPos(1, 64, 0);
			int airTicks = 0;
			boolean refilled = false;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				airTicks = r.fc.level.getBlockState(upper).isAir() ? airTicks + 1 : 0;
				if (airTicks >= 2 && r.fc.level.getBlockState(lower).is(Blocks.NETHERRACK)) {
					r.fc.block(upper, Blocks.SAND);
					refilled = true;
				}
			}
			System.out.printf(Locale.ROOT, "[dig-refill-protected] refilled=%s sent=%s out=%s%n", refilled, r.fc.sent, walk.outcome());
			assertTrue(refilled, "前提：牆的上半格被挖開過");
			assertNotNull(walk.outcome());
			assertEquals(1, r.fc.sent.stream().filter(sent -> sent.contains("start_break 1, 65, 0")).count(),
				"補進來的沙不准尋路拆，不可以再挖那一格：" + r.fc.sent);
			assertEquals(Blocks.SAND, r.fc.level.getBlockState(upper).getBlock());
		}
	}

	/** 人站在關著的鐵門格裡，開門的壓力板在身後：退回去踩板，門開了再穿過去。 */
	@Test
	void standingInAClosedIronDoorwayStepsBackOntoThePlate() {
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-3, -3, 6, 3, 63, Blocks.STONE);
			for (int z = -3; z <= 3; z++) {
				for (int y = 64; y <= 66; y++) {
					if (z == 0 && y <= 65) continue;
					r.fc.block(new BlockPos(2, y, z), Blocks.OAK_PLANKS);
				}
			}
			// 門板在門格東緣：從西邊進門格不受阻，要往東出去才被擋住
			BlockState lower = Blocks.IRON_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.WEST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
			r.fc.block(new BlockPos(2, 64, 0), lower);
			r.fc.block(new BlockPos(2, 65, 0), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
			r.fc.block(new BlockPos(1, 64, 0), Blocks.STONE_PRESSURE_PLATE);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(2.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 0));
			int ticks = r.runUntilDone(240);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[iron-doorway-start] ticks=%d sent=%s out=%s%n", ticks, r.fc.sent, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "站在關著的鐵門格裡也要出得去：" + out);
			assertEquals(new BlockPos(4, 64, 0), r.nav.feet());
			assertTrue(r.fc.sent.stream().noneMatch(sent -> sent.contains(" use ")), "壓力板鐵門不應按右鍵：" + r.fc.sent);
		}
	}

	private static PathPolicy fullPolicy(PathPolicy.BreakRule breaks) {
		return new PathPolicy(PathRules.FREE, (_, _, _) -> false, breaks, List.of(), Map.of(), List.of(), false);
	}

	@Test
	void pillarUpFromClosedPitMarksPathScaffoldAndCanBreakOwnScaffold() {
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-4, -4, 6, 8, 63, Blocks.STONE);
			// 無門 1×1、3 格高封閉井 (x=0, z=0, y=64..66)
			for (int dy = 0; dy < 3; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dz == 0) continue;
						BlockPos wp = new BlockPos(dx, 64 + dy, dz);
						r.fc.block(wp, Blocks.TUFF);
						r.h.kit.tracker.markOwned(wp, Blocks.TUFF.defaultBlockState());
					}
				}
			}
			r.fc.give(0, Items.DIRT, 16);
			r.policyRef.set(fullPolicy((x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 64, 4));
			int ticks = r.runUntilDone(300);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[place-pillar-pit] ticks=%d pos=(%.2f,%.2f,%.2f) dirt=%d out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(),
				r.fc.player.getInventory().countItem(Items.DIRT), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "無門封閉井應墊土脫困並抵達目標：" + out);
			assertEquals(new BlockPos(0, 64, 4), r.nav.feet());
			String dim = blockagent.game.world.RuleGuard.dim(r.fc.level);
			int placed = 0;
			for (int y = 64; y <= 66; y++) {
				BlockPos sp = new BlockPos(0, y, 0);
				if (r.fc.level.getBlockState(sp).is(Blocks.DIRT)) {
					placed++;
					assertTrue(r.h.ledger.isOwned(dim, sp.asLong()), "墊腳土應入帳為自有");
					assertTrue(r.h.ledger.isPathScaffold(dim, sp.asLong()), "墊腳土應標記為尋路墊腳");
					assertTrue(r.h.kit.guard.canPathBreak(0, y, 0, Blocks.DIRT.defaultBlockState()), "尋路墊腳後續應可拆");
				}
			}
			assertEquals(2, placed, "3 格深井墊出 2 格泥土即可跳出井緣");
			assertFalse(r.h.ledger.isPathScaffold(dim, new BlockPos(1, 64, 0).asLong()), "正式凝灰岩牆不應標為尋路墊腳");
		}
	}

	@Test
	void stepPillarToLedgeBringsScaffoldFromMainInventoryAndKeepsEssentials() {
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			// 重現 goto_brings_scaffold_to_hotbar：基岩走廊內 2 格高石台，快捷列 0..7 生存物資 + 8 木板 + 主背包 9 圓石
			for (int x = -2; x <= 6; x++) {
				for (int y = 63; y <= 69; y++) {
					for (int z = -1; z <= 1; z++) r.fc.block(new BlockPos(x, y, z), Blocks.BEDROCK);
				}
			}
			for (int x = -1; x <= 0; x++) {
				for (int y = 64; y <= 68; y++) r.fc.block(new BlockPos(x, y, 0), Blocks.AIR);
			}
			for (int x = 1; x <= 5; x++) {
				for (int y = 64; y <= 65; y++) r.fc.block(new BlockPos(x, y, 0), Blocks.STONE);
				for (int y = 66; y <= 68; y++) r.fc.block(new BlockPos(x, y, 0), Blocks.AIR);
			}
			net.minecraft.world.item.Item[] essentials = {Items.IRON_PICKAXE, Items.IRON_SWORD, Items.TORCH, Items.COOKED_CHICKEN,
				Items.WATER_BUCKET, Items.BOW, Items.COPPER_TORCH, Items.SHEARS};
			for (int i = 0; i < essentials.length; i++) r.fc.give(i, essentials[i], 1);
			r.fc.give(8, Items.OAK_PLANKS, 1);
			r.fc.give(9, Items.COBBLESTONE, 1);
			r.policyRef.set(fullPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 66, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			var inv = r.fc.player.getInventory();
			System.out.printf(Locale.ROOT, "[place-ledge] ticks=%d pos=(%.2f,%.2f,%.2f) slot8=%s slot9=%s out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(),
				inv.getItem(8), inv.getItem(9), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應從主背包取出圓石墊上 2 格高石台：" + out);
			assertEquals(new BlockPos(5, 66, 0), r.nav.feet());
			for (int i = 0; i < essentials.length; i++) {
				assertTrue(inv.getItem(i).is(essentials[i]), "快捷列生存物資不應被換掉：slot=" + i);
			}
			assertTrue(inv.getItem(9).is(Items.OAK_PLANKS), "應與第 8 格木板交換取出圓石");
			assertTrue(r.fc.level.getBlockState(new BlockPos(0, 64, 0)).is(Blocks.COBBLESTONE)
				|| r.fc.level.getBlockState(new BlockPos(-1, 64, 0)).is(Blocks.COBBLESTONE), "低側應放下圓石");
		}
	}

	@Test
	void bridgeAndFillGapCrossVoidAndNeverStepOnRefusedOrIgnoredBlock() {
		// (A) 兩島相隔 3 格虛空 + serverDelay=3 + 每 2 tick 亂轉視角：搭橋抵達且不掉落
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 3;
			r.fc.floor(-2, -1, 0, 1, 63, Blocks.STONE);
			r.fc.floor(4, -1, 6, 1, 63, Blocks.STONE);
			r.fc.give(0, Items.COBBLESTONE, 16);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 0));
			Random rng = new Random(707);
			int ticks = 0;
			for (; ticks < 300 && r.nav.state().active(); ticks++) {
				if (ticks % 2 == 0) {
					r.fc.player.setYRot(rng.nextFloat() * 360f - 180f);
					r.fc.player.setXRot(rng.nextFloat() * 140f - 70f);
				}
				r.stepOneTick();
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[place-bridge-cam] ticks=%d pos=(%.2f,%.2f,%.2f) left=%d out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(),
				r.fc.player.getInventory().countItem(Items.COBBLESTONE), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "亂轉視角下仍應安全搭橋過虛空：" + out);
			assertEquals(new BlockPos(5, 64, 0), r.nav.feet());
			assertEquals(Blocks.COBBLESTONE, r.fc.level.getBlockState(new BlockPos(1, 63, 0)).getBlock());
			assertEquals(Blocks.COBBLESTONE, r.fc.level.getBlockState(new BlockPos(2, 63, 0)).getBlock());
			assertEquals(Blocks.COBBLESTONE, r.fc.level.getBlockState(new BlockPos(3, 63, 0)).getBlock());
		}

		// (B) 伺服器拒絕放第一格(refuse)：絕不踏出去、絕不放第二格，立刻以執行受阻結案
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 4;
			r.fc.floor(-2, -1, 0, 1, 63, Blocks.STONE);
			r.fc.floor(4, -1, 6, 1, 63, Blocks.STONE);
			r.fc.refuse(new BlockPos(0, 63, 0));
			r.fc.give(0, Items.COBBLESTONE, 16);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(5, 64, 0));
			int ticks = r.runUntilDone(120);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[place-bridge-refused] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.EXECUTION_BLOCKED, out.reason(), "伺服器拒絕放第一格應立刻失敗：" + out);
			assertTrue(r.fc.player.getX() < 1.0 && r.fc.player.getY() >= 63.9, "不得踏出未確認的橋格");
			assertTrue(r.fc.level.getBlockState(new BlockPos(1, 63, 0)).isAir());
			assertTrue(r.fc.level.getBlockState(new BlockPos(2, 63, 0)).isAir(), "絕不接著放第二格");
		}

		// (C) 補 1 格缺口(FILL_GAP_AND_CROSS)
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-1, -1, 0, 1, 63, Blocks.STONE);
			r.fc.floor(2, -1, 4, 1, 63, Blocks.STONE);
			r.fc.give(0, Items.DIRT, 4);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			int ticks = r.runUntilDone(140);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[place-fill-gap] ticks=%d pos=(%.2f,%.2f,%.2f) out=%s%n",
				ticks, r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "應補起 1 格缺口走過對岸：" + out);
			assertEquals(new BlockPos(3, 64, 0), r.nav.feet());
			assertEquals(Blocks.DIRT, r.fc.level.getBlockState(new BlockPos(1, 63, 0)).getBlock());
		}
	}

	@Test
	void ironDoorPassesViaPressurePlateButtonAndLeverWithoutSpendingHeldBlocks() {
		// (A) 壓力板鐵門：站上壓力板開門通過，全程 0 次右鍵點擊
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-3, -3, 6, 3, 63, Blocks.STONE);
			for (int z = -3; z <= 3; z++) {
				for (int y = 64; y <= 66; y++) {
					if (z == 0 && y <= 65) continue;
					r.fc.block(new BlockPos(2, y, z), Blocks.OAK_PLANKS);
				}
			}
			BlockState lower = Blocks.IRON_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.EAST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
			r.fc.block(new BlockPos(2, 64, 0), lower);
			r.fc.block(new BlockPos(2, 65, 0), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
			r.fc.block(new BlockPos(1, 64, 0), Blocks.STONE_PRESSURE_PLATE);
			r.fc.give(0, Items.OAK_PLANKS, 8);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(-1.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 0));
			int ticks = r.runUntilDone(180);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[iron-plate] ticks=%d sent=%s out=%s%n", ticks, r.fc.sent, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "壓力板鐵門應順利通過：" + out);
			assertEquals(new BlockPos(4, 64, 0), r.nav.feet());
			assertTrue(r.fc.sent.stream().noneMatch(s -> s.contains(" use ")), "壓力板鐵門不應按右鍵：" + r.fc.sent);
			assertEquals(8, r.fc.player.getInventory().countItem(Items.OAK_PLANKS), "不應誤放手上的木板");
		}

		// (B) 門外石頭按鈕 + 門內拉桿 + 手持木板 + 每 2 tick 亂轉視角
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-3, -3, 6, 3, 63, Blocks.STONE);
			for (int z = -3; z <= 3; z++) {
				for (int y = 64; y <= 66; y++) {
					if (z == 0 && y <= 65) continue;
					r.fc.block(new BlockPos(2, y, z), Blocks.OAK_PLANKS);
				}
			}
			BlockState lower = Blocks.IRON_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.EAST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
			r.fc.block(new BlockPos(2, 64, 0), lower);
			r.fc.block(new BlockPos(2, 65, 0), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
			r.fc.block(new BlockPos(2, 65, 1), Blocks.STONE_BRICKS);
			r.fc.block(new BlockPos(1, 65, 1), Blocks.STONE_BUTTON.defaultBlockState()
				.setValue(net.minecraft.world.level.block.ButtonBlock.FACE, net.minecraft.world.level.block.state.properties.AttachFace.WALL)
				.setValue(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING, Direction.WEST));
			r.fc.give(0, Items.OAK_PLANKS, 8);
			r.policyRef.set(fullPolicy((x, y, z, st) -> false));
			r.fc.standAt(-1.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(4, 64, 0));
			Random rng = new Random(708);
			int ticks = 0;
			for (; ticks < 200 && r.nav.state().active(); ticks++) {
				if (ticks % 2 == 0) {
					r.fc.player.setYRot(rng.nextFloat() * 360f - 180f);
					r.fc.player.setXRot(rng.nextFloat() * 140f - 70f);
				}
				r.stepOneTick();
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[iron-button-cam] ticks=%d planks=%d sent=%s out=%s%n",
				ticks, r.fc.player.getInventory().countItem(Items.OAK_PLANKS), r.fc.sent, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "亂轉視角下仍應按按鈕通過鐵門：" + out);
			assertEquals(new BlockPos(4, 64, 0), r.nav.feet());
			assertEquals(8, r.fc.player.getInventory().countItem(Items.OAK_PLANKS), "手持木板按按鈕不應消耗木板");
		}
	}

	/** 往下挖途中落腳處消失或變成岩漿：每個 tick 都要重查，條件失效立刻收手不摔落。 */
	@Test
	void digDownAbortsImmediatelyWhenLandingFloorDisappearsOrBecomesLavaMidDig() {
		// (A) 開始挖 (0, 63, 0) 後把 (0, 62, 0) 挖空，底下是 10 格深井(y=53)
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 2, 2, 53, Blocks.STONE);
			for (int y = 54; y <= 65; y++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dz == 0) continue;
						r.fc.block(new BlockPos(dx, y, dz), Blocks.BEDROCK);
					}
				}
			}
			r.fc.block(new BlockPos(0, 63, 0), Blocks.STONE);
			r.fc.block(new BlockPos(0, 62, 0), Blocks.STONE);
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.policyRef.set(digPolicy((_, _, _, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 63, 0));
			boolean removedFloor = false;
			for (int i = 0; i < 120 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (!removedFloor && r.fc.sent.stream().anyMatch(s -> s.contains("start_break 0, 63, 0"))) {
					r.fc.block(new BlockPos(0, 62, 0), Blocks.AIR);
					removedFloor = true;
				}
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-down-floor-gone] removed=%s y=%.2f block63=%s sent=%s out=%s%n",
				removedFloor, r.fc.player.getY(), r.fc.level.getBlockState(new BlockPos(0, 63, 0)), r.fc.sent, out);
			assertTrue(removedFloor, "前提：已開始挖腳下方塊 (0, 63, 0)");
			assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(0, 63, 0)).getBlock(),
				"落腳處消失後應立即中止挖掘，不得挖穿腳下石頭");
			assertTrue(r.fc.player.getY() >= 63.9, "玩家不可掉入深坑：y=" + r.fc.player.getY());
			assertNotNull(out);
			assertNotEquals(NavOutcome.Reason.ARRIVED, out.reason(), "落腳處消失後不該回報抵達：" + out);
		}

		// (B) 開始挖 (0, 63, 0) 後把落腳格 (0, 62, 0) 換成岩漿
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 2, 2, 61, Blocks.BEDROCK);
			for (int y = 62; y <= 65; y++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dz == 0) continue;
						r.fc.block(new BlockPos(dx, y, dz), Blocks.BEDROCK);
					}
				}
			}
			r.fc.block(new BlockPos(0, 63, 0), Blocks.STONE);
			r.fc.block(new BlockPos(0, 62, 0), Blocks.STONE);
			r.fc.give(0, Items.IRON_PICKAXE, 1);
			r.policyRef.set(digPolicy((_, _, _, st) -> r.h.kit.guard.isNatural(st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 63, 0));
			boolean turnedLava = false;
			for (int i = 0; i < 120 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (!turnedLava && r.fc.sent.stream().anyMatch(s -> s.contains("start_break 0, 63, 0"))) {
					r.fc.block(new BlockPos(0, 62, 0), Blocks.LAVA);
					turnedLava = true;
				}
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-down-floor-lava] turned=%s y=%.2f block63=%s out=%s%n",
				turnedLava, r.fc.player.getY(), r.fc.level.getBlockState(new BlockPos(0, 63, 0)), out);
			assertTrue(turnedLava, "前提：已開始挖腳下方塊 (0, 63, 0)");
			assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(0, 63, 0)).getBlock(),
				"落腳處變成岩漿後應立即中止挖掘");
			assertTrue(r.fc.player.getY() >= 63.9, "玩家不可掉入岩漿：y=" + r.fc.player.getY());
			assertNotNull(out);
			assertNotEquals(NavOutcome.Reason.ARRIVED, out.reason(), "落腳處變成岩漿後不該回報抵達：" + out);
		}
	}

	/** 墊高挖頭頂方塊前與途中，方塊換成正式建材(canPathBreak=false)：不得開挖也不得繼續挖完。 */
	@Test
	void pillarOverheadDigAbortsWhenTargetBecomesProtectedFormalBlock() {
		// (A) 路線採用後(墊第一格前)把頭頂可挖地獄石換成受保護的自有凝灰岩
		try (Rig r = new Rig()) {
			r.fc.serverDelay = 2;
			r.fc.floor(-2, -2, 2, 2, 63, Blocks.BEDROCK);
			for (int y = 64; y <= 68; y++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dz == 0) continue;
						r.fc.block(new BlockPos(dx, y, dz), Blocks.BEDROCK);
					}
				}
			}
			BlockPos overhead = new BlockPos(0, 67, 0);
			r.fc.block(overhead, Blocks.NETHERRACK);
			r.fc.give(0, Items.DIRT, 16);
			r.fc.give(1, Items.IRON_PICKAXE, 1);
			r.policyRef.set(fullPolicy((x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 66, 0));
			boolean swapped = false;
			for (int i = 0; i < 200 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (!swapped && r.nav.routesAdopted() > 0) {
					r.fc.block(overhead, Blocks.TUFF);
					r.h.kit.tracker.markOwned(overhead, Blocks.TUFF.defaultBlockState());
					assertFalse(r.h.kit.guard.canPathBreak(0, 67, 0, Blocks.TUFF.defaultBlockState()),
						"前提：凝灰岩已登記為正式建材，不可被尋路拆除");
					swapped = true;
				}
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[pillar-overhead-protected] swapped=%s block=%s sent=%s out=%s%n",
				swapped, r.fc.level.getBlockState(overhead), r.fc.sent, out);
			assertTrue(swapped, "前提：路線採用後已將頭頂換成受保護的凝灰岩");
			assertEquals(Blocks.TUFF, r.fc.level.getBlockState(overhead).getBlock(),
				"墊高時絕不可拆除受保護的正式建材");
			assertTrue(r.fc.sent.stream().noneMatch(s -> s.contains("start_break 0, 67, 0")),
				"不可對受保護的頭頂建材送出開挖：" + r.fc.sent);
			assertNotNull(out);
			assertNotEquals(NavOutcome.Reason.ARRIVED, out.reason(), "受保護建材擋路時不可抵達：" + out);
		}

		// (B) 已經開始挖頭頂石頭後，於挖掘途中將該格登記為受保護正式建材：立刻收手不挖完
		try (Rig r = new Rig()) {
			r.fc.floor(-2, -2, 2, 2, 63, Blocks.BEDROCK);
			for (int y = 64; y <= 67; y++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dz == 0) continue;
						r.fc.block(new BlockPos(dx, y, dz), Blocks.BEDROCK);
					}
				}
			}
			BlockPos overhead = new BlockPos(0, 66, 0);
			r.fc.block(overhead, Blocks.STONE);
			r.fc.give(0, Items.DIRT, 16);
			r.fc.give(1, Items.IRON_PICKAXE, 1);
			r.policyRef.set(fullPolicy((x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st)));
			r.fc.standAt(0.5, 64.0, 0.5);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(0, 65, 0));
			boolean protectedMidDig = false;
			for (int i = 0; i < 120 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (!protectedMidDig && r.fc.sent.stream().anyMatch(s -> s.contains("start_break 0, 66, 0"))) {
					r.fc.block(overhead, Blocks.TUFF);
					r.h.kit.tracker.markOwned(overhead, Blocks.TUFF.defaultBlockState());
					protectedMidDig = true;
				}
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[pillar-overhead-mid-dig] protected=%s block=%s out=%s%n",
				protectedMidDig, r.fc.level.getBlockState(overhead), out);
			assertTrue(protectedMidDig, "前提：已開始挖頭頂方塊 (0, 66, 0)");
			assertEquals(Blocks.TUFF, r.fc.level.getBlockState(overhead).getBlock(),
				"挖掘途中轉為受保護建材後應立即中止，不得挖完");
			assertNotNull(out);
			assertNotEquals(NavOutcome.Reason.ARRIVED, out.reason(), "頭頂受保護建材擋路時不可抵達：" + out);
		}
	}

	/** 兩道 241 格長牆夾住起點：左右牆後目標各自都要搜尋數個 tick 才能繞過。 */
	private static void twoLongWalls(FakeClient fc) {
		fc.floor(-24, -126, 24, 126, 63, Blocks.STONE);
		for (int z = -120; z <= 120; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
			fc.block(new BlockPos(-10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(-10, 65, z), Blocks.STONE);
		}
	}

	/**
	 * 搜尋期間連續把目標換到完全不同的方向：
	 * (A) 具座標的目標應立即捨棄不相關的舊搜尋並直接走到最新目標 (0, 64, 3)；
	 * (B) 非單點目標連續兩次算出對新目標沒用的結果時，不採用往錯方向繞牆的路線，再替最新的目標搜一次並走到；
	 * (C) 連最後那一次也在途中換了目標、結果仍然沒有用，才以路徑失效交還呼叫端。
	 */
	@Test
	void repeatedTargetSwitchesNeverAdoptStaleWrongDirectionRoute() {
		// 先量一次繞過單側長牆的搜尋需要幾個 tick，確保後續換目標都落在搜尋進行中
		int wallSearchTicks = -1;
		try (Rig r = new Rig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 1; i <= 200 && wallSearchTicks < 0; i++) {
				r.stepOneTick();
				if (r.nav.routesAdopted() > 0) wallSearchTicks = i;
			}
			assertTrue(wallSearchTicks > Walk.REPATH_TICKS,
				"前提：繞長牆搜尋要超過 Walk.REPATH_TICKS tick：" + wallSearchTicks);
		}

		// (A) 依序下達三個目標：右牆後 → 左牆後 → 正前方三格 (0, 64, 3)
		try (Rig r = new Rig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：第一次換目標時搜尋尚未完成");

			r.startAsTask(walk, new Goal.Block(-16, 64, 0));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：第二次換目標時左牆搜尋尚未完成");

			r.startAsTask(walk, new Goal.Block(0, 64, 3));
			double maxAbsX = 0.0;
			double maxZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxZ = Math.max(maxZ, r.fc.player.getZ());
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-3-goals] ticks=%d routes=%d maxAbsX=%.2f maxZ=%.2f pos=(%.2f,%.2f) out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxZ, r.fc.player.getX(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "換成正前方三格後應直接抵達：" + out);
			assertEquals(new BlockPos(0, 64, 3), r.nav.feet());
			assertTrue(maxAbsX < 1.5 && maxZ <= 4.5,
				"絕不可走上往左牆繞路的過期路線：maxAbsX=" + maxAbsX + " maxZ=" + maxZ);
		}

		// (B) 用 Goal.AnyOf 讓進行中的搜尋留到算完，連續兩次算出對新目標沒用的結果：
		// 不採用往錯方向繞牆的路線，再替最新的目標搜最後一次，走到正前方三格
		try (Rig r = new Rig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			// 第 1 次換目標：右牆後 → 左牆後(右牆搜尋算完後會觸發第 1 次重搜)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(-16, 64, 0))));
			// 多等 2 tick 確保第一次過期重搜已經啟動，第二次換目標才落在第二輪搜尋期間
			int waitUntilSecondSearch = wallSearchTicks - Walk.REPATH_TICKS + 2;
			for (int i = 0; i < waitUntilSecondSearch; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：右牆搜尋結果過期未採用，正重搜左牆");

			// 第 2 次換目標：左牆後 → 正前方三格 (0, 64, 3)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(0, 64, 3))));
			double maxAbsX = 0.0;
			double maxZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxZ = Math.max(maxZ, r.fc.player.getZ());
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-latest-goal] ticks=%d routes=%d maxAbsX=%.2f maxZ=%.2f out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxZ, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "最新的目標就在正前方三格，應該替它搜一次並走到：" + out);
			assertEquals(new BlockPos(0, 64, 3), r.nav.feet());
			assertEquals(1, r.nav.routesAdopted(), "只採用替最新目標算的那一條路線");
			assertTrue(maxAbsX < 1.5 && maxZ <= 4.5,
				"不可走上往左右牆繞路的過期路線：maxAbsX=" + maxAbsX + " maxZ=" + maxZ);
		}

		// (C) 替最新目標搜的最後一次途中目標又換、結果仍然沒有用：交還呼叫端，一步都不往錯的方向走
		try (Rig r = new Rig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(-16, 64, 0))));
			for (int i = 0; i < wallSearchTicks - Walk.REPATH_TICKS + 2; i++) r.stepOneTick();
			// 第 2 次換目標：左牆後 → 又回到右牆後(左牆搜尋算完後觸發第 2 次、也是最後一次重搜)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < wallSearchTicks; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：左牆搜尋結果過期未採用，正替右牆搜最後一次");

			// 第 3 次換目標落在最後一次搜尋途中
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(0, 64, 3))));
			double maxAbsX = 0.0;
			double maxAbsZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxAbsZ = Math.max(maxAbsZ, Math.abs(r.fc.player.getZ() - 0.5));
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-stale-cap] ticks=%d routes=%d maxAbsX=%.2f maxAbsZ=%.2f out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxAbsZ, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.PATH_INVALIDATED, out.reason(),
				"最後一次搜尋的結果對又換過的目標沒有用，應拒絕並交還呼叫端：" + out);
			assertEquals(0, r.nav.routesAdopted(), "不可採用朝舊目標繞牆的路線");
			assertTrue(maxAbsX < 1.0 && maxAbsZ < 1.0,
				"拒絕過期路線時不應朝錯誤方向移動：maxAbsX=" + maxAbsX + " maxAbsZ=" + maxAbsZ);
		}
	}
}
