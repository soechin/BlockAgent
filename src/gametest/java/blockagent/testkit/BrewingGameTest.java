package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * T19：釀造台(docs/SPEC.md S4.2l)。從背包裡的釀造台、玻璃瓶、地獄疙瘩、熔岩球與烈焰粉開始：
 * 用 {@code use_item} 對水源裝 3 瓶水，{@code brew} 放台補燃料釀出粗製藥水，再釀成抗火藥水，
 * {@code brew(action=list)} 回報內部狀態，{@code brew(action=take)} 取出台上的瓶子。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=BrewingGameTest}
 */
@SuppressWarnings("UnstableApiUsage")
public class BrewingGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.skip("BrewingGameTest")) return;
		try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, sp);
			BlockPos c = k.myPos();
			k.flatArena(c, 12);
			k.start();
			testBrewFireResistanceFromScratch(k, c);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private static String finishTask(TestKit k, McpTestClient.Result r) {
		check(r.ok(), "任務啟動失敗：" + r.text());
		if (r.text().contains("WAIT task_running")) {
			return r.text() + "\n" + k.eventsUntil("task_done:", 60);
		}
		return r.text();
	}

	private static int countPotion(TestKit k, net.minecraft.core.Holder<net.minecraft.world.item.alchemy.Potion> potion) {
		return k.server.computeOnServer(s -> {
			var inv = k.me(s).getInventory();
			int n = 0;
			for (int i = 0; i < 36; i++) {
				ItemStack st = inv.getItem(i);
				PotionContents pc = st.get(DataComponents.POTION_CONTENTS);
				if (st.is(Items.POTION) && pc != null && pc.is(potion)) n += st.getCount();
			}
			return n;
		});
	}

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
		k.expectError(noBottle, "MISSING_MATERIALS", "T19 沒有水瓶時 brew");
		check(noBottle.text().contains("potion[water]") && noBottle.text().contains("glass_bottle"),
			"T19 缺瓶子時應提示地獄疙瘩要用水瓶、可用玻璃瓶裝水：" + noBottle.text());
		k.expectError(k.ai.call(k.ctx, "brew", args("ingredient", "diamond")), "INVALID_ARGUMENT", "T19 不是藥材的 ingredient");

		for (int i = 0; i < 3; i++) {
			var fill = k.ai.call(k.ctx, "use_item", args("item", "glass_bottle", "x", water.getX(), "y", water.getY(), "z", water.getZ()));
			check(fill.ok(), "T19 第 " + (i + 1) + " 次裝水失敗：" + fill.text());
			k.ctx.waitTicks(4);
		}
		check(countPotion(k, Potions.WATER) == 3, "T19 應裝好 3 瓶水，實際 " + countPotion(k, Potions.WATER));

		// 第一步：背包裡的釀造台放下來，補烈焰粉，水瓶 + 地獄疙瘩 → 粗製藥水
		String awkward = finishTask(k, k.ai.call(k.ctx, "brew", args("ingredient", "nether_wart")));
		check(awkward.contains("place_stand=true") && awkward.contains("expect=potion[awkward]"),
			"T19 第一次 brew 應從背包放台並預告粗製藥水：" + awkward);
		check(awkward.contains("placed_stand=") && awkward.contains("brewed=") && awkward.contains("awkward"),
			"T19 應回報釀好的粗製藥水：" + awkward);
		check(countPotion(k, Potions.AWKWARD) == 3, "T19 背包應有 3 瓶粗製藥水，實際 " + countPotion(k, Potions.AWKWARD));
		BlockPos stand = k.server.computeOnServer(s -> {
			BlockPos me = k.me(s).blockPosition();
			for (BlockPos p : BlockPos.betweenClosed(me.offset(-4, -2, -4), me.offset(4, 2, 4))) {
				if (s.overworld().getBlockState(p).is(Blocks.BREWING_STAND)) return p.immutable();
			}
			return null;
		});
		check(stand != null, "T19 附近應有放好的釀造台");

		// 第二步：自動找到剛才放的空台，粗製藥水 + 熔岩球 → 抗火藥水
		String fire = finishTask(k, k.ai.call(k.ctx, "brew", args("ingredient", "magma_cream", "match", "awkward")));
		check(fire.contains("stand=" + stand.getX() + "," + stand.getY() + "," + stand.getZ()) && fire.contains("fire_resistance"),
			"T19 第二次 brew 應用同一座台釀出抗火藥水：" + fire);
		check(countPotion(k, Potions.FIRE_RESISTANCE) == 3, "T19 背包應有 3 瓶抗火藥水，實際 " + countPotion(k, Potions.FIRE_RESISTANCE));
		check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.BLAZE_POWDER) == 0
				&& k.me(s).getInventory().countItem(Items.MAGMA_CREAM) == 0 && k.me(s).getInventory().countItem(Items.NETHER_WART) == 0),
			"T19 烈焰粉、地獄疙瘩與熔岩球都應用掉");

		// 內部狀態：瓶子格空、燃料剩 18 次(一份烈焰粉 20 次，釀了 2 次)、沒在釀
		String list = finishTask(k, k.ai.call(k.ctx, "brew", args("action", "list")));
		check(list.contains("bottles=none,none,none") && list.contains("fuel=18") && list.contains("brewing=false"),
			"T19 list 應回報空瓶子格、剩餘燃料與沒在釀：" + list);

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
		k.expectError(busy, "NO_STATION", "T19 唯一的台上有瓶子且背包沒有台");
		String take = finishTask(k, k.ai.call(k.ctx, "brew",
			args("action", "take", "x", stand.getX(), "y", stand.getY(), "z", stand.getZ())));
		check(take.contains("took=") && take.contains("potion=water") && take.contains("bottles=none,none,none"),
			"T19 take 應取出台上的水瓶：" + take);
		check(countPotion(k, Potions.WATER) == 2, "T19 背包應有 2 瓶水，實際 " + countPotion(k, Potions.WATER));
		System.out.println("[ok] T19 從零釀出抗火藥水、list 內部狀態與 take 取瓶");
	}
}
