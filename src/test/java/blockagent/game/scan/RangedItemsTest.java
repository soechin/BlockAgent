package blockagent.game.scan;

import blockagent.core.combat.Ballistics;
import blockagent.core.combat.RangedFacts;
import blockagent.core.combat.RangedFacts.Kind;
import blockagent.core.combat.RangedFacts.Landing;
import blockagent.core.combat.RangedTable;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EggItem;
import net.minecraft.world.item.EnderpearlItem;
import net.minecraft.world.item.ExperienceBottleItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SnowballItem;
import net.minecraft.world.item.ThrowablePotionItem;
import net.minecraft.world.item.TridentItem;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RangedItemsTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	/** 照原版物品類別該是哪一種出手方式；不是會射或丟的回 null。 */
	private static Kind vanillaKind(Item item) {
		if (item instanceof BowItem) return Kind.BOW;
		if (item instanceof CrossbowItem) return Kind.CROSSBOW;
		if (item instanceof TridentItem) return Kind.TRIDENT;
		boolean thrown = item instanceof SnowballItem || item instanceof EggItem || item instanceof EnderpearlItem
			|| item instanceof ThrowablePotionItem || item instanceof ExperienceBottleItem;
		return thrown ? Kind.THROW : null;
	}

	private static Ballistics.Model vanillaThrowModel(Item item) {
		if (item instanceof ThrowablePotionItem) return Ballistics.POTION;
		return item instanceof ExperienceBottleItem ? Ballistics.XP_BOTTLE : Ballistics.THROWN;
	}

	/** 遊戲改版多了同類別的新物品(例如新的蛋)時在這裡失敗：補一列。 */
	@Test
	void tableMatchesVanillaItemClasses() {
		List<String> diff = new ArrayList<>();
		for (Item item : BuiltInRegistries.ITEM) {
			String id = BuiltInRegistries.ITEM.getKey(item).getPath();
			Kind expected = vanillaKind(item);
			RangedFacts facts = RangedItems.of(item);
			if (expected != RangedItems.kind(item)) diff.add(id + " kind " + expected + " vs " + RangedItems.kind(item));
			if (facts == null) continue;
			if (expected == Kind.THROW && vanillaThrowModel(item) != facts.model()) diff.add(id + " model");
			if (item instanceof EnderpearlItem != (facts.landing() == Landing.TELEPORT)) diff.add(id + " teleport");
			if (item instanceof ThrowablePotionItem != (facts.landing() == Landing.SPLASH)) diff.add(id + " splash");
		}
		assertTrue(diff.isEmpty(), diff.toString());
	}

	@Test
	void everyRowIsARegisteredItem() {
		for (RangedFacts row : RangedTable.rows()) {
			assertTrue(BuiltInRegistries.ITEM.containsKey(Identifier.withDefaultNamespace(row.item())), row.item());
		}
	}

	@Test
	void weaponsAndModels() {
		assertSame(Ballistics.ARROW, RangedItems.of(Items.BOW).model());
		assertSame(Ballistics.CROSSBOW_ARROW, RangedItems.of(Items.CROSSBOW).model());
		assertSame(Ballistics.TRIDENT, RangedItems.of(Items.TRIDENT).model());
		// ItemStack 要進世界才綁得到元件，這裡只驗物品那一層
		for (Item weapon : List.of(Items.BOW, Items.CROSSBOW, Items.TRIDENT)) assertTrue(RangedItems.kind(weapon).weapon(), weapon.toString());
		assertFalse(RangedItems.kind(Items.SNOWBALL).weapon(), "丟擲物不是拿在手上的武器");
		assertNull(RangedItems.kind(Items.STICK));
		assertNull(RangedItems.of(Items.ARROW), "箭是彈藥，不是出手的物品");
	}

	@Test
	void thrownItemsAndLandings() {
		assertTrue(RangedItems.isThrown(Items.BLUE_EGG));
		assertFalse(RangedItems.isThrown(Items.TRIDENT));
		assertFalse(RangedItems.isThrown(Items.POTION), "喝的藥水不能丟");
		assertTrue(RangedItems.teleports(Items.ENDER_PEARL));
		assertFalse(RangedItems.teleports(Items.SNOWBALL));
		assertTrue(RangedItems.splashes(Items.LINGERING_POTION));
		assertFalse(RangedItems.splashes(Items.EXPERIENCE_BOTTLE));
		assertFalse(RangedItems.splashes(Items.STONE));
	}
}
