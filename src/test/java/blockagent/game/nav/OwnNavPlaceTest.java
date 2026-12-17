package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.fake.FakeClient;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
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

/**
 * 離線執行器的放置(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：原地墊高、
 * 墊到台階上、架橋與填坑、壓力板/按鈕/拉桿開鐵門、墊高挖頭頂時方塊換成正式建材。
 */
class OwnNavPlaceTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	private static PathPolicy fullPolicy(PathPolicy.BreakRule breaks) {
		return new PathPolicy(PathRules.FREE, (_, _, _) -> false, breaks, List.of(), Map.of(), List.of(), false);
	}

	@Test
	void pillarUpFromClosedPitMarksPathScaffoldAndCanBreakOwnScaffold() {
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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

	/** 墊高挖頭頂方塊前與途中，方塊換成正式建材(canPathBreak=false)：不得開挖也不得繼續挖完。 */
	@Test
	void pillarOverheadDigAbortsWhenTargetBecomesProtectedFormalBlock() {
		// (A) 路線採用後(墊第一格前)把頭頂可挖地獄石換成受保護的自有凝灰岩
		try (NavRig r = new NavRig()) {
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
		try (NavRig r = new NavRig()) {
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
}
