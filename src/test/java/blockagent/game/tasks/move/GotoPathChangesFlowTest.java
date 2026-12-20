package blockagent.game.tasks.move;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import blockagent.Vanilla;
import blockagent.core.result.ToolResult;
import blockagent.game.Fmt;
import blockagent.game.act.Moves;
import blockagent.game.nav.Goals;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code goto} 用正式導航走完時回報沿路改了世界什麼(R169)：墊腳放了幾格({@code placed})、挖掉幾格原本就在的方塊({@code dug})、
 * 放的還留著哪幾格({@code scaffold_left})，數字要和伺服器的世界一致；走不到而失敗時已經挖了的也要回報；沒改世界時不多出這些欄位。
 * 伺服器晚 2 tick 回應，回報只算伺服器回送確認的挖放。
 */
class GotoPathChangesFlowTest {
	private static final int SERVER_DELAY = 2;
	private static final int FEET = 64;

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	/** 回報裡 {@code key=N} 的數字；沒有這個欄位回 0。 */
	private static int count(String text, String key) {
		Matcher m = Pattern.compile(" " + key + "=(\\d+)").matcher(text);
		return m.find() ? Integer.parseInt(m.group(1)) : 0;
	}

	/** 3 格深、四周與井底是基岩的 1x1 井(腳在 y=64)，井外是石頭地面：不墊腳出不去，也沒有能挖的方塊。 */
	private static void bedrockPit(GotoRig r) {
		r.fc.floor(-4, -4, 6, 8, FEET - 1, Blocks.STONE);
		r.fc.block(new BlockPos(0, FEET - 1, 0), Blocks.BEDROCK);
		for (int dy = 0; dy < 3; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx != 0 || dz != 0) r.fc.block(new BlockPos(dx, FEET + dy, dz), Blocks.BEDROCK);
				}
			}
		}
	}

	/**
	 * 東西向的基岩走廊(z=0、腳在 y=64，地板、屋頂、兩側與西端都是基岩)，{@code x=wallFrom..wallTo} 各有一層 2 格高的泥土牆擋著：
	 * 不挖穿泥土走不到東邊。
	 */
	private static void corridorWithDirtWall(GotoRig r, int wallFrom, int wallTo) {
		for (int x = -2; x <= 7; x++) {
			for (int z = -1; z <= 1; z++) {
				r.fc.block(new BlockPos(x, FEET - 1, z), Blocks.BEDROCK);
				r.fc.block(new BlockPos(x, FEET + 2, z), Blocks.BEDROCK);
				for (int y = FEET; y <= FEET + 1; y++) {
					boolean wall = z != 0 || x == -2;
					r.fc.block(new BlockPos(x, y, z), wall ? Blocks.BEDROCK : x >= wallFrom && x <= wallTo ? Blocks.DIRT : Blocks.AIR);
				}
			}
		}
		r.fc.give(0, Items.IRON_SHOVEL, 1);
	}

	@Test
	void pillarsOutOfAPitAndReportsWhatItPutDown() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			bedrockPit(r);
			r.fc.give(0, Items.DIRT, 16);
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			BlockPos target = new BlockPos(0, FEET, 4);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_done") && end.contains("arrived=0,64,4"), end);
			List<String> standing = new ArrayList<>();
			for (int y = FEET; y <= FEET + 2; y++) {
				BlockPos cell = new BlockPos(0, y, 0);
				if (r.fc.serverBlock(cell).is(Blocks.DIRT)) standing.add(Fmt.pos(cell));
			}
			assertFalse(standing.isEmpty(), "不墊腳出不了井：" + end);
			int used = 16 - r.fc.player.getInventory().countItem(Items.DIRT);
			assertEquals(used, count(end, "placed"), "放了幾格照背包少掉的泥土：" + end);
			assertTrue(end.contains(" scaffold_left=" + String.join(";", standing) + " "), "留下的照伺服器上還在的泥土：" + standing + " " + end);
			assertFalse(end.contains(" dug="), "沒有挖東西：" + end);
		}
	}

	@Test
	void digsThroughAWallAndReportsWhatItBroke() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			corridorWithDirtWall(r, 2, 2);
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			BlockPos target = new BlockPos(5, FEET, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_done") && end.contains("arrived=5,64,0"), end);
			assertTrue(r.fc.serverBlock(new BlockPos(2, FEET, 0)).isAir() && r.fc.serverBlock(new BlockPos(2, FEET + 1, 0)).isAir(), "泥土牆挖穿");
			assertEquals(2, count(end, "dug"), end);
			assertFalse(end.contains(" placed=") || end.contains(" scaffold_left="), "沒有放東西：" + end);
		}
	}

	/**
	 * 伺服器落後：牆的兩格都在 ack 之後幾個 tick 才挖掉(原版的延後挖)。不當成伺服器拒絕，照樣走到，
	 * 晚到的空氣也算挖掉(dug=2)。
	 */
	@Test
	void aWallTheServerBreaksAFewTicksLateIsStillDugThrough() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			corridorWithDirtWall(r, 2, 2);
			r.fc.delaysDestroy(new BlockPos(2, FEET, 0), 6);
			r.fc.delaysDestroy(new BlockPos(2, FEET + 1, 0), 6);
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			BlockPos target = new BlockPos(5, FEET, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_done") && end.contains("arrived=5,64,0"), end);
			assertEquals(2, count(end, "dug"), end);
		}
	}

	/** 兩層泥土牆，伺服器不准挖第二層：走不到而失敗，第一層已經挖掉的照樣回報，被放回的第二層不算。 */
	@Test
	void reportsWhatItBrokeWhenItGivesUp() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			corridorWithDirtWall(r, 2, 3);
			r.fc.refuse(new BlockPos(3, FEET, 0));
			r.fc.refuse(new BlockPos(3, FEET + 1, 0));
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			BlockPos target = new BlockPos(6, FEET, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_failed") && end.contains("code=PATH_BLOCKED"), end);
			assertTrue(r.fc.serverBlock(new BlockPos(2, FEET, 0)).isAir() && r.fc.serverBlock(new BlockPos(2, FEET + 1, 0)).isAir(), "第一層挖穿");
			assertTrue(r.fc.serverBlock(new BlockPos(3, FEET, 0)).is(Blocks.DIRT) && r.fc.serverBlock(new BlockPos(3, FEET + 1, 0)).is(Blocks.DIRT), "第二層還在");
			assertEquals(2, count(end, "dug"), end);
		}
	}

	/**
	 * 走到一半，滅火反射把路旁的一撮火打滅(堡壘驗收第 2 條：走既有的路時回報 {@code dug=1})：反射不暫停任務，
	 * 打滅的火照樣不算挖掉方塊，地形沒變。
	 */
	@Test
	void aFirePutOutOnTheWayIsNotCountedAsDug() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			r.fc.floor(-4, -4, 16, 4, FEET - 1, Blocks.NETHERRACK);
			BlockPos fire = new BlockPos(6, FEET, 2);
			r.fc.block(fire, Blocks.FIRE);
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			Runnable nav = r.h.afterTasks;
			boolean[] snuffed = {false};
			r.h.afterTasks = () -> {
				nav.run();
				if (!snuffed[0] && r.fc.player.getX() >= 5) snuffed[0] = Moves.extinguishOne(r.fc.mc, List.of(fire), false) != null;
			};
			BlockPos target = new BlockPos(12, FEET, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(snuffed[0] && r.fc.serverBlock(fire).isAir(), "火打滅了");
			assertTrue(end.startsWith("task_done") && end.contains("arrived=12,64,0"), end);
			assertFalse(end.contains(" dug="), "打滅火不算挖掉：" + end);
		}
	}

	@Test
	void flatWalkReportsNoChanges() {
		try (GotoRig r = new GotoRig()) {
			r.fc.serverDelay = SERVER_DELAY;
			r.fc.floor(-4, -4, 16, 4, FEET - 1, Blocks.STONE);
			r.fc.give(0, Items.DIRT, 16);
			r.breaks = (x, y, z, st) -> r.h.kit.guard.canPathBreak(x, y, z, st);
			r.fc.standAt(0.5, FEET, 0.5);
			BlockPos target = new BlockPos(12, FEET, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), Fmt.pos(target), target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_done") && end.contains("arrived=12,64,0"), end);
			assertFalse(end.contains(" placed=") || end.contains(" dug=") || end.contains(" scaffold_left="), end);
		}
	}
}
