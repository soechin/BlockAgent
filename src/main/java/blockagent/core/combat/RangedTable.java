package blockagent.core.combat;

import blockagent.core.combat.RangedFacts.Kind;
import blockagent.core.combat.RangedFacts.Landing;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 會射出或丟出東西的物品的知識表：一種一列，內容都是 26.3 原版。彈道數值的依據寫在 {@link Ballistics} 各個模型上；
 * 哪個物品屬於哪一種出手方式照原版的物品類別({@code BowItem}、{@code CrossbowItem}、{@code TridentItem}、
 * {@code SnowballItem}、{@code EggItem}、{@code EnderpearlItem}、{@code ThrowablePotionItem}、{@code ExperienceBottleItem})，
 * 由 {@code RangedItemsTest} 對整個物品登錄逐一核對。讀物品當下狀態(弩有沒有上箭)的地方在 {@code game/scan/RangedItems}。
 */
public final class RangedTable {
	private RangedTable() {
	}

	private static final Map<String, RangedFacts> BY_ITEM = new LinkedHashMap<>();

	static {
		row("bow", Kind.BOW, Ballistics.ARROW, Landing.HIT);
		row("crossbow", Kind.CROSSBOW, Ballistics.CROSSBOW_ARROW, Landing.HIT);
		row("trident", Kind.TRIDENT, Ballistics.TRIDENT, Landing.HIT);
		row("snowball", Kind.THROW, Ballistics.THROWN, Landing.HIT);
		// 三種蛋都是 EggItem(javap 26.3 Items 的靜態初始化)
		row("egg", Kind.THROW, Ballistics.THROWN, Landing.HIT);
		row("blue_egg", Kind.THROW, Ballistics.THROWN, Landing.HIT);
		row("brown_egg", Kind.THROW, Ballistics.THROWN, Landing.HIT);
		row("ender_pearl", Kind.THROW, Ballistics.THROWN, Landing.TELEPORT);
		row("splash_potion", Kind.THROW, Ballistics.POTION, Landing.SPLASH);
		row("lingering_potion", Kind.THROW, Ballistics.POTION, Landing.SPLASH);
		row("experience_bottle", Kind.THROW, Ballistics.XP_BOTTLE, Landing.HIT);
	}

	private static void row(String item, Kind kind, Ballistics.Model model, Landing landing) {
		BY_ITEM.put(item, new RangedFacts(item, kind, model, landing));
	}

	/** 所有列，照表的順序。 */
	public static Iterable<RangedFacts> rows() {
		return Collections.unmodifiableCollection(BY_ITEM.values());
	}

	/** 這個物品 id(不含命名空間)的那一列；不是會射或丟的物品回 null。 */
	public static RangedFacts of(String item) {
		return BY_ITEM.get(item);
	}
}
