package blockagent.testkit.station;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;


import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 附魔台、鐵砧、砂輪、釀造台，以及寫告示牌與書。
 */
@SuppressWarnings("UnstableApiUsage")
public class EnchantGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "EnchantGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("enchant", this::testEnchant);
			arena.test("anvil", this::testAnvil);
			arena.test("grindstone", this::testGrindstone);
			arena.test("brew", this::testBrewFireResistanceFromScratch);
			arena.test("write_sign_and_book", this::writeSignAndBook);
		}
		suite.finish();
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
		String preNoBooks = untilDone(k, k.ai.call(k.ctx, "enchant", args("action", "preview", "item", "diamond_pickaxe")), 25);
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

		String pre30 = untilDone(k, k.ai.call(k.ctx, "enchant", args("action", "preview", "item", "diamond_pickaxe")), 25);
		check(pre30.contains("max_level=30"), "15 書架附魔台預覽應達 max_level=30：" + pre30);

		// 缺青金石：事前檢查回 MISSING_MATERIALS
		var noLapis = k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3));
		k.expectError(noLapis, "MISSING_MATERIALS", "沒有青金石應回 MISSING_MATERIALS");

		// 有青金石但 0 級：任務中檢查等級不足回 MISSING_MATERIALS
		k.give("minecraft:lapis_lazuli", 6);
		var lowLv = k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3));
		String lowLvText = TestKit.untilEnds(k, lowLv.text(), 15);
		check(lowLvText.contains("MISSING_MATERIALS") && lowLvText.contains("need_level="),
			"等級不足應以 MISSING_MATERIALS 失敗：" + lowLvText);

		// 給 30 級執行 option=3 附魔
		k.cmd("xp set @p 30 levels");
		k.ctx.waitTicks(4);
		String applied = untilDone(k, k.ai.call(k.ctx, "enchant", args("action", "apply", "item", "diamond_pickaxe", "option", 3)), 25);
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
		String pre = untilDone(k, k.ai.call(k.ctx, "anvil",
			args("action", "preview", "item", "diamond_pickaxe", "second_item", "enchanted_book", "second_match", "efficiency")), 25);
		check(pre.contains("owner=other") && pre.contains("cost=") && pre.contains("too_expensive=false"),
			"鐵砧預覽應回報 owner=other、cost 與 too_expensive=false：" + pre);

		// 執行合書
		String merged = untilDone(k, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "diamond_pickaxe", "second_item", "enchanted_book", "second_match", "efficiency")), 25);
		check(merged.contains("result=") && merged.contains("diamond_pickaxe") && merged.contains("efficiency:3"),
			"鐵砧合書應產出效率 III 鑽石鎬：" + merged);

		// 確保鐵砧還在(萬一 12% 碎掉先補一座供後續驗證)
		k.setBlock(anvilPos, Blocks.ANVIL.defaultBlockState());
		k.ctx.waitTicks(2);

		// 用鐵錠修補殘血鐵鎬
		String repaired = untilDone(k, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "iron_pickaxe", "second_item", "iron_ingot")), 25);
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
		String renamed = untilDone(k, k.ai.call(k.ctx, "anvil",
			args("action", "apply", "item", "name_tag", "rename", "Lucky")), 25);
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
		String tooExpText = TestKit.untilEnds(k, tooExp.text(), 15);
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

		String disench = untilDone(k, k.ai.call(k.ctx, "grindstone", args("item", "iron_sword", "match", "sharpness")), 25);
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

		String combine = untilDone(k, k.ai.call(k.ctx, "grindstone",
			args("item", "iron_pickaxe", "second_item", "iron_pickaxe")), 25);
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
		String wroteFront = untilDone(k, k.ai.call(k.ctx, "write_sign", front), 20);
		System.out.println("[write_sign] front: " + wroteFront);
		check(wroteFront.contains("side=front") && wroteFront.contains("lines=3") && wroteFront.contains("wrapped=true"),
			"正面應寫 3 行(第二行太寬折成兩行)：" + wroteFront);
		check(signLine(k, sign, SignTextSlot.FRONT, 0).equals("Ming's base") && !signLine(k, sign, SignTextSlot.FRONT, 2).isEmpty()
			&& (signLine(k, sign, SignTextSlot.FRONT, 1) + " " + signLine(k, sign, SignTextSlot.FRONT, 2)).equals("Iron mine is to the left"),
			"伺服器端正面文字應去掉格式碼並在字詞間折行");

		var back = at.deepCopy();
		back.addProperty("text", "Welcome");
		back.addProperty("side", "back");
		String wroteBack = untilDone(k, k.ai.call(k.ctx, "write_sign", back), 30);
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

		String draft = untilDone(k, k.ai.call(k.ctx, "write_book", args("text", "Day 1\nFound iron.\n---\nDay 2")), 15);
		System.out.println("[write_book] draft: " + draft);
		check(draft.contains("item=writable_book") && draft.contains("pages=2"), "書與羽毛筆應寫成兩頁：" + draft);
		String signed = untilDone(k, k.ai.call(k.ctx, "write_book", args("text", "Day 3", "title", "Diary", "append", true)), 15);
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
		String awkward = untilDone(k, k.ai.call(k.ctx, "brew", args("ingredient", "nether_wart")), 60);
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
		String fire = untilDone(k, k.ai.call(k.ctx, "brew", args("ingredient", "magma_cream", "match", "awkward")), 60);
		check(fire.contains("stand=" + stand.getX() + "," + stand.getY() + "," + stand.getZ()) && fire.contains("fire_resistance"),
			"第二次 brew 應用同一座台釀出抗火藥水：" + fire);
		check(countPotion(k, Potions.FIRE_RESISTANCE) == 3, "背包應有 3 瓶抗火藥水，實際 " + countPotion(k, Potions.FIRE_RESISTANCE) + "：" + fire);
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.BLAZE_POWDER) == 0
				&& k.me(s).getInventory().countItem(Items.MAGMA_CREAM) == 0 && k.me(s).getInventory().countItem(Items.NETHER_WART) == 0),
			"烈焰粉、地獄疙瘩與熔岩球都應用掉");

		// 內部狀態：瓶子格空、燃料剩 18 次(一份烈焰粉 20 次，釀了 2 次)、沒在釀
		String list = untilDone(k, k.ai.call(k.ctx, "brew", args("action", "list")), 60);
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
		String take = untilDone(k, k.ai.call(k.ctx, "brew",
			args("action", "take", "x", stand.getX(), "y", stand.getY(), "z", stand.getZ())), 60);
		check(take.contains("took=") && take.contains("potion=water") && take.contains("bottles=none,none,none"),
			"take 應取出台上的水瓶：" + take);
		check(countPotion(k, Potions.WATER) == 2, "背包應有 2 瓶水，實際 " + countPotion(k, Potions.WATER));
		System.out.println("[ok] 從零釀出抗火藥水、list 內部狀態與 take 取瓶");
	}
}
