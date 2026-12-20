package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.fake.FakeClient;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static blockagent.game.nav.NavRig.placeDoor;

/**
 * 離線執行器的挖掘(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：只挖不放的水平挖、削一格、往上挖階梯、往下挖、
 * 伺服器確認與亂轉視角、塌方隧道、封死的鐵門屋、空手挖出石坑、計畫後才出現的火把與補回的方塊、往下挖途中落腳處消失。
 */
class OwnNavDigTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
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
			try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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

	/** 東側兩格高的牆、其餘三面與屋頂是基岩：只能挖穿牆走到 (3,64,0)。 */
	private static void walledIn(NavRig r, net.minecraft.world.level.block.Block wall) {
		r.fc.floor(-2, -2, 6, 2, 63, Blocks.STONE);
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				r.fc.block(new BlockPos(dx, 66, dz), Blocks.BEDROCK);
				if (dx == 0 && dz == 0) continue;
				var block = dx == 1 && dz == 0 ? wall : Blocks.BEDROCK;
				r.fc.block(new BlockPos(dx, 64, dz), block);
				r.fc.block(new BlockPos(dx, 65, dz), block);
			}
		}
		r.policyRef.set(digPolicy((x, y, z, st) -> r.h.kit.guard.isNatural(st)));
		r.fc.standAt(0.5, 64.0, 0.5);
	}

	/**
	 * 伺服器落後：停手那一下到伺服器時它數的進度不到 0.7，先回 ack、方塊留著，幾個 tick 後才挖掉(原版的延後挖)。
	 * ack 時客戶端看到牆又回來，不能當成伺服器拒絕；等到空氣回來就接著走到。
	 */
	@Test
	void digWaitsOutTheServersDelayedDestroyInsteadOfCallingItRefused() {
		try (NavRig r = new NavRig()) {
			walledIn(r, Blocks.NETHERRACK);
			r.fc.delaysDestroy(new BlockPos(1, 64, 0), 6);
			r.fc.delaysDestroy(new BlockPos(1, 65, 0), 6);
			r.fc.give(0, Items.IRON_PICKAXE, 1);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			int ticks = r.runUntilDone(200);
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-delayed] ticks=%d out=%s sent=%s%n", ticks, out, r.fc.sent);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "伺服器晚幾個 tick 才挖掉不是拒絕：" + out);
			assertEquals(new BlockPos(3, 64, 0), r.nav.feet());
			assertTrue(r.fc.serverBlock(new BlockPos(1, 64, 0)).isAir() && r.fc.serverBlock(new BlockPos(1, 65, 0)).isAir());
			assertEquals(2, r.fc.sent.stream().filter(op -> op.contains("start_break")).count(), "每格只挖一次：" + r.fc.sent);
		}
	}

	/**
	 * 伺服器真的不讓挖：ack 回來方塊還在，先等過延後挖的時間(這一格用手上的工具完整挖一次的 tick 數)，
	 * 還在才判成拒絕；結果和立刻判拒絕一樣，不踏進去、不重挖。
	 */
	@Test
	void digCallsARefusalOnlyAfterTheDelayedDestroyCouldHaveHappened() {
		try (NavRig r = new NavRig()) {
			walledIn(r, Blocks.STONE);
			BlockPos refused = new BlockPos(1, 65, 0);
			r.fc.refuse(refused);
			r.fc.give(0, Items.STONE_PICKAXE, 1);

			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(3, 64, 0));
			r.runUntilDone(400);
			long concluded = r.h.tick;
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[dig-refused-wait] tick=%d out=%s sent=%s%n", concluded, out, r.fc.sent);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.EXECUTION_BLOCKED, out.reason(), out.toString());
			assertTrue(out.detail().contains("break_refused_by_server"), out.toString());
			assertTrue(r.fc.player.getX() < 1.0, "伺服器退回的方塊前不應往前踏出");
			assertEquals(1, r.fc.sent.stream().filter(op -> op.contains("start_break " + refused.toShortString())).count(), "不重挖：" + r.fc.sent);
			long stop = r.fc.sent.stream().filter(op -> op.contains("stop_break " + refused.toShortString()))
				.mapToLong(op -> Long.parseLong(op.substring(1, op.indexOf(' ')))).findFirst().orElseThrow();
			long acked = stop + r.fc.serverDelay;
			int digTicks = (int) Math.ceil(1 / Blocks.STONE.defaultBlockState().getDestroyProgress(r.fc.player, r.fc.level, refused));
			int waited = digTicks + OwnershipTracker.DELAYED_DESTROY_SLACK_TICKS;
			assertTrue(concluded - acked >= waited, "ack 後至少等 " + waited + " tick 才判拒絕：ack=" + acked + " 結案=" + concluded);
		}
	}

	@Test
	void digInCollapsedMineTunnelClearsOnlyCollapseAndPreservesStorageFloor() {
		try (NavRig r = new NavRig()) {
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
	 * GotoGameTest.goto_iron_door_switches 後半的佈置：沒有開關的鐵門、別人的木板牆、石頭地面底下是泥土。
	 * 平地比受困判定看的範圍大，人在屋外不算被關住。
	 */
	private static void sealedIronDoorHouse(NavRig r) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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

	/** 往下挖途中落腳處消失或變成岩漿：每個 tick 都要重查，條件失效立刻收手不摔落。 */
	@Test
	void digDownAbortsImmediatelyWhenLandingFloorDisappearsOrBecomesLavaMidDig() {
		// (A) 開始挖 (0, 63, 0) 後把 (0, 62, 0) 挖空，底下是 10 格深井(y=53)
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
}
