package blockagent.testkit;

import blockagent.game.Observation;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.placeRedBed;

/**
 * 觀察類工具與事件：get_surroundings、find_blocks、inspect_area、讀告示牌和書、成熟作物、隊友睡覺、天亮、昏暗與怪群的危險提醒。
 */
@SuppressWarnings("UnstableApiUsage")
public class ObserveGameTest implements FabricClientGameTest {
	/** 這個世界的朋友(要用到才生出來；換世界時清掉)。 */
	private TestKit.Friend friend;

	private TestKit.Friend friend(TestKit k, BlockPos c) {
		if (friend == null) friend = k.spawnFriend("Ming", c.east(2));
		return friend;
	}

	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "ObserveGameTest");
		try (var arena = suite.arena(k -> {
			friend = null;
			BlockPos c = k.myPos();
			k.flatArena(c, 16);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 16))) {
			arena.test("surroundings_groups", (k, c) -> surroundingsGroups(k));
			arena.test("find_blocks_groups", this::findBlocksGroups);
			arena.test("item_id_hint", (k, c) -> itemIdHint(k));
			arena.test("flowing_water_hint", this::flowingWaterHint);
			arena.test("read_signs_frames", this::testSignsAndFrames);
			arena.test("read_lectern_and_book", this::testLecternAndBook);
			arena.test("ripe_crops", this::ripeCrops);
			arena.test("find_blocks_height", this::findBlocksHeight);
			arena.test("friend_sleeping_event", this::friendSleepingEvent);
			arena.test("daybreak_event", (k, c) -> daybreakEvent(k));
			arena.test("advancements_open_and_done", (k, c) -> advancements(k));
		}
		// 戰鬥場地(耗時，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑)
		try (var arena = suite.optInArena(TestKit::fightArena)) {
			arena.test("danger", (k, c) -> {
				// 白天的暗處開始；其他情境在晚上
				k.cmd("time set 1000");
				darknessIsAdvisory(k, c);
			});
		}
		suite.finish();
	}

	/**
	 * get_surroundings 合併掃描後各組分得開(火算危險)，近處生物列座標與幼體，時間格式。
	 * 簡化：方塊和雞用指令放在身邊幾格內，雞沒有 AI；火是靈魂沙上的靈魂火(不會熄、不會延燒)；周圍沒有別的東西。
	 */
	private void surroundingsGroups(TestKit k) {
		// 合併掃描後各組還要分得開；火是危險。靈魂火放在靈魂沙上不會熄
		k.cmd("execute as @p at @s run setblock ~3 ~-1 ~ soul_sand");
		k.cmd("execute as @p at @s run setblock ~3 ~ ~ soul_fire");
		k.cmd("execute as @p at @s run setblock ~-3 ~ ~ crafting_table");
		// 驗證 tall_grass 掃描不會觸發 Baritone NPE，以及近處生物列出座標與幼體數
		k.cmd("execute as @p at @s run setblock ~2 ~ ~2 tall_grass[half=lower]");
		k.cmd("execute as @p at @s run setblock ~2 ~1 ~2 tall_grass[half=upper]");
		k.cmd("execute as @p at @s run summon minecraft:chicken ~2 ~ ~-2 {NoAI:1b}");
		k.cmd("execute as @p at @s run summon minecraft:chicken ~3 ~ ~-2 {NoAI:1b,Age:-24000}");
		k.ctx.waitTicks(5);
		var sur = k.ai.call(k.ctx, "get_surroundings", McpTestClient.args("radius", 16, "detail", true));
		check(sur.ok(), "get_surroundings 失敗：" + sur.text());
		check(sur.text().contains("- fire n=") && sur.text().contains("- crafting_table n="),
			"get_surroundings 應該分別列出火和工作台：" + sur.text());
		check(sur.text().contains("chicken") && sur.text().contains("babies=1")
			&& sur.text().contains("at=") && sur.text().contains(":baby"),
			"get_surroundings 近處應列出生物座標與幼體狀態：" + sur.text());
		check(sur.text().matches("(?s).*time=(day|dusk|night|dawn) (dusk|night|day)_in=\\d+(s|min) weather=.*"), "時間格式不對：" + sur.text());

		System.out.println("[ok] get_surroundings 分組、生物、時間格式");
	}

	/**
	 * find_blocks 的群組名稱：short_grass,tall_grass 找得到高草(掃描不出錯)、stairs 找得到樓梯。
	 * 簡化：範圍內只有一叢高草和一個樓梯。
	 */
	private void findBlocksGroups(TestKit k, BlockPos c) {
		// 場地是石頭地，高草要長在草方塊上
		k.cmd("execute as @p at @s run setblock ~2 ~-1 ~2 grass_block");
		k.cmd("execute as @p at @s run setblock ~2 ~ ~2 tall_grass[half=lower]");
		k.cmd("execute as @p at @s run setblock ~2 ~1 ~2 tall_grass[half=upper]");
		k.ctx.waitTicks(5);
		var grass = k.ai.call(k.ctx, "find_blocks", McpTestClient.args("type", "short_grass,tall_grass", "radius", 16));
		check(grass.ok() && grass.text().contains("tall_grass"), "find_blocks 應該找到 tall_grass 且無異常：" + grass.text());

		BlockPos stair = c.offset(5, 0, 5);
		k.setBlock(stair, Blocks.OAK_STAIRS.defaultBlockState());
		k.ctx.waitTicks(3);
		var foundStairs = k.ai.call(k.ctx, "find_blocks", args("type", "stairs", "radius", 16));
		check(foundStairs.ok() && foundStairs.text().contains("oak_stairs"), "find_blocks(stairs) 應該找得到樓梯：" + foundStairs.text());
		k.setBlock(stair, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] find_blocks 群組名稱");
	}

	/**
	 * find_blocks 傳物品 ID 時報錯並提示那是物品。
	 * 簡化：只看工具的回應。
	 */
	private void itemIdHint(TestKit k) {
		var itemAsBlock = k.ai.call(k.ctx, "find_blocks", args("type", "wheat_seeds"));
		k.expectError(itemAsBlock, "INVALID_ARGUMENT", "傳入物品 ID 應報錯");
		check(itemAsBlock.reason().contains("this is an item id, not a block id"), "應該提示這是物品 ID：" + itemAsBlock.text());
	}

	/**
	 * find_blocks(source_only) 濾掉流動水；空桶撈流動水報錯並附註 flowing 與 level。
	 * 簡化：只有一格水源和它流出來的一格水。
	 */
	private void flowingWaterHint(TestKit k, BlockPos c) {
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c.offset(5, 0, 0)));
		k.ctx.waitTicks(5);
		// 放一格水源在旁邊，讓 flowWater 自然變成穩定流動水(不會 3 tick 就蒸發成 air)
		BlockPos sourceWater = c.offset(5, 0, 1);
		BlockPos flowWater = c.offset(6, 0, 1);
		k.setBlock(sourceWater, Blocks.WATER.defaultBlockState());
		k.give("minecraft:bucket", 1);
		check(k.waitUntil(20, mc -> mc.level.getBlockState(flowWater).is(Blocks.WATER)
			&& !mc.level.getBlockState(flowWater).getFluidState().isSource()), "測試用的流動水沒有流過來");
		var sources = k.ai.call(k.ctx, "find_blocks", args("type", "water", "radius", 16, "source_only", true));
		check(sources.ok() && sources.text().contains("pos=" + blockagent.game.Fmt.pos(sourceWater))
			&& !sources.text().contains("pos=" + blockagent.game.Fmt.pos(flowWater)), "source_only 應濾掉流動水：" + sources.text());
		var bucket = k.ai.call(k.ctx, "use_item", args("item", "bucket", "x", flowWater.getX(), "y", flowWater.getY(), "z", flowWater.getZ()));
		k.expectError(bucket, "INVALID_ARGUMENT", "空桶撈流動水應報錯並提示");
		check(bucket.text().contains("flowing") && bucket.text().contains("level="), "應附註流動水與 level：" + bucket.text());

		k.setBlock(sourceWater, Blocks.AIR.defaultBlockState());
		k.setBlock(flowWater, Blocks.AIR.defaultBlockState());
		k.clearInventory();
		System.out.println("[ok] 流動水提示");
	}

	/**
	 * 雙面告示牌與非空物品展示框：inspect_area 讀出正反面，get_surroundings 略過空白牌並列出非空展示框。
	 * 簡化：告示牌文字與展示框物品由伺服器直接設定。
	 */
	private void testSignsAndFrames(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();

		BlockPos writtenSign = c.north(2);
		BlockPos blankSign = c.north(3);
		k.setBlock(writtenSign, Blocks.OAK_SIGN.defaultBlockState());
		k.setBlock(blankSign, Blocks.OAK_SIGN.defaultBlockState());
		k.onServer(s -> {
			SignBlockEntity be = (SignBlockEntity) s.overworld().getBlockEntity(writtenSign);
			be.setText(new SignText(
				List.of(Component.literal("Warehouse"), Component.literal("Iron"), Component.empty(), Component.empty()),
				List.of(Component.literal("Warehouse"), Component.literal("Iron"), Component.empty(), Component.empty()),
				DyeColor.BLACK, false), SignTextSlot.FRONT);
			be.setText(new SignText(
				List.of(Component.literal("BackNote"), Component.empty(), Component.empty(), Component.empty()),
				List.of(Component.literal("BackNote"), Component.empty(), Component.empty(), Component.empty()),
				DyeColor.BLACK, false), SignTextSlot.BACK);
			be.setChanged();
			s.overworld().sendBlockUpdated(writtenSign, be.getBlockState(), be.getBlockState(), Block.UPDATE_ALL);
		});

		BlockPos wallPos = c.east(2);
		k.setBlock(wallPos, Blocks.STONE.defaultBlockState());
		k.onServer(s -> {
			ItemFrame frame = new ItemFrame(s.overworld(), wallPos.west(), Direction.WEST);
			frame.setItem(new ItemStack(Items.DIAMOND));
			s.overworld().addFreshEntity(frame);
		});
		k.ctx.waitTicks(6);

		String signCoord = blockagent.game.Fmt.pos(writtenSign);
		var area = k.ai.call(k.ctx, "inspect_area", args("from", signCoord, "to", signCoord, "mode", "blocks"));
		check(area.ok() && area.text().contains("front=\"Warehouse/Iron\"") && area.text().contains("back=\"BackNote\""),
			"inspect_area 應讀出告示牌正反面文字：" + area.text());

		var surr = k.ai.call(k.ctx, "get_surroundings", args("radius", 8));
		check(surr.ok() && surr.text().contains("Warehouse/Iron") && surr.text().contains("BackNote")
				&& !surr.text().contains(blockagent.game.Fmt.pos(blankSign))
				&& surr.text().contains("frame item=diamond"),
			"get_surroundings 應列有字告示牌與非空展示框，略過空白牌：" + surr.text());

		k.setBlock(writtenSign, Blocks.AIR.defaultBlockState());
		k.setBlock(blankSign, Blocks.AIR.defaultBlockState());
		k.setBlock(wallPos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 告示牌與展示框讀取");
	}

	/**
	 * 書台讀取(自動關 LecternMenu)與背包成書分頁讀取(不開原版書本 GUI)。
	 * 簡化：書台與背包成書內容由伺服器直接寫入。
	 */
	private void testLecternAndBook(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();

		BlockPos lecternPos = c.south(2);
		k.setBlock(lecternPos, Blocks.LECTERN.defaultBlockState().setValue(LecternBlock.HAS_BOOK, true));
		k.onServer(s -> {
			LecternBlockEntity lbe = (LecternBlockEntity) s.overworld().getBlockEntity(lecternPos);
			ItemStack lecternBook = new ItemStack(Items.WRITTEN_BOOK);
			lecternBook.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
				Filterable.passThrough("Town Rules"), "Ming", 0,
				List.of(Filterable.passThrough(Component.literal("No griefing."))), true));
			lbe.setBook(lecternBook);
			lbe.setChanged();
		});
		k.ctx.waitTicks(5);
		var readLectern = k.ai.call(k.ctx, "use_block", args("x", lecternPos.getX(), "y", lecternPos.getY(), "z", lecternPos.getZ()));
		check(readLectern.ok() && readLectern.text().contains("Town Rules") && readLectern.text().contains("No griefing."),
			"use_block 應讀出書台內容：" + readLectern.text());
		check(k.ctx.computeOnClient(mc -> mc.player.containerMenu == mc.player.inventoryMenu),
			"讀完書台後應自動關閉 LecternMenu");

		k.onServer(s -> {
			ItemStack longBook = new ItemStack(Items.WRITTEN_BOOK);
			String longPage = "PageOneContent_".repeat(50);
			longBook.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
				Filterable.passThrough("Field Log"), "Amy", 0,
				List.of(
					Filterable.passThrough(Component.literal(longPage)),
					Filterable.passThrough(Component.literal(longPage)),
					Filterable.passThrough(Component.literal("FinalChapter"))),
				true));
			k.me(s).getInventory().add(longBook);
		});
		k.ctx.waitTicks(4);
		var p1 = k.ai.call(k.ctx, "use_item", args("item", "written_book", "match", "name=Field"));
		check(p1.ok() && p1.text().contains("Field Log") && p1.text().contains("truncated=true") && p1.text().contains("next_page=2"),
			"背包成書第 1 頁應回報 truncated 與 next_page=2：" + p1.text());
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "讀背包成書不應打開原版書本 GUI");

		var p2 = k.ai.call(k.ctx, "use_item", args("item", "written_book", "page", 2));
		check(p2.ok() && p2.text().contains("FinalChapter"), "背包成書翻頁應讀到最後一頁：" + p2.text());

		k.setBlock(lecternPos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 書台與背包成書分頁讀取");
	}

	/**
	 * get_surroundings 只列自己的成熟作物(含自己的藤蔓結的西瓜)，排除沒熟的和別人的。
	 * 簡化：作物用指令放、成熟度直接設；「自己的」用 markOwned 直接標記，不是自己種的；「別人的」只是沒標記，沒有朋友在場。
	 */
	private void ripeCrops(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos ground = c.north(2).below(), stem = ground.above(), fruit = stem.west();
		// 藤蔓要長在耕地上
		k.setBlock(ground, Blocks.FARMLAND.defaultBlockState());
		k.setBlock(fruit.below(), Blocks.DIRT.defaultBlockState());
		k.setBlock(fruit, Blocks.MELON.defaultBlockState());
		k.setBlock(stem, Blocks.ATTACHED_MELON_STEM.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST));
		k.ctx.waitTicks(5);
		k.ctx.runOnClient(mc -> k.agent().tracker.markOwned(stem, mc.level.getBlockState(stem)));
		BlockPos ownRipe = c.north(3), ownUnripe = c.north(3).east(), otherRipe = c.north(3).east(2);
		for (BlockPos p : new BlockPos[]{ownRipe, ownUnripe, otherRipe}) {
			k.setBlock(p.below(), Blocks.FARMLAND.defaultBlockState());
		}
		k.setBlock(ownRipe, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, CropBlock.MAX_AGE));
		k.setBlock(ownUnripe, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 3));
		k.setBlock(otherRipe, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, CropBlock.MAX_AGE));
		k.ctx.waitTicks(5);
		k.ctx.runOnClient(mc -> {
			k.agent().tracker.markOwned(ownRipe, mc.level.getBlockState(ownRipe));
			k.agent().tracker.markOwned(ownUnripe, mc.level.getBlockState(ownUnripe));
		});
		var around = k.ai.call(k.ctx, "get_surroundings", args("radius", 12));
		check(around.ok() && around.text().contains("ripe_crops n=2 ")
			&& around.text().contains("kinds=melon:1,wheat:1") && around.text().contains("owner=own"),
			"應只列出自有成熟作物(含自有藤蔓西瓜)，排除未成熟與他人作物：" + around.text());
		for (BlockPos p : new BlockPos[]{ownRipe, ownUnripe, otherRipe}) {
			k.setBlock(p, Blocks.AIR.defaultBlockState());
			k.setBlock(p.below(), Blocks.STONE.defaultBlockState());
		}
		for (BlockPos p : new BlockPos[]{ground, fruit.below(), fruit, stem}) k.setBlock(p, Blocks.AIR.defaultBlockState());
		k.setBlock(ground, Blocks.STONE.defaultBlockState());
		k.setBlock(fruit.below(), Blocks.STONE.defaultBlockState());
		System.out.println("[ok] 觀察摘要只列自己的成熟作物");
	}

	/**
	 * find_blocks 先套高度篩選再取 max 個。
	 * 簡化：範圍內只有兩塊金礦。
	 */
	private void findBlocksHeight(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos near = c.east(2), high = c.east(5).above(3);
		k.setBlock(near, Blocks.GOLD_ORE.defaultBlockState());
		k.setBlock(high, Blocks.GOLD_ORE.defaultBlockState());
		k.ctx.waitTicks(5);
		var found = k.ai.call(k.ctx, "find_blocks", args("type", "gold_ore", "radius", 16, "max", 1,
			"min_y", high.getY(), "max_y", high.getY()));
		check(found.ok() && found.text().contains("pos=" + blockagent.game.Fmt.pos(high)), "高度篩選應先於 max：" + found.text());
		k.setBlock(near, Blocks.AIR.defaultBlockState());
		k.setBlock(high, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] find_blocks 高度篩選");
	}

	/**
	 * 隊友睡覺時喚醒 wait_events(player_sleeping)，get_players 顯示 sleeping。
	 * 簡化：假玩家不能真的上床：直接設睡姿和床的座標；時間直接跳到晚上。
	 */
	private void friendSleepingEvent(TestKit k, BlockPos c) {
		TestKit.Friend friend = friend(k, c);
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos bed = c.east(2);
		k.onServer(s -> placeRedBed(s.overworld(), bed));
		k.cmd("time set 18000");
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		var waiting = k.ai.callAsync("wait_events", args("max_wait_sec", 8));
		k.ctx.waitTicks(5);
		// FakePlayer 刻意拒絕 startSleeping；透過正常 entity data 同步姿勢和睡眠座標。
		k.onServer(s -> {
			friend.player.snapTo(bed.getX() + 1.5, bed.getY() + 0.56, bed.getZ() + 0.5);
			friend.player.setPose(Pose.SLEEPING);
			friend.player.setSleepingPos(bed.east());
		});
		check(k.waitUntil(30, mc -> mc.level.players().stream().anyMatch(p -> p.getName().getString().equals(friend.name) && p.isSleeping())),
			"未收到測試隊友的睡眠同步");
		for (int i = 0; i < 160 && !waiting.isDone(); i++) k.ctx.waitTick();
		String wake = waiting.join().text();
		check(wake.contains("player_sleeping:") && wake.contains(friend.name), "隊友入睡應喚醒等待：" + wake);
		var players = k.ai.call(k.ctx, "get_players");
		check(players.text().contains("activity=sleeping"), "隊友應顯示 sleeping：" + players.text());

		k.onServer(s -> {
			friend.player.clearSleepingPos();
			friend.player.setPose(Pose.STANDING);
			friend.player.snapTo(c.getX() + 2.5, c.getY(), c.getZ() + 0.5);
		});
		k.setBlock(bed, Blocks.AIR.defaultBlockState());
		k.setBlock(bed.east(), Blocks.AIR.defaultBlockState());
		k.cmd("time set 1000");
		System.out.println("[ok] 隊友睡覺喚醒等待");
	}

	/**
	 * 過完夜晚跨進白天發 daybreak。
	 * 簡化：時間用 /time set 直接跳，不是真的過一夜。
	 */
	private void daybreakEvent(TestKit k) {
		// 過完夜晚跨進白天要發 daybreak
		k.cmd("time set 13000");
		k.ctx.waitTicks(5);
		k.cmd("time set 23500");
		k.ctx.waitTicks(5);
		var dawn = k.ai.call(k.ctx, "wait_events", McpTestClient.args("max_wait_sec", 5));
		check(dawn.text().contains("daybreak: time=day weather="), "應該收到 daybreak 事件：" + dawn.text());

		k.cmd("time set 1000");
		System.out.println("[ok] daybreak 事件");
	}

	/**
	 * get_advancements 列出看得到的未完成進度、多條件進度缺的條件，以及依分頁看已完成的；看不到的深層進度不列。
	 * 簡化：進度用 /advancement 指令給，不是實際玩出來的；測完收回全部進度。
	 */
	private void advancements(TestKit k) {
		var smeltIron = net.minecraft.resources.Identifier.withDefaultNamespace("story/smelt_iron");
		k.cmd("advancement grant @p only minecraft:story/smelt_iron");
		check(k.waitUntil(40, mc -> mc.getConnection().getAdvancements().get(smeltIron) != null),
			"先確認客戶端曾收到 story/smelt_iron");
		k.cmd("advancement revoke @p everything");
		k.cmd("advancement grant @p only minecraft:story/root");
		k.cmd("advancement grant @p only minecraft:adventure/root");
		k.cmd("advancement grant @p only minecraft:adventure/adventuring_time minecraft:plains");
		var adventuringTime = net.minecraft.resources.Identifier.withDefaultNamespace("adventure/adventuring_time");
		check(k.waitUntil(40, mc -> {
			var adv = mc.getConnection().getAdvancements();
			var node = adv.get(adventuringTime);
			return node != null && adv.progress().containsKey(node) && adv.progress().get(node).hasProgress();
		}), "客戶端沒收到 adventuring_time 的進度");

		var open = k.ai.call(k.ctx, "get_advancements", args());
		check(open.ok() && open.text().contains("[story] done=1/") && open.text().contains("- story/mine_stone "),
			"應該列出故事分頁看得到的未完成進度：" + open.text());
		check(!open.text().contains("story/smelt_iron"), "已完成進度往下兩層以外的不該列出：" + open.text());

		var adventure = k.ai.call(k.ctx, "get_advancements", args("tab", "adventure"));
		for (int page = 0; page < 10 && !adventure.text().contains("- adventure/adventuring_time "); page++) {
			var next = java.util.regex.Pattern.compile("next_offset=(\\d+)").matcher(adventure.text());
			if (!next.find()) break;
			adventure = k.ai.call(k.ctx, "get_advancements", args("tab", "adventure", "offset", Integer.parseInt(next.group(1))));
		}
		check(adventure.ok() && adventure.text().matches("(?s).*- adventure/adventuring_time type=challenge progress=1/\\d+ missing=.*")
			&& !adventure.text().contains("[story]"), "冒險分頁應列出 adventuring_time 的進度與缺的生態域：" + adventure.text());
		check(!adventure.text().matches("(?s).*missing=[^ ]*\\bplains\\b.*"), "已去過的生態域不該列為缺少：" + adventure.text());

		var done = k.ai.call(k.ctx, "get_advancements", args("tab", "story", "status", "done"));
		check(done.ok() && done.text().contains("done_ids=story/root") && !done.text().contains("- story/"),
			"status=done 只列已完成 ID：" + done.text());

		k.cmd("advancement revoke @p everything");
		System.out.println("[ok] get_advancements 分頁、缺少條件與已完成");
	}

	// ---- 戰鬥場地的情境 ----

	/**
	 * 短暫進出暗處、持續昏暗、補光，以及黑暗中遇到威脅的事件。
	 * 簡化：暗處是指令蓋的 3×3 石頭小屋；白天、晚上用 time set 直接跳；怪群是 3 隻沒有 AI 的殭屍。
	 */
	private void darknessIsAdvisory(TestKit k, BlockPos c) {
		k.clearInventory();
		BlockPos dark = c.east(12);
		String bounds = TestKit.pos(dark.offset(-1, 0, -1)) + " " + TestKit.pos(dark.offset(1, 2, 1));
		k.cmd("fill " + bounds + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(dark) + " " + TestKit.pos(dark.above()) + " minecraft:air");
		k.ctx.waitTicks(20);
		k.agent().events.drainAll();

		k.cmd("tp @p " + TestKit.pos(dark));
		int halfNotice = Observation.LOW_LIGHT_NOTICE_TICKS / 2;
		int beforeNotice = Observation.LOW_LIGHT_NOTICE_TICKS - 20;
		k.ctx.waitTicks(halfNotice);
		String brief = k.ai.call(k.ctx, "get_self").text();
		check(brief.contains("danger=medium reasons=dark,gear_weak")
			&& brief.contains("block_light=0 sky_light=0 sky_visible=false"), "白天的暗處應是中度風險：" + brief);
		check(!brief.contains("low_light:") && !brief.contains("danger_rising:"), "短暫昏暗不應發出告警：" + brief);

		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(10);
		k.cmd("tp @p " + TestKit.pos(dark));
		k.ctx.waitTicks(beforeNotice);
		String early = k.ai.call(k.ctx, "get_self").text();
		check(!early.contains("low_light:"), "回到亮處後應重新計算昏暗時間：" + early);
		k.ctx.waitTicks(Observation.LOW_LIGHT_NOTICE_TICKS - beforeNotice + 5);
		String sustained = k.ai.call(k.ctx, "get_self").text();
		check(sustained.lines().anyMatch(line -> line.contains("low_light: danger=medium")
				&& line.contains("pos=" + TestKit.pos(dark).replace(' ', ','))
				&& line.contains("block_light=0 sky_light=0 sky_visible=false"))
			&& !sustained.contains("danger_rising:"),
			"持續昏暗應送出附光照與座標的提醒：" + sustained);
		k.ctx.waitTicks(Observation.DANGER_CHECK_INTERVAL_TICKS + 5);
		String repeated = k.ai.call(k.ctx, "get_self").text();
		check(!repeated.contains("low_light:"), "同一段昏暗只提醒一次：" + repeated);
		k.setBlock(dark, Blocks.TORCH.defaultBlockState());
		k.ctx.waitTicks(15);
		String lit = k.ai.call(k.ctx, "get_self").text();
		check(lit.contains("danger=low"), "補光後應回到低度風險：" + lit);

		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + bounds + " minecraft:air");
		k.cmd("time set 18000");
		k.setBlock(c.east(), Blocks.TORCH.defaultBlockState());
		k.ctx.waitTicks(15);
		String outdoorLit = k.ai.call(k.ctx, "get_self").text();
		check(outdoorLit.contains("danger=low reasons=outdoors,gear_weak"), "夜間露天的火把應照亮腳下：" + outdoorLit);

		k.setBlock(c.east(), Blocks.AIR.defaultBlockState());
		for (int z = 0; z < 3; z++) {
			k.cmd("execute at @p run summon minecraft:zombie ~20 ~ ~" + z + " {NoAI:1b,PersistenceRequired:1b}");
		}
		// 跨越一次危險檢查週期(DANGER_CHECK_INTERVAL_TICKS)以觸發 danger_rising
		k.ctx.waitTicks(Observation.DANGER_CHECK_INTERVAL_TICKS + 2);
		String high = k.ai.call(k.ctx, "get_self").text();
		check(high.contains("danger_rising: danger=high") && high.contains("hostiles:3")
			&& !high.contains("low_light:"), "遇到怪群應直接告警：" + high);
		k.cmd("kill @e[type=minecraft:zombie]");
		System.out.println("[ok] 短暫昏暗、持續提醒、補光與怪群告警");
	}
}
