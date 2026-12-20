package blockagent.testkit.item;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComposterBlock;


import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.TestKit.waitFor;

/**
 * 身上物品的使用：吃喝、穿脫裝備、副手、睡覺、開門拉桿、堆肥桶、桶子撈倒。
 */
@SuppressWarnings("UnstableApiUsage")
public class ItemGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "ItemGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("drink_and_eat", (k, c) -> testConsumables(k));
			arena.test("unequip_slot", this::testUnequipSlot);
			arena.test("offhand_materials", this::testOffhandMaterials);
			arena.test("sleep_at_night", this::testSleepAtNight);
			arena.test("equip_armor_swap", (k, c) -> equipArmorSwap(k));
			arena.test("use_door_lever", this::useDoorLever);
			arena.test("composter_feed_and_collect", this::composterFeedAndCollect);
			arena.test("hoe_with_shield_offhand", this::hoeWithShieldOffhand);
			arena.test("bucket_rejects_liquid_target", this::bucketRejectsLiquidTarget);
			arena.test("bucket_rejects_occluded_target", this::bucketRejectsOccludedTarget);
			arena.test("bucket_pours_and_collects", this::bucketPoursAndCollects);
			arena.test("bucket_fills_cauldron", this::bucketFillsCauldron);
		}
		suite.finish();
	}
	/**
	 * 骨粉從桶頂彈開最遠幾格：javap 26.3 {@code ComposterBlock.extractProduce} 把骨粉生在桶頂(+1.01)、水平偏移 0.7 格內，
	 * {@code ItemEntity} 生成時水平初速在 ±0.1 格/tick，之後每 tick 依 {@code Block.getFriction} 衰減，滑不到 1 格；
	 * 取 3 格留給被擠動或滾下桶邊(經驗值)。
	 */
	private static final double BONE_MEAL_SCATTER = 3;

	/**
	 * 喝抗火藥水(match)與牛奶桶清除中毒、確認 effects= 回報與食物自動選擇不受影響。
	 * 簡化：藥水、牛奶、麵包由伺服器直接塞進背包；飢餓度和中毒用指令直接設。
	 */
	private void testConsumables(TestKit k) {
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			p.getInventory().add(PotionContents.createItemStack(Items.POTION, Potions.NIGHT_VISION));
			p.getInventory().add(PotionContents.createItemStack(Items.POTION, Potions.FIRE_RESISTANCE));
			p.getInventory().add(new ItemStack(Items.MILK_BUCKET));
			p.getInventory().add(new ItemStack(Items.BREAD, 2));
			p.getFoodData().setFoodLevel(20);
		});
		k.ctx.waitTicks(4);

		// 滿飽食度吃一般食物直接回 INVALID_ARGUMENT
		var fullBread = k.ai.call(k.ctx, "eat", args("item", "bread"));
		k.expectError(fullBread, "INVALID_ARGUMENT", "滿飽食度吃麵包應直接拒絕");

		// 滿飽食度喝指定抗火藥水：應成功並回報 effects= 含 fire_resistance
		String drinkFire = untilDone(k, k.ai.call(k.ctx, "eat", args("item", "potion", "match", "fire_resistance")), 15);
		check(drinkFire.contains("fire_resistance") && drinkFire.contains("effects="),
			"喝抗火藥水應回報 fire_resistance 效果：" + drinkFire);
		check(k.server.computeOnServer(s -> k.me(s).hasEffect(MobEffects.FIRE_RESISTANCE)),
			"伺服器端玩家應獲得抗火效果");

		// 給予中毒效果，喝牛奶桶清除並回報 effects=none
		k.onServer(s -> k.me(s).addEffect(new MobEffectInstance(MobEffects.POISON, 600, 0)));
		k.ctx.waitTicks(4);
		String milk = untilDone(k, k.ai.call(k.ctx, "eat", args("item", "milk_bucket")), 15);
		check(milk.contains("effects=none"), "喝牛奶應清除所有效果並回報 effects=none：" + milk);
		check(k.server.computeOnServer(s -> !k.me(s).hasEffect(MobEffects.POISON)), "伺服器端應已清除中毒");

		// 飢餓但未觸發 EAT 反射(<=14)時省略 item：自動挑安全食物(麵包)，不喝剩餘的夜視藥水
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(16));
		k.ctx.waitTicks(4);
		String autoEat = untilDone(k, k.ai.call(k.ctx, "eat", args()), 15);
		check(autoEat.contains("ate=bread"), "自動進食應挑麵包而非藥水：" + autoEat);
		System.out.println("[ok] 喝藥水、牛奶解毒、effects= 回報與自動食物選擇");
	}

	/**
	 * equip(item=none) 純卸裝：頭盔與副手回到主背包，空欄重複卸下回 already_empty。
	 * 簡化：頭盔與盾牌由指令直接裝備。
	 */
	private void testUnequipSlot(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.cmd("item replace entity @p armor.head with minecraft:diamond_helmet");
		k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
		k.ctx.waitTicks(4);

		var unHead = k.ai.call(k.ctx, "equip", args("item", "none", "slot", "head"));
		check(unHead.ok() && unHead.text().contains("OK unequipped"), "應可純卸頭盔：" + unHead.text());
		var unHeadAgain = k.ai.call(k.ctx, "equip", args("item", "none", "slot", "head"));
		check(unHeadAgain.ok() && unHeadAgain.text().contains("OK already_empty"), "空裝備欄卸下應回 already_empty：" + unHeadAgain.text());
		var unOff = k.ai.call(k.ctx, "equip", args("item", "none", "slot", "offhand"));
		check(unOff.ok() && unOff.text().contains("OK unequipped"), "應可純卸副手：" + unOff.text());
		k.ctx.waitTicks(4);
		check(k.server.computeOnServer(s -> k.me(s).getItemBySlot(EquipmentSlot.HEAD).isEmpty()
			&& k.me(s).getOffhandItem().isEmpty()
			&& k.me(s).getInventory().countItem(Items.DIAMOND_HELMET) == 1
			&& k.me(s).getInventory().countItem(Items.SHIELD) == 1),
			"卸下的頭盔和盾牌應回到主背包");
		System.out.println("[ok] 純卸裝");
	}

	/** 白天事前擋下；晚上走到幾格外的床邊躺下，天亮後起床。 */
	private void testSleepAtNight(TestKit k, BlockPos c) {
		k.ai.call(k.ctx, "stop");
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos bed = c.east(6);
		k.onServer(s -> TestKit.placeRedBed(s.overworld(), bed));
		k.cmd("time set 1000");
		check(k.waitUntil(100, mc -> mc.level.getBlockState(bed).is(net.minecraft.tags.BlockTags.BEDS)), "客戶端沒看到床");
		var at = args("x", bed.getX(), "y", bed.getY(), "z", bed.getZ());
		k.expectError(k.ai.call(k.ctx, "sleep", at), "INVALID_ARGUMENT", "白天 sleep");

		k.cmd("time set 18000");
		k.ctx.waitTicks(TestKit.ticks(1));
		String slept = TestKit.untilDone(k, k.ai.call(k.ctx, "sleep", at), 30);
		check(slept.contains("task_done") && slept.contains("asleep=true"), "晚上應走到床邊睡著：" + slept);
		check(k.server.computeOnServer(s -> k.me(s).isSleeping()), "伺服器上應在睡覺");

		k.cmd("time set 1000");
		check(k.waitUntil(100, mc -> !mc.player.isSleeping()), "天亮後應起床");
		k.cmd("fill " + TestKit.pos(bed.offset(-1, 0, -1)) + " " + TestKit.pos(bed.offset(1, 0, 1)) + " minecraft:air replace #minecraft:beds");
		System.out.println("[ok] 晚上走到床邊睡覺");
	}

	/**
	 * 副手持有材料時的 chest(put)、drop、place_block、smelt 一致性。
	 * 簡化：箱子與熔爐用指令放在身邊；材料用指令放到副手。
	 */
	private void testOffhandMaterials(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos chestPos = c.east(2);
		k.setBlock(chestPos, Blocks.CHEST.defaultBlockState());
		k.clearInventory();
		k.cmd("item replace entity @p weapon.offhand with minecraft:cobblestone 4");
		k.ctx.waitTicks(4);
		var putItems = new com.google.gson.JsonObject();
		putItems.addProperty("cobblestone", 2);
		var putRes = k.ai.call(k.ctx, "chest", args("action", "put", "x", chestPos.getX(), "y", chestPos.getY(), "z", chestPos.getZ(), "items", putItems));
		check(putRes.ok() && putRes.text().contains("task_done"), "副手材料 chest(put) 應成功：" + putRes.text());

		k.clearInventory();
		k.cmd("item replace entity @p weapon.offhand with minecraft:dirt 2");
		k.ctx.waitTicks(4);
		var dropRes = k.ai.call(k.ctx, "drop", args("item", "dirt", "count", 1));
		check(dropRes.ok() && dropRes.text().contains("count=1"), "副手材料 drop 應成功：" + dropRes.text());
		check(waitFor(k, TestKit.ticks(2), () -> k.server.computeOnServer(s -> {
			var p = k.me(s);
			int ground = s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
				p.getBoundingBox().inflate(5), e -> e.getItem().is(Items.DIRT)).stream().mapToInt(e -> e.getItem().getCount()).sum();
			return ground == 1 && p.getOffhandItem().is(Items.DIRT) && p.getOffhandItem().getCount() == 1
				&& blockagent.game.Inv.count(p, Items.DIRT) == 0;
		})), "丟棄兩塊副手泥土中的一塊後，伺服器應地上和身上各一塊");
		BlockPos placePos = c.west(2);
		var placeRes = k.ai.call(k.ctx, "place_block", args("item", "dirt", "x", placePos.getX(), "y", placePos.getY(), "z", placePos.getZ()));
		check(placeRes.ok() && placeRes.text().contains("OK placed"), "副手材料 place_block 應成功：" + placeRes.text());
		k.setBlock(placePos, Blocks.AIR.defaultBlockState());

		BlockPos furnPos = c.north(2);
		k.setBlock(furnPos, Blocks.FURNACE.defaultBlockState());
		k.clearInventory();
		k.cmd("item replace entity @p weapon.offhand with minecraft:raw_iron 1");
		k.give("minecraft:coal", 1);
		var smeltOff = k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 1, "fuel", "coal"));
		check(smeltOff.ok() && smeltOff.text().contains("task_done"), "副手原料 smelt 應成功：" + smeltOff.text());
		k.setBlock(furnPos, Blocks.AIR.defaultBlockState());
		k.setBlock(chestPos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 副手材料一致化");
	}

	/**
	 * equip 換護甲：伺服器上穿新的，舊的回背包。
	 * 簡化：護甲用指令給。
	 */
	private void equipArmorSwap(TestKit k) {
		k.clearInventory();
		k.cmd("item replace entity @p armor.chest with minecraft:iron_chestplate");
		k.give("minecraft:diamond_chestplate", 1);
		var armor = k.ai.call(k.ctx, "equip", args("item", "diamond_chestplate", "slot", "armor"));
		check(armor.ok(), "護甲無法換裝：" + armor.text());
		k.ctx.waitTicks(8);
		String equipped = k.server.computeOnServer(s -> k.me(s).getItemBySlot(EquipmentSlot.CHEST).getItem()
			+ " old=" + k.me(s).getInventory().countItem(Items.IRON_CHESTPLATE));
		check(equipped.contains("diamond_chestplate") && equipped.contains("old=1"), "伺服器應穿新甲，舊甲回背包：" + equipped);

		System.out.println("[ok] 護甲互換");
	}

	/**
	 * use_block 開關門、拉拉桿，回報方塊狀態。
	 * 簡化：門和拉桿用指令放在身邊。
	 */
	private void useDoorLever(TestKit k, BlockPos c) {
		BlockPos door = c.south(2), lever = c.west(2);
		k.cmd("setblock " + TestKit.pos(door) + " minecraft:oak_door[facing=north,half=lower,open=false]");
		k.cmd("setblock " + TestKit.pos(door.above()) + " minecraft:oak_door[facing=north,half=upper,open=false]");
		k.cmd("setblock " + TestKit.pos(lever) + " minecraft:lever[face=floor]");
		k.ctx.waitTicks(5);
		check(useBlock(k, door).text().contains("open=true"), "門應回報 open=true");
		check(useBlock(k, door).text().contains("open=false"), "門應回報 open=false");
		var pulled = useBlock(k, lever);
		check(pulled.ok() && pulled.text().contains("powered=true"), "拉桿應回報 powered=true：" + pulled.text());
		k.setBlock(door.above(), Blocks.AIR.defaultBlockState());
		k.setBlock(door, Blocks.AIR.defaultBlockState());
		k.setBlock(lever, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 門和拉桿狀態");
	}

	/**
	 * 堆肥桶投料與收骨粉：use_item 回報伺服器確認後的層數與消耗，第 7 層等熟成不誤報成功，
	 * 滿 8 層後用 use_block 與 use_item 皆可收骨粉並撿進背包。
	 * 簡化：堆肥桶與種子以指令給在腳邊(距離 1 格內以利自動撿取桶頂掉落的骨粉)。
	 */
	private void composterFeedAndCollect(TestKit k, BlockPos c) {
		BlockPos composter = c.east();
		k.setBlock(composter, Blocks.COMPOSTER.defaultBlockState());
		k.ctx.waitTicks(5);

		// 空手點未滿堆肥桶：use_block 應回報目前層數
		var emptyBlock = useBlock(k, composter);
		k.expectError(emptyBlock, "INVALID_ARGUMENT", "未滿堆肥桶 use_block 應回報未就緒");
		check(emptyBlock.text().contains("level=0"), "未滿堆肥桶 use_block 應含 level=0：" + emptyBlock.text());

		k.give("minecraft:wheat_seeds", Item.DEFAULT_MAX_STACK_SIZE);
		k.give("minecraft:stick", 1);
		k.ctx.waitTicks(5);

		var nonCompostable = k.ai.call(k.ctx, "use_item",
			args("item", "stick", "x", composter.getX(), "y", composter.getY(), "z", composter.getZ()));
		k.expectError(nonCompostable, "INVALID_ARGUMENT", "不可堆肥物品應拒絕");
		check(nonCompostable.text().contains("level=0"), "不可堆肥物品錯誤應含 level=0：" + nonCompostable.text());

		// 連續投小麥種子直到第 7 層(原版小麥種子單次升層機率 30%，給足一組幾乎必然填滿)
		boolean reachedFull = false;
		int prevSeeds = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS));
		for (int i = 0; i < Item.DEFAULT_MAX_STACK_SIZE; i++) {
			var fed = k.ai.call(k.ctx, "use_item",
				args("item", "wheat_seeds", "x", composter.getX(), "y", composter.getY(), "z", composter.getZ()));
			check(fed.ok(), "投小麥種子進堆肥桶應成功：" + fed.text());
			check(fed.text().contains("level="), "投料後應回報層數：" + fed.text());
			check(fed.text().contains("inv_change=wheat_seeds:-1"),
				"ack 後應回報消耗 1 顆種子：" + fed.text());
			int nowSeeds = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS));
			check(nowSeeds == prevSeeds - 1, "每次投料應消耗 1 顆種子：prev=" + prevSeeds + " now=" + nowSeeds);
			prevSeeds = nowSeeds;
			if (fed.text().contains("level=" + ComposterBlock.MAX_LEVEL)) {
				check(fed.text().contains("full=true"), "到第 7 層應提示已滿：" + fed.text());
				reachedFull = true;
				break;
			}
		}
		check(reachedFull, "連續投入種子應填到第 7 層");

		// 第 7 層等待 20 tick 熟成期間再投應回報等熟成且不扣種子
		int seedsAtFull = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS));
		var feedAt7 = k.ai.call(k.ctx, "use_item",
			args("item", "wheat_seeds", "x", composter.getX(), "y", composter.getY(), "z", composter.getZ()));
		k.expectError(feedAt7, "INVALID_ARGUMENT", "第 7 層等待熟成時投料不該誤報成功");
		check(feedAt7.text().contains("level=" + ComposterBlock.MAX_LEVEL), "第 7 層錯誤應含 level=7：" + feedAt7.text());
		check(k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS)) == seedsAtFull, "第 7 層投料不應消耗種子");

		// 等原版 20 tick 熟成到第 8 層，再用 use_block 收骨粉
		check(waitFor(k, TestKit.ticks(2), () -> k.server.computeOnServer(
			s -> s.overworld().getBlockState(composter).getValue(ComposterBlock.LEVEL) == ComposterBlock.READY)),
			"堆肥桶應在 20 tick 後熟成為第 8 層");
		var collected = useBlock(k, composter);
		check(collected.ok() && collected.text().contains("level=0") && collected.text().contains("collected=bone_meal"),
			"第 8 層 use_block 應收骨粉並歸零：" + collected.text());
		check(waitFor(k, TestKit.ticks(2), () -> boneMealMade(k, composter) >= 1), "收骨粉應在桶頂掉出骨粉");
		check(k.server.computeOnServer(
			s -> s.overworld().getBlockState(composter).getValue(ComposterBlock.LEVEL) == ComposterBlock.MIN_LEVEL),
			"收完骨粉後伺服器端堆肥桶應回到第 0 層");

		// 第 8 層手上拿著可堆肥物用 use_item 也應直接收骨粉、不扣種子
		k.setBlock(composter, Blocks.COMPOSTER.defaultBlockState().setValue(ComposterBlock.LEVEL, ComposterBlock.READY));
		k.ctx.waitTicks(5);
		int seedsBeforeCollect = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS));
		var collectedByItem = k.ai.call(k.ctx, "use_item",
			args("item", "wheat_seeds", "x", composter.getX(), "y", composter.getY(), "z", composter.getZ()));
		check(collectedByItem.ok() && collectedByItem.text().contains("level=0") && collectedByItem.text().contains("collected=bone_meal"),
			"第 8 層 use_item 應直接收骨粉並歸零：" + collectedByItem.text());
		check(k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.WHEAT_SEEDS)) == seedsBeforeCollect, "第 8 層用 use_item 收骨粉不應消耗種子");
		check(waitFor(k, TestKit.ticks(2), () -> boneMealMade(k, composter) >= 2), "第二次收也應掉出骨粉");

		k.setBlock(composter, Blocks.AIR.defaultBlockState());
		// 沒撿到的骨粉留在地上會被同一個場地之後的情境撿走
		k.onServer(s -> s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
			new net.minecraft.world.phys.AABB(composter).inflate(BONE_MEAL_SCATTER), e -> e.getItem().is(Items.BONE_MEAL))
			.forEach(net.minecraft.world.entity.Entity::discard));
		System.out.println("[ok] 堆肥桶投料、熟成與收骨粉");
	}

	/** 這一輪收到的骨粉一共幾個：工具只把骨粉丟在桶頂(會隨機彈開，見 ActionTools.appendComposter)，撿進背包的和還在附近地上的都算。 */
	private static int boneMealMade(TestKit k, BlockPos composter) {
		return k.server.computeOnServer(s -> Inv.count(k.me(s), Items.BONE_MEAL)
			+ s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
				new net.minecraft.world.phys.AABB(composter).inflate(BONE_MEAL_SCATTER),
				e -> e.getItem().is(Items.BONE_MEAL)).stream().mapToInt(e -> e.getItem().getCount()).sum());
	}

	private static McpTestClient.Result useBlock(TestKit k, BlockPos p) {
		return k.ai.call(k.ctx, "use_block", args("x", p.getX(), "y", p.getY(), "z", p.getZ()));
	}

	/** 平坦場地用原版熔岩源與石頭重現，檢查失敗後水桶與世界狀態。 */
	private void bucketRejectsLiquidTarget(TestKit k, BlockPos c) {
		BlockPos lava = c.north(3);
		BlockPos wall = c.north().above();
		k.setBlock(lava, Blocks.LAVA.defaultBlockState());
		k.setBlock(wall, Blocks.STONE.defaultBlockState());
		k.give("water_bucket", 1);

		var result = useBucketAt(k, "water_bucket", lava);
		k.expectError(result, "INVALID_ARGUMENT", "滿桶直接瞄熔岩應拒絕");
		check(result.reason().contains("liquid block"), "直接瞄液體應提示改瞄方塊面：" + result.text());
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(lava).is(Blocks.LAVA)), "熔岩源應保留");
		checkBucketDidNotPour(k, wall.south());
	}

	/** 平坦場地用一格石頭擋住視線，檢查沒有對擋路的石頭倒水。 */
	private void bucketRejectsOccludedTarget(TestKit k, BlockPos c) {
		BlockPos wall = c.north().above();
		BlockPos behind = c.north(3).above();
		k.setBlock(wall, Blocks.STONE.defaultBlockState());
		k.setBlock(behind, Blocks.STONE.defaultBlockState());
		k.give("water_bucket", 1);

		var result = useBucketAt(k, "water_bucket", behind);
		k.expectError(result, "INVALID_ARGUMENT", "滿桶瞄被擋的石頭應拒絕");
		check(result.reason().contains("does not hit"), "被擋時應提示視線：" + result.text());
		checkBucketDidNotPour(k, wall.south());
	}

	/** 原版水桶倒在可見石面的鄰格，空桶能以回報的來源格舀回來。 */
	private void bucketPoursAndCollects(TestKit k, BlockPos c) {
		BlockPos support = c.north(3).below();
		BlockPos water = support.above();
		k.give("water_bucket", 1);

		var poured = useBucketAt(k, "water_bucket", support);
		check(poured.ok() && poured.text().contains("fluid_target=" + Fmt.pos(water)), "水桶應回報落點：" + poured.text());
		check(waitFor(k, TestKit.ticks(2), () -> k.server.computeOnServer(s -> {
			var fluid = s.overworld().getFluidState(water);
			return fluid.is(FluidTags.WATER) && fluid.isSource();
		})), "伺服器應在回報格生成水源");

		var collected = useBucketAt(k, "bucket", water);
		check(collected.ok() && collected.text().contains("fluid_target=" + Fmt.pos(water)), "空桶應舀到回報格：" + collected.text());
		check(waitFor(k, TestKit.ticks(2), () -> k.server.computeOnServer(s ->
			!s.overworld().getFluidState(water).isSource() && Inv.count(k.me(s), Items.WATER_BUCKET) == 1)),
			"伺服器應移除指定水源並歸還水桶");
	}

	/** 原版手持水桶對自己放的煉藥鍋使用，應在點擊格直接裝滿。 */
	private void bucketFillsCauldron(TestKit k, BlockPos c) {
		BlockPos cauldron = c.north(3);
		k.give("cauldron", 1);
		var placed = k.ai.call(k.ctx, "place_block", args("item", "cauldron", "x", cauldron.getX(), "y", cauldron.getY(), "z", cauldron.getZ()));
		check(placed.ok(), "應能先放自己的煉藥鍋：" + placed.text());
		k.give("water_bucket", 1);

		var result = useBucketAt(k, "water_bucket", cauldron);
		check(result.ok(), "應能用水桶裝滿煉藥鍋：" + result.text());
		check(waitFor(k, TestKit.ticks(2), () -> k.server.computeOnServer(s -> s.overworld().getBlockState(cauldron).is(Blocks.WATER_CAULDRON))),
			"伺服器煉藥鍋應裝滿水");
	}

	private static McpTestClient.Result useBucketAt(TestKit k, String item, BlockPos pos) {
		return k.ai.call(k.ctx, "use_item", args("item", item, "x", pos.getX(), "y", pos.getY(), "z", pos.getZ()));
	}

	private static void checkBucketDidNotPour(TestKit k, BlockPos besideWall) {
		k.ctx.waitTicks(TestKit.ticks(1));
		check(k.server.computeOnServer(s -> Inv.count(k.me(s), Items.WATER_BUCKET) == 1
			&& s.overworld().getFluidState(besideWall).isEmpty()), "拒絕後應保留滿桶且擋路石頭前方沒有水");
	}

	/**
	 * 副手拿盾牌時，use_item(石鋤) 與 till_and_plant 都能鋤地，盾牌留在副手。
	 * 簡化：草方塊只有兩格，用指令放。
	 */
	private void hoeWithShieldOffhand(TestKit k, BlockPos c) {
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c.offset(5, 0, 0)));
		k.ctx.waitTicks(5);
		BlockPos grass1 = c.offset(6, -1, 3), grass2 = c.offset(7, -1, 3);
		k.setBlock(grass1, Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(grass2, Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(grass1.above(), Blocks.AIR.defaultBlockState());
		k.setBlock(grass2.above(), Blocks.AIR.defaultBlockState());
		k.give("minecraft:shield", 1);
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 2);
		k.ctx.waitTicks(5);
		check(k.ai.call(k.ctx, "equip", args("item", "shield", "slot", "offhand")).ok(), "裝備盾牌到副手失敗");
		var hoe = k.ai.call(k.ctx, "use_item", args("item", "stone_hoe", "x", grass1.getX(), "y", grass1.getY(), "z", grass1.getZ()));
		check(hoe.ok(), "副手拿盾牌時 use_item(stone_hoe) 應該成功：" + hoe.text());
		var farm = k.ai.call(k.ctx, "till_and_plant", args(
			"from", grass2.getX() + "," + grass2.getY() + "," + grass2.getZ(),
			"to", grass2.getX() + "," + grass2.getY() + "," + grass2.getZ(),
			"seed", "wheat_seeds"));
		String farmText = TestKit.untilEnds(k, farm.text(), 20);
		check(farm.ok() && farmText.contains("task_done: task=till_and_plant"), "副手拿盾牌時 till_and_plant 應該成功：" + farmText);
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(grass1).is(Blocks.FARMLAND)
			&& s.overworld().getBlockState(grass2).is(Blocks.FARMLAND)
			&& s.overworld().getBlockState(grass2.above()).is(Blocks.WHEAT)), "伺服器端應變成耕地與小麥");
		check(k.ctx.computeOnClient(mc -> mc.player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD)), "鋤地後盾牌應留在副手");

		k.setBlock(grass1, Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(grass2, Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(grass2.above(), Blocks.AIR.defaultBlockState());
		k.clearInventory();
		System.out.println("[ok] 副手拿盾牌時 use_item(鋤頭) 與 till_and_plant 都能鋤地，盾牌留在副手");
	}
}
