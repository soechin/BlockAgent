package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.core.body.Channel;
import blockagent.game.act.Facing;
import blockagent.game.scan.BuildTarget;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link BuildTask} 與 {@link PlaceTask} 不進遊戲從開工跑到結案：石地上一格要拆、要放或要清的方塊，玩家站在搆得到的地方。
 * 世界與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡的案例是伺服器不接受或不回應的佈置。清場、拆舊設計與拆鷹架等那一格的伺服器回送才計數，案例驗回報、完成後的動作與交接；
 * 放置的案例(docs/REVIEW.md R153、R154)任務現在照客戶端的預測回報，修好前只驗伺服器那邊的事實，不驗回報。
 */
class BuildTaskFlowTest {
	private static final BlockPos P = new BlockPos(2, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static TaskHarness h;
	private static FakeClient c;

	private static void site() {
		h = new TaskHarness();
		c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
	}

	private static Event run(Task task, int limit) {
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		h.ticks(c.serverDelay);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		return ended.getFirst();
	}

	/** 自己蓋的一塊木板，拆除模式(沒有要蓋的格子)把它拆掉；{@code completed} 記下完成後的動作(正式程式在這裡刪藍圖紀錄)有沒有跑。 */
	private static BuildTask demolition(boolean[] completed) {
		c.block(P, Blocks.OAK_PLANKS);
		h.kit.tracker.markOwned(P, Blocks.OAK_PLANKS.defaultBlockState());
		return new BuildTask(h.kit, "remove_blueprint", "x", P, P, Map.of(), Map.of(P, Blocks.OAK_PLANKS.defaultBlockState()),
			Set.of(P), Map.of(), Set.of()).onComplete("demolished", () -> completed[0] = true);
	}

	/**
	 * 拆掉自己蓋的舊設計，伺服器不讓挖：木板在兩邊都還在。照伺服器的回送回報沒拆掉(不算 {@code demolished})，完成後的動作不跑，
	 * 所以藍圖紀錄留著。判斷只看那一格的回送，不看所有權帳本(R102 修好與否結果一樣)。
	 */
	@Test
	void demolishingABlockTheServerPutsBackLeavesItInPlace() {
		site();
		c.refuse(P);
		boolean[] completed = {false};

		Event done = run(demolition(completed), 600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("result=unfinished not_cleared=2,64,0:server_refused"), done.text());
		assertFalse(done.text().contains("demolished="), done.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).is(Blocks.OAK_PLANKS));
		assertTrue(c.clientBlock(P).is(Blocks.OAK_PLANKS));
		assertFalse(completed[0], "伺服器放回的木板還在，完成後的動作不跑");
	}

	/** 伺服器對拆除一直不回應(沒有方塊更新也沒有 ack)：客戶端留著預測的空氣，但等到期限沒有回送就回報未確認，完成後的動作不跑。 */
	@Test
	void demolishingABlockTheServerNeverAnswersIsReportedUnconfirmed() {
		site();
		c.ignore(P);
		boolean[] completed = {false};

		Event done = run(demolition(completed), 600);

		assertTrue(done.text().contains("result=unfinished not_cleared=2,64,0:unconfirmed"), done.text());
		assertFalse(done.text().contains("demolished="), done.text());
		assertTrue(c.serverBlock(P).is(Blocks.OAK_PLANKS));
		assertFalse(completed[0], "沒等到伺服器確認，完成後的動作不跑");
	}

	/** 伺服器接受拆除：回送到了才算 {@code demolished=1}，完成後的動作照跑。 */
	@Test
	void demolishingABlockTheServerTakesRunsTheCompletion() {
		site();
		boolean[] completed = {false};

		Event done = run(demolition(completed), 600);

		assertTrue(done.text().contains("result=demolished demolished=1"), done.text());
		assertFalse(done.text().contains("not_cleared"), done.text());
		assertTrue(c.serverBlock(P).isAir());
		assertTrue(completed[0], "全部拆掉了，完成後的動作要跑");
	}

