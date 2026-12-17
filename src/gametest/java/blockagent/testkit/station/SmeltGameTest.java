package blockagent.testkit.station;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.TestKit.waitFor;

/**
 * 熔爐與箱子：smelt(暫停後接續、指定熔爐、換燃料、分給多座、跳過忙碌的、晚點再拿)、deposit 分類存放與照屬性從箱子拿東西。
 */
@SuppressWarnings("UnstableApiUsage")
public class SmeltGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "SmeltGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("chest_take_by_attr", this::testChestTakeByAttr);
			arena.test("deposit_sorts_into_own_chests", this::depositSortsIntoOwnChests);
			arena.test("deposit_uses_empty_chest_for_incompatible_stack", this::depositUsesEmptyChestForIncompatibleStack);
			arena.test("smelt_station_list_take", this::testSmeltFastAndListTake);
			arena.test("smelt_resume_after_pause", (k, c) -> smeltResumeAfterPause(k));
			arena.test("smelt_announced_furnace", this::smeltUsesAnnouncedFurnace);
			arena.test("smelt_fuel_fallback", this::smeltFuelFallback);
			arena.test("smelt_multi_furnace_split", this::smeltMultiFurnaceSplit);
			arena.test("smelt_skips_busy_furnaces", this::smeltSkipsBusyFurnaces);
			arena.test("smelt_take_later", this::smeltTakeLater);
		}
		suite.finish();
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
		String text = untilDone(k, k.ai.call(k.ctx, "deposit", args("keep", keep)), 60);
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

		String result = untilDone(k, k.ai.call(k.ctx, "deposit", args()), 30);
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
		String ev = TestKit.untilEnds(k, smelt.text(), 30);
		check(ev.contains("task_done: task=smelt") && ev.contains("placed=raw_iron:2"), "放好料就該結束：" + ev);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 0), "放好料就結束，不等燒完");
		BlockPos fur = k.ctx.computeOnClient(mc -> BlockPos.of(k.agent().carry.smelting.in(blockagent.game.world.RuleGuard.dim(mc.level)).getFirst().pos()));
		check(waitFor(k, 2 * 200 + 200, () -> furnaceSlot(k, fur, 2).getCount() == 2), "熔爐應燒出 2 個鐵錠");
		String took = untilDone(k, k.ai.call(k.ctx, "smelt", args("action", "take")), 30);
		check(took.contains("took=iron_ingot:2") && !took.contains("xp=0"), "take 應收回 2 個鐵錠與經驗：" + took);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 2), "伺服器端應有 2 個鐵錠");
		var listed = k.ai.call(k.ctx, "smelt", args("action", "list"));
		check(listed.ok() && listed.text().contains("furnaces=0"), "收完後不再登記：" + listed.text());
		k.clearInventory();
		k.agent().events.drainAll();
		System.out.println("[ok] 暫停後重新打開熔爐放料，回頭 take 收 2 個鐵錠");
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
		String charcoal = untilDone(k, k.ai.call(k.ctx, "smelt", args("item", "charcoal", "count", 2)), 25);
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
		String done = untilDone(k, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 24, "fuel", "coal")), 40);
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
		String done = untilDone(k, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 16, "fuel", "coal")), 40);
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
	 * 不給座標走訪多座收成品與經驗沒有離線案例；離線的熔爐不會燒，經驗要案例自己給。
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
		String done = untilDone(k, k.ai.call(k.ctx, "smelt", args("item", "raw_iron", "count", 6, "fuel", "oak_planks")), 40);
		check(done.contains("placed=raw_iron:6") && done.contains("furnaces=2") && done.contains("fuel=oak_planks:4"),
			"6 個粗鐵應以 3 個一批分到兩座高爐：" + done);
		k.cmd("tp @p " + TestKit.pos(c.south(8)));
		k.ctx.waitTicks(4);
		check(waitFor(k, 6 * 200 + 200, () -> blasts.stream().allMatch(p -> furnaceSlot(k, p, 2).getCount() == 3)), "兩座高爐都應燒完");
		String took = untilDone(k, k.ai.call(k.ctx, "smelt", args("action", "take")), 40);
		check(took.contains("took=iron_ingot:6") && took.contains("furnaces=2") && !took.contains("xp=0"),
			"take 應走回去收 6 個鐵錠與經驗：" + took);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.IRON_INGOT) == 6
			&& k.me(s).totalExperience > 0), "伺服器端應有 6 個鐵錠與經驗");
		check(blasts.stream().allMatch(p -> furnaceSlot(k, p, 2).isEmpty()), "高爐產物格應被收空");
		System.out.println("[ok] 兩座高爐燒完後回頭 take 收 6 個鐵錠");
	}
}
