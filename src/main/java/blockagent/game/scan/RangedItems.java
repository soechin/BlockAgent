package blockagent.game.scan;

import blockagent.core.combat.RangedFacts;
import blockagent.core.combat.RangedFacts.Kind;
import blockagent.core.combat.RangedFacts.Landing;
import blockagent.core.combat.RangedTable;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 會射出或丟出東西的物品的判斷。種類固定的特性查 {@link RangedTable}；這裡把物品對到表的那一列，並讀物品當下的狀態(弩有沒有上箭)。
 * 判斷「這是不是弓、弩、三叉戟或丟擲物」都經這裡，不要在任務、反射或戰鬥裡自己比對物品種類。
 */
public final class RangedItems {
	private RangedItems() {
	}

	/** 不是會射或丟的物品時放進快取的佔位(ConcurrentHashMap 不能放 null)。 */
	private static final RangedFacts NOT_RANGED = new RangedFacts("", null, null, Landing.HIT);
	private static final Map<Item, RangedFacts> CACHE = new ConcurrentHashMap<>();

	/** 這個物品在表裡的那一列；不是會射或丟的物品回 null。 */
	public static RangedFacts of(Item item) {
		RangedFacts facts = CACHE.computeIfAbsent(item, i -> {
			RangedFacts row = RangedTable.of(BuiltInRegistries.ITEM.getKey(i).getPath());
			return row == null ? NOT_RANGED : row;
		});
		return facts == NOT_RANGED ? null : facts;
	}

	/** 怎麼出手；不是會射或丟的物品回 null。 */
	public static Kind kind(Item item) {
		RangedFacts facts = of(item);
		return facts == null ? null : facts.kind();
	}

	public static Kind kind(ItemStack stack) {
		return kind(stack.getItem());
	}

	public static boolean isBow(ItemStack stack) {
		return kind(stack) == Kind.BOW;
	}

	public static boolean isCrossbow(ItemStack stack) {
		return kind(stack) == Kind.CROSSBOW;
	}

	public static boolean isTrident(ItemStack stack) {
		return kind(stack) == Kind.TRIDENT;
	}

	/** 按一下就丟出去的物品(雪球、蛋、珍珠、噴濺/滯留藥水、經驗瓶)。 */
	public static boolean isThrown(Item item) {
		return kind(item) == Kind.THROW;
	}

	/** 拿在手上對人射的武器：弓、弩、三叉戟。 */
	public static boolean isWeapon(ItemStack stack) {
		Kind kind = kind(stack);
		return kind != null && kind.weapon();
	}

	/** 上好箭的弩：按一下就射。 */
	public static boolean loadedCrossbow(ItemStack stack) {
		return isCrossbow(stack) && CrossbowItem.isCharged(stack);
	}

	/** 丟出去會把自己傳送過去(終界珍珠)。 */
	public static boolean teleports(Item item) {
		RangedFacts facts = of(item);
		return facts != null && facts.landing() == Landing.TELEPORT;
	}

	/** 丟出去會在落點周圍潑出藥水效果(噴濺、滯留藥水)。 */
	public static boolean splashes(Item item) {
		RangedFacts facts = of(item);
		return facts != null && facts.landing() == Landing.SPLASH;
	}
}
