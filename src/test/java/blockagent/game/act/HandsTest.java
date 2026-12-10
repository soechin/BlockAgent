package blockagent.game.act;

import blockagent.game.act.Hands.Cost;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 換上快捷列時擠掉哪一格的純邏輯測試。 */
class HandsTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void costRanksWhatAStackIsWorthOnTheHotbar() {
		// 單元測試用直接 Holder 提供元件，實際物品的預設元件由遊戲測試驗證。
		var bucket = new ItemStack(Holder.direct(Items.WATER_BUCKET));
		var hotbar = new ArrayList<>(Collections.nCopies(Inventory.SELECTION_SIZE, bucket));
		hotbar.set(0, new ItemStack(Holder.direct(Items.BOW, DataComponentMap.builder()
			.set(DataComponents.MAX_DAMAGE, 384).set(DataComponents.UNBREAKABLE, Unit.INSTANCE).build())));
		hotbar.set(1, new ItemStack(Holder.direct(Items.COPPER_TORCH)));
		hotbar.set(2, new ItemStack(Holder.direct(Items.OAK_PLANKS)));
		hotbar.set(3, new ItemStack(Holder.direct(Items.COBBLESTONE)));
		hotbar.set(4, ItemStack.EMPTY);

		Cost[] costs = Hands.costs(hotbar, 2, s -> s.getItem() == Items.COBBLESTONE);
		assertArrayEquals(new Cost[]{Cost.DAMAGEABLE, Cost.VALUABLE, Cost.IN_USE, Cost.KEPT, Cost.EMPTY,
			Cost.VALUABLE, Cost.VALUABLE, Cost.VALUABLE, Cost.VALUABLE}, costs, "不會壞的弓仍算工具；正在用的那一格最貴");
	}

	@Test
	void scaffoldOnlyTakesEmptyOrPlainSlots() {
		Cost[] costs = filled(Cost.VALUABLE);
		costs[0] = Cost.DAMAGEABLE;
		costs[2] = Cost.PLAIN;
		assertEquals(2, Hands.pickSlot(costs, Cost.PLAIN, -1));

		costs[2] = Cost.KEPT;
		assertEquals(-1, Hands.pickSlot(costs, Cost.PLAIN, -1), "任務要留的建材不拿來換墊腳方塊");

		costs[8] = Cost.EMPTY;
		assertEquals(8, Hands.pickSlot(costs, Cost.PLAIN, -1));
	}

	@Test
	void pickSlotTakesTheCheapestAndPrefersTheGivenSlotOnTies() {
		Cost[] costs = {Cost.DAMAGEABLE, Cost.DAMAGEABLE, Cost.DAMAGEABLE, Cost.EMPTY, Cost.PLAIN,
			Cost.DAMAGEABLE, Cost.PLAIN, Cost.PLAIN, Cost.PLAIN};
		assertEquals(3, Hands.pickSlot(costs, Cost.IN_USE, 0), "有空格時優先換空格");

		costs[3] = Cost.DAMAGEABLE;
		assertEquals(4, Hands.pickSlot(costs, Cost.IN_USE, 0), "不把工具擠出去");
		assertEquals(7, Hands.pickSlot(costs, Cost.IN_USE, 7), "同樣代價先用偏好的那一格");

		costs[4] = Cost.KEPT;
		assertEquals(6, Hands.pickSlot(costs, Cost.IN_USE, 0), "要留的建材跳過，換下一格一般物品");

		Cost[] tools = filled(Cost.DAMAGEABLE);
		tools[0] = Cost.KEPT;
		tools[1] = Cost.KEPT;
		assertEquals(2, Hands.pickSlot(tools, Cost.DAMAGEABLE, -1), "全是工具時才換掉沒宣告要留的工具");
		assertEquals(5, Hands.pickSlot(tools, Cost.DAMAGEABLE, 5), "換工具時先換掉被比下去的那一把");

		assertEquals(-1, Hands.pickSlot(filled(Cost.KEPT), Cost.DAMAGEABLE, -1), "全部要留時備料的請求不換");
		assertEquals(4, Hands.pickSlot(filled(Cost.KEPT), Cost.IN_USE, 4), "一定要拿到手上的請求換到手上那一格");
	}

	private static Cost[] filled(Cost cost) {
		Cost[] out = new Cost[Inventory.SELECTION_SIZE];
		java.util.Arrays.fill(out, cost);
		return out;
	}
}
