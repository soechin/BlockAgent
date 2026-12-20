package blockagent.game.tools;

import blockagent.core.Event;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.mcp.Args;
import blockagent.game.build.BuildPreflight;
import blockagent.game.scan.AreaInspection;
import blockagent.game.scan.BuildTarget;
import blockagent.game.world.RuleGuard;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 藍圖工具({@link Blueprints})從呼叫到藍圖檔：存好的紀錄、真正的 {@code BuildPreflight} 與 {@code BuildTask}，世界與伺服器的回應由
 * {@link FakeClient} 提供。驗的是紀錄什麼時候留著、什麼時候刪掉：只有每一格都看得到、自己蓋的都被伺服器確認拆掉、也沒有認不出來的
 * 相符方塊時才刪；以及清場遇到走路時自己墊的方塊時照樣清掉，清不了的格子回報是誰的。
 */
class BlueprintsFlowTest {
	private static final String ID = "00000000-0000-4000-8000-000000000152";
	private static final String WORLD = "sp-test";

	@TempDir
	Path worlds;
	private TaskHarness h;
	private FakeClient c;
	private ToolHost host;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 石地從 x=-4 鋪到 x=20(跨過 x=16 的區塊邊界)，玩家站在原點。工具只用到底座與任務排程，其他欄位不給。 */
	private void site() {
		h = new TaskHarness();
		c = new FakeClient(h);
		c.floor(-4, -4, 20, 4, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		host = new ToolHost(h.kit, h.runner, null, null, null, null, null, null, null, () -> { }, () -> "", worlds, () -> WORLD, _ -> { }, null);
	}

	private Path file() {
		return worlds.resolve(WORLD).resolve("blueprints").resolve(ID + ".json");
	}

	/** 存一份藍圖：一排木板從 {@code origin} 往東 {@code length} 格；{@code previous} 是還沒施工完成的舊版本(JSON 陣列，沒有就是 null)。 */
	private void save(BlockPos origin, int length, String previous) throws IOException {
		save(origin, "[{\"from\":\"0,0,0\",\"to\":\"" + (length - 1) + ",0,0\",\"block\":\"oak_planks\"}]", previous);
	}

	/** 存一份藍圖：{@code parts} 是零件的 JSON 陣列(座標相對 {@code origin})。 */
	private void save(BlockPos origin, String parts, String previous) throws IOException {
		String json = "{\"id\":\"" + ID + "\",\"name\":\"hut\",\"dimension\":\"minecraft:overworld\",\"origin\":\""
			+ origin.getX() + "," + origin.getY() + "," + origin.getZ() + "\",\"parts\":" + parts
			+ (previous == null ? "" : ",\"previous\":" + previous) + "}";
		Files.createDirectories(file().getParent());
		Files.writeString(file(), json, StandardCharsets.UTF_8);
	}

	/** 自己放的木板：兩邊的世界都有，帳本記成自己的。 */
	private void own(BlockPos pos) {
		c.block(pos, Blocks.OAK_PLANKS);
		h.kit.tracker.markOwned(pos, Blocks.OAK_PLANKS.defaultBlockState());
	}

	/** 走路時自己墊腳留下的圓石：兩邊的世界都有，帳本記成尋路墊腳。 */
	private void pathScaffold(BlockPos pos) {
		c.block(pos, Blocks.COBBLESTONE);
		String dim = RuleGuard.currentDim();
		h.ledger.expectPlacement(dim, pos.asLong(), RuleGuard.blockId(Blocks.COBBLESTONE.defaultBlockState()), 0, true);
		h.ledger.onBlockUpdate(dim, pos.asLong(), RuleGuard.blockId(Blocks.COBBLESTONE.defaultBlockState()), false, 0, true);
		assertTrue(h.kit.guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), c.clientBlock(pos)), "佈置：帳本要記成尋路墊腳");
	}

	private ToolResult call(String action) {
		return call(action, false);
	}

	private ToolResult call(String action, boolean replace) {
		JsonObject args = new JsonObject();
		args.addProperty("id", ID);
		if (replace) args.addProperty("replace", true);
		return Blueprints.run(host, c.mc, new Args(args), action);
	}

	/** 一格自己的木板，伺服器 20 tick 後才回、而且不讓拆；開始拆除，過到客戶端預測挖掉(伺服器還沒回)為止。 */
	private BlockPos demolishUntilPredicted() throws IOException {
		BlockPos a = new BlockPos(2, 64, 0);
		own(a);
		c.serverDelay = 20;
		c.refuse(a);
		save(a, 1, null);
		assertTrue(call("demolish").isOk());
		for (int i = 0; i < 600 && !c.clientBlock(a).isAir(); i++) h.tick();
		assertTrue(c.clientBlock(a).isAir(), "客戶端應該預測挖掉了");
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS), "伺服器還沒處理");
		return a;
	}

	private Event finish(int limit) {
		for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
		assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：sent=" + c.sent);
		h.ticks(c.serverDelay);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		return ended.getFirst();
	}

	/** 全部拆掉(伺服器都接受)：任務回報拆了兩格，之後才刪紀錄。 */
	@Test
	void demolishingEveryOwnBlockDeletesTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), b = new BlockPos(3, 64, 0);
		own(a);
		own(b);
		save(a, 2, null);

		ToolResult started = call("demolish");
		assertTrue(started.isOk(), started.text());
		assertTrue(Files.exists(file()), "開工時還不刪");
		Event done = finish(1500);

		assertTrue(done.text().contains("result=demolished demolished=2"), done.text());
		assertTrue(c.serverBlock(a).isAir() && c.serverBlock(b).isAir());
		assertFalse(Files.exists(file()), "全部拆完才刪紀錄");
	}

	/** 人離建築很遠，整份藍圖所在的區塊都沒載入：不開工、不刪紀錄，回報要先走近。 */
	@Test
	void aBlueprintWhoseChunksAreNotLoadedKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(16, 64, 0), b = new BlockPos(17, 64, 0);
		own(a);
		own(b);
		c.unload(a);
		save(a, 2, null);

		ToolResult result = call("demolish");

		assertFalse(result.isOk(), result.text());
		assertEquals("PATH_BLOCKED", result.code(), result.text());
		assertTrue(result.text().contains("unloaded=2"), result.text());
		assertFalse(h.runner.hasActiveTask(), "不開工");
		assertTrue(Files.exists(file()), "看不到的格子不能當成拆完了");
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS) && c.serverBlock(b).is(Blocks.OAK_PLANKS));
	}

	/** 只有一部分載入(藍圖跨過區塊邊界，東邊那個區塊沒載入)：載入的那一格也不先拆，紀錄留著。 */
	@Test
	void aBlueprintPartlyInAnUnloadedChunkKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(15, 64, 0), b = new BlockPos(16, 64, 0);
		own(a);
		own(b);
		c.unload(b);
		save(a, 2, null);

		ToolResult result = call("demolish");

		assertFalse(result.isOk(), result.text());
		assertEquals("PATH_BLOCKED", result.code(), result.text());
		assertTrue(result.text().contains("unloaded=1"), result.text());
		assertFalse(h.runner.hasActiveTask(), "不開工");
		assertTrue(Files.exists(file()));
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS) && c.serverBlock(b).is(Blocks.OAK_PLANKS));
	}

	/**
	 * 伺服器不讓拆：第一次拆除照伺服器的回送回報沒拆掉，紀錄留著；再拆一次，紀錄還是留著。
	 * 第二次時那一格木板還在，帳本裡卻不再是自己的(R102：預測挖掉時就移除所有權)，預檢認不出它，不開工並回報那一格；
	 * R102 修好後第二次會再開工、再被拒絕，紀錄同樣留著，所以這裡兩種走法都接受，只驗紀錄與世界。
	 */
	@Test
	void demolishingAgainAfterTheServerRefusedKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0);
		own(a);
		c.refuse(a);
		save(a, 1, null);

		assertTrue(call("demolish").isOk());
		Event first = finish(1500);
		assertTrue(first.text().contains("not_cleared=2,64,0:server_refused"), first.text());
		assertTrue(Files.exists(file()), "第一次被拒絕後紀錄還在");

		ToolResult again = call("demolish");
		if (h.runner.hasActiveTask()) finish(1500);
		else assertTrue(again.text().contains("not_own=2,64,0"), again.text());

		assertTrue(Files.exists(file()), "再拆一次後紀錄還在：" + again.text());
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS));
	}

	/**
	 * 客戶端預測挖掉、伺服器還沒回(之後會拒絕)時取消任務，馬上再下一次拆除：那一格在客戶端是預測的空氣，不能當成拆掉了，
	 * 紀錄留著。等伺服器的拒絕到了，木板在兩邊都還在。
	 */
	@Test
	void demolishingAgainAfterCancellingBeforeTheServerAnswersKeepsTheRecord() throws IOException {
		site();
		BlockPos a = demolishUntilPredicted();
		h.runner.cancel("test");

		ToolResult again = call("demolish");

		assertTrue(Files.exists(file()), "伺服器還沒回答就重拆，紀錄要留著：" + again.text());
		assertEquals("TIMEOUT", again.code(), again.text());
		assertTrue(again.text().contains("unconfirmed=2,64,0"), again.text());
		h.ticks(c.serverDelay + 2);
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS) && c.clientBlock(a).is(Blocks.OAK_PLANKS));
		assertTrue(Files.exists(file()));
	}

	/** 同上，但第一次的任務還在跑時用 {@code replace=true} 再拆一次(預檢在舊任務被取代之前就讀世界)。 */
	@Test
	void demolishingAgainWithReplaceBeforeTheServerAnswersKeepsTheRecord() throws IOException {
		site();
		BlockPos a = demolishUntilPredicted();

		ToolResult again = call("demolish", true);
		for (int i = 0; i < 600 && h.runner.hasActiveTask(); i++) h.tick();

		assertTrue(Files.exists(file()), "伺服器還沒回答就重拆，紀錄要留著：" + again.text());
		assertEquals("TIMEOUT", again.code(), again.text());
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS));
	}

	/** 伺服器對拆除完全不回應：第一次以 {@code unconfirmed} 結案，客戶端留著預測的空氣；馬上再拆一次，紀錄留著。 */
	@Test
	void demolishingAgainAfterAnUnconfirmedDemolitionKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0);
		own(a);
		c.ignore(a);
		save(a, 1, null);
		assertTrue(call("demolish").isOk());
		Event first = finish(1500);
		assertTrue(first.text().contains("not_cleared=2,64,0:unconfirmed"), first.text());
		assertTrue(c.clientBlock(a).isAir(), "客戶端還是預測的空氣");

		ToolResult again = call("demolish");

		assertTrue(Files.exists(file()), "沒確認的拆除不能讓紀錄被刪：" + again.text());
		assertEquals("TIMEOUT", again.code(), again.text());
		assertTrue(again.text().contains("unconfirmed=2,64,0"), again.text());
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS));
	}

	/**
	 * 續建也一樣：改版後新設計已經蓋好，舊版本多出來的那格剛被拆除挖下去、伺服器還沒回答(之後會拒絕)時續建，
	 * 不能把舊版本從紀錄裡拿掉。
	 */
	@Test
	void resumingBeforeTheServerAnswersAnOldCellsDemolitionKeepsTheOldVersion() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), old = new BlockPos(4, 64, 0);
		own(a);
		own(old);
		c.serverDelay = 20;
		c.refuse(old);
		save(a, 1, "[{\"origin\":\"4,64,0\",\"parts\":[{\"from\":\"0,0,0\",\"block\":\"oak_planks\"}]}]");
		assertTrue(call("resume").isOk());
		for (int i = 0; i < 600 && !c.clientBlock(old).isAir(); i++) h.tick();
		assertTrue(c.clientBlock(old).isAir(), "客戶端應該預測挖掉了");
		h.runner.cancel("test");

		ToolResult again = call("resume");

		assertTrue(Files.readString(file()).contains("\"previous\""), "舊版本還在紀錄裡：" + again.text());
	}

	/**
	 * 藍圖的格子裡有和設計相符、帳本卻不是自己的木板(所有權不見了：R102、反射或別的任務都可能造成，也可能是別人放的)：
	 * 自己的那格照拆，紀錄留著，開工訊息寫出認不出來的那一格。
	 */
	@Test
	void aMatchingBlockNotRecordedAsOwnKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), b = new BlockPos(3, 64, 0);
		own(a);
		c.block(b, Blocks.OAK_PLANKS);
		save(a, 2, null);

		ToolResult started = call("demolish");
		assertTrue(started.isOk(), started.text());
		assertTrue(started.text().contains("not_own=3,64,0"), started.text());
		Event done = finish(1500);

		assertTrue(done.text().contains("demolished=1"), done.text());
		assertTrue(c.serverBlock(a).isAir());
		assertTrue(c.serverBlock(b).is(Blocks.OAK_PLANKS), "不是自己的不拆");
		assertTrue(Files.exists(file()), "還有認不出來的相符方塊，紀錄留著");
	}

	/** 只剩認不出來的相符方塊：沒有東西可拆，但不當成拆完了，不開工、紀錄留著。 */
	@Test
	void onlyBlocksNotRecordedAsOwnLeftKeepsTheRecord() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0);
		c.block(a, Blocks.OAK_PLANKS);
		save(a, 1, null);

		ToolResult result = call("demolish");

		assertFalse(result.isOk(), result.text());
		assertEquals("RULE_PROTECTED_BLOCK", result.code(), result.text());
		assertTrue(result.text().contains("not_own=2,64,0"), result.text());
		assertFalse(h.runner.hasActiveTask());
		assertTrue(Files.exists(file()));
	}

	/**
	 * 改版後續建：新設計已經蓋好，舊版本多出來的一格在沒載入的區塊裡(那裡還有自己的木板)。看不到那一格就不能把舊版本從紀錄裡拿掉，
	 * 否則之後再也不知道要拆它；回報要先走近。
	 */
	@Test
	void resumingKeepsTheOldVersionWhileItsCellsAreUnloaded() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), old = new BlockPos(16, 64, 0);
		own(a);
		own(old);
		c.unload(old);
		save(a, 1, "[{\"origin\":\"16,64,0\",\"parts\":[{\"from\":\"0,0,0\",\"block\":\"oak_planks\"}]}]");

		ToolResult result = call("resume");

		assertFalse(result.isOk(), result.text());
		assertEquals("PATH_BLOCKED", result.code(), result.text());
		assertTrue(result.text().contains("16,64,0:unloaded"), result.text());
		assertTrue(Files.readString(file()).contains("\"previous\""), "舊版本還在紀錄裡");
	}

	/**
	 * 藍圖要空著的格子上有一根走路時自己墊的 2 格圓石柱(道路基準的 15,-56,9 與 15,-55,9)：清場時和天然方塊一樣挖掉，
	 * 不略過、不說成別人的，旁邊的木板照蓋。
	 */
	@Test
	void ownWalkingScaffoldWhereTheBlueprintWantsAirIsCleared() throws IOException {
		site();
		BlockPos low = new BlockPos(2, 64, 0), high = new BlockPos(2, 65, 0), plank = new BlockPos(3, 64, 0);
		pathScaffold(low);
		pathScaffold(high);
		c.give(0, Items.IRON_PICKAXE, 1);
		c.give(1, Items.OAK_PLANKS, 1);
		save(low, "[{\"from\":\"0,0,0\",\"to\":\"0,1,0\",\"block\":\"air\"},{\"from\":\"1,0,0\",\"block\":\"oak_planks\"}]", null);

		ToolResult started = call("resume");
		assertTrue(started.isOk(), started.text());
		assertFalse(started.text().contains("skipped"), "自己的墊腳不算擋路：" + started.text());
		Event done = finish(3000);

		assertTrue(done.text().contains("result=built") && done.text().contains("dug=2"), done.text());
		assertTrue(c.serverBlock(low).isAir() && c.serverBlock(high).isAir(), "墊腳柱要拆掉");
		assertTrue(c.serverBlock(plank).is(Blocks.OAK_PLANKS));
	}

	/**
	 * 藍圖要放別種方塊的格子上是走路時自己墊的圓石(道路基準的 39,-53,24 要的是樓梯)：先挖掉再放。
	 * 這裡改放沒有朝向的木板；樓梯朝向由原版的放置規則決定，不是這個案例要驗的。
	 */
	@Test
	void ownWalkingScaffoldWhereTheBlueprintWantsAnotherBlockIsReplaced() throws IOException {
		site();
		BlockPos at = new BlockPos(2, 64, 0);
		pathScaffold(at);
		c.give(0, Items.IRON_PICKAXE, 1);
		c.give(1, Items.OAK_PLANKS, 1);
		save(at, 1, null);

		ToolResult started = call("resume");
		assertTrue(started.isOk(), started.text());
		assertFalse(started.text().contains("skipped"), "自己的墊腳不算擋路：" + started.text());
		Event done = finish(3000);

		assertTrue(done.text().contains("result=built") && done.text().contains("dug=1"), done.text());
		assertTrue(c.serverBlock(at).is(Blocks.OAK_PLANKS), c.serverBlock(at).toString());
	}

	/** 藍圖要的就是那塊圓石，格子上正好是走路時自己墊的圓石：照原樣留著，開工後改記成正式放置，之後尋路不再把它當墊腳拆。 */
	@Test
	void ownWalkingScaffoldThatAlreadyMatchesTheDesignBecomesAFormalBlock() throws IOException {
		site();
		BlockPos at = new BlockPos(2, 64, 0), plank = new BlockPos(3, 64, 0);
		pathScaffold(at);
		c.give(0, Items.OAK_PLANKS, 1);
		save(at, "[{\"from\":\"0,0,0\",\"block\":\"cobblestone\"},{\"from\":\"1,0,0\",\"block\":\"oak_planks\"}]", null);

		ToolResult started = call("resume");
		assertTrue(started.isOk(), started.text());
		Event done = finish(3000);

		assertTrue(done.text().contains("result=built"), done.text());
		assertTrue(c.serverBlock(at).is(Blocks.COBBLESTONE) && c.serverBlock(plank).is(Blocks.OAK_PLANKS));
		assertFalse(h.kit.guard.isPathScaffold(at.getX(), at.getY(), at.getZ(), c.clientBlock(at)), "不再記成尋路墊腳");
		assertTrue(h.kit.guard.isOwned(c.level, at, c.clientBlock(at)), "仍是自己的");
	}

	/** 清場不動的格子，預檢的原因分得出是誰的：別人放的、自己另外蓋的；設計要放方塊時附上要放什麼。 */
	@Test
	void blockedCellsSayWhoseBlockItIs() {
		site();
		BlockPos others = new BlockPos(2, 64, 0), mine = new BlockPos(3, 64, 0);
		c.block(others, Blocks.COBBLESTONE);
		c.block(mine, Blocks.COBBLESTONE);
		h.kit.tracker.markOwned(mine, Blocks.COBBLESTONE.defaultBlockState());
		var cells = new LinkedHashMap<BlockPos, BuildTarget>();
		cells.put(others, BuildPreflight.AIR);
		cells.put(mine, new BuildTarget(Blocks.OAK_PLANKS.defaultBlockState(), Set.of()));
		var design = new BuildPreflight.Design(cells, AreaInspection.Region.between(others, mine), null, Set.of());

		var reasons = BuildPreflight.inspect(h.kit.guard, c.mc, design).blockers().stream()
			.collect(Collectors.toMap(BuildPreflight.Cell::pos, BuildPreflight.Cell::reason));

		assertEquals(BuildPreflight.OTHERS, reasons.get(others), reasons.toString());
		assertEquals(BuildPreflight.OWN_BUILD + " want=oak_planks", reasons.get(mine), reasons.toString());
	}

	/**
	 * 改版後新設計要一塊木板，舊版本多出來的那塊自己的木板要拆：背包沒有木板也開工，拆下來的那塊就夠蓋
	 * (2026-12-19 的 build_blueprint update 背包 0、拆除會回收的料沒算，回報缺料)。
	 * 舊的那格就在腳邊，掉落物不用走過去就撿得到(這個骨架的導航不會走)。
	 */
	@Test
	void theBlockDemolishedFromTheOldVersionPaysForTheNewOne() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), old = new BlockPos(1, 64, 0);
		own(old);
		save(a, 1, "[{\"origin\":\"1,64,0\",\"parts\":[{\"from\":\"0,0,0\",\"block\":\"oak_planks\"}]}]");

		ToolResult started = call("resume");
		assertTrue(started.isOk(), started.text());
		Event done = finish(3000);

		assertTrue(done.text().contains("result=built"), done.text());
		assertTrue(c.serverBlock(a).is(Blocks.OAK_PLANKS) && c.serverBlock(old).isAir(), done.text());
	}

	/** 拆下來的不夠：缺料只算差的那些，並寫出已經算進拆除回收的數量。 */
	@Test
	void stillShortAfterTheDemolitionSaysWhatTheClearingCovers() throws IOException {
		site();
		BlockPos a = new BlockPos(2, 64, 0), old = new BlockPos(1, 64, 0);
		own(old);
		save(a, 2, "[{\"origin\":\"1,64,0\",\"parts\":[{\"from\":\"0,0,0\",\"block\":\"oak_planks\"}]}]");

		ToolResult result = call("resume");

		assertEquals("MISSING_MATERIALS", result.code(), result.text());
		assertTrue(result.text().contains("missing=oak_planks:1 from_clearing=oak_planks:1"), result.text());
	}

	/** 設計要圓石的格子上是天然石頭：有鎬子挖下來就是圓石(26.3 {@code loot_table/blocks/stone.json})，不算缺料；沒有鎬子石頭什麼都不掉，照樣缺。 */
	@Test
	void naturalStoneDugWithAPickaxePaysForTheCobblestoneOnlyWithAPickaxe() {
		site();
		BlockPos at = new BlockPos(2, 64, 0);
		c.block(at, Blocks.STONE);
		var cells = new LinkedHashMap<BlockPos, BuildTarget>();
		cells.put(at, new BuildTarget(Blocks.COBBLESTONE.defaultBlockState(), Set.of()));
		var design = new BuildPreflight.Design(cells, AreaInspection.Region.between(at, at), null, Set.of());

		var bare = BuildPreflight.inspect(h.kit.guard, c.mc, design);
		assertEquals(java.util.Map.of(Items.COBBLESTONE, 1), bare.missing(), "沒有鎬子挖石頭不掉東西");

		c.give(0, Items.STONE_PICKAXE, 1);
		var withPickaxe = BuildPreflight.inspect(h.kit.guard, c.mc, design);
		assertEquals(java.util.Map.of(), withPickaxe.missing(), withPickaxe.missingList());
		assertEquals(1, withPickaxe.digs().size());
	}
}
