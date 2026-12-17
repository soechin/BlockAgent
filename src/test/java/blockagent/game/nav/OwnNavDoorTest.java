package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.body.Channel;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.game.act.Moves;
import blockagent.fake.FakeClient;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static blockagent.game.nav.NavRig.placeDoor;

/**
 * 離線執行器的門(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：偏離中線過門、穿過自己點開的門後回頭關上、
 * 壓力板木門、邊吃邊走遇門讓出、暫停中確認不重送、任務/反射身分、導航瞄準不取消自己的路、每兩 tick 亂轉視角、伺服器拒開的門、站在關著的鐵門格退回踩板。
 */
class OwnNavDoorTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	// ---- 偏離中線過門(開門狀態 0.0125 格餘裕 + 關門狀態木門 + 柵欄門) ----

	@Test
	void offCenterDoorwayEntryClearsOpenLeafAndClosedDoorAndFenceGate() {
		try (NavRig r = new NavRig()) {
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

	// ---- 穿過自己點開的門後回頭關上(DoorClosing 的各條件) ----

	/** 南北向一道柵欄(x = {@code gx}、y = 64)，z = 0 是朝東的柵欄門；地板只鋪到柵欄兩端，繞不過去。 */
	private static BlockPos fenceWithGate(NavRig r, int gx, boolean open) {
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

	private static boolean gateOpen(NavRig r, BlockPos g) {
		return r.fc.level.getBlockState(g).getValue(FenceGateBlock.OPEN);
	}

	/** 送出過幾次對這一格按右鍵。 */
	private static long clicksOn(NavRig r, BlockPos pos) {
		String at = " on " + pos.toShortString() + " ";
		return r.fc.sent.stream().filter(s -> s.contains(" use ") && s.contains(at)).count();
	}

	/** 從柵欄門西邊走到東邊 x = 9；{@code everyTick} 在每個 tick 之前跑。 */
	private static NavOutcome walkThroughGate(NavRig r, boolean asTask, Runnable everyTick) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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

	// ---- 壓力板木門：等紅石開門不搶點右鍵 ----

	@Test
	void pressurePlateDoorWaitsForRedstoneWithoutClicking() {
		try (NavRig r = new NavRig()) {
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

	// ---- 進食與純走路並行，遇關門立刻讓出不轉頭不點擊不失敗，交還後重算抵達 ----

	@Test
	void eatWhileWalkingYieldsAtClosedDoorWithoutClickingOrFailingThenResumes() {
		try (NavRig r = new NavRig()) {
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

	// ---- 暫停期間收到的伺服器確認，恢復後不重送 ----

	@Test
	void confirmationArrivingDuringPauseDoesNotResendClickOnResume() {
		try (NavRig r = new NavRig()) {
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

	// ---- 狩獵任務 vs 自衛反射身分 ----

	@Test
	void taskIdentityPreemptedWhileReflexIdentityProceeds() {
		try (NavRig r = new NavRig()) {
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

	// ---- 導航瞄準不取消自己的路 vs 外部 Moves.lookAt 停走 vs 舊版本不得再出手 ----

	@Test
	void navAimPreservesOwnRouteExternalAimStopsRouteAndStaleVersionRefused() {
		try (NavRig r = new NavRig()) {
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

	// ---- 每兩個 tick 之間亂轉視角，開木門與柵欄門仍點準預期格子 ----

	@Test
	void randomCameraRotationEveryTwoTicksStillClicksExactDoorAndGate() {
		try (NavRig r = new NavRig()) {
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

	// ---- 開門等伺服器回覆、停下不多走一步、走近時重查危險、禁停格與龍息的傾印 ----

	@Test
	void doorRefusedByServerIsNeverWalkedIntoOnTheClientPrediction() {
		try (NavRig r = new NavRig()) {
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

	/** 人站在關著的鐵門格裡，開門的壓力板在身後：退回去踩板，門開了再穿過去。 */
	@Test
	void standingInAClosedIronDoorwayStepsBackOntoThePlate() {
		try (NavRig r = new NavRig()) {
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
			r.policyRef.set(new PathPolicy(PathRules.FREE, (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false));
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
}
