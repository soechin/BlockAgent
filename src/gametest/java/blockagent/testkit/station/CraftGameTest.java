package blockagent.testkit.station;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;


import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 合成類工作站：craft、切石機、鍛造台與村民交易；原版地形上的鍛造升級。
 */
@SuppressWarnings("UnstableApiUsage")
public class CraftGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "CraftGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("craft_in_batches", (k, c) -> craftInBatches(k));
			arena.test("craft_resume_after_pause", this::craftResumeAfterPause);
			arena.test("offhand_craft_equip", (k, c) -> offhandCraftAndEquip(k));
			arena.test("smithing_netherite", this::smithingNetherite);
			arena.test("smithing_trim", this::smithingTrim);
			arena.test("smithing_missing", this::smithingMissing);
			arena.test("trade_villager", this::tradeVillager);
			arena.test("trade_full_result", this::tradeFullResult);
			arena.test("stonecut_place_and_batches", this::stonecutPlaceAndBatches);
			arena.test("stonecut_full_result", this::stonecutFullResult);
			arena.test("stonecut_suspend_after_take", this::stonecutSuspendAfterTake);
			arena.test("craft_in_place", this::craftInShelter);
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
	 * 雪塊要 4 顆雪球、雪球一疊只有 16 顆：做 20 個要分批，不能一次塞 20 顆。
	 * 簡化：80 顆雪球直接給，背包裡沒有別的東西。
	 */
	private void craftInBatches(TestKit k) {
		k.clearInventory();
		k.give("minecraft:snowball", 80);
		k.ctx.waitTicks(5);
		var craft = k.ai.call(k.ctx, "craft", args("item", "snow_block", "count", 20));
		String craftText = TestKit.untilEnds(k, craft.text(), 30);
		check(craftText.contains("task_done: task=craft"), "雪塊應該做好：" + craftText);
		int snow = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.SNOW_BLOCK));
		check(snow == 20, "應該做出 20 個雪塊，實際 " + snow);
		System.out.println("[ok] 雪塊分批做好 20 個");
	}

	/**
	 * 合成被打斷兩次：材料放到一半時暫停(合成格清回背包、工作台畫面關掉)，恢復後重新打開同一座工作台把這一批做完；
	 * 成品到手後、任務結束前再暫停一次，恢復後不得多做一批。
	 * 簡化：「被暫停」是直接呼叫 tasks.suspend/resume 模擬反射接手，沒有真的反射；工作台與木板直接給。
	 * 暫停時清合成格、恢復後不多做、只放一座工作台都沒有離線案例。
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
			String output = TestKit.untilEnds(k, started.text(), 30);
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
		String craftText = TestKit.untilEnds(k, craft.text(), 20);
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
		String pre = untilDone(k, k.ai.call(k.ctx, "smithing", req), 25);
		check(pre.contains("owner=other") && pre.contains("expect=netherite_sword") && pre.contains("result=\"netherite_sword["),
			"預覽應用他人鍛造台、回報獄髓劍：" + pre);
		check(serverCount(k, Items.NETHERITE_INGOT) == 2 && serverCount(k, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE) == 2
			&& serverCount(k, Items.DIAMOND_SWORD) == 2, "預覽不應消耗任何東西");

		req.addProperty("action", "apply");
		String done = untilDone(k, k.ai.call(k.ctx, "smithing", req), 25);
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
		String done = untilDone(k, k.ai.call(k.ctx, "smithing", req), 25);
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
		String againText = TestKit.untilEnds(k, again.text(), 15);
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
			// 伺服器端直接改手上的欄位不會通知客戶端；不補這個封包，兩邊以為的手上物品會不同
			p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(3));
			return v.getId();
		});
		k.ctx.waitTicks(TestKit.ticks(1));

		String list = untilDone(k, k.ai.call(k.ctx, "trade", args("action", "list")), 30);
		System.out.println("[trade_villager] list: " + list);
		check(list.contains("profession=librarian") && list.contains("level=2") && list.contains("offers=3")
				&& list.contains("pay=paper:24 get=emerald left=16 can=2") && list.contains("stored=mending:1")
				&& list.contains("pay=emerald:5,book") && list.contains("left=0 can=0"),
			"list 應列出職業、等級與三筆交易(含可換次數與沒貨)：" + list);
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "list 完應關掉交易畫面");
		check(serverCount(k, Items.PAPER) == 50, "list 不應換任何東西");

		String paper = untilDone(k, k.ai.call(k.ctx, "trade", args("action", "trade", "target", vid, "offer", 1, "count", 3)), 30);
		System.out.println("[trade_villager] paper: " + paper);
		check(paper.contains("traded=2/3") && paper.contains("stopped=not_enough_payment") && paper.contains("paper:-48") && paper.contains("emerald:+2"),
			"紙只夠換 2 次：" + paper);
		// 關畫面前搬回付款格的點擊要一趟來回才到伺服器
		k.ctx.waitTicks(5);
		check(serverCount(k, Items.PAPER) == 2 && serverCount(k, Items.EMERALD) == 6, "伺服器端應剩 2 張紙、6 顆綠寶石");

		String book = untilDone(k, k.ai.call(k.ctx, "trade", args("action", "trade", "offer", 2)), 30);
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
		String soldOutText = TestKit.untilEnds(k, soldOut.text(), 30);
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
			String output = untilDone(k, k.ai.call(k.ctx, "trade", args("action", "trade", "target", villager, "offer", 1, "count", 3)), 30);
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

		String slabs = untilDone(k, k.ai.call(k.ctx, "stonecut", args("item", "stone_brick_slab", "count", 9)), 30);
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
		String stairs = untilDone(k, k.ai.call(k.ctx, "stonecut", args("item", "cobblestone_stairs", "input", "cobblestone", "count", 70)), 40);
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
			String output = untilDone(k, started, 30);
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
			check(serverCount(k, Items.STONE_BRICK_SLAB) == 8, "暫停期間伺服器應已交付本批成品");
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			String output = TestKit.untilEnds(k, started.text(), 30);
			check(output.contains("task_done: task=stonecut"), "恢復後必須正常結案 " + output);
			check(k.waitUntil(TestKit.ticks(2), mc -> Inv.count(mc.player, Items.STONE) == 4
				&& Inv.count(mc.player, Items.STONE_BRICK_SLAB) == 8 && mc.player.containerMenu.getCarried().isEmpty()),
				"交還後石材與半磚應同步且游標清空");
			check(output.contains("result=stone_brick_slab:8") && output.contains("consumed=stone:4"), "恢復應計入暫停前的成品：" + output);
			k.ctx.waitTicks(5);
			check(serverCount(k, Items.STONE) == 4 && serverCount(k, Items.STONE_BRICK_SLAB) == 8, "伺服器不得再多切 4 次");
		} finally {
			k.setBlock(cutter, Blocks.AIR.defaultBlockState());
		}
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