	/**
	 * 挖下去(客戶端預測挖掉)的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕。回來時那一格在客戶端還是預測的空氣，
	 * 不當成拆掉了：接著等那一下的回送，照伺服器的答案回報沒拆掉，也不再挖第二次。
	 */
	@Test
	void aDemolitionTheServerRefusesDuringATakeoverIsNotCounted() {
		site();
		c.serverDelay = 8;
		c.refuse(P);
		boolean[] completed = {false};
		BuildTask task = demolition(completed);
		long[] predicted = {-1};
		c.eachTick(() -> {
			if (predicted[0] < 0 && c.clientBlock(P).isAir()) predicted[0] = h.tick;
			if (predicted[0] >= 0 && h.tick == predicted[0] + 1) h.reflexBegins(Channel.ALL);
			if (predicted[0] >= 0 && h.tick == predicted[0] + 2) h.reflexEnds();
		});

		Event done = run(task, 600);

		assertTrue(predicted[0] >= 0, "客戶端應該預測挖掉過");
		assertTrue(done.text().contains("not_cleared=2,64,0:server_refused"), done.text());
		assertFalse(done.text().contains("demolished="), done.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).is(Blocks.OAK_PLANKS));
		assertFalse(completed[0]);
	}

	/** 上一個任務留下一格自己的泥土鷹架，這次蓋一格圓石牆(已經蓋好)，收尾拆它。 */
	private static BuildTask leftoverScaffold() {
		BlockPos wall = new BlockPos(0, 64, 2);
		c.block(wall, Blocks.COBBLESTONE);
		c.block(P, Blocks.DIRT);
		h.kit.tracker.markOwned(P, Blocks.DIRT.defaultBlockState());
		h.kit.carry.rememberScaffolds(dim(), Set.of(P));
		return new BuildTask(h.kit, "build_wall", "x", wall, wall, Set.of(wall), Blocks.COBBLESTONE, Map.of(), Set.of());
	}

	private static String dim() {
		return c.level.dimension().identifier().toString();
	}

	/**
	 * 鷹架被伺服器放回：泥土在兩邊都還在。回報 {@code scaffold_left} 而不是拆掉了，並記給下一個建造任務接手。
	 * 判斷只看那一格的回送，不看所有權帳本(R102 修好與否結果一樣)。
	 */
	@Test
	void aScaffoldTheServerPutsBackIsStillThere() {
		site();
		BuildTask task = leftoverScaffold();
		c.refuse(P);

		Event done = run(task, 600);

		assertTrue(done.text().contains("scaffold_left=2,64,0"), done.text());
		assertFalse(done.text().contains("scaffold_removed"), done.text());
		assertTrue(c.serverBlock(P).is(Blocks.DIRT));
		assertTrue(c.clientBlock(P).is(Blocks.DIRT));
		assertEquals(Set.of(P), h.kit.carry.takeScaffolds(dim()), "沒拆掉的鷹架交給下一個任務");
	}

	/** 伺服器對拆鷹架一直不回應：期限到了沒有回送，算沒拆掉、記給下一個任務，不算 {@code scaffold_removed}。 */
	@Test
	void aScaffoldTheServerNeverAnswersIsLeftUnconfirmed() {
		site();
		BuildTask task = leftoverScaffold();
		c.ignore(P);

		Event done = run(task, 600);

		assertTrue(done.text().contains("scaffold_left=2,64,0"), done.text());
		assertFalse(done.text().contains("scaffold_removed"), done.text());
		assertTrue(c.serverBlock(P).is(Blocks.DIRT));
		assertEquals(Set.of(P), h.kit.carry.takeScaffolds(dim()));
	}

	/** 伺服器接受拆鷹架：回送到了才算 {@code scaffold_removed=1}，沒有留下要交接的鷹架。 */
	@Test
	void aScaffoldTheServerTakesIsCountedRemoved() {
		site();

		Event done = run(leftoverScaffold(), 600);

		assertTrue(done.text().contains("scaffold_removed=1"), done.text());
		assertFalse(done.text().contains("scaffold_left"), done.text());
		assertTrue(c.serverBlock(P).isAir());
		assertEquals(Set.of(), h.kit.carry.takeScaffolds(dim()));
	}

	/**
	 * 伺服器對放置一直不回應(沒有方塊更新也沒有 ack)：伺服器那格是空的，客戶端留著預測。任務現在等滿確認期限後照預測回報
	 * {@code result=built}，是 R153，這裡不驗回報。
	 */
	@Test
	void aPlacementTheServerNeverAnswersIsNotOnTheServer() {
		site();
		c.give(0, Items.COBBLESTONE, 4);
		c.ignore(P.below());

		run(new BuildTask(h.kit, "build_wall", "x", P, P, Set.of(P), Blocks.COBBLESTONE, Map.of(), Set.of()), 600);

		assertEquals(1, c.sent.stream().filter(op -> op.contains(" use ")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).isAir());
	}

	/**
	 * 放一塊圓石，點下去的下一個 tick 反射接手、再下一個 tick 交還；伺服器 8 tick 後拒絕。任務回來時看到客戶端還留著的預測，
	 * 現在以 {@code task_done state=cobblestone} 結案，是 R154，這裡不驗回報，只驗只點了一次、那格在兩邊最後都是空的。
	 */
	@Test
	void aTakeoverBeforeTheServerRefusesThePlacementLeavesTheSpotEmpty() {
		site();
		c.give(0, Items.COBBLESTONE, 4);
		c.serverDelay = 8;
		c.refuse(P.below());
		long[] clicked = {-1};
		c.eachTick(() -> {
			if (clicked[0] < 0 && c.sent.stream().anyMatch(op -> op.contains(" use "))) clicked[0] = h.tick;
			if (clicked[0] >= 0 && h.tick == clicked[0] + 1) h.reflexBegins(Channel.ALL);
			if (clicked[0] >= 0 && h.tick == clicked[0] + 2) h.reflexEnds();
		});
		BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(P.below()).add(0, 0.5, 0), Direction.UP, P.below(), false);
		Facing.Plan plan = new Facing.Plan(hit, c.player.getYRot(), 60f, Blocks.COBBLESTONE.defaultBlockState());

		run(new PlaceTask(h.kit, c.level, P, Items.COBBLESTONE, null, null, false, plan), 300);

		assertEquals(1, c.sent.stream().filter(op -> op.contains(" use ")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).isAir());
		assertTrue(c.clientBlock(P).isAir());
	}

	/** 點下去的下一個 tick 反射接手、再下一個 tick 交還(伺服器 8 tick 後才回)。 */
	private static void takeOverAfterTheClick() {
		long[] clicked = {-1};
		c.eachTick(() -> {
			if (clicked[0] < 0 && c.sent.stream().anyMatch(op -> op.contains(" use "))) clicked[0] = h.tick;
			if (clicked[0] >= 0 && h.tick == clicked[0] + 1) h.reflexBegins(Channel.ALL);
			if (clicked[0] >= 0 && h.tick == clicked[0] + 2) h.reflexEnds();
		});
	}

	/**
	 * 藍圖施工：放一塊圓石時被接手，伺服器 8 tick 後拒絕。{@code BlueprintPlacer} 回來時 {@code done} 看到客戶端的預測就算放好，
	 * 現在回報 {@code blocks=1/1 result=built}，是 R154，這裡不驗回報，只驗只點了一次、那格在兩邊最後都是空的。
	 */
	@Test
	void aBlueprintCellTheServerRefusesDuringATakeoverIsNotOnTheServer() {
		site();
		c.give(0, Items.COBBLESTONE, 4);
		c.serverDelay = 8;
		c.refuse(P.below());
		takeOverAfterTheClick();

		run(new BuildTask(h.kit, "build_wall", "x", P, P, Set.of(P), Blocks.COBBLESTONE, Map.of(), Set.of()), 600);

		assertEquals(1, c.sent.stream().filter(op -> op.contains(" use ")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).isAir());
		assertTrue(c.clientBlock(P).isAir());
	}

	/**
	 * 藍圖裡的一扇門：放下去時被接手，伺服器 8 tick 後拒絕。{@code DoorPlacer.nextDoor} 回來時看到客戶端預測的門就算裝好，
	 * 現在回報 {@code doors=1 result=built}，是 R154，這裡不驗回報，只驗只點了一次、那格在兩邊最後都是空的。
	 * 替身放方塊只放預設狀態(門朝北、不放上半)，所以設計的門取朝北，玩家從南邊那格放。
	 */
	@Test
	void aDoorTheServerRefusesDuringATakeoverIsNotOnTheServer() {
		site();
		c.give(0, Items.OAK_DOOR, 2);
		c.ticksPerBlock = 5;
		c.serverDelay = 8;
		c.refuse(P.below());
		takeOverAfterTheClick();
		BuildTarget door = new BuildTarget(Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.NORTH), Set.of(DoorBlock.FACING));

		run(new BuildTask(h.kit, "build_blueprint", "x", P, P.above(), Map.of(), Map.of(), Set.of(), Map.of(P, door), Set.of()), 600);

		assertEquals(1, c.sent.stream().filter(op -> op.contains(" use ")).count(), c.sent.toString());
		assertTrue(c.serverBlock(P).isAir());
		assertTrue(c.clientBlock(P).isAir());
	}
}
