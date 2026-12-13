package blockagent.testkit;

import blockagent.game.Fmt;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.Heightmap;


import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.finishTask;
import static blockagent.testkit.TestKit.waitFor;

/**
 * 物品類工具：裝備、吃喝、箱子、合成、熔爐、附魔台、鐵砧、砂輪、鍛造台、切石機、釀造台、村民交易、門和拉桿、寫告示牌與書。
 */
@SuppressWarnings("UnstableApiUsage")
public class ItemGameTest implements FabricClientGameTest {
	/**
	 * 骨粉從桶頂彈開最遠幾格：javap 26.3 {@code ComposterBlock.extractProduce} 把骨粉生在桶頂(+1.01)、水平偏移 0.7 格內，
	 * {@code ItemEntity} 生成時水平初速在 ±0.1 格/tick，之後每 tick 依 {@code Block.getFriction} 衰減，滑不到 1 格；
	 * 取 3 格留給被擠動或滾下桶邊(經驗值)。
	 */
	private static final double BONE_MEAL_SCATTER = 3;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "ItemGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("drink_and_eat", (k, c) -> testConsumables(k));
			arena.test("unequip_slot", this::testUnequipSlot);
			arena.test("chest_take_by_attr", this::testChestTakeByAttr);
			arena.test("offhand_materials", this::testOffhandMaterials);
			arena.test("sleep_at_night", this::testSleepAtNight);
			arena.test("deposit_sorts_into_own_chests", this::depositSortsIntoOwnChests);
			arena.test("deposit_uses_empty_chest_for_incompatible_stack", this::depositUsesEmptyChestForIncompatibleStack);
			arena.test("smelt_station_list_take", this::testSmeltFastAndListTake);
			arena.test("equip_armor_swap", (k, c) -> equipArmorSwap(k));
			arena.test("use_door_lever", this::useDoorLever);
			arena.test("composter_feed_and_collect", this::composterFeedAndCollect);
			arena.test("hoe_with_shield_offhand", this::hoeWithShieldOffhand);
			arena.test("bucket_rejects_liquid_target", this::bucketRejectsLiquidTarget);
			arena.test("bucket_rejects_occluded_target", this::bucketRejectsOccludedTarget);
			arena.test("bucket_pours_and_collects", this::bucketPoursAndCollects);
			arena.test("bucket_fills_cauldron", this::bucketFillsCauldron);
			arena.test("craft_in_batches", (k, c) -> craftInBatches(k));
			arena.test("craft_resume_after_pause", this::craftResumeAfterPause);
			arena.test("smelt_resume_after_pause", (k, c) -> smeltResumeAfterPause(k));
			arena.test("offhand_craft_equip", (k, c) -> offhandCraftAndEquip(k));
			arena.test("smelt_announced_furnace", this::smeltUsesAnnouncedFurnace);
			arena.test("enchant", this::testEnchant);
			arena.test("anvil", this::testAnvil);
			arena.test("grindstone", this::testGrindstone);
			arena.test("smithing_netherite", this::smithingNetherite);
			arena.test("smithing_trim", this::smithingTrim);
			arena.test("smithing_missing", this::smithingMissing);
			arena.test("trade_villager", this::tradeVillager);
			arena.test("trade_full_result", this::tradeFullResult);
			arena.test("stonecut_place_and_batches", this::stonecutPlaceAndBatches);
			arena.test("stonecut_full_result", this::stonecutFullResult);
			arena.test("stonecut_suspend_after_take", this::stonecutSuspendAfterTake);
			arena.test("smelt_fuel_fallback", this::smeltFuelFallback);
			arena.test("smelt_multi_furnace_split", this::smeltMultiFurnaceSplit);
			arena.test("smelt_skips_busy_furnaces", this::smeltSkipsBusyFurnaces);
			arena.test("smelt_take_later", this::smeltTakeLater);
			arena.test("brew", this::testBrewFireResistanceFromScratch);
			arena.test("craft_in_place", this::craftInShelter);
			arena.test("write_sign_and_book", this::writeSignAndBook);
		}
		try (var arena = suite.optInVanillaArena(k -> {
			k.difficulty("normal");
			k.cmd("gamerule spawn_mobs true");
			k.cmd("gamerule spawn_monsters true");
			k.onServer(net.minecraft.server.MinecraftServer::updateMobSpawningFlags);
			BlockPos c = k.server.computeOnServer(s -> {
				int x = k.me(s).getBlockX(), z = k.me(s).getBlockZ();
				s.overworld().getChunk(x >> 4, z >> 4);
				return new BlockPos(x, s.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
			});
			k.cmd("tp @p " + TestKit.pos(c));
			k.start();
			return c;
		})) {
			arena.test("realistic_smithing_upgrade", (k, c) -> realisticSmithingUpgrade(k));
		}
		suite.finish();
	}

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
		String drinkFire = finishTask(k, 15, k.ai.call(k.ctx, "eat", args("item", "potion", "match", "fire_resistance")));
		check(drinkFire.contains("fire_resistance") && drinkFire.contains("effects="),
			"喝抗火藥水應回報 fire_resistance 效果：" + drinkFire);
		check(k.server.computeOnServer(s -> k.me(s).hasEffect(MobEffects.FIRE_RESISTANCE)),
			"伺服器端玩家應獲得抗火效果");

		// 給予中毒效果，喝牛奶桶清除並回報 effects=none
		k.onServer(s -> k.me(s).addEffect(new MobEffectInstance(MobEffects.POISON, 600, 0)));
		k.ctx.waitTicks(4);
		String milk = finishTask(k, 15, k.ai.call(k.ctx, "eat", args("item", "milk_bucket")));
		check(milk.contains("effects=none"), "喝牛奶應清除所有效果並回報 effects=none：" + milk);
		check(k.server.computeOnServer(s -> !k.me(s).hasEffect(MobEffects.POISON)), "伺服器端應已清除中毒");

		// 飢餓但未觸發 EAT 反射(<=14)時省略 item：自動挑安全食物(麵包)，不喝剩餘的夜視藥水
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(16));
		k.ctx.waitTicks(4);
		String autoEat = finishTask(k, 15, k.ai.call(k.ctx, "eat", args()));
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
	 * chest(action=take) 依 id[屬性] 精準取出附魔書、藥水、高耐久鎬。
	 * 簡化：箱子用指令放在身邊；附魔書、藥水、工具耐久由伺服器直接設好再放進去。
	 */
	private void testChestTakeByAttr(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos chestPos = c.east(2);
		k.setBlock(chestPos, Blocks.CHEST.defaultBlockState());
		k.clearInventory();
		k.onServer(s -> {
			var reg = s.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
			ChestBlockEntity be = (ChestBlockEntity) s.overworld().getBlockEntity(chestPos);
			// 附魔書使用 STORED_ENCHANTMENTS
			ItemStack mendingBook = new ItemStack(Items.ENCHANTED_BOOK);
			var storedMending = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
				net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
			storedMending.set(reg.getOrThrow(Enchantments.MENDING), 1);
			mendingBook.set(DataComponents.STORED_ENCHANTMENTS, storedMending.toImmutable());

			ItemStack sharpBook = new ItemStack(Items.ENCHANTED_BOOK);
			var storedSharp = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
				net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
			storedSharp.set(reg.getOrThrow(Enchantments.SHARPNESS), 3);
			sharpBook.set(DataComponents.STORED_ENCHANTMENTS, storedSharp.toImmutable());

			ItemStack wornPick = new ItemStack(Items.DIAMOND_PICKAXE);
			wornPick.setDamageValue(1400);
			ItemStack freshPick = new ItemStack(Items.DIAMOND_PICKAXE);
			freshPick.setDamageValue(20);

			be.setItem(0, sharpBook);
			be.setItem(1, mendingBook);
			be.setItem(2, PotionContents.createItemStack(Items.POTION, Potions.NIGHT_VISION));
			be.setItem(3, PotionContents.createItemStack(Items.POTION, Potions.FIRE_RESISTANCE));
			be.setItem(4, wornPick);
			be.setItem(5, freshPick);
			be.setChanged();
		});
		k.ctx.waitTicks(4);

		var takeItems = new com.google.gson.JsonObject();
		takeItems.addProperty("enchanted_book[mending]", 1);
		takeItems.addProperty("potion[fire_resistance]", 1);
		takeItems.addProperty("diamond_pickaxe[best_dur]", 1);
		var taken = k.ai.call(k.ctx, "chest", args("action", "take", "x", chestPos.getX(), "y", chestPos.getY(), "z", chestPos.getZ(), "items", takeItems));
		check(taken.ok() && taken.text().contains("task_done"), "依屬性取物應成功：" + taken.text());
		k.ctx.waitTicks(4);
		check(k.server.computeOnServer(s -> {
			var inv = k.me(s).getInventory();
			boolean hasMending = false, hasFirePot = false, hasFreshPick = false;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = inv.getItem(i);
				if (st.is(Items.ENCHANTED_BOOK)) {
					var stored = st.get(DataComponents.STORED_ENCHANTMENTS);
					if (stored != null && stored.entrySet().stream().anyMatch(e -> e.getKey().getRegisteredName().endsWith("mending"))) {
						hasMending = true;
					}
				}
				if (st.is(Items.POTION)) {
					var pc = st.get(DataComponents.POTION_CONTENTS);
					if (pc != null && pc.is(Potions.FIRE_RESISTANCE)) hasFirePot = true;
				}
				if (st.is(Items.DIAMOND_PICKAXE) && st.getDamageValue() == 20) hasFreshPick = true;
			}
			return hasMending && hasFirePot && hasFreshPick;
		}), "應精準拿到修補書、抗火藥水與高耐久鑽石鎬");
		k.setBlock(chestPos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 箱子依屬性取物");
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
	 * deposit 把背包依箱子現有內容歸位：圓石回圓石箱(泥土同類跟進)、生金跟生鐵放一起、腐肉進空格最多的箱子；
	 * 工具、武器、護甲、食物、火把與副手盾牌留在身上，keep 額外留的圓石也留著；別人的箱子沒被放東西，原有的物品也都還在。
	 * 簡化：箱子用指令放在身邊，自己的三個用 markOwned 標記，別人的那個是伺服器直接放的；箱子原有物品由伺服器直接塞。
	 */
	private void depositSortsIntoOwnChests(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos stoneChest = c.east(2), oreChest = c.west(2), emptyChest = c.north(2), othersChest = c.south(2);
		for (BlockPos p : List.of(stoneChest, oreChest, emptyChest, othersChest)) k.setBlock(p, Blocks.CHEST.defaultBlockState());
		k.onServer(s -> {
			var lvl = s.overworld();
			((ChestBlockEntity) lvl.getBlockEntity(stoneChest)).setItem(0, new ItemStack(Items.COBBLESTONE, 10));
			((ChestBlockEntity) lvl.getBlockEntity(oreChest)).setItem(0, new ItemStack(Items.RAW_IRON, 5));
			((ChestBlockEntity) lvl.getBlockEntity(othersChest)).setItem(0, new ItemStack(Items.DIRT, 1));
		});
		k.clearInventory();
		for (String[] g : new String[][]{{"diamond_pickaxe", "1"}, {"iron_sword", "1"}, {"iron_helmet", "1"}, {"bread", "5"},
			{"torch", "16"}, {"cobblestone", "84"}, {"raw_iron", "12"}, {"raw_gold", "3"}, {"dirt", "30"}, {"rotten_flesh", "4"}}) {
			k.give("minecraft:" + g[0], Integer.parseInt(g[1]));
		}
		k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
		k.ctx.waitTicks(4);

		k.expectError(k.ai.call(k.ctx, "deposit", args()), "NO_STATION", "附近只有別人的箱子時不分類存放");
		k.ctx.runOnClient(mc -> {
			for (BlockPos p : List.of(stoneChest, oreChest, emptyChest)) k.agent().tracker.markOwned(p, mc.level.getBlockState(p));
		});
		var keep = new com.google.gson.JsonObject();
		keep.addProperty("cobblestone", 16);
		String text = finishTask(k, 60, k.ai.call(k.ctx, "deposit", args("keep", keep)));
		check(text.contains("task_done") && text.contains("left=none"), "應全部歸位：" + text);

		java.util.function.BiFunction<BlockPos, net.minecraft.world.item.Item, Integer> inChest = (p, item) -> k.server.computeOnServer(s -> {
			var be = (ChestBlockEntity) s.overworld().getBlockEntity(p);
			int n = 0;
			for (int i = 0; i < be.getContainerSize(); i++) if (be.getItem(i).is(item)) n += be.getItem(i).getCount();
			return n;
		});
		check(inChest.apply(stoneChest, Items.COBBLESTONE) == 10 + 84 - 16, "圓石應放回圓石箱、留 16 個：" + text);
		check(inChest.apply(stoneChest, Items.DIRT) == 30, "泥土應跟圓石放一起：" + text);
		check(inChest.apply(oreChest, Items.RAW_IRON) == 17 && inChest.apply(oreChest, Items.RAW_GOLD) == 3, "生鐵、生金應放進礦物箱：" + text);
		check(inChest.apply(emptyChest, Items.ROTTEN_FLESH) == 4, "腐肉應放進空格最多的箱子：" + text);
		check(k.server.computeOnServer(s -> {
			var be = (ChestBlockEntity) s.overworld().getBlockEntity(othersChest);
			int filled = 0;
			for (int i = 0; i < be.getContainerSize(); i++) if (!be.getItem(i).isEmpty()) filled++;
			return filled == 1 && be.getItem(0).is(Items.DIRT) && be.getItem(0).getCount() == 1;
		}), "別人的箱子應原封不動：" + text);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			var inv = p.getInventory();
			return inv.countItem(Items.DIAMOND_PICKAXE) == 1 && inv.countItem(Items.IRON_SWORD) == 1 && inv.countItem(Items.IRON_HELMET) == 1
				&& inv.countItem(Items.BREAD) == 5 && inv.countItem(Items.TORCH) == 16 && inv.countItem(Items.COBBLESTONE) == 16
				&& inv.countItem(Items.RAW_IRON) == 0 && inv.countItem(Items.DIRT) == 0 && inv.countItem(Items.ROTTEN_FLESH) == 0
				&& p.getOffhandItem().is(Items.SHIELD);
		}), "隨身物品、keep 的圓石與副手盾牌應留在身上：" + text);
		for (BlockPos p : List.of(stoneChest, oreChest, emptyChest, othersChest)) k.setBlock(p, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] deposit 依箱子內容歸位，留下隨身物品，不碰別人的箱子");
	}

	/**
	 * 普通圓石的部分堆疊只收普通圓石，改名且堆疊上限為 1 的圓石改放另一個空箱。
	 * 簡化：伺服器直接準備箱子與物品元件，客戶端帳本標記兩箱為自有。
	 * 元件不同的同種物品不併入，沒有離線案例。
	 */
	private void depositUsesEmptyChestForIncompatibleStack(TestKit k, BlockPos c) {
		BlockPos near = c.south(2), spare = c.north(3);
		k.setBlock(near, Blocks.CHEST.defaultBlockState());
		k.setBlock(spare, Blocks.CHEST.defaultBlockState());
		k.clearInventory();
		k.onServer(s -> {
			var box = (ChestBlockEntity) s.overworld().getBlockEntity(near);
			for (int slot = 1; slot < box.getContainerSize(); slot++) box.setItem(slot, new ItemStack(Items.DIRT));
			var plain = new ItemStack(Items.COBBLESTONE);
			box.setItem(0, plain.copyWithCount(plain.getMaxStackSize() - 1));
			k.me(s).getInventory().add(plain);
			var named = new ItemStack(Items.COBBLESTONE);
			named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Keep this name"));
			named.set(DataComponents.MAX_STACK_SIZE, 1);
			k.me(s).getInventory().add(named);
		});
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(near).is(Blocks.CHEST)
			&& mc.level.getBlockState(spare).is(Blocks.CHEST) && mc.player.getInventory().countItem(Items.COBBLESTONE) == 2),
			"箱子與兩件同 ID 的物品應已同步");
		k.ctx.runOnClient(mc -> {
			k.agent().tracker.markOwned(near, mc.level.getBlockState(near));
			k.agent().tracker.markOwned(spare, mc.level.getBlockState(spare));
		});

		String result = finishTask(k, 30, k.ai.call(k.ctx, "deposit", args()));
		check(result.contains("to_store=cobblestone:2") && result.contains("left=none"), "兩種圓石都應存入：" + result);
		check(k.server.computeOnServer(s -> {
			var level = s.overworld();
			var filled = ((ChestBlockEntity) level.getBlockEntity(near)).getItem(0);
			var fallback = (ChestBlockEntity) level.getBlockEntity(spare);
			for (int slot = 0; slot < fallback.getContainerSize(); slot++) {
				ItemStack item = fallback.getItem(slot);
				if (item.is(Items.COBBLESTONE) && item.has(DataComponents.CUSTOM_NAME) && item.getMaxStackSize() == 1) {
					return filled.is(Items.COBBLESTONE) && !filled.has(DataComponents.CUSTOM_NAME)
						&& filled.getCount() == filled.getMaxStackSize();
				}
			}
			return false;
		}), "普通圓石應補滿原有堆疊，改名圓石應進空箱並保有原元件：" + result);
	}

	/**
	 * smelt 優先用高爐燒鐵礦、煙燻爐烤肉，以及 action=list/take。
	 * 簡化：熔爐、高爐、煙燻爐用指令放在身邊；list/take 用的產物直接塞進熔爐。
	 * 高爐與煙燻爐優先、list 沒有離線案例；給座標的單座 take 另由離線的 {@code SmeltTaskFlowTest} 驗。
	 */
	private void testSmeltFastAndListTake(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();

		BlockPos regular = c.east(2);
		BlockPos blast = c.north(3);
		BlockPos smoker = c.south(3);
		k.setBlock(regular, Blocks.FURNACE.defaultBlockState());
		k.setBlock(blast, Blocks.BLAST_FURNACE.defaultBlockState());
		k.setBlock(smoker, Blocks.SMOKER.defaultBlockState());
		k.ctx.waitTicks(5);

		k.give("minecraft:raw_iron", 1);
		k.give("minecraft:coal", 1);
		var ironSmelt = k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 1, "fuel", "coal"));
		check(ironSmelt.ok() && ironSmelt.text().contains("blast_furnace") && ironSmelt.text().contains("task_done"),
			"燒鐵礦應優先使用高爐：" + ironSmelt.text());

		k.give("minecraft:beef", 1);
		k.give("minecraft:coal", 1);
		var beefSmelt = k.ai.call(k.ctx, "smelt", args("item", "beef", "count", 1, "fuel", "coal"));
		check(beefSmelt.ok() && beefSmelt.text().contains("smoker") && beefSmelt.text().contains("task_done"),
			"烤牛肉應優先使用煙燻爐：" + beefSmelt.text());

		// 預先在普通熔爐放入產物，測試 action=list 與 action=take
		k.clearInventory();
		k.onServer(s -> {
			AbstractFurnaceBlockEntity fbe = (AbstractFurnaceBlockEntity) s.overworld().getBlockEntity(regular);
			fbe.setItem(0, new ItemStack(Items.COBBLESTONE, 3));
			fbe.setItem(2, new ItemStack(Items.STONE, 5));
			fbe.setChanged();
		});
		k.ctx.waitTicks(4);

		var listed = k.ai.call(k.ctx, "smelt", args("action", "list", "x", regular.getX(), "y", regular.getY(), "z", regular.getZ()));
		check(listed.ok() && listed.text().contains("in=cobblestone:3") && listed.text().contains("out=stone:5") && listed.text().contains("progress="),
			"smelt list 應回報爐內內容與進度：" + listed.text());

		var took = k.ai.call(k.ctx, "smelt", args("action", "take", "x", regular.getX(), "y", regular.getY(), "z", regular.getZ()));
		check(took.ok() && took.text().contains("took=stone:5"), "smelt take 應取出既有產物：" + took.text());
		k.ctx.waitTicks(4);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.STONE) == 5),
			"伺服器端背包應有 5 個石頭");

		k.setBlock(regular, Blocks.AIR.defaultBlockState());
		k.setBlock(blast, Blocks.AIR.defaultBlockState());
		k.setBlock(smoker, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 高爐/煙燻爐優先與 smelt list/take");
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
		String farmText = farm.text().contains("task_done:") ? farm.text() : farm.text() + "\n" + k.eventsUntil("task_", 20);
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

	/**
	 * 雪塊要 4 顆雪球、雪球一疊只有 16 顆：做 20 個要分批，不能一次塞 20 顆。
	 * 簡化：80 顆雪球直接給，背包裡沒有別的東西。
	 */
	private void craftInBatches(TestKit k) {
		k.clearInventory();
		k.give("minecraft:snowball", 80);
		k.ctx.waitTicks(5);
		var craft = k.ai.call(k.ctx, "craft", args("item", "snow_block", "count", 20));
		String craftText = craft.text().contains("task_done:") || craft.text().contains("task_failed:") ? craft.text()
			: craft.text() + "\n" + k.eventsUntil("task_done:", 30);
		check(craftText.contains("task_done: task=craft"), "雪塊應該做好：" + craftText);
		int snow = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.SNOW_BLOCK));
		check(snow == 20, "應該做出 20 個雪塊，實際 " + snow);
		System.out.println("[ok] 雪塊分批做好 20 個");
	}

	/**
	 * 合成被打斷兩次：材料放到一半時暫停(合成格清回背包、工作台畫面關掉)，恢復後重新打開同一座工作台把這一批做完；
	 * 成品到手後、任務結束前再暫停一次，恢復後不得多做一批。
	 * 簡化：「被暫停」是直接呼叫 tasks.suspend/resume 模擬反射接手，沒有真的反射；工作台與木板直接給。
	 * 暫停時清合成格、恢復後不多做、只放一座工作台都沒有離線案例；離線的合成沒有整包重送，驗不到這些時序。
	 */
	private void craftResumeAfterPause(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:crafting_table", 1);
		k.give("minecraft:oak_planks", 24);
		k.ctx.waitTicks(5);
		try {
			var started = k.ai.call(k.ctx, "craft", args("item", "chest", "count", 2, "wait_sec", 0));
			check(started.ok(), "應開始合成：" + started.text());
			check(k.waitUntil(200, mc -> mc.player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu m
				&& k.agent().tasks.openedContainer() && m.getSlot(3).hasItem() && k.agent().tasks.suspend()), "應在材料放到一半時暫停");
			k.ctx.waitTicks(10);
			check(k.ctx.computeOnClient(mc -> mc.player.containerMenu == mc.player.inventoryMenu), "暫停時應該關掉工作台畫面");
			check(serverCount(k, Items.OAK_PLANKS) == 24, "暫停時合成格的木板應全數回到背包，實際 " + serverCount(k, Items.OAK_PLANKS));
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			check(k.waitUntil(200, mc -> Inv.count(mc.player, Items.CHEST) == 2 && k.agent().tasks.current() != null
				&& k.agent().tasks.suspend()), "應在成品到手後、任務結束前暫停");
			k.ctx.waitTicks(5);
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			String output = k.eventsUntil("task_", 30);
			check(output.contains("task_done: task=craft") && output.contains("placed_table="), "恢復後應該做完：" + output);
			k.ctx.waitTicks(5);
			check(serverCount(k, Items.CHEST) == 2 && serverCount(k, Items.OAK_PLANKS) == 8,
				"恢復後不得多做一批：箱子 " + serverCount(k, Items.CHEST) + "、木板 " + serverCount(k, Items.OAK_PLANKS));
			check(serverCount(k, Items.CRAFTING_TABLE) == 0, "工作台只放一座，恢復後用同一座");
			System.out.println("[ok] 合成被打斷兩次後接著做完，沒有多做");
		} finally {
			k.cmd("execute at @p run fill ~-3 ~-1 ~-3 ~3 ~1 ~3 minecraft:air replace minecraft:crafting_table");
		}
	}

	/**
	 * 從背包放一座熔爐燒 2 個粗鐵：開爐時被暫停(關掉熔爐畫面)，恢復後自己重新打開放好料就結束，不等燒完；
	 * 燒好後用 take(不給座標)回來收 2 個鐵錠和經驗。
	 * 簡化：「被暫停」是直接呼叫 tasks.suspend/resume 模擬反射接手，沒有真的反射。
	 */
	private void smeltResumeAfterPause(TestKit k) {
		k.clearInventory();
		k.ctx.runOnClient(mc -> k.agent().carry.smelting.clear());
		k.give("minecraft:raw_iron", 2);
		k.give("minecraft:coal", 1);
		k.give("minecraft:furnace", 1);
		k.ctx.waitTicks(5);
		var smelt = k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 2, "fuel", "coal", "wait_sec", 0));
		check(smelt.ok() && smelt.text().contains("furnace=from_inventory"), "smelt 開始失敗：" + smelt.text());
		check(k.waitUntil(200, mc -> mc.player.containerMenu instanceof net.minecraft.world.inventory.FurnaceMenu
			&& k.agent().tasks.openedContainer()), "沒有打開熔爐");
		// 模擬反射接手：暫停任務(關掉熔爐畫面)，過一下再恢復
		k.ctx.runOnClient(mc -> k.agent().tasks.suspend());
		k.ctx.waitTicks(10);
		check(k.ctx.computeOnClient(mc -> mc.player.containerMenu == mc.player.inventoryMenu), "暫停時應該關掉熔爐畫面");
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String ev = k.eventsUntil("task_done: task=smelt", 30);
		check(ev.contains("task_done: task=smelt") && ev.contains("placed=raw_iron:2"), "放好料就該結束：" + ev);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 0), "放好料就結束，不等燒完");
		BlockPos fur = k.ctx.computeOnClient(mc -> BlockPos.of(k.agent().carry.smelting.in(blockagent.game.world.RuleGuard.dim(mc.level)).getFirst().pos()));
		check(waitFor(k, 2 * 200 + 200, () -> furnaceSlot(k, fur, 2).getCount() == 2), "熔爐應燒出 2 個鐵錠");
		String took = untilTaskDone(k, 30, k.ai.call(k.ctx, "smelt", args("action", "take")));
		check(took.contains("took=iron_ingot:2") && !took.contains("xp=0"), "take 應收回 2 個鐵錠與經驗：" + took);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 2), "伺服器端應有 2 個鐵錠");
		var listed = k.ai.call(k.ctx, "smelt", args("action", "list"));
		check(listed.ok() && listed.text().contains("furnaces=0"), "收完後不再登記：" + listed.text());
		k.clearInventory();
		k.agent().events.drainAll();
		System.out.println("[ok] 暫停後重新打開熔爐放料，回頭 take 收 2 個鐵錠");
	}

	/** 背景任務開工後不論先回 WAIT 或 started，都讀事件直到 task_done/task_failed。 */
	private static String untilTaskDone(TestKit k, int maxSec, McpTestClient.Result r) {
		check(r.ok(), "任務啟動失敗：" + r.text());
		if (r.text().contains("task_done:") || r.text().contains("task_failed:")) return r.text();
		return r.text() + "\n" + k.eventsUntil("task_done: task=smelt", maxSec);
	}

	private static ItemStack furnaceSlot(TestKit k, BlockPos pos, int slot) {
		return k.server.computeOnServer(s -> {
			if (!(s.overworld().getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity fbe)) return ItemStack.EMPTY;
			return fbe.getItem(slot).copy();
		});
	}

	private static void setFurnace(TestKit k, BlockPos pos, ItemStack in, ItemStack fuel, ItemStack out) {
		k.onServer(s -> {
			AbstractFurnaceBlockEntity fbe = (AbstractFurnaceBlockEntity) s.overworld().getBlockEntity(pos);
			fbe.setItem(0, in);
			fbe.setItem(1, fuel);
			fbe.setItem(2, out);
			fbe.setChanged();
		});
	}

	/**
	 * 材料在副手時 craft 會換回主背包來合成；equip(mainhand) 能直接換到主手。
	 * 簡化：原木直接給，背包裡沒有別的東西。
	 * 副手材料換回主背包再合成沒有離線案例。
	 */
	private void offhandCraftAndEquip(TestKit k) {
		k.clearInventory();
		k.give("minecraft:jungle_log", 4);
		k.ctx.waitTicks(5);
		check(k.ai.call(k.ctx, "equip", args("item", "jungle_log", "slot", "offhand")).ok(), "放原木到副手失敗");
		var craft = k.ai.call(k.ctx, "craft", args("item", "jungle_planks", "count", 4));
		String craftText = craft.text().contains("task_done:") || craft.text().contains("task_failed:") ? craft.text()
			: craft.text() + "\n" + k.eventsUntil("task_done:", 20);
		check(craft.ok() && craftText.contains("task_done: task=craft"), "副手有原木時應能合成木板：" + craftText);
		int planks = k.ctx.computeOnClient(mc -> blockagent.game.Inv.countWithOffhand(mc.player, net.minecraft.world.item.Items.JUNGLE_PLANKS));
		check(planks >= 4, "應該做出至少 4 個叢林木板，實際 " + planks);

		k.clearInventory();
		k.give("minecraft:oak_log", 2);
		k.ctx.waitTicks(5);
		check(k.ai.call(k.ctx, "equip", args("item", "oak_log", "slot", "offhand")).ok(), "放橡木原木到副手失敗");
		var eqMain = k.ai.call(k.ctx, "equip", args("item", "oak_log", "slot", "mainhand"));
		check(eqMain.ok(), "equip(mainhand) 應該找得到副手物品：" + eqMain.text());
		check(k.ctx.computeOnClient(mc -> mc.player.getMainHandItem().is(net.minecraft.world.item.Items.OAK_LOG)), "橡木原木應該換到主手");

		k.clearInventory();
		k.agent().events.drainAll();
		System.out.println("[ok] 副手材料合成與 equip(mainhand) 驗證通過");
	}

	/**
	 * smelt 開工時預告的熔爐(自己的)就是實際用的那座。
	 * 簡化：兩座熔爐用指令放；「自己的」那座用 markOwned 直接標記，不是自己放的。
	 * 預報的熔爐就是實際點燃的那座，要看原版熔爐真的燒，沒有離線案例。
	 */
	private void smeltUsesAnnouncedFurnace(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos other = c.south(), owned = c.north(3);
		k.setBlock(other, Blocks.FURNACE.defaultBlockState());
		k.setBlock(owned, Blocks.FURNACE.defaultBlockState());
		k.ctx.waitTicks(5);
		k.ctx.runOnClient(mc -> k.agent().tracker.markOwned(owned, mc.level.getBlockState(owned)));
		k.give("minecraft:raw_iron", 1);
		k.give("minecraft:coal", 1);
		var smelt = k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 1, "fuel", "coal", "wait_sec", 0));
		check(smelt.ok() && smelt.text().contains("furnace=" + blockagent.game.Fmt.pos(owned)), "應預報自有熔爐：" + smelt.text());
		check(k.waitUntil(120, mc -> mc.level.getBlockState(owned).getValue(BlockStateProperties.LIT)
			&& !mc.level.getBlockState(other).getValue(BlockStateProperties.LIT)), "實際應用預報的熔爐");
		k.ai.call(k.ctx, "stop");
		k.setBlock(other, Blocks.AIR.defaultBlockState());
		k.setBlock(owned, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 開工預報與實際使用同一熔爐");
	}

	/**
	 * 附魔台 preview(無書架 vs 15 書架 max_level=30)、收包不掉物、等級/青金石不足與 apply 附魔。
	 * 簡化：附魔台和 15 座書架用指令擺；等級和青金石用指令給。
	 */
	private void testEnchant(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos table = c.east(3);
		k.setBlock(table, Blocks.ENCHANTING_TABLE.defaultBlockState());
		k.cmd("xp set @p 0 levels");
		k.cmd("xp set @p 0 points");
		k.onServer(s -> k.me(s).getInventory().add(new ItemStack(Items.DIAMOND_PICKAXE)));
		k.ctx.waitTicks(4);

		// 無書架預覽：應回 offers= 與 max_level(<30)，並把物品收進背包
		String preNoBooks = finishTask(k, 25, k.ai.call(k.ctx, "enchant", args("action", "preview", "item", "diamond_pickaxe")));
		check(preNoBooks.contains("offers=") && preNoBooks.contains("max_level=") && !preNoBooks.contains("max_level=30"),
			"無書架附魔台預覽應低於 30 級：" + preNoBooks);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.DIAMOND_PICKAXE) == 1),
			"預覽結束後鑽石鎬應收回背包");

		// 擺出 15 座書架(5×5 外框留空 1 格，y 與 y+1 層)
		int placed = 0;
		for (int dy = 0; dy <= 1 && placed < 15; dy++) {
			for (int dx = -2; dx <= 2 && placed < 15; dx++) {
				for (int dz = -2; dz <= 2 && placed < 15; dz++) {
					if (Math.abs(dx) != 2 && Math.abs(dz) != 2) continue;
					if (dx == -2 && dz == 0) continue; // 留出西側入口讓玩家走近
					k.setBlock(table.offset(dx, dy, dz), Blocks.BOOKSHELF.defaultBlockState());
					placed++;
				}
			}
		}
		k.ctx.waitTicks(4);

		String pre30 = finishTask(k, 25, k.ai.call(k.ctx, "enchant", args("action", "preview", "item", "diamond_pickaxe")));
		check(pre30.contains("max_level=30"), "15 書架附魔台預覽應達 max_level=30：" + pre30);

		// 缺青金石：事前檢查回 MISSING_MATERIALS
		var noLapis = k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3));
		k.expectError(noLapis, "MISSING_MATERIALS", "沒有青金石應回 MISSING_MATERIALS");

		// 有青金石但 0 級：任務中檢查等級不足回 MISSING_MATERIALS
		k.give("minecraft:lapis_lazuli", 6);
		var lowLv = k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3));
		String lowLvText = lowLv.text().contains("WAIT task_running") ? k.eventsUntil("task_failed:", 15) : lowLv.text();
		check(lowLvText.contains("MISSING_MATERIALS") && lowLvText.contains("need_level="),
			"等級不足應以 MISSING_MATERIALS 失敗：" + lowLvText);

		// 給 30 級執行 option=3 附魔
		k.cmd("xp set @p 30 levels");
		k.ctx.waitTicks(4);
		String applied = finishTask(k, 25, k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3)));
		check(applied.contains("result=") && applied.contains("diamond_pickaxe") && applied.contains("ench="),
			"附魔成功應回報含附魔的 result=：" + applied);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			boolean hasEnch = false;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.DIAMOND_PICKAXE) && !st.getEnchantments().isEmpty()) hasEnch = true;
			}
			return hasEnch && p.experienceLevel < 30 && p.getInventory().countItem(Items.LAPIS_LAZULI) == 3;
		}), "伺服器端應有附魔鑽石鎬且消耗等級與 3 個青金石");

		// 清理場地
		for (int dy = 0; dy <= 1; dy++) {
			for (int dx = -2; dx <= 2; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					k.setBlock(table.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		System.out.println("[ok] 附魔台預覽(30級書架)、缺料/缺等級與執行附魔");
	}

	/**
	 * 鐵砧預覽/合書/修補/命名牌改名、等級不足與 Too Expensive，且允許使用他人鐵砧。
	 * 簡化：鐵砧是伺服器直接放的(算別人的)，碎掉就再放一座；附魔書、工具耐久直接設好給。
	 */
	private void testAnvil(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos anvilPos = c.north(3);
		// 直接由伺服器放置(owner=other)，驗證允許使用他人鐵砧
		k.setBlock(anvilPos, Blocks.ANVIL.defaultBlockState());
		k.cmd("xp set @p 20 levels");
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			p.getInventory().add(new ItemStack(Items.DIAMOND_PICKAXE));
			ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
			ItemEnchantments.Mutable mut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
			mut.set(enchReg.getOrThrow(Enchantments.EFFICIENCY), 3);
			book.set(DataComponents.STORED_ENCHANTMENTS, mut.toImmutable());
			p.getInventory().add(book);

			ItemStack damagedIron = new ItemStack(Items.IRON_PICKAXE);
			damagedIron.setDamageValue(120);
			p.getInventory().add(damagedIron);
			p.getInventory().add(new ItemStack(Items.IRON_INGOT, 4));
			p.getInventory().add(new ItemStack(Items.NAME_TAG, 1));
		});
		k.ctx.waitTicks(4);

		// 預覽合書
		String pre = finishTask(k, 25, k.ai.call(k.ctx, "anvil",
			args("action", "preview", "item", "diamond_pickaxe", "second_item", "enchanted_book", "second_match", "efficiency")));
		check(pre.contains("owner=other") && pre.contains("cost=") && pre.contains("too_expensive=false"),
			"鐵砧預覽應回報 owner=other、cost 與 too_expensive=false：" + pre);

		// 執行合書
		String merged = finishTask(k, 25, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "diamond_pickaxe", "second_item", "enchanted_book", "second_match", "efficiency")));
		check(merged.contains("result=") && merged.contains("diamond_pickaxe") && merged.contains("efficiency:3"),
			"鐵砧合書應產出效率 III 鑽石鎬：" + merged);

		// 確保鐵砧還在(萬一 12% 碎掉先補一座供後續驗證)
		k.setBlock(anvilPos, Blocks.ANVIL.defaultBlockState());
		k.ctx.waitTicks(2);

		// 用鐵錠修補殘血鐵鎬
		String repaired = finishTask(k, 25, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "iron_pickaxe", "second_item", "iron_ingot")));
		check(repaired.contains("result=") && repaired.contains("iron_pickaxe"), "鐵砧修補應成功：" + repaired);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_PICKAXE) && st.getDamageValue() < 120) return true;
			}
			return false;
		}), "伺服器端鐵鎬耐久應回復");

		k.setBlock(anvilPos, Blocks.ANVIL.defaultBlockState());
		k.ctx.waitTicks(2);

		// 幫命名牌改名
		String renamed = finishTask(k, 25, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "name_tag", "rename", "Lucky")));
		check(renamed.contains("Lucky"), "鐵砧改名命名牌應回報 Lucky：" + renamed);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				var name = st.get(DataComponents.CUSTOM_NAME);
				if (st.is(Items.NAME_TAG) && name != null && "Lucky".equals(name.getString())) return true;
			}
			return false;
		}), "伺服器端命名牌應已改名為 Lucky");

		// Too Expensive 驗證(純改名在原版會封頂 39 級，須搭配修補或合併才會 >= 40)
		k.setBlock(anvilPos, Blocks.ANVIL.defaultBlockState());
		k.cmd("xp set @p 50 levels");
		k.onServer(s -> {
			var p = k.me(s);
			ItemStack expSword = new ItemStack(Items.GOLDEN_SWORD);
			expSword.setDamageValue(20);
			expSword.set(DataComponents.REPAIR_COST, 40);
			p.getInventory().add(expSword);
			p.getInventory().add(new ItemStack(Items.GOLD_INGOT, 1));
		});
		k.ctx.waitTicks(4);
		var tooExp = k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "golden_sword", "second_item", "gold_ingot"));
		String tooExpText = tooExp.text().contains("WAIT task_running") ? k.eventsUntil("task_failed:", 15) : tooExp.text();
		check(tooExpText.contains("INVALID_ARGUMENT") && tooExpText.contains("too expensive"),
			"超過 39 級應以 too expensive 拒絕：" + tooExpText);

		k.setBlock(anvilPos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 鐵砧預覽、合書、修補、命名牌改名、他人鐵砧與 Too Expensive");
	}

	/**
	 * 砂輪單件拆附魔回經驗與兩件同種裝備合修。
	 * 簡化：砂輪用指令放；附魔和耐久直接設好給。
	 */
	private void testGrindstone(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos gs = c.south(3);
		k.setBlock(gs, Blocks.GRINDSTONE.defaultBlockState());
		k.cmd("xp set @p 0 levels");
		k.cmd("xp set @p 0 points");
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			ItemStack sword = new ItemStack(Items.IRON_SWORD);
			sword.enchant(enchReg.getOrThrow(Enchantments.SHARPNESS), 3);
			p.getInventory().add(sword);

			ItemStack p1 = new ItemStack(Items.IRON_PICKAXE);
			p1.setDamageValue(180);
			ItemStack p2 = new ItemStack(Items.IRON_PICKAXE);
			p2.setDamageValue(180);
			p.getInventory().add(p1);
			p.getInventory().add(p2);
		});
		k.ctx.waitTicks(4);

		String disench = finishTask(k, 25, k.ai.call(k.ctx, "grindstone", args("item", "iron_sword", "match", "sharpness")));
		check(disench.contains("result=") && disench.contains("iron_sword") && !disench.contains("sharpness"),
			"砂輪拆附魔應回報無附魔的鐵劍：" + disench);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			boolean cleanSword = false;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_SWORD) && st.getEnchantments().isEmpty()) cleanSword = true;
			}
			return cleanSword && (p.totalExperience > 0 || p.experienceLevel > 0 || p.experienceProgress > 0f);
		}), "伺服器端應移除附魔並吸收經驗");

		String combine = finishTask(k, 25, k.ai.call(k.ctx, "grindstone",
			args("item", "iron_pickaxe", "second_item", "iron_pickaxe")));
		check(combine.contains("result=") && combine.contains("iron_pickaxe"), "砂輪合修兩把鐵鎬應成功：" + combine);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			int count = 0;
			boolean repaired = false;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_PICKAXE)) {
					count++;
					if (st.getDamageValue() < 150) repaired = true;
				}
			}
			return count == 1 && repaired;
		}), "合修後應只剩 1 把且耐久顯著提升");

		k.setBlock(gs, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 砂輪拆附魔回經驗與兩件合修");
	}

	/** 伺服器端背包(含副手)裡這種物品的總數。 */
	private static int serverCount(TestKit k, net.minecraft.world.item.Item item) {
		return k.server.computeOnServer(s -> {
			var p = k.me(s);
			int n = p.getOffhandItem().is(item) ? p.getOffhandItem().getCount() : 0;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(item)) n += st.getCount();
			}
			return n;
		});
	}

	/**
	 * 鍛造台升級獄髓劍：身上兩把鑽石劍，用 match 指定有鋒利 V、用過的那把；先 preview 不消耗，再 apply。
	 * 升級後附魔與已用掉的耐久原樣保留，模板和獄髓錠各用掉 1 個，另一把鑽石劍沒動到。獄髓錠放副手。
	 * 簡化：鍛造台用指令放(owner=other)；裝備、模板與獄髓錠直接給。
	 * 升級後的回報另由離線的 {@code SmithingTaskFlowTest} 驗；預覽不消耗、真的保留附魔與耐久、match 挑對、副手材料只有這裡。
	 */
	private void smithingNetherite(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos table = c.east(3);
		k.setBlock(table, Blocks.SMITHING_TABLE.defaultBlockState());
		int usedDurability = 300;
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			p.getInventory().add(new ItemStack(Items.DIAMOND_SWORD));
			ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
			sword.enchant(enchReg.getOrThrow(Enchantments.SHARPNESS), 5);
			sword.setDamageValue(usedDurability);
			p.getInventory().add(sword);
			p.getInventory().add(new ItemStack(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 2));
			p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.NETHERITE_INGOT, 2));
		});
		k.ctx.waitTicks(4);

		var req = args("action", "preview", "item", "diamond_sword", "match", "sharpness",
			"template", "netherite_upgrade_smithing_template", "material", "netherite_ingot");
		String pre = finishTask(k, 25, k.ai.call(k.ctx, "smithing", req));
		check(pre.contains("owner=other") && pre.contains("expect=netherite_sword") && pre.contains("result=\"netherite_sword["),
			"預覽應用他人鍛造台、回報獄髓劍：" + pre);
		check(serverCount(k, Items.NETHERITE_INGOT) == 2 && serverCount(k, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 2
			&& serverCount(k, Items.DIAMOND_SWORD) == 2, "預覽不應消耗任何東西");

		req.addProperty("action", "apply");
		String done = finishTask(k, 25, k.ai.call(k.ctx, "smithing", req));
		check(done.contains("before=\"diamond_sword[") && done.contains("result=\"netherite_sword[") && done.contains("sharpness:5")
				&& done.contains("ench_kept=true") && done.contains("damage_kept=true")
				&& done.contains("consumed=netherite_upgrade_smithing_template,netherite_ingot"),
			"升級應回報前後物品、附魔與耐久保留和消耗：" + done);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.NETHERITE_SWORD)) {
					return st.getDamageValue() == usedDurability && st.getEnchantments().getLevel(
						s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS)) == 5;
				}
			}
			return false;
		}), "伺服器端獄髓劍應保留鋒利 V 與已用掉的耐久");
		check(serverCount(k, Items.NETHERITE_INGOT) == 1 && serverCount(k, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 1,
			"模板和獄髓錠應各用掉 1 個");
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.DIAMOND_SWORD)) return st.getEnchantments().isEmpty();
			}
			return false;
		}), "沒附魔的鑽石劍應留在背包");
		k.setBlock(table, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 鍛造台預覽與升級獄髓劍(match、副手材料、他人鍛造台)");
	}

	/**
	 * 盔甲加紋飾：附近沒有鍛造台，從背包放一座(owner=own)，鐵胸甲加海岸紋飾、紫水晶碎片當材料；同一件再加同一種紋飾沒有產物要拒絕。
	 * 簡化：模板、材料和鍛造台直接給。
	 */
	private void smithingTrim(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("iron_chestplate", 1);
		k.give("coast_armor_trim_smithing_template", 2);
		k.give("amethyst_shard", 2);
		k.give("smithing_table", 1);

		var req = args("action", "apply", "item", "iron_chestplate",
			"template", "coast_armor_trim_smithing_template", "material", "amethyst_shard");
		String done = finishTask(k, 25, k.ai.call(k.ctx, "smithing", req));
		check(done.contains("place_table=true") && done.contains("placed_table=true") && done.contains("kind=trim"),
			"附近沒有鍛造台應從背包放一座：" + done);
		check(done.contains("result=\"iron_chestplate[") && done.contains("trim=coast:amethyst"), "應回報加上海岸紫水晶紋飾：" + done);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				var trim = st.get(DataComponents.TRIM);
				if (st.is(Items.IRON_CHESTPLATE) && trim != null) {
					return trim.pattern().is(net.minecraft.world.item.equipment.trim.TrimPatterns.COAST)
						&& trim.material().is(net.minecraft.world.item.equipment.trim.TrimMaterials.AMETHYST);
				}
			}
			return false;
		}), "伺服器端鐵胸甲應有海岸紫水晶紋飾");
		check(serverCount(k, Items.SMITHING_TABLE) == 0, "背包的鍛造台應已放下");

		// 同一件再加同一種紋飾：原版不給產物，東西要收回背包
		var again = k.ai.call(k.ctx, "smithing", req);
		String againText = again.text().contains("WAIT task_running") ? k.eventsUntil("task_failed:", 15) : again.text();
		check(againText.contains("INVALID_ARGUMENT") && againText.contains("no result"), "重複同一種紋飾應拒絕：" + againText);
		check(serverCount(k, Items.COAST_ARMOR_TRIM_SMITHING_TEMPLATE) == 1 && serverCount(k, Items.AMETHYST_SHARD) == 1
			&& serverCount(k, Items.IRON_CHESTPLATE) == 1, "失敗時東西應收回背包");
		System.out.println("[ok] 從背包放鍛造台、盔甲加紋飾、重複紋飾拒絕");
	}

	/**
	 * 缺模板、缺獄髓錠、材料不對、裝備穿在身上：都在動手前拒絕並說明缺什麼，不走去鍛造台也不動背包。
	 * 簡化：鍛造台用指令放；東西直接給。
	 * 這些是工具層的開工前檢查，離線流程測試直接建任務、不經工具層。
	 */
	private void smithingMissing(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos table = c.west(3);
		k.setBlock(table, Blocks.SMITHING_TABLE.defaultBlockState());
		k.give("diamond_sword", 1);
		k.give("netherite_ingot", 1);
		var upgrade = args("action", "apply", "item", "diamond_sword",
			"template", "netherite_upgrade_smithing_template", "material", "netherite_ingot");

		var noTemplate = k.ai.call(k.ctx, "smithing", upgrade);
		k.expectError(noTemplate, "MISSING_MATERIALS", "沒有升級模板");
		check(noTemplate.text().contains("item=netherite_upgrade_smithing_template") && noTemplate.text().contains("ask a player"),
			"缺模板應說明缺哪個模板、請玩家給：" + noTemplate.text());

		k.clearInventory();
		k.give("diamond_sword", 1);
		k.give("netherite_upgrade_smithing_template", 1);
		var noIngot = k.ai.call(k.ctx, "smithing", upgrade);
		k.expectError(noIngot, "MISSING_MATERIALS", "沒有獄髓錠");
		check(noIngot.text().contains("item=netherite_ingot"), "缺材料應說明缺獄髓錠：" + noIngot.text());

		k.give("diamond", 1);
		var wrong = k.ai.call(k.ctx, "smithing", args("action", "apply", "item", "diamond_sword",
			"template", "netherite_upgrade_smithing_template", "material", "diamond"));
		k.expectError(wrong, "INVALID_ARGUMENT", "材料不對");
		check(wrong.text().contains("netherite_upgrade_smithing_template+netherite_ingot"), "應列出這件能用的模板與材料：" + wrong.text());

		k.cmd("item replace entity @p armor.chest with minecraft:diamond_chestplate");
		k.give("netherite_ingot", 1);
		var worn = k.ai.call(k.ctx, "smithing", args("action", "apply", "item", "diamond_chestplate",
			"template", "netherite_upgrade_smithing_template", "material", "netherite_ingot"));
		k.expectError(worn, "MISSING_MATERIALS", "胸甲穿在身上");
		check(worn.text().contains("worn=chest") && worn.text().contains("slot=chest"), "應說明穿在胸甲格、先卸下：" + worn.text());

		check(serverCount(k, Items.DIAMOND_SWORD) == 1 && serverCount(k, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 1
			&& serverCount(k, Items.NETHERITE_INGOT) == 1, "拒絕時背包不變");
		check(k.server.computeOnServer(s -> k.me(s).getItemBySlot(EquipmentSlot.CHEST).is(Items.DIAMOND_CHESTPLATE)), "胸甲仍穿著");
		k.setBlock(table, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 鍛造台缺模板、缺材料、材料不對與穿著的盔甲都在動手前拒絕");
	}

	/**
	 * 貼近實玩：打完龍回到原版地表，身上穿全套鑽石甲(胸甲保護 IV)、拿著用過的鋒利 V 鑽石劍，帶著鎬、食物、方塊、
	 * 一座鍛造台、2 個升級模板與 2 個獄髓錠。先升級手上的劍；再升級胸甲：穿著時被拒絕、卸下、升級、穿回去。
	 * 每步之間空檔幾秒，最後再觀察 10 秒仍活著、東西都在。普通難度、會生怪、有晝夜。
	 * 簡化：裝備與材料用指令給(原版的模板要從堡壘遺跡拿，模組前提是玩家給)；起點用指令 tp 到出生點地表。
	 * 原版地表上從頭到尾的整合，沒有離線案例。
	 */
	private void realisticSmithingUpgrade(TestKit k) {
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		// 上一次跑這個情境放下的鍛造台還在的話會被沿用，就驗不到「從背包放一座」
		k.cmd("execute at @p run fill ~-8 ~-3 ~-8 ~8 ~3 ~8 minecraft:air replace minecraft:smithing_table");
		k.cmd("effect clear @p");
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			ItemStack chest = new ItemStack(Items.DIAMOND_CHESTPLATE);
			chest.enchant(enchReg.getOrThrow(Enchantments.PROTECTION), 4);
			chest.setDamageValue(150);
			p.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
			p.setItemSlot(EquipmentSlot.CHEST, chest);
			p.setItemSlot(EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
			p.setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.DIAMOND_BOOTS));
			ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
			sword.enchant(enchReg.getOrThrow(Enchantments.SHARPNESS), 5);
			sword.enchant(enchReg.getOrThrow(Enchantments.UNBREAKING), 3);
			sword.setDamageValue(400);
			p.getInventory().setItem(0, sword);
			p.getInventory().setSelectedSlot(0);
			// 伺服器端直接改手上的欄位不會通知客戶端；不補這個封包，兩邊以為的手上物品會不同
			p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(0));
			p.getInventory().add(new ItemStack(Items.DIAMOND_PICKAXE));
			p.getInventory().add(new ItemStack(Items.COOKED_BEEF, 16));
			p.getInventory().add(new ItemStack(Items.COBBLESTONE, 64));
			p.getInventory().add(new ItemStack(Items.SMITHING_TABLE));
			p.getInventory().add(new ItemStack(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 2));
			p.getInventory().add(new ItemStack(Items.NETHERITE_INGOT, 2));
		});
		k.ctx.waitTicks(TestKit.ticks(3));

		String sword = TestKit.untilDone(k, k.ai.call(k.ctx, "smithing", args("action", "apply", "item", "diamond_sword",
			"template", "netherite_upgrade_smithing_template", "material", "netherite_ingot")), 60);
		System.out.println("[realistic_smithing_upgrade] sword: " + sword);
		check(sword.contains("task_done") && sword.contains("placed_table=true") && sword.contains("result=\"netherite_sword[")
			&& sword.contains("ench_kept=true") && sword.contains("damage_kept=true"), "應放下鍛造台並升級手上的劍：" + sword);
		k.ctx.waitTicks(TestKit.ticks(3));

		var chestArgs = args("action", "apply", "item", "diamond_chestplate",
			"template", "netherite_upgrade_smithing_template", "material", "netherite_ingot");
		var worn = k.ai.call(k.ctx, "smithing", chestArgs);
		k.expectError(worn, "MISSING_MATERIALS", "胸甲還穿著");
		var off = k.ai.call(k.ctx, "equip", args("item", "none", "slot", "chest"));
		check(off.ok(), "應可卸下胸甲：" + off.text());
		k.ctx.waitTicks(TestKit.ticks(2));
		String chest = TestKit.untilDone(k, k.ai.call(k.ctx, "smithing", chestArgs), 60);
		System.out.println("[realistic_smithing_upgrade] chest: " + chest);
		check(chest.contains("task_done") && chest.contains("owner=own") && chest.contains("result=\"netherite_chestplate[")
			&& chest.contains("protection:4") && chest.contains("damage_kept=true"), "應用剛放的鍛造台升級胸甲：" + chest);
		var on = k.ai.call(k.ctx, "equip", args("item", "netherite_chestplate", "slot", "chest"));
		check(on.ok(), "應可穿回獄髓胸甲：" + on.text());

		k.ctx.waitTicks(TestKit.ticks(10));
		check(TestKit.alive(k), "升級後應存活");
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			return p.getItemBySlot(EquipmentSlot.CHEST).is(Items.NETHERITE_CHESTPLATE)
				&& p.getInventory().countItem(Items.NETHERITE_SWORD) == 1
				&& p.getInventory().countItem(Items.NETHERITE_INGOT) == 0
				&& p.getInventory().countItem(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 0
				&& p.getInventory().countItem(Items.DIAMOND_SWORD) == 0;
		}), "應穿著獄髓胸甲、背包有獄髓劍，模板與獄髓錠用完");
		System.out.println("[ok] 實際物資：放鍛造台、升級劍、卸下胸甲升級再穿回");
	}

	/**
	 * 跟會走動的圖書管理員交易：list 列出三筆(紙換綠寶石、綠寶石+書換修補書、已沒貨的麵包)；
	 * 紙只夠換 2 次卻要 3 次時換 2 次並說明停下原因；換修補書；沒貨的那筆拒絕；交易完畫面都要關掉，
	 * 村民其他互動(use_on_entity)照樣擋下。
	 * 簡化：村民的職業、等級與交易清單用伺服器直接設(原版交易是隨機的)，紙、綠寶石和書直接給。
	 */
	private void tradeVillager(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		int vid = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var v = net.minecraft.world.entity.EntityTypes.VILLAGER.spawn(lvl, c.offset(6, 0, 3),
				net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			var prof = s.registryAccess().lookupOrThrow(Registries.VILLAGER_PROFESSION)
				.getOrThrow(net.minecraft.world.entity.npc.villager.VillagerProfession.LIBRARIAN);
			v.setVillagerData(v.getVillagerData().withProfession(prof).withLevel(2));
			// 有經驗值才不會因為沒有工作站而失業
			v.setVillagerXp(10);
			var offers = new net.minecraft.world.item.trading.MerchantOffers();
			offers.add(new net.minecraft.world.item.trading.MerchantOffer(new net.minecraft.world.item.trading.ItemCost(Items.PAPER, 24),
				new ItemStack(Items.EMERALD), 16, 2, 0.05f));
			ItemStack mending = new ItemStack(Items.ENCHANTED_BOOK);
			var ench = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
			ench.set(s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.MENDING), 1);
			mending.set(DataComponents.STORED_ENCHANTMENTS, ench.toImmutable());
			offers.add(new net.minecraft.world.item.trading.MerchantOffer(new net.minecraft.world.item.trading.ItemCost(Items.EMERALD, 5),
				java.util.Optional.of(new net.minecraft.world.item.trading.ItemCost(Items.BOOK)), mending, 12, 10, 0.2f));
			var bread = new net.minecraft.world.item.trading.MerchantOffer(new net.minecraft.world.item.trading.ItemCost(Items.EMERALD, 1),
				new ItemStack(Items.BREAD, 6), 16, 1, 0.05f);
			bread.setToOutOfStock();
			offers.add(bread);
			v.setOffers(offers);
			var p = k.me(s);
			p.getInventory().add(new ItemStack(Items.PAPER, 50));
			p.getInventory().add(new ItemStack(Items.EMERALD, 4));
			p.getInventory().add(new ItemStack(Items.BOOK, 2));
			p.getInventory().add(new ItemStack(Items.COBBLESTONE, 32));
			p.getInventory().setSelectedSlot(3);
			return v.getId();
		});
		k.ctx.waitTicks(TestKit.ticks(1));

		String list = finishTask(k, 30, k.ai.call(k.ctx, "trade", args("action", "list")));
		System.out.println("[trade_villager] list: " + list);
		check(list.contains("profession=librarian") && list.contains("level=2") && list.contains("offers=3")
				&& list.contains("pay=paper:24 get=emerald left=16 can=2") && list.contains("stored=mending:1")
				&& list.contains("pay=emerald:5,book") && list.contains("left=0 can=0"),
			"list 應列出職業、等級與三筆交易(含可換次數與沒貨)：" + list);
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "list 完應關掉交易畫面");
		check(serverCount(k, Items.PAPER) == 50, "list 不應換任何東西");

		String paper = finishTask(k, 30, k.ai.call(k.ctx, "trade", args("action", "trade", "target", vid, "offer", 1, "count", 3)));
		System.out.println("[trade_villager] paper: " + paper);
		check(paper.contains("traded=2/3") && paper.contains("stopped=not_enough_payment") && paper.contains("paper:-48") && paper.contains("emerald:+2"),
			"紙只夠換 2 次：" + paper);
		// 關畫面前搬回付款格的點擊要一趟來回才到伺服器
		k.ctx.waitTicks(5);
		check(serverCount(k, Items.PAPER) == 2 && serverCount(k, Items.EMERALD) == 6, "伺服器端應剩 2 張紙、6 顆綠寶石");

		String book = finishTask(k, 30, k.ai.call(k.ctx, "trade", args("action", "trade", "offer", 2)));
		System.out.println("[trade_villager] book: " + book);
		check(book.contains("traded=1/1") && book.contains("stored=mending:1") && book.contains("emerald:-5")
			&& book.contains("book:-1") && book.contains("enchanted_book:+1"), "應換到修補書並回報背包差異：" + book);
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.ENCHANTED_BOOK)) return true;
			}
			return false;
		}) && serverCount(k, Items.EMERALD) == 1 && serverCount(k, Items.BOOK) == 1, "伺服器端應有修補書，綠寶石剩 1、書剩 1");

		var soldOut = k.ai.call(k.ctx, "trade", args("action", "trade", "offer", 3));
		String soldOutText = soldOut.text().contains("WAIT task_running") ? k.eventsUntil("task_failed:", 30) : soldOut.text();
		check(soldOutText.contains("INVALID_ARGUMENT") && soldOutText.contains("out of stock"), "沒貨的交易應拒絕：" + soldOutText);
		check(serverCount(k, Items.BREAD) == 0 && serverCount(k, Items.EMERALD) == 1, "沒貨不應扣綠寶石");
		k.ctx.waitTicks(TestKit.ticks(1));
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "交易完應關掉交易畫面");

		var use = k.ai.call(k.ctx, "use_on_entity", args("target", vid));
		k.expectError(use, "RULE_PROTECTED_ENTITY", "交易以外的村民互動照擋");
		check(use.hint() != null && use.hint().contains("use trade"), "應該指向 trade：" + use.text());
		check(k.server.computeOnServer(s -> s.overworld().getEntity(vid) instanceof net.minecraft.world.entity.LivingEntity v
			&& v.getHealth() == v.getMaxHealth()), "村民應毫髮無傷");
		k.onServer(s -> {
			var v = s.overworld().getEntity(vid);
			if (v != null) v.discard();
		});
		System.out.println("[ok] 村民交易(list、付款不夠只換一部分、附魔書、沒貨拒絕)");
	}

	/** 一次交易需要完整的背包空間，前一筆用完空間後不追加下一筆。 */
	private void tradeFullResult(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		int villager = k.server.computeOnServer(s -> {
			var v = net.minecraft.world.entity.EntityTypes.VILLAGER.spawn(s.overworld(), c.offset(2, 0, 0),
				net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			var profession = s.registryAccess().lookupOrThrow(Registries.VILLAGER_PROFESSION)
				.getOrThrow(net.minecraft.world.entity.npc.villager.VillagerProfession.LIBRARIAN);
			v.setVillagerData(v.getVillagerData().withProfession(profession));
			v.setVillagerXp(1);
			var offers = new net.minecraft.world.item.trading.MerchantOffers();
			offers.add(new net.minecraft.world.item.trading.MerchantOffer(new net.minecraft.world.item.trading.ItemCost(Items.EMERALD, 16),
				new ItemStack(Items.BREAD, 64), 16, 0, 0));
			v.setOffers(offers);
			var inv = k.me(s).getInventory();
			for (int i = 0; i < Inv.MAIN_SIZE; i++) inv.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
			inv.setItem(0, ItemStack.EMPTY);
			inv.setItem(1, new ItemStack(Items.EMERALD, 64));
			inv.setItem(2, new ItemStack(Items.BREAD, 63));
			return v.getId();
		});
		k.ctx.waitTicks(TestKit.ticks(1));

		try {
			String output = finishTask(k, 30, k.ai.call(k.ctx, "trade", args("action", "trade", "target", villager, "offer", 1, "count", 3)));
			check(output.contains("traded=2/3") && output.contains("stopped=inventory_full") && output.contains("got=bread:128"),
				"背包僅剩一個麵包的空間時，不能花掉第三筆付款：" + output);
			k.ctx.waitTicks(5);
			check(serverCount(k, Items.BREAD) == 191, "只應收到兩筆交易的 128 個麵包");
			check(k.server.computeOnServer(s -> s.overworld().getEntity(villager) instanceof net.minecraft.world.entity.npc.villager.Villager v
				&& v.getOffers().getFirst().getUses() == 2), "伺服器只應執行兩筆交易");
		} finally {
			k.onServer(s -> {
				var v = s.overworld().getEntity(villager);
				if (v != null) v.discard();
			});
		}
	}

	/**
	 * 切石機：附近沒有就從背包放一座(owner=own)，石頭切石磚半磚(1 切 2)；省略 input 時挑身上最多的材料；
	 * 用朋友的切石機把 70 個圓石切成樓梯(超過一組要分兩批)；切不了的東西和材料不夠直接拒絕。
	 * 簡化：材料和切石機直接給，朋友的切石機用指令放。
	 * 一次 Shift 切完整批另由離線的 {@code StonecutTaskFlowTest} 驗；從背包放切石機、一切二、超過一組分批與工具層的拒絕只有這裡。
	 */
	private void stonecutPlaceAndBatches(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("stone", 10);
		k.give("stone_bricks", 3);
		k.give("stonecutter", 1);
		k.ctx.waitTicks(4);

		String slabs = finishTask(k, 30, k.ai.call(k.ctx, "stonecut", args("item", "stone_brick_slab", "count", 9)));
		System.out.println("[stonecut] slabs: " + slabs);
		check(slabs.contains("input=stone ") && slabs.contains("cuts=5") && slabs.contains("place_cutter=true")
				&& slabs.contains("result=stone_brick_slab:10") && slabs.contains("consumed=stone:5") && slabs.contains("placed_cutter=true"),
			"應放下切石機、挑最多的石頭切 5 次得 10 個半磚：" + slabs);
		k.ctx.waitTicks(5);
		check(serverCount(k, Items.STONE_BRICK_SLAB) == 10 && serverCount(k, Items.STONE) == 5 && serverCount(k, Items.STONE_BRICKS) == 3
			&& serverCount(k, Items.STONECUTTER) == 0, "伺服器端應有 10 個半磚、剩 5 個石頭，石磚沒動");
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "切完應關掉切石機畫面");

		BlockPos placed = k.server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(c.offset(-4, -1, -4), c.offset(4, 2, 4))) {
				if (s.overworld().getBlockState(p).is(Blocks.STONECUTTER)) return p.immutable();
			}
			return null;
		});
		check(placed != null, "應該看得到放下的切石機");
		k.setBlock(placed, Blocks.AIR.defaultBlockState());
		BlockPos friends = c.west(3);
		k.setBlock(friends, Blocks.STONECUTTER.defaultBlockState());
		k.clearInventory();
		k.give("cobblestone", 80);
		k.ctx.waitTicks(4);
		String stairs = finishTask(k, 40, k.ai.call(k.ctx, "stonecut", args("item", "cobblestone_stairs", "input", "cobblestone", "count", 70)));
		System.out.println("[stonecut] stairs: " + stairs);
		check(stairs.contains("owner=other") && stairs.contains("result=cobblestone_stairs:70") && stairs.contains("consumed=cobblestone:70"),
			"應用朋友的切石機分批切 70 個樓梯：" + stairs);
		k.ctx.waitTicks(5);
		check(serverCount(k, Items.COBBLESTONE_STAIRS) == 70 && serverCount(k, Items.COBBLESTONE) == 10, "伺服器端應有 70 個樓梯、剩 10 個圓石");

		k.give("oak_planks", 4);
		k.expectError(k.ai.call(k.ctx, "stonecut", args("item", "oak_stairs")), "INVALID_ARGUMENT", "切石機切不了木頭");
		k.expectError(k.ai.call(k.ctx, "stonecut", args("item", "stone_bricks", "input", "cobblestone")), "INVALID_ARGUMENT", "圓石切不出石磚");
		k.expectError(k.ai.call(k.ctx, "stonecut", args("item", "cobblestone_wall", "count", 20)), "MISSING_MATERIALS", "圓石不夠 20 個");
		k.setBlock(friends, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 切石機(放切石機、挑材料、1 切 2、分批、用朋友的、錯誤)");
	}

	/** 背包剩三格半磚容量時只做一份，不把第二份缺的半磚丟在地上。 */
	private void stonecutFullResult(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.onServer(s -> {
			var inv = k.me(s).getInventory();
			for (int i = 0; i < Inv.MAIN_SIZE; i++) inv.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
			inv.setItem(1, new ItemStack(Items.STONE, 8));
			inv.setItem(2, new ItemStack(Items.STONE_BRICK_SLAB, 61));
		});
		BlockPos cutter = c.west(3);
		k.setBlock(cutter, Blocks.STONECUTTER.defaultBlockState());
		k.ctx.waitTicks(TestKit.ticks(1));
		try {
			var started = k.ai.call(k.ctx, "stonecut", args("x", cutter.getX(), "y", cutter.getY(), "z", cutter.getZ(),
				"item", "stone_brick_slab", "input", "stone", "count", 8));
			String output = finishTask(k, 30, started);
			check(output.contains("result=stone_brick_slab:2") && output.contains("consumed=stone:1") && output.contains("stopped=inventory_full"),
				"只做完整的一份半磚：" + output);
			k.ctx.waitTicks(5);
			check(serverCount(k, Items.STONE) == 7 && serverCount(k, Items.STONE_BRICK_SLAB) == 63, "背包只應消耗 1 個石頭並收到 2 個半磚");
		} finally {
			k.setBlock(cutter, Blocks.AIR.defaultBlockState());
		}
	}

	/**
	 * 在拿到成品與更新切石計數中間，以任務反射使用的接口暫停。
	 * 暫停後重開時對帳沒有離線案例。
	 */
	private void stonecutSuspendAfterTake(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("stone", 8);
		BlockPos cutter = c.west(3);
		k.setBlock(cutter, Blocks.STONECUTTER.defaultBlockState());
		try {
			var started = k.ai.call(k.ctx, "stonecut", args("x", cutter.getX(), "y", cutter.getY(), "z", cutter.getZ(),
				"item", "stone_brick_slab", "input", "stone", "count", 8, "wait_sec", 0));
			check(started.ok(), "應開始切石：" + started.text());
			check(k.waitUntil(160, mc -> {
				var task = k.agent().tasks.current();
				return Inv.count(mc.player, Items.STONE_BRICK_SLAB) == 8 && task != null && task.progress().contains("cuts=0/4")
					&& k.agent().tasks.suspend();
			}), "應在拿到半磚後、切石計數更新前暫停");
			k.ctx.waitTicks(5);
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			String output = k.eventsUntil("task_", 30);
			check(output.contains("result=stone_brick_slab:8") && output.contains("consumed=stone:4"), "恢復應計入暫停前的成品：" + output);
			k.ctx.waitTicks(5);
			check(serverCount(k, Items.STONE) == 4 && serverCount(k, Items.STONE_BRICK_SLAB) == 8, "伺服器不得再多切 4 次");
		} finally {
			k.setBlock(cutter, Blocks.AIR.defaultBlockState());
		}
	}

	/**
	 * 寫告示牌與書：自己放的告示牌寫正面、繞到背面寫背面，再從背面塗螢光墨囊、上蠟；上蠟後和別人的告示牌都拒絕；
	 * 書與羽毛筆寫成兩頁(--- 換頁)，再接著寫並署名成成書。放下告示牌時原版自動打開的編輯畫面不能一直開著。
	 * 簡化：告示牌、墨囊、蜂巢和書直接給；別人的告示牌用指令放。
	 */
	private void writeSignAndBook(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("oak_sign", 1);
		k.give("glow_ink_sac", 1);
		k.give("honeycomb", 1);
		k.give("writable_book", 1);
		k.ctx.waitTicks(4);

		BlockPos sign = c.north(2);
		var placed = k.ai.call(k.ctx, "place_block", args("item", "oak_sign", "x", sign.getX(), "y", sign.getY(), "z", sign.getZ()));
		check(placed.ok(), "應該放得下告示牌：" + placed.text());
		check(k.waitUntil(10, mc -> mc.gui.screen() == null), "放下告示牌後自動打開的編輯畫面應該被關掉");

		var at = args("x", sign.getX(), "y", sign.getY(), "z", sign.getZ());
		var front = at.deepCopy();
		front.addProperty("text", "§cMing's base\nIron mine is to the left");
		String wroteFront = finishTask(k, 20, k.ai.call(k.ctx, "write_sign", front));
		System.out.println("[write_sign] front: " + wroteFront);
		check(wroteFront.contains("side=front") && wroteFront.contains("lines=3") && wroteFront.contains("wrapped=true"),
			"正面應寫 3 行(第二行太寬折成兩行)：" + wroteFront);
		check(signLine(k, sign, SignTextSlot.FRONT, 0).equals("Ming's base") && !signLine(k, sign, SignTextSlot.FRONT, 2).isEmpty()
			&& (signLine(k, sign, SignTextSlot.FRONT, 1) + " " + signLine(k, sign, SignTextSlot.FRONT, 2)).equals("Iron mine is to the left"),
			"伺服器端正面文字應去掉格式碼並在字詞間折行");

		var back = at.deepCopy();
		back.addProperty("text", "Welcome");
		back.addProperty("side", "back");
		String wroteBack = finishTask(k, 30, k.ai.call(k.ctx, "write_sign", back));
		System.out.println("[write_sign] back: " + wroteBack);
		check(wroteBack.contains("side=back") && signLine(k, sign, SignTextSlot.BACK, 0).equals("Welcome")
			&& signLine(k, sign, SignTextSlot.FRONT, 0).equals("Ming's base"), "應繞到背面寫背面，正面不變：" + wroteBack);
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "寫完應關掉編輯畫面");

		var glow = at.deepCopy();
		glow.addProperty("item", "glow_ink_sac");
		var glowed = k.ai.call(k.ctx, "use_item", glow);
		check(glowed.ok(), "從背面塗螢光墨囊：" + glowed.text());
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> signEntity(s, sign).getText(SignTextSlot.BACK).hasGlowingText()
			&& !signEntity(s, sign).getText(SignTextSlot.FRONT).hasGlowingText()), "螢光應只塗在站的那一面(背面)");
		var wax = at.deepCopy();
		wax.addProperty("item", "honeycomb");
		check(k.ai.call(k.ctx, "use_item", wax).ok(), "上蠟");
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> signEntity(s, sign).isWaxed()), "伺服器端應已上蠟");
		front.addProperty("text", "changed");
		k.expectError(k.ai.call(k.ctx, "write_sign", front), "INVALID_ARGUMENT", "上蠟的告示牌不能再寫");

		BlockPos others = c.east(3);
		k.setBlock(others, Blocks.OAK_SIGN.defaultBlockState());
		k.ctx.waitTicks(4);
		k.expectError(k.ai.call(k.ctx, "write_sign", args("x", others.getX(), "y", others.getY(), "z", others.getZ(), "text", "hi")),
			"RULE_PROTECTED_BLOCK", "別人的告示牌不能寫");
		check(signLine(k, others, SignTextSlot.FRONT, 0).isEmpty(), "別人的告示牌文字不變");
		k.expectError(k.ai.call(k.ctx, "write_book", args("text", "x", "title", "a title that is too long")),
			"INVALID_ARGUMENT", "書名超過 15 字");

		String draft = finishTask(k, 15, k.ai.call(k.ctx, "write_book", args("text", "Day 1\nFound iron.\n---\nDay 2")));
		System.out.println("[write_book] draft: " + draft);
		check(draft.contains("item=writable_book") && draft.contains("pages=2"), "書與羽毛筆應寫成兩頁：" + draft);
		String signed = finishTask(k, 15, k.ai.call(k.ctx, "write_book", args("text", "Day 3", "title", "Diary", "append", true)));
		System.out.println("[write_book] signed: " + signed);
		check(signed.contains("item=written_book") && signed.contains("pages=3") && signed.contains("signed=true"), "應接著寫並署名：" + signed);
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				var book = p.getInventory().getItem(i).get(DataComponents.WRITTEN_BOOK_CONTENT);
				if (book != null) {
					return "Diary".equals(book.title().raw()) && p.getPlainTextName().equals(book.author()) && book.pages().size() == 3
						&& "Day 2".equals(book.pages().get(1).raw().getString());
				}
			}
			return false;
		}), "伺服器端應有書名 Diary、作者是自己、3 頁的成書");
		k.setBlock(sign, Blocks.AIR.defaultBlockState());
		k.setBlock(others, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 寫告示牌與書(正反面、折行、上色、上蠟、保護、分頁、署名)");
	}

	private static SignBlockEntity signEntity(net.minecraft.server.MinecraftServer s, BlockPos p) {
		return (SignBlockEntity) s.overworld().getBlockEntity(p);
	}

	private static String signLine(TestKit k, BlockPos p, SignTextSlot side, int line) {
		return k.server.computeOnServer(s -> signEntity(s, p).getText(side).getMessages(false).get(line).getString());
	}

	/**
	 * 只帶原木燒木炭：剩下的原木自動當燃料，放進熔爐就結束。
	 * 簡化：熔爐用指令放在身邊；背包只有 6 個原木。
	 * 原料兼作燃料沒有離線案例。
	 */
	private void smeltFuelFallback(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();

		// 1. smelt 同料剩餘自動燃料：只帶 6 個橡木原木(無木板/煤炭)燒 2 個木炭
		BlockPos fur = c.north(2);
		k.setBlock(fur, Blocks.FURNACE.defaultBlockState());
		k.give("minecraft:oak_log", 6);
		k.ctx.waitTicks(4);
		String charcoal = finishTask(k, 25, k.ai.call(k.ctx, "smelt", args("item", "charcoal", "count", 2)));
		check(charcoal.contains("placed=oak_log:2") && charcoal.contains("fuel=oak_log:2"),
			"只帶原木燒木炭應自動以剩餘原木為燃料：" + charcoal);
		check(furnaceSlot(k, fur, 0).getCount() + furnaceSlot(k, fur, 2).getCount() == 2, "熔爐裡應有 2 個原木在燒");
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.OAK_LOG) == 2), "身上剩 2 個原木");
		k.setBlock(fur, Blocks.AIR.defaultBlockState());

		System.out.println("[ok] 原木燒木炭自動以剩餘原木為燃料");
	}

	/**
	 * 24 個粗鐵配 3 個煤：以一個煤 8 件為一批分到三座熔爐同時燒，放完就結束；list 不給座標回報三座的預估。
	 * 簡化：三座熔爐用指令放在身邊(不是自己放的)。
	 * 多座熔爐分配原料與燃料沒有離線案例；一塊煤配八件另由離線的 {@code SmeltTaskFlowTest} 驗。
	 */
	private void smeltMultiFurnaceSplit(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.ctx.runOnClient(mc -> k.agent().carry.smelting.clear());
		List<BlockPos> furnaces = List.of(c.east(2), c.east(2).north(2), c.east(2).south(2));
		for (BlockPos p : furnaces) k.setBlock(p, Blocks.FURNACE.defaultBlockState());
		k.give("minecraft:raw_iron", 24);
		k.give("minecraft:coal", 3);
		k.ctx.waitTicks(4);
		String done = finishTask(k, 40, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 24, "fuel", "coal")));
		check(done.contains("placed=raw_iron:24") && done.contains("furnaces=3") && done.contains("fuel=coal:3"),
			"24 個粗鐵應分到三座熔爐：" + done);
		for (BlockPos p : furnaces) {
			int queued = furnaceSlot(k, p, 0).getCount() + furnaceSlot(k, p, 2).getCount();
			check(queued == 8 && furnaceSlot(k, p, 0).is(Items.RAW_IRON), "每座熔爐應放 8 個粗鐵：" + Fmt.pos(p) + " " + queued);
		}
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.RAW_IRON) == 0
			&& k.me(s).getInventory().countItem(Items.COAL) == 0
			&& k.me(s).getInventory().countItem(Items.IRON_INGOT) == 0), "原料燃料都放進去了，也沒等燒完");
		var listed = k.ai.call(k.ctx, "smelt", args("action", "list"));
		check(listed.ok() && listed.text().contains("furnaces=3") && listed.text().contains("ready_in="), "list 應回報三座的預估：" + listed.text());
		System.out.println("[ok] 多爐拆批：24 個粗鐵分到三座熔爐");
	}

	/**
	 * 別人正在用的熔爐不動：原料格有別人的東西、產物格有別人的成品、正在燒別人原料的都略過；
	 * 自己的熔爐裡上次燒好的成品先收走再放新料。
	 * 簡化：熔爐用指令放，內容由伺服器直接塞；「自己的」用 markOwned 標記；「正在燒」的是放了沙子和煤讓它真的燒起來。
	 * 略過別人的與正在燒的熔爐、先收自己的舊成品沒有離線案例。
	 */
	private void smeltSkipsBusyFurnaces(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos own = c.north(2), othersInput = c.east(2), othersOutput = c.west(2), othersLit = c.south(2), free = c.south(5);
		for (BlockPos p : List.of(own, othersInput, othersOutput, othersLit, free)) k.setBlock(p, Blocks.FURNACE.defaultBlockState());
		k.ctx.waitTicks(2);
		k.ctx.runOnClient(mc -> k.agent().tracker.markOwned(own, mc.level.getBlockState(own)));
		setFurnace(k, own, ItemStack.EMPTY, ItemStack.EMPTY, new ItemStack(Items.IRON_INGOT, 3));
		setFurnace(k, othersInput, new ItemStack(Items.COBBLESTONE, 5), ItemStack.EMPTY, ItemStack.EMPTY);
		setFurnace(k, othersOutput, ItemStack.EMPTY, ItemStack.EMPTY, new ItemStack(Items.STONE, 4));
		setFurnace(k, othersLit, new ItemStack(Items.SAND, 16), new ItemStack(Items.COAL, 2), ItemStack.EMPTY);
		check(k.waitUntil(40, mc -> mc.level.getBlockState(othersLit).getValue(BlockStateProperties.LIT)), "別人的熔爐應該燒起來");
		k.give("minecraft:raw_iron", 16);
		k.give("minecraft:coal", 2);
		k.ctx.waitTicks(4);
		String done = finishTask(k, 40, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 16, "fuel", "coal")));
		check(done.contains("placed=raw_iron:16") && done.contains("furnaces=2") && done.contains("collected=iron_ingot:3"),
			"應用自己的和空的那座，並先收走自己的成品：" + done);
		check(done.contains(Fmt.pos(othersInput) + " input") && done.contains(Fmt.pos(othersOutput) + " output"),
			"被佔用的應回報略過原因：" + done);
		check(furnaceSlot(k, own, 0).is(Items.RAW_IRON) && furnaceSlot(k, free, 0).is(Items.RAW_IRON), "自己的和空的熔爐應放進粗鐵");
		check(furnaceSlot(k, othersInput, 0).is(Items.COBBLESTONE) && furnaceSlot(k, othersInput, 0).getCount() == 5
			&& furnaceSlot(k, othersInput, 1).isEmpty(), "別人原料格的東西不動也不加燃料");
		check(furnaceSlot(k, othersOutput, 2).is(Items.STONE) && furnaceSlot(k, othersOutput, 2).getCount() == 4
			&& furnaceSlot(k, othersOutput, 0).isEmpty(), "別人的成品不拿也不放料");
		ItemStack litIn = furnaceSlot(k, othersLit, 0), litOut = furnaceSlot(k, othersLit, 2);
		check((litIn.isEmpty() || litIn.is(Items.SAND)) && (litOut.isEmpty() || litOut.is(Items.GLASS)), "正在燒的別人熔爐不混料");
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 3), "自己的 3 個鐵錠應收回背包");
		System.out.println("[ok] 別人在用的熔爐不動，自己的舊成品先收");
	}

	/**
	 * 6 個粗鐵用木板當燃料：以 3 件(剛好 2 塊木板)一批分到兩座高爐，放完走開；燒好後 take 不給座標走回去收 6 個鐵錠與經驗。
	 * 簡化：高爐用指令放在身邊；「走開」是直接 tp。
	 * 不給座標走訪多座收成品與經驗沒有離線案例；離線的熔爐不會燒、沒有經驗。
	 */
	private void smeltTakeLater(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.ctx.runOnClient(mc -> k.agent().carry.smelting.clear());
		k.cmd("xp set @p 0 points");
		k.cmd("xp set @p 0 levels");
		List<BlockPos> blasts = List.of(c.north(3), c.north(3).east(2));
		for (BlockPos p : blasts) k.setBlock(p, Blocks.BLAST_FURNACE.defaultBlockState());
		k.give("minecraft:raw_iron", 6);
		k.give("minecraft:oak_planks", 4);
		k.ctx.waitTicks(4);
		String done = finishTask(k, 40, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 6, "fuel", "oak_planks")));
		check(done.contains("placed=raw_iron:6") && done.contains("furnaces=2") && done.contains("fuel=oak_planks:4"),
			"6 個粗鐵應以 3 個一批分到兩座高爐：" + done);
		k.cmd("tp @p " + TestKit.pos(c.south(8)));
		k.ctx.waitTicks(4);
		check(waitFor(k, 6 * 200 + 200, () -> blasts.stream().allMatch(p -> furnaceSlot(k, p, 2).getCount() == 3)), "兩座高爐都應燒完");
		String took = untilTaskDone(k, 40, k.ai.call(k.ctx, "smelt", args("action", "take")));
		check(took.contains("took=iron_ingot:6") && took.contains("furnaces=2") && !took.contains("xp=0"),
			"take 應走回去收 6 個鐵錠與經驗：" + took);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 6
			&& k.me(s).totalExperience > 0), "伺服器端應有 6 個鐵錠與經驗");
		check(blasts.stream().allMatch(p -> furnaceSlot(k, p, 2).isEmpty()), "高爐產物格應被收空");
		System.out.println("[ok] 兩座高爐燒完後回頭 take 收 6 個鐵錠");
	}

	private static int countPotion(TestKit k, net.minecraft.core.Holder<net.minecraft.world.item.alchemy.Potion> potion) {
		return k.server.computeOnServer(s -> {
			var inv = k.me(s).getInventory();
			int n = 0;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = inv.getItem(i);
				PotionContents pc = st.get(DataComponents.POTION_CONTENTS);
				if (st.is(Items.POTION) && pc != null && pc.is(potion)) n += st.getCount();
			}
			return n;
		});
	}

	/**
	 * 從零釀抗火藥水：玻璃瓶裝水、放下釀造台補烈焰粉、釀粗製藥水再釀抗火藥水；action=list 回報內部狀態、take 取回瓶子。
	 * 簡化：材料直接給(不用去地獄拿)；水源只有一格，在身邊。
	 */
	private void testBrewFireResistanceFromScratch(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos water = c.east(2).below();
		k.setBlock(water.below(), Blocks.STONE.defaultBlockState());
		k.setBlock(water, Blocks.WATER.defaultBlockState());
		k.give("glass_bottle", 3);
		k.give("nether_wart", 1);
		k.give("magma_cream", 1);
		k.give("blaze_powder", 1);
		k.give("brewing_stand", 1);
		k.ctx.waitTicks(4);

		// 沒有能釀的瓶子：提示去裝水
		var noBottle = k.ai.call(k.ctx, "brew", args("ingredient", "nether_wart"));
		k.expectError(noBottle, "MISSING_MATERIALS", "沒有水瓶時 brew");
		check(noBottle.text().contains("potion[water]") && noBottle.text().contains("glass_bottle"),
			"缺瓶子時應提示地獄疙瘩要用水瓶、可用玻璃瓶裝水：" + noBottle.text());
		k.expectError(k.ai.call(k.ctx, "brew", args("ingredient", "diamond")), "INVALID_ARGUMENT", "不是藥材的 ingredient");

		for (int i = 0; i < 3; i++) {
			var fill = k.ai.call(k.ctx, "use_item", args("item", "glass_bottle", "x", water.getX(), "y", water.getY(), "z", water.getZ()));
			check(fill.ok(), "第 " + (i + 1) + " 次裝水失敗：" + fill.text());
			k.ctx.waitTicks(4);
		}
		check(countPotion(k, Potions.WATER) == 3, "應裝好 3 瓶水，實際 " + countPotion(k, Potions.WATER));

		// 第一步：背包裡的釀造台放下來，補烈焰粉，水瓶 + 地獄疙瘩 → 粗製藥水
		String awkward = finishTask(k, 60, k.ai.call(k.ctx, "brew", args("ingredient", "nether_wart")));
		check(awkward.contains("place_stand=true") && awkward.contains("expect=potion[awkward]"),
			"第一次 brew 應從背包放台並預告粗製藥水：" + awkward);
		check(awkward.contains("placed_stand=") && awkward.contains("brewed=") && awkward.contains("awkward"),
			"應回報釀好的粗製藥水：" + awkward);
		check(countPotion(k, Potions.AWKWARD) == 3, "背包應有 3 瓶粗製藥水，實際 " + countPotion(k, Potions.AWKWARD));
		BlockPos stand = k.server.computeOnServer(s -> {
			BlockPos me = k.me(s).blockPosition();
			for (BlockPos p : BlockPos.betweenClosed(me.offset(-4, -2, -4), me.offset(4, 2, 4))) {
				if (s.overworld().getBlockState(p).is(Blocks.BREWING_STAND)) return p.immutable();
			}
			return null;
		});
		check(stand != null, "附近應有放好的釀造台");

		// 第二步：自動找到剛才放的空台，粗製藥水 + 熔岩球 → 抗火藥水
		String fire = finishTask(k, 60, k.ai.call(k.ctx, "brew", args("ingredient", "magma_cream", "match", "awkward")));
		check(fire.contains("stand=" + stand.getX() + "," + stand.getY() + "," + stand.getZ()) && fire.contains("fire_resistance"),
			"第二次 brew 應用同一座台釀出抗火藥水：" + fire);
		check(countPotion(k, Potions.FIRE_RESISTANCE) == 3, "背包應有 3 瓶抗火藥水，實際 " + countPotion(k, Potions.FIRE_RESISTANCE) + "：" + fire);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.BLAZE_POWDER) == 0
				&& k.me(s).getInventory().countItem(Items.MAGMA_CREAM) == 0 && k.me(s).getInventory().countItem(Items.NETHER_WART) == 0),
			"烈焰粉、地獄疙瘩與熔岩球都應用掉");

		// 內部狀態：瓶子格空、燃料剩 18 次(一份烈焰粉 20 次，釀了 2 次)、沒在釀
		String list = finishTask(k, 60, k.ai.call(k.ctx, "brew", args("action", "list")));
		check(list.contains("bottles=none,none,none") && list.contains("fuel=18") && list.contains("brewing=false"),
			"list 應回報空瓶子格、剩餘燃料與沒在釀：" + list);

		// 台上留著瓶子時：take 取回，自動找台的 brew 不會用這座
		k.onServer(s -> {
			if (s.overworld().getBlockEntity(stand) instanceof BrewingStandBlockEntity be) {
				be.setItem(1, PotionContents.createItemStack(Items.POTION, Potions.WATER));
			}
		});
		k.ctx.waitTicks(4);
		k.give("nether_wart", 1);
		k.onServer(s -> k.me(s).getInventory().add(PotionContents.createItemStack(Items.POTION, Potions.WATER)));
		k.ctx.waitTicks(4);
		var busy = k.ai.call(k.ctx, "brew", args("ingredient", "nether_wart"));
		k.expectError(busy, "NO_STATION", "唯一的台上有瓶子且背包沒有台");
		String take = finishTask(k, 60, k.ai.call(k.ctx, "brew",
			args("action", "take", "x", stand.getX(), "y", stand.getY(), "z", stand.getZ())));
		check(take.contains("took=") && take.contains("potion=water") && take.contains("bottles=none,none,none"),
			"take 應取出台上的水瓶：" + take);
		check(countPotion(k, Potions.WATER) == 2, "背包應有 2 瓶水，實際 " + countPotion(k, Potions.WATER));
		System.out.println("[ok] 從零釀出抗火藥水、list 內部狀態與 take 取瓶");
	}

	/**
	 * 晚上外面有怪時，在避難屋裡原地放工作台合成；開始時的進度從 0 算起。
	 * 簡化：「避難屋」只是頭上 2 格的一片 5×5 木板屋頂，沒有牆；殭屍沒有 AI、站在 10 格外；晚上是用 /time set 直接跳。
	 * 危險時原地放一座新工作台沒有離線案例。
	 */
	private void craftInShelter(TestKit k, BlockPos c) throws Exception {
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("time set 18000");
		k.clearInventory();
		k.give("minecraft:crafting_table", 1);
		k.give("minecraft:oak_planks", 8);
		k.give("minecraft:chest", 3);
		for (BlockPos p : BlockPos.betweenClosed(c.offset(-2, 2, -2), c.offset(2, 2, 2))) {
			k.setBlock(p.immutable(), Blocks.OAK_PLANKS.defaultBlockState());
		}
		k.setBlock(c.east(6), Blocks.CRAFTING_TABLE.defaultBlockState());
		k.cmd("execute at @p run summon minecraft:zombie ~10 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("execute at @p run summon minecraft:zombie ~10 ~ ~1 {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("execute at @p run summon minecraft:zombie ~10 ~ ~2 {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(10);
		var craft = k.ai.call(k.ctx, "craft", args("item", "chest"));
		check(craft.ok() && craft.text().contains("uses=new_table")
			&& k.waitUntil(100, mc -> mc.player.getInventory().countItem(Items.CHEST) == 4),
			"高危險時應在室內放工作台並完成合成：" + craft.text());
		check(k.myPos().distSqr(c) <= 1, "應在原地合成");
		check(java.nio.file.Files.readAllLines(k.agent().log.file()).stream()
			.map(line -> com.google.gson.JsonParser.parseString(line).getAsJsonObject())
			.anyMatch(entry -> entry.get("action").getAsString().equals("task_start")
				&& entry.get("result").getAsString().startsWith("craft item=chest made=0/1")),
			"開始合成的 made 應從 0 起算");
		System.out.println("[ok] 高危險時原地合成、起始進度正確");
	}
}
