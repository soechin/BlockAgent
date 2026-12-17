package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.body.Channel;
import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.SearchDump;
import blockagent.core.nav.SearchResult;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.step.StepHost;
import blockagent.game.step.WalkTo;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.tasks.move.GotoTask;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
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
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 離線執行器的走路(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：基本移動、斜走牆角、上下台階、墜落、低天花板樓梯、
 * 游泳上岸、梯子與藤蔓、起點不是可站格、被推離路線、Walk 帶原因結果與 WalkTo 立即結案、等效 PathPolicy 不中斷搜尋、
 * 實體阻擋短暫懲罰、Task.start 守衛、失敗傾印重播、墜落中停下。
 */
class OwnNavWalkTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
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

	// ---- 基本移動、斜走、上下台階、墜落 ----

	@Test
	void basicWalkDiagonalStepUpStepDownAndFall() {
		try (NavRig r = new NavRig()) {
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

	// ---- 低天花板樓梯(對照 FakeWalking，不撞頭不拆頂) ----

	@Test
	void lowCeilingStairsClimbsSmoothlyWithoutBreakingCeiling() {
		try (NavRig r = new NavRig()) {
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

	// ---- 斜走牆角：寬敞時斜走，窄縫時繞過不撞角 ----

	@Test
	void diagonalCornerWideVsNarrowClearsWithoutSnagging() {
		try (NavRig r = new NavRig()) {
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

	// ---- Walk 帶原因結果、WalkTo 立即結案(不等 40 tick)、換目標不收到舊失敗 ----

	@Test
	void walkOutcomeDeliversReasonImmediatelyToWalkToAndClearsOnNewGoal() {
		try (NavRig r = new NavRig()) {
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

	// ---- 連續換上等效 PathPolicy 不會中斷進行中的搜尋 ----

	@Test
	void equivalentPolicyRefreshDoesNotRestartActiveSearch() {
		try (NavRig r = new NavRig()) {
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

	// ---- 實體阻擋門口時施加短暫懲罰重算改走替代通道 ----

	@Test
	void entityBlockingNarrowGapAddsTransientPenaltyAndReroutes() {
		try (NavRig r = new NavRig()) {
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

	// ---- 守衛測試：Task.start 不啟動導航 ----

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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig(new NavTrace(dir, Runnable::run))) {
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

	@Test
	void stopWhileFallingEndsAtLandingWithoutStartingTheNextStep() {
		Map<MoveKind, StepDriver> drivers = new EnumMap<>(OwnNav.defaultDrivers());
		CountingDriver walking = new CountingDriver(drivers.get(MoveKind.WALK));
		drivers.put(MoveKind.WALK, walking);
		try (NavRig r = new NavRig(new NavTrace(null), drivers)) {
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
}
